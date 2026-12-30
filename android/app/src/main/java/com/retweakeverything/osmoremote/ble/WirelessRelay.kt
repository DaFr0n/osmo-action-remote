package com.retweakeverything.osmoremote.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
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
import com.retweakeverything.osmoremote.core.CameraDevice
import com.retweakeverything.osmoremote.core.Logger
import com.retweakeverything.osmoremote.core.TransportException
import com.retweakeverything.osmoremote.protocol.WakeAdvert
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * An ESP32 with the osmo-bridge firmware on a battery or power bank. It takes
 * the camera's address over Bluetooth and sends the wake advertisement.
 *
 * Callers must hold BLUETOOTH_SCAN and BLUETOOTH_CONNECT.
 */
@SuppressLint("MissingPermission")
class WirelessRelay(private val context: Context, private val logger: Logger) {

    /** False when no relay is in range. */
    suspend fun wake(camera: CameraDevice): Boolean {
        val relay = find() ?: run { logger.log("wake: no ESP32 in range"); return false }
        logger.log("wake: asking the ESP32 ${relay.address}")
        val address = camera.address.split(":").map { it.toInt(16).toByte() }.toByteArray()
        // The first connection attempt to a Bluetooth device fails now and then.
        if (!send(relay, address) && !send(relay, address)) throw TransportException("The ESP32 is in range but did not take the request. Try again.")
        logger.log("wake: the ESP32 is broadcasting")
        delay(WakeAdvert.DURATION_MS)
        return true
    }

    private suspend fun find(): BluetoothDevice? {
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return null
        val found = CompletableDeferred<BluetoothDevice?>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { found.complete(result.device) }
            override fun onScanFailed(errorCode: Int) { logger.log("wake: scan failed ($errorCode)"); found.complete(null) }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        return try {
            withTimeoutOrNull(FIND_MS) { found.await() }
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
    }

    private suspend fun send(relay: BluetoothDevice, address: ByteArray): Boolean {
        val result = CompletableDeferred<String?>()
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!g.discoverServices()) result.complete("could not list services")
                } else {
                    result.complete("link closed ($status)")
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val c = g.getService(SERVICE)?.getCharacteristic(WAKE)
                if (c == null || !write(g, c, address)) result.complete("no wake service ($status)")
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                result.complete(if (status == BluetoothGatt.GATT_SUCCESS) null else "refused ($status)")
            }
        }
        val gatt = relay.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) ?: return false
        try {
            var problem: String? = "no answer"
            withTimeoutOrNull(SEND_MS) { problem = result.await() }
            problem?.let { logger.log("wake: ESP32: $it") }
            return problem == null
        } finally {
            gatt.disconnect()
            delay(CLOSE_MS) // the ESP32 waits for this before it broadcasts
            gatt.close()
        }
    }

    @Suppress("DEPRECATION")
    private fun write(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = value
            g.writeCharacteristic(c)
        }

    private companion object {
        // Also in firmware/osmo-bridge.
        val SERVICE: UUID = UUID.fromString("6f736d6f-0001-4b57-8a11-0c3a5e1b7d20")
        val WAKE: UUID = UUID.fromString("6f736d6f-0002-4b57-8a11-0c3a5e1b7d20")
        const val FIND_MS = 5_000L
        const val SEND_MS = 8_000L
        const val CLOSE_MS = 300L
    }
}
