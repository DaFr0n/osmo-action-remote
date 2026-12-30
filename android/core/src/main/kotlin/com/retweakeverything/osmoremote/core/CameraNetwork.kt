package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.protocol.DumlRequest

/** Something that carries settings requests to the camera and brings back the reply payload. */
interface SettingsChannel {
    /** Null when the camera stays silent. */
    suspend fun request(r: DumlRequest, attempts: Int = 2, timeoutMs: Long = 1_500): ByteArray?

    /** The last value the camera reported by itself under [name], such as `cam_image_effect`. */
    fun reported(name: String): ByteArray? = null
}

/** The camera's own Wi-Fi network. The app module implements it with Android's APIs. */
interface CameraNetwork {
    /** Joins, runs [block], and leaves again whatever happens. Throws [TransportException] when it cannot join. */
    suspend fun <T> join(ssid: String, password: String, block: suspend (NetworkSockets) -> T): T
}

/** Sockets to the camera over its own network, whatever else the phone is connected to. */
interface NetworkSockets {
    suspend fun sendTcp(port: Int, bytes: ByteArray)
    suspend fun openUdp(port: Int): DatagramLink
}

interface DatagramLink {
    suspend fun send(bytes: ByteArray)

    /** One packet, or null after [timeoutMs]. */
    suspend fun receive(timeoutMs: Int): ByteArray?
    fun close()
}
