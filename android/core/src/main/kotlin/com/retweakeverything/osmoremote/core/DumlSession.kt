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
 * A DJI Mimo style session on the link the R SDK session already uses. It has
 * its own pairing, so the camera asks for approval once more the first time.
 */
class DumlSession(
    private val transport: CameraTransport,
    private val write: suspend (ByteArray) -> Unit,
    private val scope: CoroutineScope,
    private val identity: String,
    private val logger: Logger = Logger.NONE,
) {
    private val assembler = DumlAssembler()
    private val seq = AtomicInteger(0x100)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<ByteArray>>()
    private val pairLock = Mutex()
    private var approved = CompletableDeferred<Boolean>()
    private var paired = false

    init {
        // UNDISPATCHED so replies to the first write cannot be missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.incoming.collect { chunk -> assembler.feed(chunk).forEach { onFrame(it) } }
        }
    }

    /** Sends [r] and returns the reply payload, or null when the camera stays silent. */
    suspend fun request(r: DumlRequest, attempts: Int = 2, timeoutMs: Long = 1_500): ByteArray? {
        repeat(attempts) {
            val id = seq.incrementAndGet() and 0xFFFF
            val waiter = CompletableDeferred<ByteArray>()
            pending[id] = waiter
            try {
                logger.log("duml tx %02x/%02x %s".format(r.cmdSet, r.cmdId, if (r.cmdSet == 0x07) "(pairing)" else r.payload.toHex()))
                write(DumlFrame(DumlCommands.APP, r.receiver, id, DumlFrame.FLAG_REQUEST, r.cmdSet, r.cmdId, r.payload).encode())
                val reply = withTimeoutOrNull(timeoutMs) { waiter.await() }
                logger.log("duml rx %02x/%02x %s".format(r.cmdSet, r.cmdId, reply?.toHex() ?: "no reply"))
                if (reply != null) return reply
            } finally {
                pending.remove(id)
            }
        }
        return null
    }

    /**
     * Pairs if this link has not done so yet. [onApprovalNeeded] fires when the
     * user has to accept on the camera; null means do not wait for that.
     */
    suspend fun ensurePaired(onApprovalNeeded: (() -> Unit)?) = pairLock.withLock {
        if (paired) return@withLock
        approved = CompletableDeferred()
        request(DumlCommands.openSession(), attempts = 1)
        var reply = request(DumlCommands.pair(identity))
        if (reply == null) {
            // Some cameras only listen after this extra write.
            transport.armAppProtocol()
            reply = request(DumlCommands.pair(identity))
        }
        if (reply == null) throw CommandException("the camera does not answer settings commands over Bluetooth")
        when (val code = reply.getOrNull(1)?.toInt() ?: -1) {
            1 -> Unit
            2 -> {
                if (onApprovalNeeded == null) throw CommandException("settings access is not approved yet")
                onApprovalNeeded()
                if (withTimeoutOrNull(APPROVAL_MS) { approved.await() } != true) {
                    throw CommandException("settings access was not approved on the camera")
                }
            }
            else -> throw CommandException("the camera refused settings access (code $code)")
        }
        paired = true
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

    private fun onFrame(f: DumlFrame) {
        if (f.isResponse) {
            pending[f.seq]?.complete(f.payload)
        } else if (f.isRequest && f.receiver == DumlCommands.APP) {
            if (f.cmdSet == 0x07 && f.cmdId == 0x46) approved.complete(f.payload.firstOrNull()?.toInt() != 0)
            scope.launch { runCatching { write(f.reply(if (f.cmdSet == 0x00 && f.cmdId == 0x81) DEVICE_INFO else f.payload).encode()) } }
        }
    }

    private companion object {
        const val APPROVAL_MS = 60_000L
        const val KEEPALIVE_MS = 1_000L

        /** How an app identifies itself when the camera asks. */
        val DEVICE_INFO: ByteArray = byteArrayOf(0, 0x41, 0x50, 0x50) + ByteArray(37) + byteArrayOf(2) + ByteArray(8) + byteArrayOf(2, 8) + ByteArray(10)
    }
}
