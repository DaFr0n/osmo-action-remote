package com.retweakeverything.osmoremote.ble

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import com.retweakeverything.osmoremote.core.CameraNetwork
import com.retweakeverything.osmoremote.core.DatagramLink
import com.retweakeverything.osmoremote.core.Logger
import com.retweakeverything.osmoremote.core.NetworkSockets
import com.retweakeverything.osmoremote.core.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Joins the camera's own Wi-Fi for as long as a settings session lasts. Android
 * shows its own dialog for this. Only sockets opened here use that network, and
 * they only ever talk to the camera.
 */
class PhoneWifi(private val context: Context, private val logger: Logger) : CameraNetwork {

    override suspend fun <T> join(ssid: String, password: String, block: suspend (NetworkSockets) -> T): T {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (context.getSystemService(WifiManager::class.java)?.isWifiEnabled == false) throw TransportException("turn on the phone's Wi-Fi first")
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build())
            .build()
        val joined = CompletableDeferred<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { joined.complete(network) }
            override fun onUnavailable() { joined.completeExceptionally(TransportException("the phone did not join the camera's Wi-Fi")) }
            override fun onLost(network: Network) { logger.log("wifi: network lost") }
        }
        logger.log("wifi: joining the camera's network")
        cm.requestNetwork(request, callback, JOIN_TIMEOUT_MS)
        try {
            val network = joined.await()
            val gateway = cm.getLinkProperties(network)?.routes?.mapNotNull { it.gateway }?.firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }
            logger.log("wifi: joined, gateway=${gateway?.hostAddress}")
            return block(Sockets(network, gateway ?: InetAddress.getByAddress(DEFAULT_ADDRESS)))
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
            logger.log("wifi: left the camera's network")
        }
    }

    private class Sockets(private val network: Network, private val camera: InetAddress) : NetworkSockets {
        override suspend fun sendTcp(port: Int, bytes: ByteArray) = withContext(Dispatchers.IO) {
            try {
                network.socketFactory.createSocket().use { s ->
                    s.connect(InetSocketAddress(camera, port), TCP_TIMEOUT_MS)
                    s.getOutputStream().apply { write(bytes); flush() }
                    delay(TCP_LINGER_MS)
                }
            } catch (e: IOException) {
                throw TransportException(e.message ?: "TCP failed")
            }
        }

        override suspend fun openUdp(port: Int): DatagramLink = withContext(Dispatchers.IO) {
            val socket = DatagramSocket()
            try {
                network.bindSocket(socket)
            } catch (e: IOException) {
                socket.close()
                // Android answers EPERM when a VPN forbids other networks.
                throw TransportException("Android blocked the camera's Wi-Fi (${e.message}). If a VPN is on, turn it off")
            }
            Udp(socket, camera, port)
        }
    }

    private class Udp(private val socket: DatagramSocket, private val camera: InetAddress, private val port: Int) : DatagramLink {
        private val buffer = ByteArray(65_536)

        override suspend fun send(bytes: ByteArray) = withContext(Dispatchers.IO) { socket.send(DatagramPacket(bytes, bytes.size, camera, port)) }

        override suspend fun receive(timeoutMs: Int): ByteArray? = withContext(Dispatchers.IO) {
            try {
                socket.soTimeout = timeoutMs
                val p = DatagramPacket(buffer, buffer.size)
                socket.receive(p)
                if (p.address == camera && p.port == port) buffer.copyOf(p.length) else null
            } catch (_: SocketTimeoutException) {
                null
            } catch (_: IOException) {
                // Closed or unreachable: do not spin while the session winds down.
                delay(timeoutMs.toLong())
                null
            }
        }

        override fun close() = socket.close()
    }

    private companion object {
        const val JOIN_TIMEOUT_MS = 60_000
        const val TCP_TIMEOUT_MS = 1_200
        const val TCP_LINGER_MS = 400L
        val DEFAULT_ADDRESS = byteArrayOf(192.toByte(), 168.toByte(), 2, 1)
    }
}
