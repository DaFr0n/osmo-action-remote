package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.protocol.DumlAssembler
import com.retweakeverything.osmoremote.protocol.DumlCommands
import com.retweakeverything.osmoremote.protocol.DumlFrame
import com.retweakeverything.osmoremote.protocol.DumlRequest
import com.retweakeverything.osmoremote.protocol.UdpPacket
import com.retweakeverything.osmoremote.protocol.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * DJI Mimo's settings session over the camera's Wi-Fi: DUML frames inside a
 * sequenced UDP protocol. The behaviour, including the re-handshake when the
 * camera still holds an older session, follows Osmosis (MIT), which runs it
 * against an Action 4.
 */
class Datalink(
    private val sockets: NetworkSockets,
    private val scope: CoroutineScope,
    private val identity: String,
    private val logger: Logger = Logger.NONE,
    private val random: Random = Random.Default,
) : SettingsChannel {
    private lateinit var link: DatagramLink
    private var sessionId = 0
    private var baseSeq = 0

    /** The camera's sequence channel. It repeats our base unless it is stuck in an older session. */
    private var channel = 0
    private var packetSeq = 0
    private var commandCount = 0
    private var frameSeq = 0xA000
    private var videoCursor = 0
    private var downloadCursor = 0
    private val sendLock = Mutex()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<ByteArray>>()
    private val jobs = mutableListOf<Job>()
    private val values = ConcurrentHashMap<String, ByteArray>()
    private val heard = mutableSetOf<Int>()

    suspend fun open() {
        // The camera expects this knock before it answers on UDP. It does not always listen, so failure is fine.
        try {
            val p = DumlCommands.pair(identity)
            sockets.sendTcp(TCP_PORT, DumlFrame(DumlCommands.APP, p.receiver, 0x8092, DumlFrame.FLAG_REQUEST, p.cmdSet, p.cmdId, p.payload).encode())
        } catch (e: TransportException) {
            logger.log("wifi: knock failed (${e.message})")
        }
        var stale = 0
        while (true) {
            link = sockets.openUdp(UDP_PORT)
            sessionId = random.nextInt(0x1000, 0xFFFE)
            baseSeq = random.nextInt(0x1000, 0xF000) and 0xFFF8
            channel = baseSeq
            packetSeq = 0
            if (!handshake()) { link.close(); throw CommandException("the camera did not answer on its Wi-Fi") }
            learnChannel()
            if (channel == baseSeq) break
            link.close()
            if (stale == STALE_DELAYS_MS.size) throw CommandException("the camera is still busy with an earlier Wi-Fi session; switch it off and on")
            logger.log("wifi: camera holds an older session, trying again")
            delay(STALE_DELAYS_MS[stale++])
        }
        packetSeq = (channel + 8) and 0xFFFF
        logger.log("wifi: session open")
        jobs += scope.launch { while (true) link.receive(RECEIVE_MS)?.let { onPacket(it) } }
        jobs += scope.launch { while (true) { acknowledge(); delay(ACK_EVERY_MS) } }

        // Without this registration the camera treats commands as coming from nobody.
        val info = DumlCommands.appInfo()
        send(DumlFrame(DumlCommands.APP, info.receiver, nextFrameSeq(), 0x80, info.cmdSet, info.cmdId, info.payload))
        delay(400)
        request(DumlCommands.appPresence(), attempts = 1, timeoutMs = 800)
        jobs += scope.launch {
            while (true) {
                delay(1_000)
                val p = DumlCommands.appPresence()
                send(DumlFrame(DumlCommands.APP, p.receiver, nextFrameSeq(), DumlFrame.FLAG_REQUEST, p.cmdSet, p.cmdId, p.payload))
            }
        }
    }

    fun close() {
        jobs.forEach { it.cancel() }
        if (::link.isInitialized) link.close()
    }

    private suspend fun handshake(): Boolean {
        repeat(HANDSHAKE_TRIES) {
            sendPacket(UdpPacket.HANDSHAKE, UdpPacket.handshake(baseSeq))
            val answered = withTimeoutOrNull(HANDSHAKE_WAIT_MS) {
                while (true) {
                    val p = link.receive(RECEIVE_MS) ?: continue
                    if (p.size >= 8 && p[6].toInt() == UdpPacket.HANDSHAKE) { readCursors(p); break }
                }
            } != null
            if (answered) return true
        }
        return false
    }

    /** The camera's first status packet says which sequence space it counts in. */
    private suspend fun learnChannel() {
        withTimeoutOrNull(CHANNEL_WAIT_MS) {
            while (true) {
                val p = link.receive(RECEIVE_MS)
                if (p != null && UdpPacket.belongsTo(p, sessionId)) {
                    readCursors(p)
                    if (UdpPacket.isStatus(p)) break
                }
                acknowledge()
            }
        }
    }

    private fun readCursors(p: ByteArray) {
        if (p.size >= 10) UdpPacket.u16(p, 8).takeIf { it != 0 }?.let { channel = it }
        if (UdpPacket.isStatus(p)) {
            videoCursor = UdpPacket.u16(p, 10)
            downloadCursor = UdpPacket.u16(p, 18)
        }
    }

    private fun onPacket(p: ByteArray) {
        if (!UdpPacket.belongsTo(p, sessionId)) return
        readCursors(p)
        for (f in DumlAssembler().feed(p)) {
            if (heard.add((f.cmdSet shl 8) or f.cmdId)) logger.log("wifi heard %02x/%02x flags=%02x len=%d".format(f.cmdSet, f.cmdId, f.flags, f.payload.size))
            if (!f.isResponse && f.cmdSet == 0x00 && f.cmdId == 0x99) DumlCommands.namedValue(f.payload)?.let { (name, value) ->
                if (!values[name].contentEquals(value)) logger.log("wifi value $name ${value.toHex().take(800)}")
                values[name] = value
            }
            // An empty reply only confirms delivery; the real one follows.
            if (f.isResponse && f.payload.isNotEmpty()) pending[f.seq]?.complete(f.payload)
        }
    }

    override fun reported(name: String): ByteArray? = values[name]

    override suspend fun request(r: DumlRequest, attempts: Int, timeoutMs: Long): ByteArray? {
        repeat(attempts) {
            val id = nextFrameSeq()
            val waiter = CompletableDeferred<ByteArray>()
            pending[id] = waiter
            try {
                logger.log("wifi tx %02x/%02x %s".format(r.cmdSet, r.cmdId, r.payload.toHex()))
                send(DumlFrame(DumlCommands.APP, r.receiver, id, DumlFrame.FLAG_REQUEST, r.cmdSet, r.cmdId, r.payload))
                val reply = withTimeoutOrNull(timeoutMs) { waiter.await() }
                logger.log("wifi rx %02x/%02x %s".format(r.cmdSet, r.cmdId, reply?.toHex() ?: "no reply"))
                if (reply != null) return reply
            } finally {
                pending.remove(id)
            }
        }
        return null
    }

    @Synchronized private fun nextFrameSeq(): Int { frameSeq = (frameSeq + 1) and 0xFFFF; return frameSeq }

    private suspend fun send(f: DumlFrame) = sendLock.withLock {
        commandCount++
        put(UdpPacket.COMMAND, UdpPacket.routing(packetSeq, commandCount) + f.encode(), packetSeq)
        packetSeq = (packetSeq + 8) and 0xFFFF
    }

    private suspend fun sendPacket(type: Int, payload: ByteArray) = sendLock.withLock {
        put(type, payload, packetSeq)
        packetSeq = (packetSeq + 8) and 0xFFFF
    }

    /** The camera stops sending what it does not see acknowledged. */
    private suspend fun acknowledge() = sendLock.withLock {
        put(UdpPacket.ACK, UdpPacket.acknowledgement(videoCursor, downloadCursor, baseSeq), 0)
    }

    private suspend fun put(type: Int, payload: ByteArray, seq: Int) {
        try {
            link.send(UdpPacket.build(type, payload, sessionId, seq))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A lost packet and a failed send look the same to the caller: no reply.
            logger.log("wifi: send failed (${e.message})")
        }
    }

    private companion object {
        const val UDP_PORT = 9004
        const val TCP_PORT = 7001
        const val HANDSHAKE_TRIES = 20
        const val HANDSHAKE_WAIT_MS = 350L
        const val CHANNEL_WAIT_MS = 2_000L
        const val RECEIVE_MS = 200
        const val ACK_EVERY_MS = 200L
        val STALE_DELAYS_MS = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)
    }
}
