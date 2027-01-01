package com.leviknet.vpn

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import androidx.work.Configuration
import java.io.File

class LevikVpnApplication : Application(), Configuration.Provider {
    enum class ProcessKind {
        MAIN,
        YANDEX_GUEST,
        CORE_HOST,
        OTHER_ISOLATED,
    }

    private val currentProcessKind: ProcessKind by lazy(LazyThreadSafetyMode.PUBLICATION) {
        processKind(this)
    }

    private val containerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        check(currentProcessKind == ProcessKind.MAIN) {
            "AppContainer must not be initialized in isolated process ($currentProcessKind)"
        }
        AppContainer(this)
    }

    val container: AppContainer by containerDelegate
    internal val initializedContainer: AppContainer?
        get() = if (containerDelegate.isInitialized()) container else null

    override val workManagerConfiguration: Configuration
        get() {
            check(currentProcessKind == ProcessKind.MAIN) {
                "WorkManager must not be initialized in isolated process ($currentProcessKind)"
            }
            return Configuration.Builder()
                .setDefaultProcessName(packageName)
                .build()
        }

    override fun onCreate() {
        super.onCreate()
        when (currentProcessKind) {
            ProcessKind.YANDEX_GUEST -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    android.webkit.WebView.setDataDirectorySuffix("yandex_guest")
                }
                return
            }
            ProcessKind.CORE_HOST,
            ProcessKind.OTHER_ISOLATED,
            -> {
                // Isolated transport/probe host processes must never bootstrap AppContainer,
                // Xray, WorkManager, Wi-Fi auto-connect, subscription sync, or user sessions.
                return
            }
            ProcessKind.MAIN -> Unit
        }
        com.leviknet.vpn.core.logger.AppLogger.attachDiskLog(
            com.leviknet.vpn.core.logger.DiskLog(File(noBackupFilesDir, "logs")),
        )
        // Eagerly initialize the container so the Wi-Fi auto-connect monitor
        // and subscription refresh loop run even before the first activity.
        container
        com.leviknet.vpn.core.notification.SubscriptionNotificationManager.ensureChannel(this)
        com.leviknet.vpn.vpn.SubscriptionSyncWorker.enqueuePeriodic(this)
        com.leviknet.vpn.core.update.scheduleBackgroundUpdateChecks(this)
    }

    companion object {
        private const val MAX_CMDLINE_BYTES = 256
        private const val YANDEX_GUEST_SUFFIX = ":yandex_guest"
        private const val CORE_HOST_SUFFIX_PREFIX = ":core_"

        @JvmStatic
        fun currentProcessName(context: Context): String? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val apiName = runCatching { getProcessName() }.getOrNull()?.trim()
                if (!apiName.isNullOrEmpty()) return apiName
            }
            readProcSelfCmdline()?.let { return it }
            return readProcessNameFromActivityManager(context)
        }

        @JvmStatic
        fun processKind(context: Context): ProcessKind =
            classifyProcessName(currentProcessName(context), context.packageName)

        @JvmStatic
        fun isMainProcess(context: Context): Boolean = processKind(context) == ProcessKind.MAIN

        @JvmStatic
        fun isCoreHostProcess(context: Context): Boolean = processKind(context) == ProcessKind.CORE_HOST

        @JvmStatic
        fun isIsolatedServiceProcess(context: Context): Boolean = processKind(context) != ProcessKind.MAIN

        internal fun classifyProcessName(processName: String?, packageName: String): ProcessKind {
            val normalized = processName?.trim()
            if (normalized.isNullOrEmpty() || normalized == packageName) return ProcessKind.MAIN
            if (normalized == "$packageName$YANDEX_GUEST_SUFFIX" ||
                normalized.endsWith(YANDEX_GUEST_SUFFIX)
            ) {
                return ProcessKind.YANDEX_GUEST
            }
            if (normalized.startsWith("$packageName$CORE_HOST_SUFFIX_PREFIX")) {
                return ProcessKind.CORE_HOST
            }
            return ProcessKind.OTHER_ISOLATED
        }

        internal fun parseProcCmdlineBytes(raw: ByteArray, length: Int = raw.size): String? {
            val limit = minOf(length, raw.size, MAX_CMDLINE_BYTES)
            var end = 0
            while (end < limit && raw[end] != 0.toByte()) {
                end++
            }
            if (end <= 0) return null
            return raw.copyOfRange(0, end).decodeToString().trim().takeIf { it.isNotEmpty() }
        }

        private fun readProcSelfCmdline(): String? = runCatching {
            val file = File("/proc/self/cmdline")
            if (!file.isFile) return null
            file.inputStream().use { input ->
                val buffer = ByteArray(MAX_CMDLINE_BYTES)
                val read = input.read(buffer)
                if (read <= 0) null else parseProcCmdlineBytes(buffer, read)
            }
        }.getOrNull()

        private fun readProcessNameFromActivityManager(context: Context): String? = runCatching {
            val pid = Process.myPid()
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return null
            manager.runningAppProcesses
                ?.firstOrNull { it.pid == pid }
                ?.processName
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
