package dev.luma.cast.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import dev.luma.cast.media.Destination
import dev.luma.cast.network.observeWifiBand
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class PowerUse { OFF, PAUSED, STREAMING, WIFI }

internal fun PlayerState.powerUse(legacyWifi: Boolean, screenOn: Boolean): PowerUse = when {
    !active -> PowerUse.OFF
    phase == Phase.PAUSED && !recovering -> PowerUse.PAUSED
    legacyWifi && !screenOn && destination == Destination.CAST &&
        (phase == Phase.PLAYING || phase == Phase.BUFFERING || recovering) -> PowerUse.WIFI
    else -> PowerUse.STREAMING
}

/** Service lifetime only. No Wi-Fi changes, process-wide routing or battery exemptions. */
internal class StreamPower(private val context: Context, private val onScreenChange: () -> Unit = {}) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val power = context.getSystemService(PowerManager::class.java)
    private val screenOn = MutableStateFlow(power.isInteractive)
    private val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MihuraCast:Stream")
        .apply { setReferenceCounted(false) }
    private var wifi: WifiManager.WifiLock? = null
    private var registered = false

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn.value = power.isInteractive
            Log.i(TAG, "Stream screenOn=${screenOn.value} cpuHeld=${wake.isHeld}")
            onScreenChange()
        }
    }

    fun start(states: StateFlow<PlayerState>) {
        try {
            ContextCompat.registerReceiver(context, screen, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_SCREEN_ON)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        } catch (error: RuntimeException) {
            // Losing optional screen hints must not prevent the CPU lease or crash the service.
            screenOn.value = true
            Log.w(TAG, "Screen monitoring unavailable type=${error.javaClass.simpleName}")
        }
        // From API 34 HIGH_PERF becomes a low-latency lock that requires the screen to be on.
        val legacyWifi = if (Build.VERSION.SDK_INT < 34) {
            observeWifiBand(context).map { it != null }.onStart { emit(false) }.catch { emit(false) }
        } else flowOf(false)
        scope.launch {
            combine(states, screenOn, legacyWifi) { s, on, legacy -> s.powerUse(legacy, on) }
                .distinctUntilChanged().collectLatest { use ->
                    setWifiLock(use == PowerUse.WIFI)
                    if (use == PowerUse.PAUSED) delay(60_000)
                    if (use == PowerUse.OFF || use == PowerUse.PAUSED) {
                        releaseCpu()
                    } else {
                        // Renew a finite, non-reference-counted lease only while actually streaming.
                        while (isActive) {
                            wake.acquire(10 * 60_000L)
                            delay(5 * 60_000L)
                        }
                    }
                }
        }
    }

    @Suppress("DEPRECATION")
    private fun setWifiLock(needed: Boolean) {
        try {
            if (needed && wifi == null) {
                val manager = context.applicationContext.getSystemService(WifiManager::class.java) ?: return
                wifi = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MihuraCast:Cast")
                    .apply { acquire() }
            } else if (!needed) {
                wifi?.takeIf { it.isHeld }?.release()
                wifi = null
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Optional Wi-Fi lock unavailable type=${e.javaClass.simpleName}")
        }
    }

    private fun releaseCpu() {
        if (wake.isHeld) wake.release()
    }

    fun close() {
        scope.cancel()
        if (registered) context.unregisterReceiver(screen)
        registered = false
        setWifiLock(false)
        releaseCpu()
    }

    private companion object { const val TAG = "MihuraCast" }
}
