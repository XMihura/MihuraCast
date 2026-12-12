package dev.luma.cast.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.SocketException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A session may only serve from a Wi-Fi or Ethernet address. Never bind to a tunnel. */
internal class Lan(context: Context, private val receiver: Inet4Address?) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var directNetwork: Network? = null
    // A new network can reuse the previous DHCP address between two monitor ticks.
    var networkHandle: Long? = null
        private set

    suspend fun address(): Inet4Address? = withContext(Dispatchers.IO) {
        networkHandle = null
        val active = manager.activeNetwork ?: return@withContext null
        val caps = manager.getNetworkCapabilities(active) ?: return@withContext null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) return@withContext null
            networkHandle = active.networkHandle
            return@withContext manager.getLinkProperties(active)?.linkAddresses
                ?.map { it.address }?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        }

        // A split VPN can leave the receiver on the local subnet. Ask the OS which
        // source it would use, without sending a packet or overriding VPN routing.
        val tv = receiver ?: return@withContext null
        val source = try {
            DatagramSocket().use { socket ->
                socket.connect(tv, 8009)
                socket.localAddress as? Inet4Address
            }
        } catch (_: SocketException) {
            null
        } ?: return@withContext null
        // A Wi-Fi reconnect replaces the Network handle, even with the same DHCP lease.
        if (directNetwork?.let { manager.getLinkProperties(it)?.directlyConnects(source, tv) } != true) {
            directNetwork = findNetwork(source, tv)
        }
        networkHandle = directNetwork?.networkHandle
        source.takeIf { directNetwork != null }
    }

    private suspend fun findNetwork(source: Inet4Address, tv: Inet4Address) = withTimeoutOrNull(2_000) {
        callbackFlow {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    if (properties.directlyConnects(source, tv)) trySend(network)
                }
            }
            manager.registerNetworkCallback(request, callback)
            awaitClose { manager.unregisterNetworkCallback(callback) }
        }.first()
    }

    private fun LinkProperties.directlyConnects(source: Inet4Address, tv: Inet4Address) =
        linkAddresses.any { it.address == source } &&
            routes.any { !it.isDefaultRoute && it.gateway?.isAnyLocalAddress != false && it.matches(tv) }
}
