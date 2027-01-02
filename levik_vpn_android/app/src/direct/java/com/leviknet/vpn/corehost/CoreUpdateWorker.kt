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
            val fromHint = HINT_WORK_NAME in tags
            if (fromHint) AndroidCoreUpdatePreferences(applicationContext).lastHintTriggerEpochMs = System.currentTimeMillis()
            val outcomes = controller.syncEnabledModulesInBackground(fromHint = fromHint)
            val retryable = outcomes.values.any { outcome ->
                outcome.retryable(fromHint = fromHint)
            }
            if (retryable && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            runCatching { CoreHostRuntime.getController(applicationContext).reportWorkerFailure() }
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

        internal fun hintDelayMs(last: Long, now: Long): Long =
            if (last > 0 && now - last in 0 until MIN_HINT_INTERVAL_MS) MIN_HINT_INTERVAL_MS - (now - last) else 0L

        fun enqueuePeriodic(
            context: Context,
            rolloutBucket: Int,
            unmeteredOnly: Boolean,
            replaceExisting: Boolean = false,
        ) {
            if (!LevikVpnApplication.isMainProcess(context)) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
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
                if (replaceExisting) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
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
            policyChanged: Boolean = false,
        ): Boolean {
            if (!LevikVpnApplication.isMainProcess(context)) return false
            val last = preferences.lastHintTriggerEpochMs
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (preferences.unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<CoreUpdateWorker>()
                .addTag(HINT_WORK_NAME)
                .setInitialDelay(hintDelayMs(last, nowEpochMs), TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                HINT_WORK_NAME,
                // An earlier UNMETERED job must not survive the user's switch to CONNECTED.
                if (policyChanged) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request,
            )
            return true
        }
    }
}

internal fun CoreSyncOutcome.retryable(fromHint: Boolean = true): Boolean =
    (fromHint && this == CoreSyncOutcome.SkippedNetworkPolicy) ||
        this is CoreSyncOutcome.Failed && reason.endsWith("_fetch_failed")
