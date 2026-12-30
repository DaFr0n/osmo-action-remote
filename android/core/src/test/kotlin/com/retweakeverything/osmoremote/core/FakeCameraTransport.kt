package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.protocol.CmdType
import com.retweakeverything.osmoremote.protocol.Command
import com.retweakeverything.osmoremote.protocol.DumlAssembler
import com.retweakeverything.osmoremote.protocol.DumlFrame
import com.retweakeverything.osmoremote.protocol.FrameAssembler
import com.retweakeverything.osmoremote.protocol.RsdkFrame
import com.retweakeverything.osmoremote.protocol.UdpPacket
import com.retweakeverything.osmoremote.protocol.hexToBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Simulates the Action 5 Pro's observed behavior at the byte level: replies
 * to the connection request, then keeps resending its own ALLOW request
 * until acked, then streams status pushes once subscribed. Notifications are
 * split into 20-byte chunks and interleaved with DUML telemetry.
 */
class FakeCameraTransport(
    private val scope: CoroutineScope,
    var allowConnection: Boolean = true,
    var confirmDelayMs: Long = 200,
) : CameraTransport {
    private val _link = MutableStateFlow<LinkState>(LinkState.Disconnected)
    override val linkState: StateFlow<LinkState> = _link
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1024)
    override val incoming: SharedFlow<ByteArray> = _incoming

    private val fromApp = FrameAssembler()
    val received = mutableListOf<RsdkFrame>()
    var acksReceived = 0
    var cameraRequestsSent = 0
    var capturing = false
    var modeCode = 0x01
    var sleeping = false

    /** Exposure plus save time. While it lasts, other commands are refused with 0xE4, as on an Action 4. */
    var photoMs = 0L
    var photosTaken = 0
    var customMode = 0

    /** Custom modes Quick Switch steps through; 0 is a normal mode. */
    var quickSwitch = listOf(0)

    /** Models firmware where one press only opens the menu. */
    var pressesPerStep = 1
    private var presses = 0
    private var acked = false
    private var jobs = mutableListOf<Job>()

    private val duml = "552f046305254203000d0200fb0f00003cfeffff00000000000000004001004c000000000000200000000000019ed7".hexToBytes()

    override suspend fun connect(device: CameraDevice) {
        _link.value = LinkState.Connecting
        onAppLink = false
        acked = false
        delay(10)
        _link.value = LinkState.Connected
    }

    override suspend fun write(bytes: ByteArray) {
        check(_link.value == LinkState.Connected) { "write while not connected" }
        if (onAppLink) dumlFromApp.feed(bytes).forEach { handleDuml(it) } else fromApp.feed(bytes).forEach { handle(it) }
    }

    override suspend fun disconnect() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        _link.value = LinkState.Disconnected
    }

    /** Simulates the camera going out of range. */
    fun dropLink() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        _link.value = LinkState.Disconnected
    }

    /** DJI app protocol (DUML). [params] holds the 02/8E parameters this camera knows. */
    var appProtocol = false
    /** As on the real camera, a link answers either R SDK or the app protocol. */
    private var onAppLink = false
    var appLinksOpened = 0
    var refuseAppLinks = 0
    var needsApproval = false
    /** The user does not react, and the camera gives up. */
    var missedApprovals = 0
    val params = mutableMapOf(0x00 to 0, 0x08 to 0, 0x09 to 2, 0x0F to 7, 0x33 to 0, 0x34 to 0)
    private var sharpness = 0
    private var denoise = 0
    private var ev = 0x10
    private var auto = 1
    private var iso = 0
    private var shutter = 0x8064
    private var kelvin = 55
    var slotsForgetSharpness = false
    private data class Contents(val params: Map<Int, Int>, val sharpness: Int, val denoise: Int, val ev: Int, val auto: Int, val kelvin: Int, val mode: Int, val rest: List<Int>)
    private val slotContents = mutableMapOf<Int, Contents>()
    fun storedMode(slot: Int) = slotContents[slot]?.mode
    var evBusy = 0
    var clockWorks = true
    private var clock = byteArrayOf(0xEA.toByte(), 0x07, 1, 1, 0, 0, 0)
    val refusedCommands = mutableSetOf<Int>()
    val dumlReceived = mutableListOf<DumlFrame>()
    val savedSlots = mutableSetOf<Int>()
    private val dumlFromApp = DumlAssembler()
    private var resolution = 16
    private var fps = 3
    private var interval = 0
    private var duration = 0

    override suspend fun connectAppProtocol(device: CameraDevice) {
        check(_link.value == LinkState.Disconnected) { "the previous link is still open" }
        if (refuseAppLinks-- > 0) throw TransportException("refused")
        connect(device)
        onAppLink = true
        appLinksOpened++
    }

    private fun handleDuml(f: DumlFrame) {
        // Observed on an Action 4: Bluetooth answers pairing, Wi-Fi details and 02/8E, refuses the clock, ignores the rest.
        if (!appProtocol || sleeping) return
        when {
            f.cmdSet == 0x07 || (f.cmdSet == 0x02 && f.cmdId == 0x8E) -> answerDuml(f) { emitChunked(it) }
            f.cmdSet == 0x00 && f.cmdId == 0x6A -> emitChunked(f.reply(byteArrayOf(0xE0.toByte())).encode())
        }
    }

    /** The camera's Wi-Fi. [staleSessions] handshakes are answered from an older session's sequence space. */
    val wifi = FakeWifi()

    inner class FakeWifi : CameraNetwork {
        var joins = 0
        var staleSessions = 0

        override suspend fun <T> join(ssid: String, password: String, block: suspend (NetworkSockets) -> T): T {
            if (ssid != "OsmoAction4-TEST" || password != "secret12") throw TransportException("wrong Wi-Fi details")
            joins++
            return block(object : NetworkSockets {
                override suspend fun sendTcp(port: Int, bytes: ByteArray) = Unit
                override suspend fun openUdp(port: Int): DatagramLink = FakeUdp()
            })
        }

        inner class FakeUdp : DatagramLink {
            private val out = Channel<ByteArray>(Channel.UNLIMITED)
            private var session = 0
            private var registered = false
            private var lastSeq = 0

            override suspend fun send(bytes: ByteArray) {
                session = UdpPacket.u16(bytes, 2)
                check(UdpPacket.belongsTo(bytes, session)) { "bad packet header" }
                when (bytes[6].toInt()) {
                    UdpPacket.HANDSHAKE -> {
                        out.trySend(UdpPacket.build(UdpPacket.HANDSHAKE, byteArrayOf(0), session, 0))
                        val base = UdpPacket.u16(bytes, 8)
                        val channel = if (staleSessions-- > 0) base xor 0x0100 else base
                        lastSeq = channel
                        out.trySend(UdpPacket.build(UdpPacket.STATUS, ByteArray(26).also { it[0] = channel.toByte(); it[1] = (channel shr 8).toByte() }, session, 0))
                    }
                    UdpPacket.COMMAND -> {
                        check(UdpPacket.u16(bytes, 10) == (lastSeq + 8 and 0xFFFF)) { "sequence out of step" }
                        lastSeq = UdpPacket.u16(bytes, 10)
                        for (f in DumlAssembler().feed(bytes)) {
                            if (f.cmdSet == 0x00 && f.cmdId == 0x88) {
                                registered = true
                                out.trySend(UdpPacket.build(0x01, ByteArray(12) + DumlFrame(0x28, 0x02, 1, 0, 0x00, 0x99, expo()).encode(), session, 0))
                                out.trySend(UdpPacket.build(0x01, ByteArray(12) + imageEffect(), session, 0))
                            }
                            if (!registered || f.isResponse) continue
                            out.trySend(UdpPacket.build(0x01, ByteArray(12) + f.reply(ByteArray(0)).encode(), session, 0)) // delivery only
                            answerDuml(f) { out.trySend(UdpPacket.build(0x01, ByteArray(12) + it, session, 0)) }
                        }
                    }
                }
            }

            /** Polls: a timed-out channel receive can swallow a packet arriving at that instant, which a socket never does. */
            override suspend fun receive(timeoutMs: Int): ByteArray? {
                repeat(timeoutMs / 10) {
                    out.tryReceive().getOrNull()?.let { return it }
                    delay(10)
                }
                return null
            }
            override fun close() { out.close() }
        }
    }

    private fun expo() = named("cam_expo_param", byteArrayOf(0, 0, shutter.toByte(), (shutter shr 8).toByte(), 0, iso.toByte(), ev.toByte(), auto.toByte()))
    private fun imageEffect() = pushed("cam_image_effect", ByteArray(16).also { it[4] = 6; it[5] = kelvin.toByte(); it[9] = 6; it[10] = kelvin.toByte() })
    private fun slotList() = pushed("cam_custom_mode_params", ("00010${customMode}01" + (1..5).joinToString("") { if (it in savedSlots) "01030${it}0${slotContents.getValue(it).mode}010209" else "01030${it}ff00" }).hexToBytes())
    private fun pushed(name: String, value: ByteArray) = DumlFrame(0x28, 0x02, 1, 0, 0x00, 0x99, named(name, value)).encode()

    private fun named(name: String, value: ByteArray): ByteArray {
        val head = ByteArray(15).also { it[0] = 2; it[1] = 6; it[13] = name.length.toByte() }
        return head + name.toByteArray() + ByteArray(8).also { it[6] = value.size.toByte() } + value
    }

    /** The unproven fear: a change made while a slot is in use ends up in that slot. */
    var changesReachTheSlotInUse = false
    var modeOverWifi = true
    var modeBusy = 0
    var loadBusy = 0
    /** As on an Action 4, a shutter speed that is already set is refused. */
    var refusesSameShutter = false
    enum class Overwrite { WORKS, REFUSED, IGNORED }
    var overwrite = Overwrite.WORKS
    /** Slots in the camera's Quick Switch list. */
    val ticked = mutableSetOf<Int>()

    private fun answerDuml(f: DumlFrame, emit: (ByteArray) -> Unit) {
        val isSetting = f.cmdSet == 0x02 && f.cmdId != 0xE1 && !(f.cmdId == 0x8E && f.payload[2].toInt() == 0x2F)
        answerDumlNow(f, emit)
        if (changesReachTheSlotInUse && isSetting && customMode in savedSlots) {
            slotContents[customMode] = Contents(params.toMap(), sharpness, denoise, ev, auto, kelvin, modeCode, listOf(resolution, fps, interval, duration, iso, shutter))
        }
    }

    private fun answerDumlNow(f: DumlFrame, emit: (ByteArray) -> Unit) {
        dumlReceived += f
        if (f.isResponse) return
        fun answer(vararg v: Int) = emit(f.reply(ByteArray(v.size) { v[it].toByte() }).encode())
        fun text(s: String) = emit(f.reply(byteArrayOf(0, s.length.toByte()) + s.toByteArray()).encode())
        val b = f.payload.map { it.toInt() and 0xFF }
        when {
            f.cmdSet == 0x07 && f.cmdId == 0x45 -> {
                answer(0, if (needsApproval) 2 else 1)
                if (needsApproval) jobs += scope.launch {
                    delay(1_000)
                    emitChunked(DumlFrame(0x07, 0x02, 9, DumlFrame.FLAG_REQUEST, 0x07, 0x46, byteArrayOf(if (missedApprovals-- > 0) 2 else 1)).encode())
                }
            }
            f.cmdSet == 0x07 && f.cmdId == 0x07 -> text("OsmoAction4-TEST")
            f.cmdSet == 0x07 && f.cmdId == 0x0E -> text("secret12")
            f.cmdSet == 0x00 && f.cmdId == 0x6A -> answer(0xE0) // seen on an Action 4
            f.cmdSet == 0x00 && f.cmdId == 0x99 -> { answer(0); if ("custom_mode_params" in String(f.payload, Charsets.US_ASCII)) emit(slotList()) }
            f.cmdSet == 0x00 && f.cmdId == 0x4A -> { if (clockWorks) clock = f.payload.copyOf(7); answer(0) }
            f.cmdSet != 0x02 -> answer(0)
            f.cmdId in refusedCommands -> answer(0xE0)
            f.cmdId == 0x42 -> answer(0xE1) // already Normal, seen on an Action 4
            f.cmdId == 0x2E && evBusy-- > 0 -> answer(0xE1)
            // Seen on an Action 4: Image adjustment on Default only takes 0.
            (f.cmdId == 0x38 || f.cmdId == 0x44) && b[0] != 0 && params[0x33] != 1 -> answer(0xE3)
            f.cmdId == 0x38 -> { sharpness = b[0]; answer(0) }
            f.cmdId == 0x44 -> { denoise = b[0]; answer(0) }
            f.cmdId == 0x39 -> answer(0, sharpness)
            f.cmdId == 0x45 -> answer(0, denoise)
            f.cmdId == 0x54 -> answer(0) // accepted without effect, as on an Action 4
            f.cmdId == 0x28 && refusesSameShutter && shutter == (b[1] or (b[2] shl 8)) -> answer(0xE1)
            f.cmdId == 0xE1 && modeBusy-- > 0 -> answer(0xE1) // seen on an Action 4
            f.cmdId == 0xE1 -> if (modeOverWifi) { modeCode = b[0]; customMode = 0; answer(0) } else answer(0xE0)
            f.cmdId == 0x55 -> emit(f.reply(byteArrayOf(0) + clock + byteArrayOf(0, 0)).encode())
            f.cmdId == 0x8E -> {
                val pid = b[2] or (b[3] shl 8)
                val known = params[pid]
                when {
                    b[0] == 1 && pid == 0x2F && b[6] == 3 && loadBusy-- > 0 -> answer(0xE1) // seen on an Action 4
                    b[0] == 1 && pid == 0x2F -> {
                        if (b[6] == 0 && b[5] in savedSlots) return answer(0xE4) // seen on an Action 4
                        if (b[6] == 1) { // a guess: the camera's own menu overwrites and adds to Quick Switch
                            if (overwrite == Overwrite.REFUSED || b[5] !in savedSlots) return answer(0xE3)
                            if (overwrite == Overwrite.IGNORED) return answer(0)
                            slotContents[b[5]] = Contents(params.toMap(), if (slotsForgetSharpness) 0 else sharpness, denoise, ev, auto, kelvin, modeCode, listOf(resolution, fps, interval, duration, iso, shutter))
                            customMode = b[5]
                            ticked += b[5]
                            emit(slotList())
                        }
                        if (b[6] == 2) { savedSlots -= b[5]; slotContents -= b[5]; ticked -= b[5] }
                        if (b[6] == 0) {
                            slotContents[b[5]] = Contents(params.toMap(), if (slotsForgetSharpness) 0 else sharpness, denoise, ev, auto, kelvin, modeCode, listOf(resolution, fps, interval, duration, iso, shutter))
                            customMode = b[5] // the new slot is in use from here on
                            savedSlots += b[5]
                            emit(slotList())
                        }
                        if (b[6] == 3) { if (b[5] !in savedSlots) return answer(0xDF); customMode = b[5]
                            slotContents.getValue(b[5]).let { params.putAll(it.params); sharpness = it.sharpness; denoise = it.denoise; ev = it.ev; auto = it.auto; kelvin = it.kelvin; modeCode = it.mode; resolution = it.rest[0]; fps = it.rest[1]; interval = it.rest[2]; duration = it.rest[3]; iso = it.rest[4]; shutter = it.rest[5] }
                            emit(slotList())
                            emit(DumlFrame(0x28, 0x02, 1, 0, 0x00, 0x99, expo()).encode())
                            emit(pushed("cam_video_param_v2", byteArrayOf(resolution.toByte(), fps.toByte())))
                            emit(pushed("cam_lapse_param", byteArrayOf(0, interval.toByte(), (interval shr 8).toByte(), 0, 0, duration.toByte(), (duration shr 8).toByte(), 0, 0)))
                            emit(imageEffect())
                        }
                        answer(0)
                    }
                    known == null -> answer(0xE3)
                    b[0] == 0 -> answer(0, 0, 1, b[2], b[3], 1, known)
                    else -> { params[pid] = b[5]; answer(0) }
                }
            }
            else -> {
                if (f.cmdId == 0x2E) ev = b[0]
                if (f.cmdId == 0x2A) iso = b[0]
                if (f.cmdId == 0x28) shutter = b[1] or (b[2] shl 8)
                if (f.cmdId == 0x1E) auto = b[0]
                if (f.cmdId == 0x2C) kelvin = b[1]
                if (f.cmdId == 0x18) { resolution = b[0]; fps = b[1] }
                if (f.cmdId == 0x6C) { interval = b[3] or (b[4] shl 8); duration = b[5] or (b[6] shl 8) }
                answer(0)
            }
        }
    }

    private fun handle(f: RsdkFrame) {
        received += f
        when {
            f.command == Command.CONNECTION && f.isResponse -> { acksReceived++; acked = true }
            f.command == Command.CONNECTION -> {
                reply(f, "44ff00000000000000")
                jobs += scope.launch {
                    delay(confirmDelayMs)
                    val result = if (allowConnection) "00" else "01"
                    val req = "44ff000000000000000000000000000000000000000000000000" + "02" + result + "000000000000"
                    var seq = 7000
                    while (isActive && !acked) {
                        cameraRequestsSent++
                        notify(RsdkFrame(0x00, 0x19, seq++, CmdType.RESPONSE_REQUIRED, payload = req.hexToBytes()))
                        delay(50)
                    }
                }
            }
            f.command == Command.STATUS_SUBSCRIBE -> {
                reply(f, "0000000000")
                jobs += scope.launch {
                    while (isActive) {
                        notify(statusFrame())
                        emitChunked(duml)
                        delay(500)
                    }
                }
            }
            f.command == Command.RECORD_CONTROL -> {
                if (photoMs > 0 && modeCode == 0x05) return onShutter(f)
                val start = f.payload[4].toInt() == 0
                capturing = start
                reply(f, "00")
                notify(statusFrame())
            }
            f.command == Command.MODE_SWITCH -> {
                if (capturing && modeCode == 0x05) return reply(f, "e4")
                modeCode = f.payload[4].toInt() and 0xFF
                customMode = 0
                reply(f, "00")
                notify(statusFrame())
            }
            f.command == Command.POWER_MODE -> {
                sleeping = f.payload[0].toInt() == 3
                reply(f, "00")
                notify(statusFrame())
            }
            f.command == Command.KEY_REPORT -> {
                reply(f, "00")
                if (!capturing && ++presses % pressesPerStep == 0) {
                    customMode = quickSwitch[(quickSwitch.indexOf(customMode) + 1) % quickSwitch.size]
                    notify(statusFrame())
                }
            }
            else -> reply(f, "00")
        }
    }

    private fun onShutter(f: RsdkFrame) {
        if (capturing) return reply(f, "e4")
        reply(f, "00")
        jobs += scope.launch {
            delay(100)
            capturing = true
            notify(statusFrame())
            delay(photoMs)
            capturing = false
            photosTaken++
            notify(statusFrame())
        }
    }

    /** What the camera does when it hears the wake advertisement. */
    fun hearWakeAdvert() {
        sleeping = false
        notify(statusFrame())
    }

    private fun reply(to: RsdkFrame, payloadHex: String) =
        notify(RsdkFrame(to.cmdSet, to.cmdId, to.seq, CmdType.FRAME_RESPONSE, payload = payloadHex.hexToBytes()))

    private fun statusFrame(): RsdkFrame {
        val p = ByteArray(38)
        p[0] = modeCode.toByte()
        p[1] = (if (capturing) 0x03 else 0x01).toByte()
        p[2] = resolution.toByte(); p[3] = fps.toByte(); p[4] = (params[0x08] ?: 0).toByte()
        p[11] = interval.toByte(); p[12] = (interval shr 8).toByte()
        p[13] = duration.toByte(); p[14] = (duration shr 8).toByte()
        p[27] = customMode.toByte()
        p[28] = (if (sleeping) 3 else 0).toByte()
        p[37] = 63
        return RsdkFrame(0x1D, 0x02, 0, CmdType.RESPONSE_NONE, payload = p)
    }

    private fun notify(frame: RsdkFrame) = emitChunked(frame.encode())

    private fun emitChunked(bytes: ByteArray) {
        bytes.toList().chunked(20).forEach { check(_incoming.tryEmit(it.toByteArray())) }
    }
}

class InMemoryPairingStore : PairingStore {
    val paired = mutableSetOf<String>()
    var last: CameraDevice? = null
    override fun isPaired(address: String) = address in paired
    override fun markPaired(device: CameraDevice) { paired += device.address; last = device }
    override fun forget(address: String) { paired -= address }
    override fun lastDevice() = last
}

/** A route over one fake camera; [wakes] decides whether the advertisement reaches it. */
class FakeRoute(
    private val transport: () -> CameraTransport,
    var wakes: (CameraDevice) -> Unit = {},
    override val id: String = "fake",
    override val network: CameraNetwork? = null,
) : CameraRoute {
    var wakeCalls = 0
    override val scanner: CameraScanner = object : CameraScanner {
        override fun scan() = kotlinx.coroutines.flow.emptyFlow<List<DiscoveredCamera>>()
    }
    var wakeAttempts = 1
    override val waker: CameraWaker = object : CameraWaker {
        override val attempts get() = wakeAttempts
        override suspend fun wake(device: CameraDevice) { wakeCalls++; wakes(device) }
    }
    override fun newTransport(): CameraTransport = transport()
    var helperRoute: CameraRoute? = null
    var releases = 0
    override suspend fun helper(): CameraRoute? = helperRoute
    override suspend fun release() { releases++ }
}
