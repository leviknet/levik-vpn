package com.leviknet.vpn.corehost

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import com.leviknet.vpn.LevikVpnApplication
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated, closed (`exported="false"`) bound service hosting ONE version of ONE native Go
 * transport module per OS process (Plan Section 3.1).
 *
 * Security & lifecycle guarantees:
 * - Rejects callers outside `Process.myUid()`.
 * - Rejects binding unless running in its declared `:core_*` process with matching action/component.
 * - Independently re-verifies canonical path containment, read-only permissions (0444 for dynamic),
 *   SHA-256 digest, and ELF/ABI/16KB alignment BEFORE `dlopen()`.
 * - Never unloads a Go runtime in-place; if a different SHA-256 is requested, returns
 *   `core_process_reload_required` so the controller switches slots or restarts the process.
 * - Monitors owner Binder via `DeathRecipient`: terminates child transport immediately on owner death.
 * - Duplicates every outbound socket fd via `ParcelFileDescriptor.fromFd` (never closing Go's fd),
 *   blocks synchronously for main-process `protectAndBind` confirmation before connect, and closes
 *   the duplicate in `finally`.
 */
abstract class CoreHostService : Service() {
    protected abstract val expectedProcessSuffix: String

    internal var driver: NativeModuleDriver = CoreNativeBridge

    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val shuttingDown = AtomicBoolean(false)

    @Volatile private var loadedSha256: String? = null
    @Volatile private var loadedPath: String? = null
    @Volatile private var activeSession: ActiveHostSession? = null

    private data class ActiveHostSession(
        val sessionId: String,
        val handle: Long,
        val protector: ICoreSocketProtector,
        val callback: ICoreSessionCallback,
        val deathRecipient: IBinder.DeathRecipient,
        val sessionActive: AtomicBoolean,
        @Volatile var stopped: Boolean = false,
    )

    private val binder = object : ICoreHostService.Stub() {
        override fun getHostPid(): Int {
            enforceSameUid()
            return Process.myPid()
        }

        override fun getLoadedModuleSha256(): String {
            enforceSameUid()
            return loadedSha256.orEmpty()
        }

        override fun describeModule(
            moduleId: String?,
            libraryPath: String?,
            expectedSha256: String?,
            hostApiVersion: Int,
        ): Bundle {
            enforceSameUid()
            return runCatching {
                ensureVerifiedModuleLoaded(moduleId, libraryPath, expectedSha256, hostApiVersion)
                val res = driver.describe()
                if (res.code != CoreNativeBridge.ERR_OK || res.outJson.isNullOrBlank()) {
                    errorBundle(CoreNativeBridge.stableErrorCode(res.code, res.errJson))
                } else {
                    Bundle().apply {
                        putBoolean(KEY_OK, true)
                        putString(KEY_JSON, res.outJson)
                    }
                }
            }.getOrElse { error -> errorBundle(errorToCode(error)) }
        }

        override fun selfTestModule(
            moduleId: String?,
            libraryPath: String?,
            expectedSha256: String?,
            hostApiVersion: Int,
        ): Bundle {
            enforceSameUid()
            return runCatching {
                ensureVerifiedModuleLoaded(moduleId, libraryPath, expectedSha256, hostApiVersion)
                val res = driver.selfTest("""{"timeoutMs":$SELF_TEST_TIMEOUT_MS}""")
                if (res.code != CoreNativeBridge.ERR_OK || res.outJson.isNullOrBlank()) {
                    errorBundle(CoreNativeBridge.stableErrorCode(res.code, res.errJson))
                } else {
                    Bundle().apply {
                        putBoolean(KEY_OK, true)
                        putString(KEY_JSON, res.outJson)
                    }
                }
            }.getOrElse { error -> errorBundle(errorToCode(error)) }
        }

        override fun startSession(
            sessionId: String?,
            moduleId: String?,
            libraryPath: String?,
            expectedSha256: String?,
            hostApiVersion: Int,
            configSchema: Int,
            configJson: String?,
            protector: ICoreSocketProtector?,
            callback: ICoreSessionCallback?,
        ): Bundle {
            enforceSameUid()
            if (sessionId.isNullOrBlank() || configJson.isNullOrBlank() || protector == null || callback == null) {
                return errorBundle("invalid_arg")
            }
            val parsedModule = moduleId?.let(CoreModuleId::fromWireId)
                ?: return errorBundle("invalid_arg")

            return runCatching {
                CoreConfigBoundaryValidator.validateForModule(parsedModule, configSchema, configJson)
                ensureVerifiedModuleLoaded(moduleId, libraryPath, expectedSha256, hostApiVersion)

                synchronized(stateLock) {
                    if (activeSession != null) {
                        return errorBundle("busy")
                    }
                }

                // Holder allows callbacks fired during prepare/start to validate ownership immediately.
                val sessionActive = AtomicBoolean(true)
                val callbacks = object : CoreNativeCallbacks {
                    override fun onProtectFd(fd: Int): Boolean = onProtectClassifiedFd(fd, false) != 0

                    override fun onProtectAlternateFd(fd: Int): Boolean = onProtectClassifiedFd(fd, true) != 0

                    override fun onProtectClassifiedFd(fd: Int, alternate: Boolean): Int {
                        if (!sessionActive.get() || fd < 0) return 0
                        var dupPfd: ParcelFileDescriptor? = null
                        return try {
                            // ParcelFileDescriptor.fromFd duplicates fd; closing dupPfd never closes Go's fd.
                            dupPfd = ParcelFileDescriptor.fromFd(fd)
                            protector.protectAndBindFd(sessionId, dupPfd, alternate)
                                .takeIf { sessionActive.get() && it in 1..3 } ?: 0
                        } catch (_: Throwable) {
                            0
                        } finally {
                            runCatching { dupPfd?.close() }
                        }
                    }

                    override fun onNativeEvent(handle: Long, eventJson: String) {
                        if (!sessionActive.get()) return
                        val event = runCatching {
                            CoreNativeBridge.WIRE_JSON.decodeFromString(
                                NativeEventPayload.serializer(),
                                eventJson,
                            )
                        }.getOrNull() ?: return
                        if (parsedModule == CoreModuleId.TSUBASA && event.type == "turbo" &&
                            event.code in setOf("starting", "stopped")
                        ) {
                            runCatching { protector.turboActive(sessionId, event.code == "starting") }
                        }
                        if (event.type == "terminal_error") {
                            val code = event.code.takeIf { CoreHostValidation.ERROR_CODE_REGEX.matches(it) }
                                ?: "core_process_crashed"
                            runCatching { callback.onTerminalFailure(sessionId, code) }
                        }
                    }
                }

                val prepared = driver.prepare(configJson, callbacks)
                if (prepared.code != CoreNativeBridge.ERR_OK || prepared.outJson.isNullOrBlank()) {
                    sessionActive.set(false)
                    return errorBundle(CoreNativeBridge.stableErrorCode(prepared.code, prepared.errJson))
                }

                val prepOut = try {
                    CoreNativeBridge.WIRE_JSON.decodeFromString(
                        NativePrepareOutput.serializer(),
                        prepared.outJson,
                    )
                } catch (_: Exception) {
                    sessionActive.set(false)
                    driver.stop(prepared.handle, STOP_TIMEOUT_MS)
                    return errorBundle("internal_error")
                }

                val deathRecipient = IBinder.DeathRecipient {
                    // Owner process died: terminate transport immediately and exit isolated process.
                    sessionActive.set(false)
                    stopActiveSessionInternal(expectedSessionId = sessionId)
                    scheduleProcessExit()
                }
                try {
                    callback.asBinder().linkToDeath(deathRecipient, 0)
                } catch (_: Throwable) {
                    sessionActive.set(false)
                    driver.stop(prepared.handle, STOP_TIMEOUT_MS)
                    return errorBundle("core_owner_dead")
                }

                val session = ActiveHostSession(
                    sessionId = sessionId,
                    handle = prepared.handle,
                    protector = protector,
                    callback = callback,
                    deathRecipient = deathRecipient,
                    sessionActive = sessionActive,
                )
                synchronized(stateLock) {
                    if (activeSession != null) {
                        sessionActive.set(false)
                        runCatching { callback.asBinder().unlinkToDeath(deathRecipient, 0) }
                        driver.stop(prepared.handle, STOP_TIMEOUT_MS)
                        return errorBundle("busy")
                    }
                    activeSession = session
                }

                val started = driver.start(prepared.handle, START_TIMEOUT_MS)
                if (started.code != CoreNativeBridge.ERR_OK || started.outJson.isNullOrBlank()) {
                    sessionActive.set(false)
                    stopActiveSessionInternal(expectedSessionId = sessionId)
                    return errorBundle(CoreNativeBridge.stableErrorCode(started.code, started.errJson))
                }

                val startOut = runCatching {
                    CoreNativeBridge.WIRE_JSON.decodeFromString(
                        NativeStartOutput.serializer(),
                        started.outJson,
                    )
                }.getOrNull()
                if (startOut == null || !startOut.connected) {
                    sessionActive.set(false)
                    stopActiveSessionInternal(expectedSessionId = sessionId)
                    return errorBundle("handshake_failed")
                }

                val desc = driver.describe().outJson?.let {
                    runCatching {
                        CoreNativeBridge.WIRE_JSON.decodeFromString(NativeDescribeInfo.serializer(), it)
                    }.getOrNull()
                }

                Bundle().apply {
                    putBoolean(KEY_OK, true)
                    putString(KEY_PROXY_HOST, prepOut.listenHost)
                    putInt(KEY_PROXY_PORT, prepOut.listenPort)
                    putString(KEY_PROXY_USER, prepOut.socksUsername)
                    putString(KEY_PROXY_PASS, prepOut.socksPassword)
                    putString(KEY_MODULE_BUILD, desc?.levikBuild.orEmpty())
                    putString(KEY_UPSTREAM_VERSION, desc?.upstreamVersion.orEmpty())
                }
            }.getOrElse { error -> errorBundle(errorToCode(error)) }
        }

        override fun getStats(sessionId: String?): Bundle {
            enforceSameUid()
            val session = synchronized(stateLock) {
                activeSession?.takeIf { it.sessionId == sessionId && !it.stopped }
            } ?: return errorBundle("invalid_handle")
            val res = driver.stats(session.handle)
            return if (res.code == CoreNativeBridge.ERR_OK && !res.outJson.isNullOrBlank()) {
                Bundle().apply {
                    putBoolean(KEY_OK, true)
                    putString(KEY_JSON, res.outJson)
                }
            } else {
                errorBundle(CoreNativeBridge.stableErrorCode(res.code, res.errJson))
            }
        }

        override fun notifyNetworkChanged(sessionId: String?): Boolean {
            enforceSameUid()
            val session = synchronized(stateLock) {
                activeSession?.takeIf { it.sessionId == sessionId && !it.stopped }
            } ?: return false
            return driver.networkChanged(session.handle, CONTROL_TIMEOUT_MS).code == CoreNativeBridge.ERR_OK
        }

        override fun notifyWake(sessionId: String?): Boolean {
            enforceSameUid()
            val session = synchronized(stateLock) {
                activeSession?.takeIf { it.sessionId == sessionId && !it.stopped }
            } ?: return false
            return driver.wake(session.handle, CONTROL_TIMEOUT_MS).code == CoreNativeBridge.ERR_OK
        }

        override fun setPowerMode(sessionId: String?, modeFlags: Int): Boolean {
            enforceSameUid()
            val session = synchronized(stateLock) {
                activeSession?.takeIf { it.sessionId == sessionId && !it.stopped }
            } ?: return false
            return driver.setPowerMode(session.handle, modeFlags) == CoreNativeBridge.ERR_OK
        }

        override fun stopSession(sessionId: String?): Boolean {
            enforceSameUid()
            if (sessionId.isNullOrBlank()) return false
            return stopActiveSessionInternal(expectedSessionId = sessionId)
        }

        override fun shutdownProcess() {
            enforceSameUid()
            stopActiveSessionInternal(expectedSessionId = null)
            scheduleProcessExit()
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        val currentProcess = LevikVpnApplication.currentProcessName(this)
        val expectedProcess = "$packageName$expectedProcessSuffix"
        val processAllowed = currentProcess == expectedProcess
        val actionAllowed = intent?.action == ACTION_CORE_HOST
        val packageAllowed = intent?.component?.packageName == packageName
        val componentAllowed = intent?.component?.className == javaClass.name
        return if (processAllowed && actionAllowed && packageAllowed && componentAllowed) {
            binder
        } else {
            null
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopActiveSessionInternal(expectedSessionId = null)
        return false
    }

    override fun onDestroy() {
        stopActiveSessionInternal(expectedSessionId = null)
        super.onDestroy()
    }

    private fun enforceSameUid() {
        if (Binder.getCallingUid() != Process.myUid()) {
            throw SecurityException("Unauthorized cross-UID access to CoreHostService")
        }
    }

    private fun ensureVerifiedModuleLoaded(
        moduleId: String?,
        libraryPath: String?,
        expectedSha256: String?,
        hostApiVersion: Int,
    ) {
        if (hostApiVersion != CoreHostValidation.HOST_API_V1) {
            throw CoreHostException("unsupported_host_api", "Unsupported hostApiVersion")
        }
        val parsedModule = moduleId?.let(CoreModuleId::fromWireId)
            ?: throw CoreHostException("invalid_arg", "Unknown moduleId")
        val normalizedSha = expectedSha256?.trim()?.lowercase()
            ?.takeIf { CoreHostValidation.SHA256_REGEX.matches(it) }
            ?: throw CoreHostException("invalid_arg", "Invalid expectedSha256")
        if (libraryPath.isNullOrBlank()) {
            throw CoreHostException("invalid_arg", "Blank libraryPath")
        }

        synchronized(stateLock) {
            val currentSha = loadedSha256
            if (currentSha != null) {
                if (currentSha == normalizedSha) return
                throw CoreHostException(
                    "core_process_reload_required",
                    "Process already hosts a different module SHA-256",
                )
            }

            val verifiedFile = verifyLibraryPathInsideHost(parsedModule, libraryPath, normalizedSha)
            val rc = driver.loadModule(verifiedFile.absolutePath)
            if (rc != CoreNativeBridge.ERR_OK) {
                throw CoreHostException(
                    CoreNativeBridge.stableErrorCode(rc, null),
                    "Native module load failed (rc=$rc)",
                )
            }
            loadedSha256 = normalizedSha
            loadedPath = verifiedFile.absolutePath
        }
    }

    /**
     * Independent defense-in-depth check inside the isolated process before `dlopen()`.
     * Never trusts an unverified path from IPC.
     */
    private fun verifyLibraryPathInsideHost(
        moduleId: CoreModuleId,
        rawPath: String,
        expectedSha256: String,
    ): File {
        val requested = File(rawPath)
        if (!requested.isFile || Files.isSymbolicLink(requested.toPath())) {
            throw CoreHostException("core_tamper_detected", "Module file missing or symlink")
        }
        val canonical = requested.canonicalFile
        val dynamicRoot = File(noBackupFilesDir, "corehost/modules/${moduleId.wireId}").canonicalFile
        val nativeRoot = applicationInfo.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let { File(it).canonicalFile }

        val inDynamicStore = canonical.toPath().startsWith(dynamicRoot.toPath())
        val inNativeLibDir = nativeRoot != null &&
            canonical.toPath().startsWith(nativeRoot.toPath()) &&
            canonical.name == moduleId.defaultLibraryFileName

        if (!inDynamicStore && !inNativeLibDir) {
            throw CoreHostException("core_tamper_detected", "Module path outside trusted APK/store root")
        }
        val processAbi = CoreProcessAbiDetector.currentProcessAbi()
            ?: throw CoreHostException("core_abi_mismatch", "Unsupported process ABI")
        if (inDynamicStore) {
            if (canonical.canWrite()) {
                throw CoreHostException("core_permission_error", "Dynamic module is writable before load")
            }
            val hashDir = canonical.parentFile
            val abiDir = hashDir?.parentFile
            if (canonical.name != moduleId.defaultLibraryFileName ||
                hashDir?.name != expectedSha256 ||
                abiDir?.name != processAbi
            ) {
                throw CoreHostException("core_tamper_detected", "Dynamic module path layout mismatch")
            }
        }
        val actualSha = CoreStore.computeFileSha256(canonical)
        if (actualSha != expectedSha256) {
            throw CoreHostException("core_tamper_detected", "Module SHA-256 mismatch inside host process")
        }
        try {
            CoreElfValidator.validate(canonical, processAbi)
        } catch (error: CoreElfValidationException) {
            throw CoreHostException("core_abi_mismatch", "Module ELF check failed inside host", error)
        }
        return canonical
    }

    private fun stopActiveSessionInternal(expectedSessionId: String?): Boolean {
        val session = synchronized(stateLock) {
            val current = activeSession ?: return false
            if (expectedSessionId != null && current.sessionId != expectedSessionId) return false
            current.stopped = true
            current.sessionActive.set(false)
            activeSession = null
            current
        }
        runCatching { session.callback.asBinder().unlinkToDeath(session.deathRecipient, 0) }
        val rc = driver.stop(session.handle, STOP_TIMEOUT_MS).code
        return rc == CoreNativeBridge.ERR_OK || rc == CoreNativeBridge.ERR_INVALID_HANDLE
    }

    private fun scheduleProcessExit() {
        if (!shuttingDown.compareAndSet(false, true)) return
        // Exit asynchronously after the Binder reply is flushed so the OS reaps the Go runtime cleanly.
        mainHandler.postDelayed({
            Process.killProcess(Process.myPid())
        }, PROCESS_EXIT_DELAY_MS)
    }

    private fun errorBundle(code: String): Bundle = Bundle().apply {
        putBoolean(KEY_OK, false)
        putString(
            KEY_ERROR_CODE,
            code.takeIf { CoreHostValidation.ERROR_CODE_REGEX.matches(it) } ?: "internal_error",
        )
    }

    private fun errorToCode(error: Throwable): String = when (error) {
        is CoreHostException -> error.code
        is CoreStoreException -> when (error.kind) {
            CoreStoreErrorKind.PERMISSION_ERROR -> "core_permission_error"
            CoreStoreErrorKind.ELF_INVALID -> "core_abi_mismatch"
            else -> "core_tamper_detected"
        }
        is SecurityException -> "unauthorized"
        else -> "internal_error"
    }

    companion object {
        const val ACTION_CORE_HOST = "com.leviknet.vpn.CORE_HOST_V1"
        const val KEY_OK = "ok"
        const val KEY_ERROR_CODE = "errorCode"
        const val KEY_JSON = "json"
        const val KEY_PROXY_HOST = "proxyHost"
        const val KEY_PROXY_PORT = "proxyPort"
        const val KEY_PROXY_USER = "proxyUser"
        const val KEY_PROXY_PASS = "proxyPass"
        const val KEY_MODULE_BUILD = "moduleBuild"
        const val KEY_UPSTREAM_VERSION = "upstreamVersion"

        private const val SELF_TEST_TIMEOUT_MS = 5_000
        private const val START_TIMEOUT_MS = 15_000
        private const val CONTROL_TIMEOUT_MS = 5_000
        private const val STOP_TIMEOUT_MS = 3_000
        private const val PROCESS_EXIT_DELAY_MS = 50L
    }
}

class TsubasaCoreHostService : CoreHostService() {
    override val expectedProcessSuffix: String = ":core_tsubasa"
}

class TsubasaStandbyCoreHostService : CoreHostService() {
    override val expectedProcessSuffix: String = ":core_tsubasa_standby"
}

class CoreProbeHostService : CoreHostService() {
    override val expectedProcessSuffix: String = ":core_probe"
}

class TuicCoreHostService : CoreHostService() {
    override val expectedProcessSuffix: String = ":core_tuic"
}

class TrustTunnelCoreHostService : CoreHostService() {
    override val expectedProcessSuffix: String = ":core_trusttunnel"
}
