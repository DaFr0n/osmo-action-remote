package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.protocol.DumlAssembler
import com.retweakeverything.osmoremote.protocol.DumlCommands
import com.retweakeverything.osmoremote.protocol.DumlFrame
import com.retweakeverything.osmoremote.protocol.DumlRequest
import com.retweakeverything.osmoremote.protocol.toHex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A DJI Mimo style session. It needs a link of its own, opened with
 * [CameraTransport.connectAppProtocol]: a camera that has been addressed over R
 * SDK ignores these commands. It also has its own pairing, so the camera asks
 * for approval once more the first time.
 */
class DumlSession(
    private val transport: CameraTransport,
    private val scope: CoroutineScope,
    private val identity: String,
    private val logger: Logger = Logger.NONE,
) : SettingsChannel {
    private val assembler = DumlAssembler()
    private val seq = AtomicInteger(0x100)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<ByteArray>>()
    private val writeLock = Mutex()
    private val approved = CompletableDeferred<Boolean>()
    private val heard = mutableSetOf<Int>()

    init {
        // UNDISPATCHED so replies to the first write cannot be missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.incoming.collect { chunk -> assembler.feed(chunk).forEach { onFrame(it) } }
        }
    }

    /** Sends [r] and returns the reply payload, or null when the camera stays silent. */
    override suspend fun request(r: DumlRequest, attempts: Int, timeoutMs: Long): ByteArray? {
        repeat(attempts) {
            val id = seq.incrementAndGet() and 0xFFFF
            val waiter = CompletableDeferred<ByteArray>()
            pending[id] = waiter
            try {
                logger.log("duml tx %02x/%02x %s".format(r.cmdSet, r.cmdId, if (r.cmdSet == 0x07) "(private)" else r.payload.toHex()))
                write(DumlFrame(DumlCommands.APP, r.receiver, id, DumlFrame.FLAG_REQUEST, r.cmdSet, r.cmdId, r.payload).encode())
                val reply = withTimeoutOrNull(timeoutMs) { waiter.await() }
                logger.log("duml rx %02x/%02x %s".format(r.cmdSet, r.cmdId, when {
                    reply == null -> "no reply"
                    r.cmdSet == 0x07 && r.cmdId != 0x45 -> "(private, ${reply.size} bytes)" // Wi-Fi name and password
                    else -> reply.toHex()
                }))
                if (reply != null) return reply
            } finally {
                pending.remove(id)
            }
        }
        return null
    }

    /**
     * Must complete before any other request. [onApprovalNeeded] fires when the
     * user has to accept on the camera.
     */
    suspend fun pair(onApprovalNeeded: () -> Unit) {
        request(DumlCommands.openSession(), attempts = 1, timeoutMs = 300) // an Action 4 never answers this
        val reply = request(DumlCommands.pair(identity), attempts = 3, timeoutMs = 4_000)
            ?: throw CommandException("the camera does not answer on the settings link")
        when (val code = reply.getOrNull(1)?.toInt() ?: -1) {
            1 -> Unit
            2 -> {
                onApprovalNeeded()
                if (withTimeoutOrNull(APPROVAL_MS) { approved.await() } != true) throw NotApprovedException()
            }
            else -> throw CommandException("the camera refused settings access (code $code)")
        }
        scope.launch {
            while (true) {
                delay(KEEPALIVE_MS)
                runCatching {
                    val k = DumlCommands.keepAlive()
                    write(DumlFrame(DumlCommands.APP, k.receiver, seq.incrementAndGet() and 0xFFFF, DumlFrame.FLAG_REQUEST, k.cmdSet, k.cmdId, k.payload).encode())
                }
            }
        }
    }

    /**
     * What Mimo does to wake an Osmo Nano. A sleeping camera cannot ask the user
     * for approval, so the pairing answer does not matter here.
     */
    suspend fun wake() {
        request(DumlCommands.openSession(), attempts = 1, timeoutMs = 500)
        request(DumlCommands.pair(identity), attempts = 1, timeoutMs = 2_000)
        repeat(WAKE_TRIES) {
            request(DumlCommands.keepAlive(), attempts = 1, timeoutMs = 300)
            request(DumlCommands.wake(), attempts = 1, timeoutMs = 1_200)
        }
    }

    private suspend fun write(bytes: ByteArray) = writeLock.withLock { transport.write(bytes) }

    private fun onFrame(f: DumlFrame) {
        // One line per kind of message: enough to tell a silent camera from a mismatched reply.
        if (heard.add((f.cmdSet shl 8) or f.cmdId)) logger.log("duml heard %02x/%02x flags=%02x len=%d".format(f.cmdSet, f.cmdId, f.flags, f.payload.size))
        if (f.isResponse) {
            pending[f.seq]?.complete(f.payload)
        } else if (f.isRequest && f.receiver == DumlCommands.APP) {
            if (f.cmdSet == 0x07 && f.cmdId == 0x46) {
                // 1 is accepted. The camera also sends this when its request times out after 20 seconds.
                val answer = f.payload.firstOrNull()?.toInt()
                logger.log("approval on the camera: $answer")
                approved.complete(answer == 1)
            }
            scope.launch { runCatching { write(f.reply(if (f.cmdSet == 0x00 && f.cmdId == 0x81) DEVICE_INFO else f.payload).encode()) } }
        }
    }

    private companion object {
        const val WAKE_TRIES = 3
        const val APPROVAL_MS = 60_000L
        const val KEEPALIVE_MS = 1_000L

        /** How an app identifies itself when the camera asks. */
        val DEVICE_INFO: ByteArray = DumlCommands.appInfo().payload
    }
}
