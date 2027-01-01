package com.leviknet.vpn.corehost

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

class CoreStoreException(
    val kind: CoreStoreErrorKind,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

enum class CoreStoreErrorKind {
    WRITER_CONFLICT,
    INSUFFICIENT_SPACE,
    SIZE_MISMATCH,
    DIGEST_MISMATCH,
    ELF_INVALID,
    PERMISSION_ERROR,
    TAMPER_DETECTED,
    PATH_UNTRUSTED,
    IO_ERROR,
}

/**
 * Internal no-backup verified module store (Plan Section 4.2 & 4.3).
 *
 * Security & durability guarantees:
 * - Segregated by `modules/<moduleId>/<abi>/<sha256>/<libraryFileName>`.
 * - Single-writer lock per module (in-process ReentrantLock + OS FileLock).
 * - Pre-write size & free-space check reserving space for working copy + candidate + headroom.
 * - Exclusive file create (CREATE_NEW) -> streaming size + SHA-256 verification ->
 *   ELF/ABI/16KB page-alignment verification -> fsync & close write FD -> chmod 0444 (read-only) ->
 *   atomic rename to final immutable path.
 * - Never overwrites a file belonging to a running process; cleans only unused files.
 * - Full re-verification (canonical path containment, read-only check, exact size, SHA-256, ELF)
 *   before every load (catches tamper-after-check).
 */
class CoreStore(
    val rootDir: File,
    private val usableSpaceProvider: (File) -> Long = { dir -> dir.usableSpace },
    private val minReserveFreeBytes: Long = DEFAULT_FREE_SPACE_RESERVE_BYTES,
) {
    private val modulesRoot = File(rootDir, "modules")
    private val locksRoot = File(rootDir, "locks")
    private val moduleLocks = ConcurrentHashMap<CoreModuleId, ReentrantLock>()
    private val pinnedHashes = ConcurrentHashMap<String, Int>()
    private val pinLock = Any()

    init {
        modulesRoot.mkdirs()
        locksRoot.mkdirs()
    }

    fun libraryFileFor(
        moduleId: CoreModuleId,
        abi: String,
        sha256: String,
        libraryFileName: String,
    ): File {
        require(abi in CoreHostValidation.SUPPORTED_ABIS) { "Unsupported ABI: $abi" }
        require(CoreHostValidation.SHA256_REGEX.matches(sha256)) { "Invalid sha256" }
        require(SAFE_LIB_NAME.matches(libraryFileName)) { "Invalid libraryFileName" }
        return File(File(File(File(modulesRoot, moduleId.wireId), abi), sha256), libraryFileName)
    }

    fun pinHash(sha256: String) {
        synchronized(pinLock) {
            pinnedHashes[sha256] = (pinnedHashes[sha256] ?: 0) + 1
        }
    }

    fun unpinHash(sha256: String) {
        synchronized(pinLock) {
            val current = pinnedHashes[sha256] ?: return
            if (current <= 1) pinnedHashes.remove(sha256) else pinnedHashes[sha256] = current - 1
        }
    }

    fun isHashPinned(sha256: String): Boolean = synchronized(pinLock) {
        (pinnedHashes[sha256] ?: 0) > 0
    }

    /**
     * Executes [block] while holding the single-writer lock (in-process + OS file lock) for [moduleId].
     * Fails immediately with [CoreStoreErrorKind.WRITER_CONFLICT] if another writer holds it.
     */
    fun <T> withSingleWriterLock(moduleId: CoreModuleId, block: () -> T): T {
        val jvmLock = moduleLocks.computeIfAbsent(moduleId) { ReentrantLock() }
        if (!jvmLock.tryLock()) {
            throw CoreStoreException(
                CoreStoreErrorKind.WRITER_CONFLICT,
                "Another writer is already updating module ${moduleId.wireId}",
            )
        }
        var raf: RandomAccessFile? = null
        var fileLock: FileLock? = null
        try {
            locksRoot.mkdirs()
            val lockFile = File(locksRoot, "${moduleId.wireId}.lock")
            raf = RandomAccessFile(lockFile, "rw")
            fileLock = try {
                raf.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } ?: throw CoreStoreException(
                CoreStoreErrorKind.WRITER_CONFLICT,
                "OS file lock busy for module ${moduleId.wireId}",
            )
            return block()
        } finally {
            runCatching { fileLock?.release() }
            runCatching { raf?.close() }
            jvmLock.unlock()
        }
    }

    /**
     * Writes, verifies, marks read-only (0444), fsyncs, and atomically publishes an immutable module file.
     * Never overwrites an already verified immutable file for the same SHA-256.
     */
    fun storeVerifiedModule(
        moduleId: CoreModuleId,
        artifact: CoreAbiArtifact,
        source: InputStream,
    ): File = withSingleWriterLock(moduleId) {
        if (artifact.size !in CoreManifestVerifier.MIN_MODULE_BYTES..CoreManifestVerifier.MAX_MODULE_BYTES) {
            throw CoreStoreException(
                CoreStoreErrorKind.SIZE_MISMATCH,
                "Artifact size ${artifact.size} is outside permitted bounds",
            )
        }
        val normalizedSha = CoreManifestVerifier.normalizeSha256(artifact.sha256, "artifact.sha256")
        val targetFile = libraryFileFor(moduleId, artifact.abi, normalizedSha, artifact.libraryFileName)
        val targetDir = targetFile.parentFile!!

        // If an identical immutable verified file already exists (and is not a symlink),
        // never overwrite it (could be loaded in a running process!).
        if (targetFile.exists()) {
            val isSymlink = Files.isSymbolicLink(targetFile.toPath())
            val alreadyValid = !isSymlink && targetFile.isFile && runCatching {
                verifyStoredFile(targetFile, artifact.abi, artifact.size, normalizedSha, requireReadOnly = true)
            }.isSuccess
            if (alreadyValid) {
                return@withSingleWriterLock targetFile
            }
            if (isHashPinned(normalizedSha)) {
                throw CoreStoreException(
                    CoreStoreErrorKind.WRITER_CONFLICT,
                    "Refusing to overwrite pinned running module $normalizedSha",
                )
            }
            makeDeletableAndDelete(targetFile)
        }

        // Pre-write free-space check: reserve enough space for working copy + candidate + headroom.
        val requiredFree = artifact.size * 2L + minReserveFreeBytes
        val available = usableSpaceProvider(rootDir)
        if (available < requiredFree) {
            throw CoreStoreException(
                CoreStoreErrorKind.INSUFFICIENT_SPACE,
                "Insufficient free space ($available < $requiredFree bytes)",
            )
        }

        if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.exists()) {
            throw CoreStoreException(
                CoreStoreErrorKind.IO_ERROR,
                "Failed to create module storage directory",
            )
        }

        val tempFile = File(targetDir, ".stage-${UUID.randomUUID()}.tmp")
        var committed = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L

            // Exclusive creation (O_CREAT | O_EXCL | O_WRONLY) prevents symlink/pre-created file races.
            FileChannel.open(
                tempFile.toPath(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    written += count
                    if (written > artifact.size) {
                        throw CoreStoreException(
                            CoreStoreErrorKind.SIZE_MISMATCH,
                            "Module stream exceeded expected size ${artifact.size}",
                        )
                    }
                    digest.update(buffer, 0, count)
                    val bb = ByteBuffer.wrap(buffer, 0, count)
                    while (bb.hasRemaining()) {
                        channel.write(bb)
                    }
                }
                if (written != artifact.size) {
                    throw CoreStoreException(
                        CoreStoreErrorKind.SIZE_MISMATCH,
                        "Module stream truncated ($written != ${artifact.size})",
                    )
                }
                // Fsync data + metadata and close ALL write descriptors before permission change or load.
                channel.force(true)
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualSha != normalizedSha) {
                throw CoreStoreException(
                    CoreStoreErrorKind.DIGEST_MISMATCH,
                    "Downloaded module SHA-256 mismatch",
                )
            }

            try {
                CoreElfValidator.validate(tempFile, artifact.abi)
            } catch (error: CoreElfValidationException) {
                throw CoreStoreException(
                    CoreStoreErrorKind.ELF_INVALID,
                    "ELF validation failed: ${error.message}",
                    error,
                )
            }

            enforceReadOnly0444(tempFile)

            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                if (!tempFile.renameTo(targetFile)) {
                    throw CoreStoreException(
                        CoreStoreErrorKind.IO_ERROR,
                        "Failed to atomically publish verified module",
                    )
                }
            }
            // Best-effort directory fsync for power-loss durability.
            runCatching {
                FileChannel.open(targetDir.toPath(), StandardOpenOption.READ).use { it.force(true) }
            }

            // Final check on published file.
            verifyStoredFile(targetFile, artifact.abi, artifact.size, normalizedSha, requireReadOnly = true)
            committed = true
            targetFile
        } finally {
            if (!committed) {
                makeDeletableAndDelete(tempFile)
            }
        }
    }

    /**
     * Full pre-load verification invoked BEFORE every dlopen/System.load (Plan Section 4.2).
     * Rejects symlink escape, writable dynamic modules, size/SHA-256 tampering, and invalid ELF.
     */
    fun verifyBeforeLoad(
        entry: StoredModuleEntry,
        builtInNativeLibraryDir: File? = null,
    ): File {
        val file = if (entry.isBuiltIn) {
            val nativeDir = builtInNativeLibraryDir
                ?: throw CoreStoreException(
                    CoreStoreErrorKind.PATH_UNTRUSTED,
                    "Built-in nativeLibraryDir not configured",
                )
            if (!SAFE_LIB_NAME.matches(entry.libraryFileName)) {
                throw CoreStoreException(CoreStoreErrorKind.PATH_UNTRUSTED, "Invalid built-in library filename")
            }
            File(nativeDir, entry.libraryFileName)
        } else {
            libraryFileFor(
                moduleId = CoreModuleId.fromWireId(entry.moduleId)
                    ?: throw CoreStoreException(CoreStoreErrorKind.PATH_UNTRUSTED, "Unknown moduleId"),
                abi = entry.abi,
                sha256 = entry.sha256,
                libraryFileName = entry.libraryFileName,
            )
        }

        val allowedRoot = (if (entry.isBuiltIn) builtInNativeLibraryDir!! else modulesRoot).canonicalFile
        val canonicalFile = try {
            file.canonicalFile
        } catch (error: IOException) {
            throw CoreStoreException(CoreStoreErrorKind.PATH_UNTRUSTED, "Unable to resolve module path", error)
        }
        val rootPath = allowedRoot.toPath()
        val filePath = canonicalFile.toPath()
        if (!filePath.startsWith(rootPath) || Files.isSymbolicLink(file.toPath())) {
            throw CoreStoreException(
                CoreStoreErrorKind.PATH_UNTRUSTED,
                "Module path escapes trusted directory or is a symlink",
            )
        }

        verifyStoredFile(
            file = canonicalFile,
            expectedAbi = entry.abi,
            expectedSize = entry.size,
            expectedSha256 = entry.sha256,
            requireReadOnly = !entry.isBuiltIn,
        )
        return canonicalFile
    }

    /**
     * Removes only unpinned, unreferenced module directories and orphaned `.tmp` files.
     * Never touches built-in files, active/previous/staged entries, or hashes pinned by live processes.
     */
    fun garbageCollect(moduleId: CoreModuleId, keepHashes: Set<String>): Int =
        withSingleWriterLock(moduleId) {
            val moduleDir = File(modulesRoot, moduleId.wireId)
            if (!moduleDir.isDirectory) return@withSingleWriterLock 0
            var removed = 0
            moduleDir.listFiles()?.forEach { abiDir ->
                if (!abiDir.isDirectory) return@forEach
                abiDir.listFiles()?.forEach { hashDir ->
                    val hash = hashDir.name
                    if (hash in keepHashes || isHashPinned(hash)) {
                        // Clean only orphan temp files inside kept hash dirs.
                        hashDir.listFiles()?.filter { it.name.startsWith(".stage-") && it.name.endsWith(".tmp") }
                            ?.forEach {
                                makeDeletableAndDelete(it)
                                removed++
                            }
                    } else {
                        deleteRecursively(hashDir)
                        removed++
                    }
                }
            }
            removed
        }

    private fun verifyStoredFile(
        file: File,
        expectedAbi: String,
        expectedSize: Long,
        expectedSha256: String,
        requireReadOnly: Boolean,
    ) {
        if (!file.isFile) {
            throw CoreStoreException(CoreStoreErrorKind.TAMPER_DETECTED, "Module file is missing")
        }
        if (requireReadOnly && file.canWrite()) {
            throw CoreStoreException(
                CoreStoreErrorKind.PERMISSION_ERROR,
                "Dynamic module file must be read-only (0444) before load",
            )
        }
        val actualSize = file.length()
        if (actualSize != expectedSize) {
            throw CoreStoreException(
                CoreStoreErrorKind.TAMPER_DETECTED,
                "Module size mismatch ($actualSize != $expectedSize)",
            )
        }
        val actualSha = computeFileSha256(file)
        if (actualSha != expectedSha256) {
            throw CoreStoreException(
                CoreStoreErrorKind.TAMPER_DETECTED,
                "Module SHA-256 mismatch before load (tampering detected)",
            )
        }
        try {
            CoreElfValidator.validate(file, expectedAbi)
        } catch (error: CoreElfValidationException) {
            throw CoreStoreException(
                CoreStoreErrorKind.ELF_INVALID,
                "Module ELF check failed before load: ${error.message}",
                error,
            )
        }
    }

    private fun enforceReadOnly0444(file: File) {
        val posixApplied = runCatching {
            Files.setPosixFilePermissions(
                file.toPath(),
                PosixFilePermissions.fromString("r--r--r--"),
            )
            true
        }.getOrDefault(false)
        if (!posixApplied) {
            file.setExecutable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, false)
        }
        if (file.canWrite()) {
            throw CoreStoreException(
                CoreStoreErrorKind.PERMISSION_ERROR,
                "Failed to lock module file to read-only (0444)",
            )
        }
    }

    private fun makeDeletableAndDelete(file: File) {
        if (!file.exists()) return
        runCatching { file.setWritable(true, true) }
        runCatching { file.delete() }
    }

    private fun deleteRecursively(dir: File) {
        if (!dir.exists()) return
        if (dir.isDirectory) {
            dir.listFiles()?.forEach { child -> deleteRecursively(child) }
        }
        makeDeletableAndDelete(dir)
    }

    companion object {
        const val DEFAULT_FREE_SPACE_RESERVE_BYTES = 16L * 1024 * 1024
        private val SAFE_LIB_NAME = Regex("^lib[a-z0-9_]{1,48}\\.so$")

        internal fun computeFileSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
