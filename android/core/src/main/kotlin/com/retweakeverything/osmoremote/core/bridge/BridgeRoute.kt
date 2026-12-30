package com.retweakeverything.osmoremote.core.bridge

import com.retweakeverything.osmoremote.core.CameraDevice
import com.retweakeverything.osmoremote.core.CameraNetwork
import com.retweakeverything.osmoremote.core.CameraRoute
import com.retweakeverything.osmoremote.core.CameraScanner
import com.retweakeverything.osmoremote.core.CameraTransport
import com.retweakeverything.osmoremote.core.CameraWaker
import com.retweakeverything.osmoremote.core.DiscoveredCamera
import com.retweakeverything.osmoremote.core.LinkState
import com.retweakeverything.osmoremote.core.TransportException
import com.retweakeverything.osmoremote.protocol.WakeAdvert
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch

/** Camera reached through an ESP32 running firmware/osmo-bridge, on USB or over Bluetooth. */
class BridgeRoute(private val client: BridgeClient) : CameraRoute {
    override val id: String = "usb"
    override val scanner: CameraScanner = BridgeScanner(client)
    override val waker: CameraWaker = BridgeWaker(client)
    override fun newTransport(): CameraTransport = BridgeTransport(client)
    override suspend fun release() = client.close()
}

/**
 * An ESP32 on a battery holds the link to the camera, so it is the remote the
 * camera listens to however it goes to sleep, its own button included. Settings
 * and presets need the camera's app protocol and Wi-Fi: [phone] steps in for those.
 */
class BatteryRoute(
    private val client: BridgeClient,
    override val network: CameraNetwork,
    private val phone: () -> CameraTransport,
) : CameraRoute {
    override val id: String = "battery"
    override val pairingId: String = "usb" // the same board, however it is reached
    override val scanner: CameraScanner = object : CameraScanner {
        private val inner = BridgeScanner(client)
        // Until the board is switched on or back in range.
        override fun scan(): Flow<List<DiscoveredCamera>> = inner.scan().retryWhen { e, _ -> (e is TransportException).also { if (it) delay(RETRY_MS) } }
    }
    override val waker: CameraWaker = BridgeWaker(client)
    override fun newTransport(): CameraTransport = SplitTransport(BridgeTransport(client), phone())
    override suspend fun release() = client.close()

    private companion object { const val RETRY_MS = 1_000L }
}

/** Remote control through [remote], the app protocol through [app]. One of them is in use at a time. */
class SplitTransport(private val remote: CameraTransport, private val app: CameraTransport) : CameraTransport {
    @Volatile private var active = remote
    override val linkState: StateFlow<LinkState> get() = active.linkState
    override val incoming: SharedFlow<ByteArray> get() = active.incoming

    override suspend fun connect(device: CameraDevice) {
        active = remote
        remote.connect(device)
    }

    override suspend fun connectAppProtocol(device: CameraDevice) {
        active = app
        app.connectAppProtocol(device)
    }

    override suspend fun write(bytes: ByteArray) = active.write(bytes)
    override suspend fun disconnect() = active.disconnect()
}

class BridgeTransport(private val client: BridgeClient) : CameraTransport {
    override val linkState: StateFlow<LinkState> = client.cameraLink
    override val incoming: SharedFlow<ByteArray> = client.rx

    override suspend fun connect(device: CameraDevice) {
        client.open()
        client.connectCamera(device.address)
    }

    override suspend fun write(bytes: ByteArray) {
        if (client.cameraLink.value !is LinkState.Connected) throw TransportException("not connected")
        client.send(bytes)
    }

    override suspend fun disconnect() {
        client.disconnectCamera()
    }
}

class BridgeWaker(private val client: BridgeClient) : CameraWaker {
    // About a minute. Put to sleep with its own button, an Action 4 ignored the first broadcast twice, and took the next one.
    override val attempts: Int = 10

    override suspend fun wake(device: CameraDevice) {
        client.open()
        try {
            client.wake(device.address, WakeAdvert.DURATION_MS)
        } catch (e: TransportException) {
            // The error can belong to a connection attempt that was cut short.
            client.wake(device.address, WakeAdvert.DURATION_MS)
        }
    }
}

/** Repeats short ESP32 scans and emits the cumulative list of DJI cameras seen. */
class BridgeScanner(private val client: BridgeClient, private val roundSeconds: Int = 4) : CameraScanner {
    override fun scan(): Flow<List<DiscoveredCamera>> = channelFlow {
        client.open()
        client.disconnectCamera() // a linked camera does not show up in a scan
        val found = linkedMapOf<String, DiscoveredCamera>()
        launch {
            client.lines.collect { line ->
                parseScanResult(line)?.let {
                    found[it.device.address] = it
                    send(found.values.sortedByDescending { c -> c.rssi })
                }
            }
        }
        send(emptyList())
        while (true) {
            client.request("SCAN $roundSeconds", listOf("SCAN_DONE"), roundSeconds * 1_000L + 4_000)
        }
    }

    companion object {
        /** "SCAN_RESULT <addr> <type> <rssi> <mfr-hex|-> <name>" */
        fun parseScanResult(line: String): DiscoveredCamera? {
            if (!line.startsWith("SCAN_RESULT ")) return null
            val p = line.split(' ', limit = 6)
            if (p.size < 6) return null
            val rssi = p[3].toIntOrNull() ?: return null
            val name = p[5].trim().takeIf { it != "-" } ?: p[1].uppercase()
            return DiscoveredCamera(CameraDevice(p[1].uppercase(), name), rssi)
        }
    }
}
