package com.leviknet.vpn.corehost

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.leviknet.vpn.LevikVpnApplication
import com.leviknet.vpn.core.logger.AppLogger
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Silent background worker checking the independent Direct signed core-module channel
 * (Plan Section 4.2).
 *
 * - Runs ONLY in the main process (`LevikVpnApplication.isMainProcess`).
 * - Daily target (24h) with deterministic per-device jitter (0..240 min), battery-not-low,
 *   storage-not-low, connected network, and exponential backoff.
 * - Enforces physical-network unmetered check inside [CoreUpdateEngine] so an active VPN
 *   cannot disguise cellular data as unmetered.
 * - Never posts user notifications.
 * - Stays inactive until `remoteCoreUpdatesEnabled` feature flag is explicitly enabled ("Пока без OTA").
 */
class CoreUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (!LevikVpnApplication.isMainProcess(applicationContext)) {
            return Result.success()
        }
        return try {
            val controller = CoreHostRuntime.getController(applicationContext)
            val outcomes = controller.syncEnabledModulesInBackground()
            val retryable = outcomes.values.any { outcome ->
                outcome is CoreSyncOutcome.Failed && outcome.reason.endsWith("_fetch_failed")
            }
            if (retryable && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            AppLogger.w(LOG_TAG, "Background core module check failed")
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.success()
        }
    }

    companion object {
        private const val LOG_TAG = "CoreUpdateWorker"
        internal const val PERIODIC_WORK_NAME = "levik_core_module_update_periodic"
        internal const val HINT_WORK_NAME = "levik_core_module_update_hint"
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val MIN_HINT_INTERVAL_MS = 15L * 60 * 1000
        private const val BACKOFF_INITIAL_MINUTES = 30L

        internal fun initialDelayMinutesForBucket(rolloutBucket: Int): Long {
            val clamped = rolloutBucket.coerceIn(0, 99)
            // Deterministic 15..255 minute jitter across devices.
            return 15L + (clamped * 240L) / 100L
        }

        fun enqueuePeriodic(context: Context, rolloutBucket: Int) {
            if (!LevikVpnApplication.isMainProcess(context)) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<CoreUpdateWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(initialDelayMinutesForBucket(rolloutBucket), TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        fun cancelAll(context: Context) {
            if (!LevikVpnApplication.isMainProcess(context)) return
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork(PERIODIC_WORK_NAME)
            manager.cancelUniqueWork(HINT_WORK_NAME)
        }

        fun enqueueRateLimitedHintCheck(
            context: Context,
            preferences: CoreUpdatePreferenceStore,
            nowEpochMs: Long = System.currentTimeMillis(),
        ): Boolean {
            if (!LevikVpnApplication.isMainProcess(context)) return false
            val last = preferences.lastHintTriggerEpochMs
            if (last > 0L && nowEpochMs - last in 0 until MIN_HINT_INTERVAL_MS) {
                return false
            }
            preferences.lastHintTriggerEpochMs = nowEpochMs
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<CoreUpdateWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                HINT_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
            return true
        }
    }
}
