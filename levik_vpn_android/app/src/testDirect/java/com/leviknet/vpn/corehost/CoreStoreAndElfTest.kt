package com.leviknet.vpn.corehost

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreStoreAndElfTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `validates 16KB-aligned ELF across arm64, x86_64, armeabi-v7a and rejects violations`() {
        val dir = tempFolder.newFolder("elf")

        for (abi in listOf("arm64-v8a", "x86_64", "armeabi-v7a")) {
            val ok = CoreHostTestFixtures.writeTempElf(
                dir,
                "ok-$abi.so",
                CoreHostTestFixtures.buildSyntheticElf(abi = abi),
            )
            val inspection = CoreElfValidator.validate(ok, abi)
            assertEquals(abi, inspection.abi)
            assertEquals(listOf("libc.so", "libdl.so"), inspection.neededLibraries)
        }

        // Wrong ABI (x86_64 binary validated as arm64-v8a)
        val x86Elf = CoreHostTestFixtures.writeTempElf(
            dir,
            "x86.so",
            CoreHostTestFixtures.buildSyntheticElf(abi = "x86_64"),
        )
        assertThrows(CoreElfValidationException::class.java) {
            CoreElfValidator.validate(x86Elf, "arm64-v8a")
        }

        // 4KB-only alignment on 64-bit ABI MUST fail 16KB Android page-size check!
        val bad4k = CoreHostTestFixtures.writeTempElf(
            dir,
            "bad4k.so",
            CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", loadAlign = 4096L),
        )
        assertThrows(CoreElfValidationException::class.java) {
            CoreElfValidator.validate(bad4k, "arm64-v8a")
        }

        // Non-congruent offset/vaddr mod 16KB MUST fail!
        val badMod = CoreHostTestFixtures.writeTempElf(
            dir,
            "badmod.so",
            CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", loadOffsetModMismatch = true),
        )
        assertThrows(CoreElfValidationException::class.java) {
            CoreElfValidator.validate(badMod, "arm64-v8a")
        }

        // Non-ET_DYN (ET_EXEC = 2) rejected
        val execElf = CoreHostTestFixtures.writeTempElf(
            dir,
            "exec.so",
            CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", elfType = 2),
        )
        assertThrows(CoreElfValidationException::class.java) {
            CoreElfValidator.validate(execElf, "arm64-v8a")
        }

        // Missing PT_DYNAMIC rejected
        val noDyn = CoreHostTestFixtures.writeTempElf(
            dir,
            "nodyn.so",
            CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", includeDynamic = false),
        )
        assertThrows(CoreElfValidationException::class.java) {
            CoreElfValidator.validate(noDyn, "arm64-v8a")
        }

        // Disallowed DT_NEEDED library rejected
        val badDep = CoreHostTestFixtures.writeTempElf(
            dir,
            "baddep.so",
            CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", neededLibs = listOf("libc.so", "libuntrusted.so")),
        )
        assertThrows(CoreElfValidationException::class.java) {
            CoreElfValidator.validate(badDep, "arm64-v8a")
        }

        // Also verify real NDK-compiled liblevikcorehost.so binaries if present from Gradle build!
        val generatedBridgeRoot = File("build/generated/directCoreHostJniLibs")
        if (generatedBridgeRoot.isDirectory) {
            for (abi in listOf("arm64-v8a", "x86_64", "armeabi-v7a")) {
                val realSo = File(generatedBridgeRoot, "$abi/liblevikcorehost.so")
                if (realSo.isFile) {
                    val info = CoreElfValidator.validate(realSo, abi)
                    assertEquals(abi, info.abi)
                    assertTrue(info.minLoadAlign >= 16384L)
                }
            }
        }

        // Also verify real Go c-shared liblevik_core_tsubasa.so binaries across all 3 ABIs if built!
        val tsubasaJniRoot = File("../native/tsubasa/build/android/jniLibs")
        if (tsubasaJniRoot.isDirectory) {
            for (abi in listOf("arm64-v8a", "x86_64", "armeabi-v7a")) {
                val realTsubasa = File(tsubasaJniRoot, "$abi/liblevik_core_tsubasa.so")
                if (realTsubasa.isFile) {
                    val info = CoreElfValidator.validate(realTsubasa, abi)
                    assertEquals(abi, info.abi)
                    assertTrue(info.minLoadAlign >= 16384L)
                    assertTrue(info.neededLibraries.contains("libc.so"))
                }
            }
        }
    }

    @Test
    fun `Experiment A real Go c-shared builds A and B pass CoreStore 0444 and 16KB ELF verification`() {
        val expARoot = File("../native/tsubasa/build/experiment-a")
        val fileA = File(expARoot, "build-A/jniLibs/arm64-v8a/liblevik_core_tsubasa.so")
        val fileB = File(expARoot, "build-B/jniLibs/arm64-v8a/liblevik_core_tsubasa.so")
        if (!fileA.isFile || !fileB.isFile) return

        val store = CoreStore(tempFolder.newFolder("expA-real-store"), usableSpaceProvider = { 512L * 1024 * 1024 })
        val shaA = CoreStore.computeFileSha256(fileA)
        val shaB = CoreStore.computeFileSha256(fileB)
        assertTrue("Experiment A builds A and B must have distinct SHA-256", shaA != shaB)

        val storedA = fileA.inputStream().buffered().use { input ->
            store.storeVerifiedModule(
                CoreModuleId.TSUBASA,
                CoreAbiArtifact("arm64-v8a", 26, fileA.length(), shaA, "expA/A/$shaA.so", "liblevik_core_tsubasa.so"),
                input,
            )
        }
        val storedB = fileB.inputStream().buffered().use { input ->
            store.storeVerifiedModule(
                CoreModuleId.TSUBASA,
                CoreAbiArtifact("arm64-v8a", 26, fileB.length(), shaB, "expA/B/$shaB.so", "liblevik_core_tsubasa.so"),
                input,
            )
        }
        assertFalse(storedA.canWrite())
        assertFalse(storedB.canWrite())

        val entryA = StoredModuleEntry("tsubasa", "arm64-v8a", shaA, fileA.length(), "liblevik_core_tsubasa.so", "2027.01.01-tsubasa.1", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 120, 200, 26, 1L)
        val entryB = StoredModuleEntry("tsubasa", "arm64-v8a", shaB, fileB.length(), "liblevik_core_tsubasa.so", "2027.01.01-tsubasa.2", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 120, 200, 26, 2L)
        assertEquals(storedA.canonicalPath, store.verifyBeforeLoad(entryA).canonicalPath)
        assertEquals(storedB.canonicalPath, store.verifyBeforeLoad(entryB).canonicalPath)
    }

    @Test
    fun `stores verified read-only 0444 module and catches tamper-after-check and symlink escape`() {
        val root = tempFolder.newFolder("store")
        val store = CoreStore(root, usableSpaceProvider = { 512L * 1024 * 1024 })
        val bytes = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "build-A")
        val sha = CoreManifestVerifier.sha256Hex(bytes)
        val artifact = CoreAbiArtifact(
            abi = "arm64-v8a",
            minApi = 26,
            size = bytes.size.toLong(),
            sha256 = sha,
            relativePath = "stable/tsubasa/arm64-v8a/$sha.so",
            libraryFileName = "liblevik_core_tsubasa.so",
        )

        val stored = store.storeVerifiedModule(CoreModuleId.TSUBASA, artifact, ByteArrayInputStream(bytes))
        assertTrue(stored.isFile)
        assertFalse("Stored dynamic module MUST be read-only (0444)", stored.canWrite())

        val entry = StoredModuleEntry(
            moduleId = "tsubasa",
            abi = "arm64-v8a",
            sha256 = sha,
            size = bytes.size.toLong(),
            libraryFileName = "liblevik_core_tsubasa.so",
            levikBuild = "1.0-A",
            upstreamVersion = "314.72",
            hostApi = 1,
            configSchemas = listOf(1),
            serverGenerations = listOf("gen2"),
            requiredCapabilities = listOf("streams", "datagrams"),
            compatibleApkMinCode = 100,
            compatibleApkMaxCode = 200,
            minApi = 26,
            releaseNumber = 1L,
        )
        assertEquals(stored.canonicalPath, store.verifyBeforeLoad(entry).canonicalPath)

        // Making file writable MUST fail verifyBeforeLoad (targetSdk 34+/37 DCL read-only check)!
        assertTrue(stored.setWritable(true, true))
        val permErr = assertThrows(CoreStoreException::class.java) {
            store.verifyBeforeLoad(entry)
        }
        assertEquals(CoreStoreErrorKind.PERMISSION_ERROR, permErr.kind)

        // Tampering 1 byte and re-locking read-only MUST fail SHA-256 check!
        val tampered = bytes.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0xFF).toByte()
        stored.writeBytes(tampered)
        assertTrue(stored.setWritable(false, false))
        val tamperErr = assertThrows(CoreStoreException::class.java) {
            store.verifyBeforeLoad(entry)
        }
        assertEquals(CoreStoreErrorKind.TAMPER_DETECTED, tamperErr.kind)

        // Symlink replacement MUST fail path-untrusted check!
        assertTrue(stored.setWritable(true, true))
        assertTrue(stored.delete())
        val outside = File(tempFolder.newFolder("outside"), "evil.so").apply { writeBytes(bytes); setReadOnly() }
        Files.createSymbolicLink(stored.toPath(), outside.toPath())
        val symlinkErr = assertThrows(CoreStoreException::class.java) {
            store.verifyBeforeLoad(entry)
        }
        assertEquals(CoreStoreErrorKind.PATH_UNTRUSTED, symlinkErr.kind)
    }

    @Test
    fun `rejects low free space, truncated stream, oversized stream, and concurrent writer conflict`() {
        val root = tempFolder.newFolder("store-edge")
        val bytes = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "build-X")
        val sha = CoreManifestVerifier.sha256Hex(bytes)
        val artifact = CoreAbiArtifact(
            abi = "arm64-v8a",
            minApi = 26,
            size = bytes.size.toLong(),
            sha256 = sha,
            relativePath = "stable/tsubasa/arm64-v8a/$sha.so",
            libraryFileName = "liblevik_core_tsubasa.so",
        )

        // Low free space rejected BEFORE writing anything
        val lowSpaceStore = CoreStore(root, usableSpaceProvider = { 1024L })
        val spaceErr = assertThrows(CoreStoreException::class.java) {
            lowSpaceStore.storeVerifiedModule(CoreModuleId.TSUBASA, artifact, ByteArrayInputStream(bytes))
        }
        assertEquals(CoreStoreErrorKind.INSUFFICIENT_SPACE, spaceErr.kind)
        assertFalse(lowSpaceStore.libraryFileFor(CoreModuleId.TSUBASA, "arm64-v8a", sha, "liblevik_core_tsubasa.so").exists())

        // Interrupted/truncated write cleans up temp file cleanly
        val okStore = CoreStore(root, usableSpaceProvider = { 512L * 1024 * 1024 })
        val truncErr = assertThrows(CoreStoreException::class.java) {
            okStore.storeVerifiedModule(
                CoreModuleId.TSUBASA,
                artifact,
                ByteArrayInputStream(bytes.copyOf(bytes.size / 2)),
            )
        }
        assertEquals(CoreStoreErrorKind.SIZE_MISMATCH, truncErr.kind)
        val hashDir = okStore.libraryFileFor(CoreModuleId.TSUBASA, "arm64-v8a", sha, "liblevik_core_tsubasa.so").parentFile!!
        assertTrue(hashDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        // Concurrent writer conflict fails fast with WRITER_CONFLICT
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondError = AtomicReference<Throwable?>()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit {
                okStore.withSingleWriterLock(CoreModuleId.TSUBASA) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val err = assertThrows(CoreStoreException::class.java) {
                okStore.storeVerifiedModule(CoreModuleId.TSUBASA, artifact, ByteArrayInputStream(bytes))
            }
            secondError.set(err)
            release.countDown()
            future.get(5, TimeUnit.SECONDS)
            assertEquals(CoreStoreErrorKind.WRITER_CONFLICT, (secondError.get() as CoreStoreException).kind)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `garbageCollect deletes only unused modules and preserves pinned and referenced hashes`() {
        val root = tempFolder.newFolder("store-gc")
        val store = CoreStore(root, usableSpaceProvider = { 512L * 1024 * 1024 })

        fun put(marker: String): Pair<String, File> {
            val b = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = marker)
            val s = CoreManifestVerifier.sha256Hex(b)
            val f = store.storeVerifiedModule(
                CoreModuleId.TSUBASA,
                CoreAbiArtifact("arm64-v8a", 26, b.size.toLong(), s, "stable/$s.so", "liblevik_core_tsubasa.so"),
                ByteArrayInputStream(b),
            )
            return s to f
        }

        val (shaActive, fileActive) = put("active")
        val (shaPinned, filePinned) = put("pinned-running")
        val (shaUnused, fileUnused) = put("old-unused")

        store.pinHash(shaPinned)
        val removed = store.garbageCollect(CoreModuleId.TSUBASA, keepHashes = setOf(shaActive))
        assertTrue(removed >= 1)
        assertTrue(fileActive.isFile)
        assertTrue(filePinned.isFile)
        assertFalse(fileUnused.exists())
        store.unpinHash(shaPinned)
    }

    @Test
    fun `resolves 32-bit process ABI on 64-bit device accurately`() {
        assertEquals(
            "armeabi-v7a",
            CoreProcessAbiDetector.currentProcessAbi(
                is64BitProcess = false,
                supported64Abis = arrayOf("arm64-v8a"),
                supported32Abis = arrayOf("armeabi-v7a"),
                supportedAllAbis = arrayOf("arm64-v8a", "armeabi-v7a"),
            ),
        )
        assertEquals(
            "arm64-v8a",
            CoreProcessAbiDetector.currentProcessAbi(
                is64BitProcess = true,
                supported64Abis = arrayOf("arm64-v8a"),
                supported32Abis = arrayOf("armeabi-v7a"),
                supportedAllAbis = arrayOf("arm64-v8a", "armeabi-v7a"),
            ),
        )
    }
}
