package com.leviknet.vpn.core.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.leviknet.vpn.core.logger.AppLogger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tracks system power state (screen interactive, Doze idle, Battery Saver) via
 * reactive system broadcasts so background loops can sleep while the screen is
 * off and wake immediately on user return.
 */
class PowerStateMonitor(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)

    private val mutableInteractive = MutableStateFlow(powerManager?.isInteractive != false)
    val interactive: StateFlow<Boolean> = mutableInteractive.asStateFlow()

    private val mutableDeviceIdle = MutableStateFlow(powerManager?.isDeviceIdleMode == true)
    val deviceIdle: StateFlow<Boolean> = mutableDeviceIdle.asStateFlow()

    private val mutablePowerSave = MutableStateFlow(powerManager?.isPowerSaveMode == true)
    val powerSave: StateFlow<Boolean> = mutablePowerSave.asStateFlow()

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> mutableInteractive.value = true
                Intent.ACTION_SCREEN_OFF -> mutableInteractive.value = false
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    mutableDeviceIdle.value = powerManager?.isDeviceIdleMode == true
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    mutablePowerSave.value = powerManager?.isPowerSaveMode == true
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
        }.onFailure { error ->
            AppLogger.w(TAG, "Failed to register power state receiver: ${error.javaClass.simpleName}")
        }
    }

    override fun close() {
        if (!registered) return
        registered = false
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    private companion object {
        const val TAG = "PowerStateMonitor"
    }
}

/**
 * Waits up to [timeoutMs] until either [wake] receives a signal or (when [waitForInteractive]
 * is true) [interactive] becomes true.
 */
internal suspend fun awaitDelayOrWake(
    timeoutMs: Long,
    wake: ReceiveChannel<Unit>,
    interactive: StateFlow<Boolean>? = null,
    waitForInteractive: Boolean = false,
) {
    if (timeoutMs <= 0L) return
    if (waitForInteractive && interactive?.value == true) return
    withTimeoutOrNull(timeoutMs) {
        if (!waitForInteractive || interactive == null) {
            wake.receiveCatching()
        } else {
            coroutineScope {
                val signal = Channel<Unit>(Channel.CONFLATED)
                val wakeJob = launch {
                    wake.receiveCatching()
                    signal.trySend(Unit)
                }
                val screenJob = launch {
                    interactive.first { it }
                    signal.trySend(Unit)
                }
                try {
                    signal.receiveCatching()
                } finally {
                    wakeJob.cancel()
                    screenJob.cancel()
                }
            }
        }
    }
}

/**
 * Sleeps until [durationMs] of elapsed boot time ([elapsedRealtimeMs]) has passed,
 * waking on screen-on or Doze exit to re-check remaining time so deep CPU sleep
 * cannot delay credential renewal or expiry deadlines.
 */
internal suspend fun awaitElapsedRealtime(
    durationMs: Long,
    interactive: StateFlow<Boolean>,
    deviceIdle: StateFlow<Boolean>,
    elapsedRealtimeMs: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    if (durationMs <= 0L) return
    val deadline = elapsedRealtimeMs() + durationMs
    while (true) {
        val remaining = deadline - elapsedRealtimeMs()
        if (remaining <= 0L) return
        withTimeoutOrNull(remaining) {
            coroutineScope {
                val signal = Channel<Unit>(Channel.CONFLATED)
                val screenJob = launch {
                    interactive.drop(1).first { it }
                    signal.trySend(Unit)
                }
                val dozeJob = launch {
                    deviceIdle.drop(1).first { !it }
                    signal.trySend(Unit)
                }
                try {
                    signal.receiveCatching()
                } finally {
                    screenJob.cancel()
                    dozeJob.cancel()
                }
            }
        }
    }
}
