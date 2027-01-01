package com.leviknet.vpn.corehost

import android.os.Build
import android.os.Process
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CoreElfValidationException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

data class CoreElfInspection(
    val abi: String,
    val elfClass: Int,
    val machine: Int,
    val loadSegmentCount: Int,
    val minLoadAlign: Long,
    val hasDynamicSegment: Boolean,
    val neededLibraries: List<String>,
)

/**
 * Pure binary ELF validator verifying architecture, shared-object type, 16KB page-size
 * alignment (Android 15+/targetSdk 35+ requirement), and DT_NEEDED system dependencies.
 */
object CoreElfValidator {
    private const val ELFCLASS32 = 1
    private const val ELFCLASS64 = 2
    private const val ELFDATA2LSB = 1
    private const val ET_DYN = 3
    private const val EM_ARM = 40
    private const val EM_X86_64 = 62
    private const val EM_AARCH64 = 183

    private const val PT_LOAD = 1
    private const val PT_DYNAMIC = 2

    private const val DT_NULL = 0L
    private const val DT_NEEDED = 1L
    private const val DT_STRTAB = 5L
    private const val DT_STRSZ = 10L

    const val PAGE_SIZE_4K = 4096L
    const val PAGE_SIZE_16K = 16384L

    private const val MAX_PHDRS = 64
    private const val MAX_DYNAMIC_ENTRIES = 1024
    private const val MAX_STRTAB_BYTES = 2 * 1024 * 1024
    private const val MAX_NEEDED_LIB_NAME = 128

    private val ALLOWED_SYSTEM_LIBS = setOf(
        "libc.so",
        "libdl.so",
        "libm.so",
        "liblog.so",
        "libz.so",
        "libandroid.so",
        "libstdc++.so",
        "libc++_shared.so",
    )

    private val ABI_SPEC = mapOf(
        "arm64-v8a" to Pair(ELFCLASS64, EM_AARCH64),
        "armeabi-v7a" to Pair(ELFCLASS32, EM_ARM),
        "x86_64" to Pair(ELFCLASS64, EM_X86_64),
    )

    fun validate(file: File, expectedAbi: String): CoreElfInspection {
        val spec = ABI_SPEC[expectedAbi]
            ?: throw CoreElfValidationException("Unsupported target ABI: $expectedAbi")
        if (!file.isFile) {
            throw CoreElfValidationException("Module file does not exist")
        }
        val fileLength = file.length()
        if (fileLength < 64L) {
            throw CoreElfValidationException("File is too small to be a valid ELF shared library")
        }

        RandomAccessFile(file, "r").use { raf ->
            val ehdr = ByteArray(64)
            raf.readFully(ehdr)
            if (ehdr[0] != 0x7f.toByte() ||
                ehdr[1] != 'E'.code.toByte() ||
                ehdr[2] != 'L'.code.toByte() ||
                ehdr[3] != 'F'.code.toByte()
            ) {
                throw CoreElfValidationException("Invalid ELF magic header")
            }
            val elfClass = ehdr[4].toInt() and 0xff
            val elfData = ehdr[5].toInt() and 0xff
            if (elfData != ELFDATA2LSB) {
                throw CoreElfValidationException("ELF must be little-endian")
            }
            if (elfClass != spec.first) {
                throw CoreElfValidationException(
                    "ELF class $elfClass does not match expected ABI $expectedAbi",
                )
            }

            val buf = ByteBuffer.wrap(ehdr).order(ByteOrder.LITTLE_ENDIAN)
            val elfType = buf.getShort(16).toInt() and 0xffff
            val elfMachine = buf.getShort(18).toInt() and 0xffff
            if (elfType != ET_DYN) {
                throw CoreElfValidationException("ELF must be ET_DYN shared library (got $elfType)")
            }
            if (elfMachine != spec.second) {
                throw CoreElfValidationException(
                    "ELF machine $elfMachine does not match expected ABI $expectedAbi",
                )
            }

            val is64 = elfClass == ELFCLASS64
            val phOff = if (is64) buf.getLong(32) else (buf.getInt(28).toLong() and 0xffffffffL)
            val phEntSize = buf.getShort(if (is64) 54 else 42).toInt() and 0xffff
            val phNum = buf.getShort(if (is64) 56 else 44).toInt() and 0xffff
            val expectedEntSize = if (is64) 56 else 32
            if (phOff <= 0L || phNum !in 1..MAX_PHDRS || phEntSize != expectedEntSize) {
                throw CoreElfValidationException("Invalid ELF program header table")
            }
            val phTableEnd = phOff + phNum.toLong() * phEntSize
            if (phTableEnd > fileLength) {
                throw CoreElfValidationException("ELF program header table exceeds file length")
            }

            val phBytes = ByteArray(phNum * phEntSize)
            raf.seek(phOff)
            raf.readFully(phBytes)
            val phBuf = ByteBuffer.wrap(phBytes).order(ByteOrder.LITTLE_ENDIAN)

            val requiredPageAlign = if (is64) PAGE_SIZE_16K else PAGE_SIZE_4K
            val loadSegments = mutableListOf<LoadSegment>()
            var dynamicSegment: DynamicSegment? = null
            var minLoadAlign = Long.MAX_VALUE

            for (i in 0 until phNum) {
                val base = i * phEntSize
                val pType = phBuf.getInt(base)
                val pOffset: Long
                val pVaddr: Long
                val pFilesz: Long
                val pMemsz: Long
                val pAlign: Long
                if (is64) {
                    pOffset = phBuf.getLong(base + 8)
                    pVaddr = phBuf.getLong(base + 16)
                    pFilesz = phBuf.getLong(base + 32)
                    pMemsz = phBuf.getLong(base + 40)
                    pAlign = phBuf.getLong(base + 48)
                } else {
                    pOffset = phBuf.getInt(base + 4).toLong() and 0xffffffffL
                    pVaddr = phBuf.getInt(base + 8).toLong() and 0xffffffffL
                    pFilesz = phBuf.getInt(base + 16).toLong() and 0xffffffffL
                    pMemsz = phBuf.getInt(base + 20).toLong() and 0xffffffffL
                    pAlign = phBuf.getInt(base + 28).toLong() and 0xffffffffL
                }

                if (pOffset < 0L || pFilesz < 0L || pOffset + pFilesz > fileLength) {
                    throw CoreElfValidationException("ELF segment exceeds file length")
                }

                when (pType) {
                    PT_LOAD -> {
                        if (pAlign < requiredPageAlign || (pAlign and (pAlign - 1L)) != 0L) {
                            throw CoreElfValidationException(
                                "PT_LOAD segment alignment $pAlign fails $requiredPageAlign-byte page requirement for $expectedAbi",
                            )
                        }
                        if ((pOffset % requiredPageAlign) != (pVaddr % requiredPageAlign)) {
                            throw CoreElfValidationException(
                                "PT_LOAD segment offset/vaddr not congruent modulo $requiredPageAlign",
                            )
                        }
                        if (pAlign < minLoadAlign) minLoadAlign = pAlign
                        loadSegments += LoadSegment(pOffset, pVaddr, pFilesz, pMemsz)
                    }
                    PT_DYNAMIC -> {
                        dynamicSegment = DynamicSegment(pOffset, pFilesz)
                    }
                }
            }

            if (loadSegments.isEmpty()) {
                throw CoreElfValidationException("ELF contains no PT_LOAD segments")
            }
            if (dynamicSegment == null) {
                throw CoreElfValidationException("ELF contains no PT_DYNAMIC segment")
            }

            val neededLibs = inspectNeededLibraries(raf, fileLength, is64, dynamicSegment, loadSegments)
            return CoreElfInspection(
                abi = expectedAbi,
                elfClass = elfClass,
                machine = elfMachine,
                loadSegmentCount = loadSegments.size,
                minLoadAlign = minLoadAlign,
                hasDynamicSegment = true,
                neededLibraries = neededLibs,
            )
        }
    }

    private fun inspectNeededLibraries(
        raf: RandomAccessFile,
        fileLength: Long,
        is64: Boolean,
        dynamicSegment: DynamicSegment,
        loadSegments: List<LoadSegment>,
    ): List<String> {
        val entrySize = if (is64) 16 else 8
        if (dynamicSegment.fileSize == 0L || dynamicSegment.fileSize > MAX_DYNAMIC_ENTRIES.toLong() * entrySize) {
            if (dynamicSegment.fileSize == 0L) return emptyList()
            throw CoreElfValidationException("PT_DYNAMIC segment exceeds allowed bounds")
        }
        val dynBytes = ByteArray(dynamicSegment.fileSize.toInt())
        raf.seek(dynamicSegment.offset)
        raf.readFully(dynBytes)
        val buf = ByteBuffer.wrap(dynBytes).order(ByteOrder.LITTLE_ENDIAN)

        val neededOffsets = mutableListOf<Long>()
        var strtabVaddr: Long? = null
        var strtabSize: Long? = null

        val count = dynBytes.size / entrySize
        for (i in 0 until count) {
            val base = i * entrySize
            val tag = if (is64) buf.getLong(base) else buf.getInt(base).toLong()
            val value = if (is64) buf.getLong(base + 8) else (buf.getInt(base + 4).toLong() and 0xffffffffL)
            when (tag) {
                DT_NULL -> break
                DT_NEEDED -> neededOffsets += value
                DT_STRTAB -> strtabVaddr = value
                DT_STRSZ -> strtabSize = value
            }
        }
        if (neededOffsets.isEmpty()) return emptyList()

        val vaddr = strtabVaddr
            ?: throw CoreElfValidationException("DT_NEEDED present without DT_STRTAB")
        val size = strtabSize
            ?: throw CoreElfValidationException("DT_NEEDED present without DT_STRSZ")
        if (size <= 0L || size > MAX_STRTAB_BYTES) {
            throw CoreElfValidationException("DT_STRSZ is out of bounds")
        }

        val strtabFileOffset = mapVaddrToFileOffset(vaddr, size, loadSegments)
            ?: throw CoreElfValidationException("DT_STRTAB does not map into any PT_LOAD segment")
        if (strtabFileOffset + size > fileLength) {
            throw CoreElfValidationException("DT_STRTAB exceeds file length")
        }

        val strtab = ByteArray(size.toInt())
        raf.seek(strtabFileOffset)
        raf.readFully(strtab)

        val result = mutableListOf<String>()
        for (off in neededOffsets) {
            if (off < 0L || off >= strtab.size) {
                throw CoreElfValidationException("DT_NEEDED string offset out of bounds")
            }
            val start = off.toInt()
            var end = start
            while (end < strtab.size && strtab[end] != 0.toByte() && end - start <= MAX_NEEDED_LIB_NAME) {
                end++
            }
            if (end >= strtab.size || strtab[end] != 0.toByte()) {
                throw CoreElfValidationException("Unterminated DT_NEEDED library name")
            }
            val name = strtab.copyOfRange(start, end).decodeToString()
            if (name !in ALLOWED_SYSTEM_LIBS) {
                throw CoreElfValidationException("Disallowed DT_NEEDED dependency: $name")
            }
            result += name
        }
        return result
    }

    private fun mapVaddrToFileOffset(
        vaddr: Long,
        size: Long,
        loadSegments: List<LoadSegment>,
    ): Long? {
        for (seg in loadSegments) {
            val segEnd = seg.vaddr + seg.fileSize
            if (vaddr >= seg.vaddr && vaddr + size <= segEnd) {
                return seg.offset + (vaddr - seg.vaddr)
            }
        }
        return null
    }

    private data class LoadSegment(
        val offset: Long,
        val vaddr: Long,
        val fileSize: Long,
        val memSize: Long,
    )

    private data class DynamicSegment(
        val offset: Long,
        val fileSize: Long,
    )
}

/**
 * Resolves the effective ABI of the CURRENT Android process, handling 32-bit app processes
 * running on 64-bit devices (Plan Section 4.2).
 */
internal object CoreProcessAbiDetector {
    fun currentProcessAbi(
        is64BitProcess: Boolean = runCatching { Process.is64Bit() }.getOrDefault(true),
        supported64Abis: Array<String> = runCatching { Build.SUPPORTED_64_BIT_ABIS }.getOrDefault(emptyArray()),
        supported32Abis: Array<String> = runCatching { Build.SUPPORTED_32_BIT_ABIS }.getOrDefault(emptyArray()),
        supportedAllAbis: Array<String> = runCatching { Build.SUPPORTED_ABIS }.getOrDefault(emptyArray()),
    ): String? {
        val preferred = if (is64BitProcess) supported64Abis else supported32Abis
        preferred.firstOrNull { it in CoreHostValidation.SUPPORTED_ABIS }?.let { return it }
        return supportedAllAbis.firstOrNull { abi ->
            abi in CoreHostValidation.SUPPORTED_ABIS &&
                (if (is64BitProcess) abi != "armeabi-v7a" else abi == "armeabi-v7a")
        }
    }
}
