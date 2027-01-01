package com.leviknet.vpn.corehost

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

internal object CoreHostTestFixtures {
    const val TEST_PACKAGE = "com.leviknet.vpn"
    const val TEST_ABI_ARM64 = "arm64-v8a"
    const val TEST_ABI_X86_64 = "x86_64"
    const val TEST_ABI_ARM32 = "armeabi-v7a"
    const val TEST_PSK = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 32 zero bytes in base64url (43 chars)

    fun generateP256KeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    fun publicKeyBase64(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    fun signBytes(privateKey: PrivateKey, payload: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(payload)
            sign()
        }
        return Base64.getEncoder().encodeToString(sig).toByteArray(Charsets.UTF_8)
    }

    fun signEnvelope(keyId: String, privateKey: PrivateKey, payload: ByteArray): ByteArray {
        val b64 = signBytes(privateKey, payload).decodeToString()
        return "$keyId:$b64".toByteArray(Charsets.UTF_8)
    }

    /**
     * Synthesizes a valid minimal little-endian ELF shared library (`ET_DYN`) with customizable
     * ABI class/machine, `PT_LOAD` page alignment, `PT_DYNAMIC` + `DT_NEEDED` entries, and unique
     * payload marker so Experiment A builds A and B have genuinely distinct SHA-256 digests.
     */
    fun buildSyntheticElf(
        abi: String = TEST_ABI_ARM64,
        loadAlign: Long = if (abi == TEST_ABI_ARM32) 4096L else 16384L,
        loadOffsetModMismatch: Boolean = false,
        elfType: Int = 3, // ET_DYN
        includeDynamic: Boolean = true,
        neededLibs: List<String> = listOf("libc.so", "libdl.so"),
        payloadMarker: String = "build-A",
        totalSize: Int = 8192,
    ): ByteArray {
        require(totalSize >= 4096)
        val is64 = abi != TEST_ABI_ARM32
        val machine = when (abi) {
            TEST_ABI_ARM64 -> 183
            TEST_ABI_X86_64 -> 62
            TEST_ABI_ARM32 -> 40
            else -> error("Unknown abi $abi")
        }

        val bytes = ByteArray(totalSize)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // ELF magic & identification
        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = (if (is64) 2 else 1).toByte() // EI_CLASS
        bytes[5] = 1 // EI_DATA = little-endian
        bytes[6] = 1 // EI_VERSION

        val phOff = if (is64) 64L else 52L
        val phEntSize = if (is64) 56 else 32
        val phNum = if (includeDynamic) 2 else 1

        buf.putShort(16, elfType.toShort())
        buf.putShort(18, machine.toShort())
        buf.putInt(20, 1) // e_version
        if (is64) {
            buf.putLong(32, phOff)
            buf.putShort(52, 64) // e_ehsize
            buf.putShort(54, phEntSize.toShort())
            buf.putShort(56, phNum.toShort())
        } else {
            buf.putInt(28, phOff.toInt())
            buf.putShort(40, 52) // e_ehsize
            buf.putShort(42, phEntSize.toShort())
            buf.putShort(44, phNum.toShort())
        }

        // Layout inside PT_LOAD [0..totalSize):
        //   0x0400: string table (DT_STRTAB)
        //   0x0800: PT_DYNAMIC entries
        //   0x0C00: unique payload marker
        val strtabOff = 0x0400
        val dynOff = 0x0800
        val markerOff = 0x0C00

        val strOut = ByteArrayOutputStream()
        strOut.write(0) // offset 0 = empty string
        val neededOffsets = mutableListOf<Int>()
        for (lib in neededLibs) {
            neededOffsets += strOut.size()
            strOut.write(lib.toByteArray(Charsets.UTF_8))
            strOut.write(0)
        }
        val strtabBytes = strOut.toByteArray()
        System.arraycopy(strtabBytes, 0, bytes, strtabOff, strtabBytes.size)

        val dynEntrySize = if (is64) 16 else 8
        val dynEntries = mutableListOf<Pair<Long, Long>>()
        for (off in neededOffsets) {
            dynEntries += 1L to off.toLong() // DT_NEEDED
        }
        dynEntries += 5L to strtabOff.toLong() // DT_STRTAB (vaddr == offset since PT_LOAD vaddr=0)
        dynEntries += 10L to strtabBytes.size.toLong() // DT_STRSZ
        dynEntries += 0L to 0L // DT_NULL

        val dynSize = dynEntries.size * dynEntrySize
        var pos = dynOff
        for ((tag, value) in dynEntries) {
            if (is64) {
                buf.putLong(pos, tag)
                buf.putLong(pos + 8, value)
            } else {
                buf.putInt(pos, tag.toInt())
                buf.putInt(pos + 4, value.toInt())
            }
            pos += dynEntrySize
        }

        val markerBytes = payloadMarker.toByteArray(Charsets.UTF_8)
        System.arraycopy(markerBytes, 0, bytes, markerOff, minOf(markerBytes.size, totalSize - markerOff))

        // Program header 0: PT_LOAD
        val ph0 = phOff.toInt()
        val loadVaddr = if (loadOffsetModMismatch) 0x1000L else 0L
        if (is64) {
            buf.putInt(ph0, 1) // PT_LOAD
            buf.putInt(ph0 + 4, 5) // PF_R | PF_X
            buf.putLong(ph0 + 8, 0L) // p_offset
            buf.putLong(ph0 + 16, loadVaddr) // p_vaddr
            buf.putLong(ph0 + 24, loadVaddr) // p_paddr
            buf.putLong(ph0 + 32, totalSize.toLong()) // p_filesz
            buf.putLong(ph0 + 40, totalSize.toLong()) // p_memsz
            buf.putLong(ph0 + 48, loadAlign) // p_align
        } else {
            buf.putInt(ph0, 1) // PT_LOAD
            buf.putInt(ph0 + 4, 0) // p_offset
            buf.putInt(ph0 + 8, loadVaddr.toInt()) // p_vaddr
            buf.putInt(ph0 + 12, loadVaddr.toInt()) // p_paddr
            buf.putInt(ph0 + 16, totalSize) // p_filesz
            buf.putInt(ph0 + 20, totalSize) // p_memsz
            buf.putInt(ph0 + 24, 5) // PF_R | PF_X
            buf.putInt(ph0 + 28, loadAlign.toInt()) // p_align
        }

        // Program header 1: PT_DYNAMIC
        if (includeDynamic) {
            val ph1 = ph0 + phEntSize
            if (is64) {
                buf.putInt(ph1, 2) // PT_DYNAMIC
                buf.putInt(ph1 + 4, 6) // PF_R | PF_W
                buf.putLong(ph1 + 8, dynOff.toLong())
                buf.putLong(ph1 + 16, dynOff.toLong())
                buf.putLong(ph1 + 24, dynOff.toLong())
                buf.putLong(ph1 + 32, dynSize.toLong())
                buf.putLong(ph1 + 40, dynSize.toLong())
                buf.putLong(ph1 + 48, 8L)
            } else {
                buf.putInt(ph1, 2) // PT_DYNAMIC
                buf.putInt(ph1 + 4, dynOff)
                buf.putInt(ph1 + 8, dynOff)
                buf.putInt(ph1 + 12, dynOff)
                buf.putInt(ph1 + 16, dynSize)
                buf.putInt(ph1 + 20, dynSize)
                buf.putInt(ph1 + 24, 6)
                buf.putInt(ph1 + 28, 4)
            }
        }

        return bytes
    }

    fun writeTempElf(dir: File, name: String, bytes: ByteArray): File {
        dir.mkdirs()
        return File(dir, name).apply { writeBytes(bytes) }
    }
}
