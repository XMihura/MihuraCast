package dev.luma.cast.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged

internal enum class WifiBand { GHZ_2_4, GHZ_5, GHZ_6 }

internal fun wifiBand(frequencyMHz: Int): WifiBand? = when (frequencyMHz) {
    in 2400..2500 -> WifiBand.GHZ_2_4
    in 4900..5895 -> WifiBand.GHZ_5
    in 5925..7125 -> WifiBand.GHZ_6
    else -> null
}

/** Observe the phone's default network only while the video screen is visible. */
internal fun observeWifiBand(context: Context): Flow<WifiBand?> = callbackFlow<WifiBand?> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val info = when {
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> null
                Build.VERSION.SDK_INT >= 31 -> caps.transportInfo as? WifiInfo
                else -> {
                    @Suppress("DEPRECATION")
                    try {
                        context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo
                    } catch (_: SecurityException) {
                        null
                    }
                }
            }
            trySend(info?.frequency?.let(::wifiBand))
        }

        override fun onLost(network: Network) {
            trySend(null)
        }
    }
    manager.registerDefaultNetworkCallback(callback)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.catch { emit(null) }.distinctUntilChanged()
