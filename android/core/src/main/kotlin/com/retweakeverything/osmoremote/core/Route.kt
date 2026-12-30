package com.retweakeverything.osmoremote.core

/** Sends DJI's wake advertisement for [device]. Returns once it has been broadcast. */
interface CameraWaker {
    /** How often a camera that does not react is worth calling. */
    val attempts: Int get() = 1

    suspend fun wake(device: CameraDevice)
}

/**
 * One way of reaching the camera. Every route speaks the same R SDK bytes and
 * sends the same wake payload; only the radio doing it differs (the phone's
 * Bluetooth, or an ESP32 relay on USB). The rest of the app never asks which
 * route is active.
 */
interface CameraRoute {
    /** Stable id. */
    val id: String

    /** Which Bluetooth identity the camera sees; pairings are kept per identity. */
    val pairingId: String get() = id
    val scanner: CameraScanner
    val waker: CameraWaker

    /** The camera's Wi-Fi, for settings it does not accept over Bluetooth. Null when this route has none. */
    val network: CameraNetwork? get() = null
    fun newTransport(): CameraTransport

    /**
     * Another radio nearby that can wake the camera when this route cannot, or
     * null. An Action 4 linked to the phone when it went to sleep ignores an
     * ESP32's wake broadcast, so the helper has to be the one that puts it to sleep.
     */
    suspend fun helper(): CameraRoute? = null

    /** Lets go of the relay hardware, if any, without touching its link to the camera. */
    suspend fun release() = Unit
}

/**
 * Keeps pairings separate per route: the camera sees the phone and the ESP32
 * as different remotes, so pairing one says nothing about the other.
 */
class RoutePairingStore(
    private val inner: PairingStore,
    private val route: () -> CameraRoute,
) : PairingStore {
    private fun key(address: String) = "${route().pairingId}|$address"

    override fun isPaired(address: String): Boolean = inner.isPaired(key(address))
    override fun markPaired(device: CameraDevice) = inner.markPaired(device.copy(address = key(device.address)))
    override fun forget(address: String) = inner.forget(key(address))

    override fun lastDevice(): CameraDevice? {
        val d = inner.lastDevice() ?: return null
        val prefix = "${route().pairingId}|"
        return if (d.address.startsWith(prefix)) d.copy(address = d.address.removePrefix(prefix)) else null
    }
}
