package com.retweakeverything.osmoremote.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.retweakeverything.osmoremote.core.CameraDevice
import com.retweakeverything.osmoremote.core.CameraTransport
import com.retweakeverything.osmoremote.core.LinkState
import com.retweakeverything.osmoremote.core.Logger
import com.retweakeverything.osmoremote.core.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * BLE link to a DJI camera: service fff0, notifications on fff4, writes to
 * fff5 (write without response). One instance per connection attempt.
 *
 * Callers must hold BLUETOOTH_CONNECT; the UI requests it before connecting.
 */
@SuppressLint("MissingPermission")
class BleCameraTransport(
    private val context: Context,
    private val logger: Logger,
) : CameraTransport {
    private val _link = MutableStateFlow<LinkState>(LinkState.Disconnected)
    override val linkState: StateFlow<LinkState> = _link

    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 512)
    override val incoming: SharedFlow<ByteArray> = _incoming

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var setupDone = CompletableDeferred<Unit>()
    private val writeAcks = Channel<Int>(Channel.CONFLATED)
    private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    @Volatile private var mtu = DEFAULT_MTU
    @Volatile private var closing = false

    /** Completes when Android reports the link closed. */
    @Volatile private var released = CompletableDeferred<Unit>()

    /** Android can report the MTU and the services twice; each step must run once per connection. */
    private var discoveryStarted = false
    private var servicesHandled = false
    private val handler = Handler(Looper.getMainLooper())

    /** Set for a DJI Mimo style link: both characteristics notify, and pairing is armed. */
    @Volatile private var appProtocol = false

    override suspend fun connectAppProtocol(device: CameraDevice) {
        appProtocol = true
        connect(device)
    }

    override suspend fun connect(device: CameraDevice) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw TransportException("Bluetooth not available")
        if (!adapter.isEnabled) throw TransportException("Bluetooth is off")
        closing = false
        setupDone = CompletableDeferred()
        released = CompletableDeferred()
        discoveryStarted = false
        servicesHandled = false
        _link.value = LinkState.Connecting
        logger.log("ble: connecting to ${device.name} ${device.address}")
        val remote = adapter.getRemoteDevice(device.address)
        gatt = remote.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw TransportException("connectGatt returned null")

        val ok = withTimeoutOrNull(SETUP_TIMEOUT_MS) { runCatching { setupDone.await() } }
        if (ok == null || ok.isFailure) {
            val reason = ok?.exceptionOrNull()?.message ?: "timed out setting up the link"
            release()
            _link.value = LinkState.Failed(reason)
            throw TransportException(reason)
        }
        _link.value = LinkState.Connected
        logger.log("ble: link ready, mtu=$mtu")
    }

    override suspend fun write(bytes: ByteArray) {
        val g = gatt ?: throw TransportException("not connected")
        val c = writeChar ?: throw TransportException("write characteristic missing")
        val chunkSize = (mtu - 3).coerceAtLeast(20)
        var offset = 0
        while (offset < bytes.size) {
            val chunk = bytes.copyOfRange(offset, minOf(bytes.size, offset + chunkSize))
            writeChunk(g, c, chunk)
            offset += chunk.size
        }
    }

    override suspend fun disconnect() {
        release()
        _link.value = LinkState.Disconnected
    }

    /**
     * Closing without waiting leaves Android holding the old connection, and the
     * next connect is then handed that one. Runs even when the caller is cancelled.
     */
    private suspend fun release() = withContext(NonCancellable) {
        closing = true
        gatt?.let {
            it.disconnect()
            val done = withTimeoutOrNull(RELEASE_TIMEOUT_MS) { released.await() } != null
            logger.log("ble: link released=$done")
        }
        close()
    }

    private suspend fun writeChunk(g: BluetoothGatt, c: BluetoothGattCharacteristic, chunk: ByteArray) {
        repeat(WRITE_RETRIES) {
            while (writeAcks.tryReceive().isSuccess) { /* drain stale acks */ }
            if (startWrite(g, c, chunk)) {
                // Android reports writes without response through onCharacteristicWrite too;
                // waiting for it is our flow control. Fall through on timeout.
                withTimeoutOrNull(WRITE_ACK_TIMEOUT_MS) { writeAcks.receive() }
                return
            }
            delay(BUSY_BACKOFF_MS)
        }
        throw TransportException("BLE write failed (stack busy)")
    }

    @Suppress("DEPRECATION")
    private fun startWrite(
        g: BluetoothGatt, c: BluetoothGattCharacteristic, chunk: ByteArray,
        type: Int = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
    ): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, chunk, type) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = type
            c.value = chunk
            g.writeCharacteristic(c)
        }

    private fun close() {
        gatt?.close()
        gatt = null
        writeChar = null
        notifyChar = null
        notifyQueue.clear()
    }

    private fun fail(reason: String) {
        logger.log("ble: setup failed: $reason")
        setupDone.completeExceptionally(TransportException(reason))
    }

    /** Android refuses an operation while another is pending, so try again shortly. */
    private fun startWhenFree(what: String, attempt: Int = 1, onGiveUp: () -> Unit, start: () -> Boolean) {
        if (closing || start()) return
        if (attempt >= START_ATTEMPTS) { logger.log("ble: $what still refused after $attempt tries"); onGiveUp(); return }
        handler.postDelayed({ startWhenFree(what, attempt + 1, onGiveUp, start) }, START_RETRY_MS)
    }

    private fun enableNextNotification(g: BluetoothGatt) {
        val c = notifyQueue.removeFirstOrNull()
        if (c == null) {
            val arm = notifyChar
            if (!appProtocol || arm == null) {
                setupDone.complete(Unit)
            } else {
                startWhenFree("arming", onGiveUp = { fail("could not arm the settings link") }) {
                    startWrite(g, arm, byteArrayOf(0x01, 0x00), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                }
            }
            return
        }
        g.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(CCCD)
        if (cccd == null) {
            enableNextNotification(g)
            return
        }
        val giveUp = {
            if (appProtocol && c.uuid == WRITE_CHAR) enableNextNotification(g)
            else fail("could not enable notifications on ${c.uuid.short()}")
        }
        startWhenFree("notifications on ${c.uuid.short()}", onGiveUp = giveUp) { startDescriptorWrite(g, cccd) }
    }

    @Suppress("DEPRECATION")
    private fun startDescriptorWrite(g: BluetoothGatt, cccd: BluetoothGattDescriptor): Boolean {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = value
            g.writeDescriptor(cccd)
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            logger.log("ble: state=$newState status=$status")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    logger.log("ble: ${if (appProtocol) "settings" else "remote"} link up")
                    if (!g.requestMtu(if (appProtocol) APP_MTU else TARGET_MTU)) onMtuChanged(g, DEFAULT_MTU, BluetoothGatt.GATT_FAILURE)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (!setupDone.isCompleted) fail("disconnected during setup (status $status)")
                    g.close()
                    if (gatt === g) gatt = null
                    released.complete(Unit)
                    _link.value = if (closing) LinkState.Disconnected else LinkState.Failed("link lost (status $status)")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            if (discoveryStarted) return
            discoveryStarted = true
            startWhenFree("service discovery", onGiveUp = { fail("service discovery did not start") }) { g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (servicesHandled) return
            servicesHandled = true
            val service = g.getService(SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                fail("camera service fff0 not found (status $status)")
                return
            }
            writeChar = service.getCharacteristic(WRITE_CHAR) ?: run { fail("fff5 not found"); return }
            notifyQueue.clear()
            service.getCharacteristic(NOTIFY_CHAR)?.let { notifyChar = it; notifyQueue.addLast(it) }
                ?: run { fail("fff4 not found"); return }
            // The camera may answer on the write characteristic as well.
            if (appProtocol) writeChar?.let { notifyQueue.addLast(it) }
            enableNextNotification(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            logger.log("ble: notifications on ${d.characteristic.uuid.short()} status=$status")
            val optional = appProtocol && d.characteristic.uuid == WRITE_CHAR
            if (status != BluetoothGatt.GATT_SUCCESS && !optional) {
                fail("enabling notifications failed (status $status)")
                return
            }
            enableNextNotification(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (appProtocol && c.uuid == NOTIFY_CHAR) {
                logger.log("ble: settings link armed, status=$status")
                setupDone.complete(Unit)
                return
            }
            writeAcks.trySend(status)
        }

        // API 33+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            _incoming.tryEmit(value)
        }

        // API 31-32
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) _incoming.tryEmit(c.value ?: return)
        }
    }

    private companion object {
        val SERVICE: UUID = uuid16(0xFFF0)
        val NOTIFY_CHAR: UUID = uuid16(0xFFF4)
        val WRITE_CHAR: UUID = uuid16(0xFFF5)
        val CCCD: UUID = uuid16(0x2902)
        const val DEFAULT_MTU = 23
        const val TARGET_MTU = 247
        const val APP_MTU = 517
        const val SETUP_TIMEOUT_MS = 15_000L
        const val WRITE_ACK_TIMEOUT_MS = 500L
        const val RELEASE_TIMEOUT_MS = 3_000L
        const val START_ATTEMPTS = 20
        const val START_RETRY_MS = 150L
        const val WRITE_RETRIES = 10
        const val BUSY_BACKOFF_MS = 20L

        fun uuid16(v: Int): UUID = UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(v))
        fun UUID.short(): String = toString().substring(4, 8)
    }
}
