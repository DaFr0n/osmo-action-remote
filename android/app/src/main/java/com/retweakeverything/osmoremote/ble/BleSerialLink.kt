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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.retweakeverything.osmoremote.core.Logger
import com.retweakeverything.osmoremote.core.TransportException
import com.retweakeverything.osmoremote.core.bridge.SerialLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * The line protocol of an ESP32 with the osmo-bridge firmware, over Bluetooth:
 * for a board on a battery or power bank. The ESP32 keeps its link to the
 * camera when this link closes.
 *
 * Callers must hold BLUETOOTH_SCAN and BLUETOOTH_CONNECT.
 */
@SuppressLint("MissingPermission")
class BleSerialLink(private val context: Context, private val logger: Logger) : SerialLink {
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1024)
    override val incoming: SharedFlow<ByteArray> = _incoming
    private val _open = MutableStateFlow(false)
    override val isOpen: StateFlow<Boolean> = _open

    private var board: BluetoothDevice? = null
    private var gatt: BluetoothGatt? = null
    private var command: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    private val writes = Channel<Int>(Channel.CONFLATED)

    /** Looks for a board nearby. False when none answers. */
    suspend fun find(): Boolean {
        if (_open.value) return true
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return false
        val found = CompletableDeferred<BluetoothDevice?>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { found.complete(result.device) }
            override fun onScanFailed(errorCode: Int) { logger.log("esp32: scan failed ($errorCode)"); found.complete(null) }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        board = try {
            withTimeoutOrNull(FIND_MS) { found.await() }
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
        logger.log(board?.let { "esp32: found ${it.address}" } ?: "esp32: none in range")
        return board != null
    }

    override suspend fun open() {
        if (_open.value) return
        if (board == null) find()
        val device = board ?: throw TransportException("No ESP32 in range")
        // The first connection attempt to a Bluetooth device fails now and then.
        val problem = tryOpen(device)?.let { logger.log("esp32: $it, trying once more"); delay(RETRY_MS); tryOpen(device) }
        if (problem != null) board = null // look for it again next time
        if (problem != null) throw TransportException("ESP32: $problem")
    }

    /** Null on success, otherwise what went wrong. */
    private suspend fun tryOpen(device: BluetoothDevice): String? {
        val setup = CompletableDeferred<String?>()
        val callback = object : BluetoothGattCallback() {
            private var discovering = false
            private var refreshed = false

            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!g.requestMtu(MTU)) discover(g)
                } else {
                    if (_open.value) logger.log("esp32: link closed ($status)")
                    setup.complete("link closed ($status)")
                    if (g === gatt) _open.value = false
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = value
                discover(g)
            }

            private fun discover(g: BluetoothGatt) {
                if (discovering) return
                discovering = true
                if (!g.discoverServices()) setup.complete("could not list its services")
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val service = g.getService(SERVICE)
                val answers = service?.getCharacteristic(ANSWER)
                command = service?.getCharacteristic(COMMAND)
                if (answers == null || command == null) {
                    // Android may remember the services of the firmware that was on it before.
                    if (!refreshed && runCatching { g.javaClass.getMethod("refresh").invoke(g) == true }.getOrDefault(false)) {
                        refreshed = true
                        if (g.discoverServices()) return
                    }
                    setup.complete("older firmware, flash osmo-bridge 6")
                    return
                }
                val d = answers.getDescriptor(CCCD)
                if (d == null || !g.setCharacteristicNotification(answers, true) || !enable(g, d)) setup.complete("could not listen to it")
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                setup.complete(if (status == BluetoothGatt.GATT_SUCCESS) null else "could not listen to it ($status)")
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { writes.trySend(status) }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { _incoming.tryEmit(value) }

            @Deprecated("Called before Android 13")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) c.value?.let { _incoming.tryEmit(it.copyOf()) }
            }
        }
        gatt?.close() // left over when the board went away
        mtu = 23
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) ?: return "could not connect"
        gatt = g
        var ready = false
        try {
            var problem: String? = "no answer"
            withTimeoutOrNull(OPEN_MS) { problem = setup.await() }
            ready = problem == null
            if (ready) _open.value = true
            return problem
        } finally {
            if (!ready) drop()
        }
    }

    override suspend fun write(bytes: ByteArray) {
        val size = (mtu - 3).coerceAtLeast(20)
        var offset = 0
        while (offset < bytes.size) {
            val chunk = bytes.copyOfRange(offset, minOf(bytes.size, offset + size))
            val g = gatt
            val c = command
            if (g == null || c == null || !_open.value) throw TransportException("ESP32 link is closed")
            writes.tryReceive()
            if (!start(g, c, chunk)) throw TransportException("ESP32 did not take the command")
            val status = withTimeoutOrNull(WRITE_MS) { writes.receive() }
            if (status != BluetoothGatt.GATT_SUCCESS) throw TransportException("ESP32 did not take the command (${status ?: "no answer"})")
            offset += chunk.size
        }
    }

    override suspend fun close() {
        gatt?.disconnect()
        try {
            delay(CLOSE_MS) // so the disconnect goes out before the handle is gone
        } finally {
            drop()
        }
    }

    private fun drop() {
        _open.value = false
        gatt?.let { it.disconnect(); it.close() }
        gatt = null
        command = null
    }

    @Suppress("DEPRECATION")
    private fun start(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = value
            g.writeCharacteristic(c)
        }

    @Suppress("DEPRECATION")
    private fun enable(g: BluetoothGatt, d: BluetoothGattDescriptor): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }

    private companion object {
        // Also in firmware/osmo-bridge.
        val SERVICE: UUID = UUID.fromString("6f736d6f-0001-4b57-8a11-0c3a5e1b7d20")
        val COMMAND: UUID = UUID.fromString("6f736d6f-0003-4b57-8a11-0c3a5e1b7d20")
        val ANSWER: UUID = UUID.fromString("6f736d6f-0004-4b57-8a11-0c3a5e1b7d20")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val MTU = 247
        const val FIND_MS = 5_000L
        const val OPEN_MS = 10_000L
        const val RETRY_MS = 500L
        const val WRITE_MS = 3_000L
        const val CLOSE_MS = 300L
    }
}
