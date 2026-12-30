package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.core.preset.Preset
import com.retweakeverything.osmoremote.core.preset.PresetApplier
import com.retweakeverything.osmoremote.core.preset.SettingResult
import com.retweakeverything.osmoremote.protocol.toHex
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CameraStatus
import com.retweakeverything.osmoremote.protocol.CaptureState
import com.retweakeverything.osmoremote.protocol.Commands
import com.retweakeverything.osmoremote.protocol.DumlCommands
import com.retweakeverything.osmoremote.protocol.DumlRequest
import com.retweakeverything.osmoremote.protocol.KeyCode
import com.retweakeverything.osmoremote.protocol.RsdkFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

sealed interface ConnectionState {
    val device: CameraDevice?

    data object Idle : ConnectionState { override val device: CameraDevice? = null }
    data class Connecting(override val device: CameraDevice) : ConnectionState
    data class AwaitingConfirmation(override val device: CameraDevice, val code: Int) : ConnectionState
    data class Ready(override val device: CameraDevice, val model: CameraModel) : ConnectionState
    data class Reconnecting(override val device: CameraDevice, val attempt: Int, val reason: String) : ConnectionState
    data class Failed(override val device: CameraDevice?, val reason: String) : ConnectionState
}

/** A time to give the camera. [epochSeconds] is read at the moment of sending. */
class CameraClock(val utcOffsetMinutes: Int, val zoneId: String, val epochSeconds: () -> Long)

/** Prompt while the camera waits for the user to accept this app on its screen. */
const val ACCEPT_ON_CAMERA = "Accept the request on the camera's screen"

/**
 * Owns the lifetime of the connection to one camera: link + handshake, then
 * watches the link and reconnects with backoff when it drops unexpectedly.
 * Also implements [CameraActions] on top of the current session.
 */
class CameraConnectionManager(
    /** The route in use; asked for a fresh transport on every connection attempt. */
    private val route: () -> CameraRoute,
    private val pairingStore: PairingStore,
    private val scope: CoroutineScope,
    private val timeouts: SessionTimeouts = SessionTimeouts(),
    private val reconnectDelaysMs: List<Long> = listOf(1_000, 2_000, 5_000, 10_000),
    private val codeGenerator: () -> Int = { Random.nextInt(1000, 10000) },
    private val logger: Logger = Logger.NONE,
    private val wakeConfirmMs: Long = 20_000,
    /** How long to keep retrying a command the camera refuses because it is busy. */
    private val busyRetryMs: Long = 6_000,
    /**
     * Pause between closing one link and opening the next. Android keeps a closed
     * connection alive for a few seconds and would hand it straight back; on an
     * Action 4, 2 s was too short and 5 s worked.
     */
    private val linkSettleMs: Long = 5_000,
    /** 32 characters, kept per install: the camera remembers it as the approved app. */
    private val appIdentity: () -> String = { "00000000000000000000000000000000" },
    /** The camera sees a helper as a remote of its own, with its own pairing. */
    private val helperPairings: (CameraRoute) -> PairingStore = { pairingStore },
) : CameraActions {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state

    private val _status = MutableStateFlow<CameraStatus?>(null)
    override val status: StateFlow<CameraStatus?> = _status

    override val ready: StateFlow<Boolean> =
        _state.map { it is ConnectionState.Ready }.stateIn(scope, SharingStarted.Eagerly, false)

    @Volatile var autoReconnect: Boolean = true

    private var job: Job? = null
    private var session: CameraSession? = null

    /** True while the R SDK link is down on purpose, to be restored afterwards. */
    private var restoreAfterAppLink = false
    /** The camera sleeps in the care of a helper; there is no link of our own. */
    private var parked = false
    private var sessionScope: CoroutineScope? = null
    private var transport: CameraTransport? = null

    fun connect(device: CameraDevice) {
        restoreAfterAppLink = false
        parked = false
        val previous = job
        job = scope.launch {
            previous?.cancelAndJoin()
            run(device)
        }
    }

    suspend fun disconnect() {
        restoreAfterAppLink = false
        parked = false
        job?.cancelAndJoin()
        job = null
        teardown()
        runCatching { route().release() }
        _status.value = null
        _state.value = ConnectionState.Idle
    }

    suspend fun forget(device: CameraDevice) {
        if (_state.value.device?.address == device.address) disconnect()
        pairingStore.forget(device.address)
    }

    private var lastReading: Map<String, String>? = null

    private suspend fun run(device: CameraDevice) {
        var attempt = 0
        while (true) {
            val outcome = try {
                _state.value = if (attempt == 0) ConnectionState.Connecting(device)
                else ConnectionState.Reconnecting(device, attempt, (_state.value as? ConnectionState.Reconnecting)?.reason ?: "link lost")
                connectOnce(device)
                attempt = 0
                awaitLinkLoss()
            } catch (e: CancellationException) {
                teardown()
                throw e
            } catch (e: HandshakeException) {
                if (!e.retryable) {
                    teardown()
                    _state.value = ConnectionState.Failed(device, e.message ?: "handshake failed")
                    return
                }
                e.message ?: "handshake failed"
            } catch (e: Exception) {
                e.message ?: e::class.simpleName ?: "connection error"
            }
            teardown()
            if (!autoReconnect) {
                _state.value = ConnectionState.Failed(device, outcome)
                return
            }
            attempt++
            logger.log("connection lost ($outcome), reconnect attempt $attempt")
            _state.value = ConnectionState.Reconnecting(device, attempt, outcome)
            delay(reconnectDelaysMs[(attempt - 1).coerceAtMost(reconnectDelaysMs.lastIndex)])
        }
    }

    private suspend fun connectOnce(device: CameraDevice) {
        val t = route().newTransport().also { transport = it }
        t.connect(device)
        // Child of the running connection job, so cancelling the job also stops the session.
        val parent = currentCoroutineContext()[Job]
        val sScope = CoroutineScope(currentCoroutineContext() + SupervisorJob(parent)).also { sessionScope = it }
        val s = CameraSession(t, sScope, timeouts, logger)
        session = s
        s.start()
        val firstPairing = !pairingStore.isPaired(device.address)
        val code = codeGenerator()
        val deviceId = s.handshake(firstPairing, code) {
            _state.value = ConnectionState.AwaitingConfirmation(device, code)
        }
        pairingStore.markPaired(device)
        sScope.launch {
            s.status.collect {
                if (it == null) return@collect
                val old = _status.value
                if (old?.customMode != it.customMode || old.modeCode != it.modeCode) logger.log("camera is on ${if (it.customMode == 0) "no slot" else "C${it.customMode}"}, ${it.modeLabel}")
                _status.value = it
            }
        }
        val model = CameraModel.fromDeviceId(deviceId).takeIf { it != CameraModel.UNKNOWN } ?: device.model
        _state.value = ConnectionState.Ready(device, model)
    }

    private suspend fun awaitLinkLoss(): String {
        val t = transport ?: return "no transport"
        val lost = t.linkState.first { it is LinkState.Disconnected || it is LinkState.Failed }
        return (lost as? LinkState.Failed)?.reason ?: "link lost"
    }

    private suspend fun teardown() {
        session?.close()
        session = null
        sessionScope?.cancel()
        sessionScope = null
        transport?.let { runCatching { it.disconnect() } }
        transport = null
    }

    // ---- CameraActions ---------------------------------------------------

    private fun requireSession(): CameraSession {
        if (parked) throw CommandException("camera is asleep: wake it first")
        return session?.takeIf { _state.value is ConnectionState.Ready } ?: throw CameraUnavailableException()
    }

    private fun requireAwake(): CameraSession {
        val s = requireSession()
        if (status.value?.sleeping == true) throw CommandException("camera is asleep: wake it first")
        return s
    }

    /**
     * Sends a command and requires a success reply. A camera that is still
     * saving a photo or changing mode answers [BUSY]; the command was refused,
     * so sending it again is safe.
     */
    private suspend fun ack(build: (CameraSession) -> RsdkFrame) {
        var waited = 0L
        while (true) {
            val s = requireAwake()
            val reply = try {
                s.sendAwait(build(s))
            } catch (e: CommandException) {
                if (_state.value !is ConnectionState.Ready) throw CameraUnavailableException(e.message ?: "")
                throw e
            }
            val code = Commands.returnCode(reply)
            if (code == null || code == 0) return
            val playback = status.value?.captureState == CaptureState.PLAYBACK
            if (code != BUSY || playback || waited >= busyRetryMs) {
                throw CommandException(
                    when {
                        playback -> "leave playback on the camera first (error 0x%02x)".format(code)
                        code == BUSY -> "camera is busy or cannot do that right now (error 0xe4)"
                        else -> "camera returned error 0x%02x".format(code)
                    },
                )
            }
            logger.log("camera busy (0xe4), retrying")
            delay(BUSY_BACKOFF_MS)
            waited += BUSY_BACKOFF_MS
        }
    }

    override suspend fun startRecording() {
        ack { Commands.recordControl(it.next(), start = true, deviceId = it.deviceId) }
        awaitStatus(3_000) { it.isCapturing }
    }

    override suspend fun stopRecording() {
        ack { Commands.recordControl(it.next(), start = false, deviceId = it.deviceId) }
        awaitStatus(3_000) { !it.isCapturing }
    }

    /** Returns once the photo is taken, so a long exposure is not cut across by the next command. */
    override suspend fun takePhoto() {
        val before = status.value
        ack { Commands.recordControl(it.next(), start = true, deviceId = it.deviceId) }
        // The ack only means the shutter was accepted. Status still reads idle until the
        // exposure starts, so wait for it to start (after any self-timer) and then to end.
        val countdown = (before?.photoCountdownMs ?: 0).coerceIn(0, MAX_COUNTDOWN_MS)
        awaitStatus(PHOTO_START_MS + countdown) { it.isCapturing || it.remainingPhotos != before?.remainingPhotos }
        awaitStatus(PHOTO_FINISH_MS) { !it.isCapturing }
    }

    override suspend fun setMode(mode: CameraMode) {
        ack { Commands.modeSwitch(it.next(), mode, it.deviceId) }
        awaitStatus(4_000) { it.modeCode == mode.code && it.customMode == 0 }
    }

    override suspend fun highlight() {
        val s = requireAwake()
        s.sendOptional(Commands.keyReport(s.next(), KeyCode.QS))
    }

    /**
     * Switches to custom mode C[slot] by pressing Quick Switch until the camera
     * reports it. The protocol has no direct command for this, so it only
     * reaches modes ticked in the camera's Quick Switch list.
     */
    suspend fun selectCustomMode(slot: Int) {
        require(slot in 1..5) { "slot must be 1-5" }
        requireAwake()
        val start = status.value ?: throw CameraUnavailableException("no status from the camera yet")
        // While recording, the same key adds a highlight instead.
        if (start.isCapturing) throw CommandException("stop recording before switching preset")
        if (start.captureState == CaptureState.PLAYBACK) throw CommandException("leave playback on the camera first")
        if (start.customMode == slot) return
        val seen = mutableSetOf(start.customMode to start.modeCode)
        // Some firmware uses the first press only to open the Quick Switch menu,
        // so press more times in a row when a press changes nothing.
        var burst = 1
        repeat(MAX_QS_STEPS) {
            val before = status.value ?: throw CameraUnavailableException()
            val s = requireAwake()
            if (before.isCapturing) throw CommandException("stop recording before switching preset")
            repeat(burst) { i ->
                if (i > 0) delay(QS_BURST_GAP_MS)
                s.sendOptional(Commands.keyReport(s.next(), KeyCode.QS))
            }
            val now = withTimeoutOrNull(QS_SETTLE_MS) {
                status.first { it != null && (it.customMode != before.customMode || it.modeCode != before.modeCode) }
            }
            if (now == null) {
                if (++burst > MAX_QS_BURST) throw CommandException("the camera did not react to Quick Switch")
                return@repeat
            }
            // The two values can arrive in separate pushes; let them settle.
            delay(QS_CONFIRM_MS)
            val settled = status.value ?: now
            logger.log("quick switch: custom mode ${settled.customMode}, mode ${settled.modeLabel}")
            if (settled.customMode == slot) return
            if (!seen.add(settled.customMode to settled.modeCode)) {
                throw CommandException("C$slot is not in the camera's Quick Switch list. Tick it on the camera, then try again.")
            }
        }
        throw CommandException("could not reach C$slot with Quick Switch")
    }

    private fun requireIdle() {
        requireAwake()
        if (status.value?.isCapturing == true) throw CommandException("stop recording first")
        if (status.value?.captureState == CaptureState.PLAYBACK) throw CommandException("leave playback on the camera first")
    }

    /**
     * Swaps the R SDK link for a settings link, runs [block], then restores the
     * R SDK link and waits for a fresh status, so callers can check the outcome.
     *
     * [prompt] tells the user what to accept, on the camera or the phone. Over
     * Bluetooth an Action 4 only answers 02/8E parameters; [overWifi] carries
     * everything else.
     */
    private suspend fun <T> withAppLink(prompt: (String) -> Unit, overWifi: Boolean = false, block: suspend (SettingsChannel) -> T): T {
        requireIdle()
        val device = _state.value.device ?: throw CameraUnavailableException()
        job?.cancelAndJoin()
        job = null
        restoreAfterAppLink = true
        _state.value = ConnectionState.Connecting(device)
        val linkScope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        var link: CameraTransport? = null
        try {
            link = openAppLink(device)
            val d = DumlSession(link, linkScope, appIdentity(), logger)
            d.pair { prompt(ACCEPT_ON_CAMERA) }
            return if (overWifi) withDatalink(d, linkScope, prompt, block) else block(d)
        } catch (e: TransportException) {
            throw CommandException("could not open the settings link: ${e.message}")
        } finally {
            withContext(NonCancellable) {
                linkScope.cancel()
                link?.let { runCatching { it.disconnect() } }
                delay(linkSettleMs)
                if (restoreAfterAppLink) {
                    _status.value = null
                    connect(device)
                    withTimeoutOrNull(RESTORE_MS) { ready.first { it }; status.first { it != null } }
                }
            }
        }
    }

    /** Bluetooth stays connected throughout: it is what keeps the camera's Wi-Fi up. */
    private suspend fun <T> withDatalink(d: DumlSession, linkScope: CoroutineScope, prompt: (String) -> Unit, block: suspend (SettingsChannel) -> T): T {
        val network = route().network ?: throw CommandException("settings need the phone's own Bluetooth, not the ESP32")
        val ssid = d.request(DumlCommands.wifiName())?.let { DumlCommands.stringValue(it) }
        val password = d.request(DumlCommands.wifiPassword())?.let { DumlCommands.stringValue(it) }
        if (ssid == null || password == null) throw CommandException("the camera did not share its Wi-Fi details")
        d.request(DumlCommands.wake(), attempts = 1)
        prompt("Allow joining the camera's Wi-Fi if Android asks")
        return network.join(ssid, password) { sockets ->
            val datalink = Datalink(sockets, linkScope, appIdentity(), logger)
            try {
                datalink.open()
                block(datalink)
            } finally {
                datalink.close()
            }
        }
    }

    /** The camera can refuse the first attempt while it is still closing the previous link. */
    private suspend fun openAppLink(device: CameraDevice): CameraTransport {
        delay(linkSettleMs)
        val first = route().newTransport()
        try {
            first.connectAppProtocol(device)
            return first
        } catch (e: Exception) {
            runCatching { first.disconnect() }
            if (e !is TransportException) throw e
            logger.log("settings link failed (${e.message}), trying once more")
        }
        delay(linkSettleMs)
        return route().newTransport().also { it.connectAppProtocol(device) }
    }

    /**
     * Sends every setting in [preset] and reports what the camera said to each.
     * With [clock], the date and time go along, since the link is open anyway.
     * With [store], the camera then keeps the result in the preset's C slot,
     * without any setting it refused.
     */
    suspend fun applyPreset(preset: Preset, clock: CameraClock? = null, store: Boolean = false, prompt: (String) -> Unit): List<SettingResult> {
        require(!store || preset.slot in 1..5) { "the preset has no slot" }
        requireIdle()
        val now = status.value
        if (now == null || now.modeCode != preset.mode.code || now.customMode != 0) setMode(preset.mode)
        val saving = "Save to C${preset.slot}"
        val results = withAppLink(prompt, overWifi = true) { d ->
            buildList {
                addAll(PresetApplier(d).apply(preset))
                if (store) {
                    val problem = storeSlot(d, preset.slot, preset.mode, overwrite = false)
                    val listed = d.reported(SLOT_LIST)?.let { DumlCommands.slotFilled(it, preset.slot) } == true
                    add(SettingResult(saving, problem == null, problem ?: if (listed) CONFIRMED else "accepted, check it on the camera"))
                    // The slot is loaded now, so this shows what it really holds.
                    if (problem == null && any { it.name == "Sharpness" && it.ok }) {
                        val kept = d.request(DumlCommands.getSharpness(), attempts = 1)?.takeIf { it.size >= 2 && it[0].toInt() == 0 }?.get(1)?.toInt()
                        if (kept != null && kept != preset.sharpness) add(SettingResult("Sharpness in C${preset.slot}", false, "the slot holds $kept"))
                    }
                }
                if (clock != null) sendClock(d, clock).let { add(SettingResult("Date and time", it == null, it ?: "set from this phone")) }
            }
        }
        if (!store || status.value?.customMode != preset.slot) return results
        return results.map { if (it.name == saving && it.ok) it.copy(detail = CONFIRMED) else it }
    }

    /**
     * Sends and stores every preset that has a slot. All of them go over one
     * connection where the camera allows it, and every slot is then loaded and
     * compared. Whatever fails is done again on a connection of its own, which is
     * slower but known to work. Slots that already match are left alone, unless
     * [rewrite] asks for all of them, to get them into Quick Switch.
     */
    suspend fun storeAll(presets: List<Preset>, clock: CameraClock? = null, rewrite: Boolean = false, progress: (Preset) -> Unit = {}, prompt: (String) -> Unit): List<Pair<Preset, List<SettingResult>>> {
        val all = presets.filter { it.slot in 1..5 }.distinctBy { it.slot }.sortedBy { it.slot }
        val sent = mutableMapOf<Int, List<SettingResult>>()
        val checks = mutableMapOf<Int, List<SettingResult>>()
        var problem: CommandException? = null
        var failures = 0
        var before = -1
        while (ready.value && (sent.size > before || problem != null)) {
            before = sent.size
            val rest = all.filter { it.slot !in sent }
            if (rest.isEmpty()) break
            problem = null
            try {
                storeTogether(rest, clock.takeIf { sent.isEmpty() }, rewrite, sent, checks, progress, prompt)
            } catch (e: NotApprovedException) {
                if (sent.isEmpty()) throw e
                problem = e
                break
            } catch (e: CommandException) {
                logger.log("saving together stopped: ${e.message}")
                problem = e
                if (++failures == 2) break
            }
        }
        if (sent.isEmpty()) problem?.let { throw it }

        // Only slots that were tried and turned out wrong. One that was never reached may well be fine, and
        // saving it again would take it out of Quick Switch.
        val again = all.filter { p -> sent[p.slot]?.let { !stored(p, it) || checks[p.slot].orEmpty().isNotEmpty() } == true }
        for (p in again) {
            if (!ready.value) break
            logger.log("C${p.slot} again, on its own")
            progress(p)
            checks.remove(p.slot)
            sent[p.slot] = try {
                applyPreset(p, clock.takeIf { sent.isEmpty() }, store = true, prompt)
            } catch (e: CommandException) {
                listOf(SettingResult("Save to C${p.slot}", false, e.message ?: "failed"))
            }
        }
        // What a slot holds matters more than whether it was saved just now.
        val unchecked = all.filter { p -> p.slot !in checks && sent[p.slot]?.let { stored(p, it) } == true }
        if (unchecked.isNotEmpty() && ready.value) {
            try { withAppLink(prompt, overWifi = true) { d -> checkSlots(d, unchecked, checks) } } catch (e: CommandException) { logger.log("slots not checked: ${e.message}") }
        }
        return all.map { p -> p to (sent[p.slot] ?: listOf(SettingResult("Save to C${p.slot}", false, problem?.message ?: "not reached, try again"))) + checks[p.slot].orEmpty() }
    }

    private fun stored(p: Preset, results: List<SettingResult>) = results.any { it.name == "Save to C${p.slot}" && it.ok }

    /** Stores as many of [presets] as one connection allows, at least the first, and adds them to [sent] and [checks]. */
    private suspend fun storeTogether(
        presets: List<Preset>, clock: CameraClock?, rewrite: Boolean, sent: MutableMap<Int, List<SettingResult>>, checks: MutableMap<Int, List<SettingResult>>,
        progress: (Preset) -> Unit, prompt: (String) -> Unit,
    ) {
        requireIdle()
        val first = presets.first()
        if (status.value?.modeCode != first.mode.code || status.value?.customMode != 0) setMode(first.mode)
        withAppLink(prompt, overWifi = true) { d ->
            var mode = first.mode
            val done = mutableListOf<Preset>()
            val loaded = !rewrite && sent.isEmpty() && keepMatching(d, presets, sent, checks)
            for (p in presets.filter { it.slot !in sent }) {
                if (p != first || loaded) {
                    // Also needed within one mode: it leaves the slot that was just saved.
                    val code = switchMode(d, p.mode)
                    if (code != 0 && p.mode != mode) break // the next connection switches the usual way
                    delay(MODE_SETTLE_MS)
                    mode = p.mode
                }
                progress(p)
                val results = PresetApplier(d).apply(p)
                var problem = storeSlot(d, p.slot, p.mode, load = false)
                val list = d.reported(SLOT_LIST)
                val storedMode = list?.let { DumlCommands.slotMode(it, p.slot) }
                if (problem == null && storedMode != null && storedMode != p.mode.code) problem = "the camera saved another mode"
                sent[p.slot] = results + SettingResult("Save to C${p.slot}", problem == null, problem ?: if (storedMode != null) CONFIRMED else "accepted, check it on the camera")
                if (problem == null) done += p
            }
            if (clock != null && first.slot in sent) sendClock(d, clock).let { sent[first.slot] = sent.getValue(first.slot) + SettingResult("Date and time", it == null, it ?: "set from this phone") }
            if (done.isNotEmpty()) checkSlots(d, done, checks)
        }
    }

    /**
     * Leaves slots alone that already hold their preset. Rewriting one means
     * deleting it, and the camera then forgets that it was in Quick Switch.
     * Returns whether slots were loaded, so that the camera is not where it was.
     */
    private suspend fun keepMatching(d: SettingsChannel, presets: List<Preset>, sent: MutableMap<Int, List<SettingResult>>, checks: MutableMap<Int, List<SettingResult>>): Boolean {
        d.request(DumlCommands.subscribe(SLOT_LIST, SLOT_LIST_ID), attempts = 1, timeoutMs = 500)
        waitUntil(1_000) { d.reported(SLOT_LIST) != null }
        val candidates = presets.filter { p -> d.reported(SLOT_LIST)?.let { DumlCommands.slotMode(it, p.slot) } == p.mode.code }
        if (candidates.isEmpty()) return false
        // Loading slots needs a way back to a normal mode afterwards.
        // "Not now" still means that the camera knows the command, and deleting a good slot is worse than a wait.
        if (switchMode(d, presets.first().mode) !in listOf(0, DumlCommands.TRY_AGAIN)) return false
        delay(MODE_SETTLE_MS)
        SLOT_VALUES.forEachIndexed { i, name -> d.request(DumlCommands.subscribe(name, SLOT_LIST_ID + 0x10 + i), attempts = 1, timeoutMs = 500) }
        for (p in candidates) {
            logger.log("---- does C${p.slot} need saving? ----")
            if (loadSlot(d, p.slot) != 0) continue
            waitUntil(SLOT_LOAD_MS) { d.reported(SLOT_LIST)?.getOrNull(2)?.toInt() == p.slot }
            delay(2 * VALUES_MS)
            if (PresetApplier(d).holds(p)) {
                sent[p.slot] = listOf(SettingResult("Save to C${p.slot}", true, UNCHANGED))
                checks[p.slot] = emptyList()
            }
        }
        // Back to a normal mode, so that what follows cannot touch the last slot.
        switchMode(d, presets.first().mode)
        delay(MODE_SETTLE_MS)
        return true
    }

    /** Switches to a normal mode over Wi-Fi. */
    private suspend fun switchMode(d: SettingsChannel, mode: CameraMode): Int? = whenReady(d, DumlCommands.mode(mode.code))

    private suspend fun loadSlot(d: SettingsChannel, slot: Int): Int? = whenReady(d, DumlCommands.setParam(DumlCommands.Param.CUSTOM_MODE, slot, SLOT_LOAD))

    /** The camera can be busy for a moment after a save or a switch. Returns its last answer. */
    private suspend fun whenReady(d: SettingsChannel, r: DumlRequest): Int? {
        var code: Int? = null
        for (i in 0 until 6) {
            if (i > 0) delay(500)
            code = d.request(r, attempts = 1, timeoutMs = 4_000)?.firstOrNull()?.toInt()?.and(0xFF)
            if (code != DumlCommands.TRY_AGAIN) break
        }
        return code
    }

    /** Loads each slot in turn, compares it with its preset and adds any differences to [into]. Ends on the lowest slot. */
    private suspend fun checkSlots(d: SettingsChannel, presets: List<Preset>, into: MutableMap<Int, List<SettingResult>>) {
        listOf("cam_image_effect", "cam_expo_param").forEachIndexed { i, name -> d.request(DumlCommands.subscribe(name, SLOT_LIST_ID + 1 + i), attempts = 1, timeoutMs = 500) }
        for (p in presets.sortedByDescending { it.slot }) {
            logger.log("---- checking C${p.slot} ----")
            val code = loadSlot(d, p.slot)
            if (code != 0) { into[p.slot] = listOf(SettingResult("Check of C${p.slot}", false, "the camera did not load it")); continue }
            // The third byte of the list is the slot in use. Wait the full time on a camera that does not say.
            waitUntil(SLOT_LOAD_MS) { d.reported(SLOT_LIST)?.getOrNull(2)?.toInt() == p.slot }
            delay(VALUES_MS)
            var differences = PresetApplier(d).differences(p)
            if (differences.isNotEmpty()) { delay(SLOT_LOAD_MS); differences = PresetApplier(d).differences(p) }
            into[p.slot] = differences.map { SettingResult("C${p.slot} kept another value", false, it) }
        }
    }

    private suspend fun waitUntil(maxMs: Long, condition: () -> Boolean) {
        repeat((maxMs / 100).toInt()) { if (condition()) return; delay(100) }
    }

    /**
     * Stores the current settings in C[slot], then with [load] switches to it so
     * the camera's status shows it. Null on success, otherwise the reason.
     *
     * Overwriting is what the camera's own menu does, and leaves the slot in
     * Quick Switch. Other cameras may not know it, so it only counts when the
     * camera then lists the slot with the right [mode], and callers compare the
     * contents. Without [overwrite], a slot in use is deleted first, which takes
     * it out of Quick Switch.
     */
    private suspend fun storeSlot(d: SettingsChannel, slot: Int, mode: CameraMode?, load: Boolean = true, overwrite: Boolean = true): String? {
        d.request(DumlCommands.subscribe(SLOT_LIST, SLOT_LIST_ID), attempts = 1, timeoutMs = 500)
        waitUntil(1_000) { d.reported(SLOT_LIST) != null }
        fun filled() = d.reported(SLOT_LIST)?.let { DumlCommands.slotFilled(it, slot) }
        suspend fun send(operation: Int) =
            d.request(DumlCommands.setParam(DumlCommands.Param.CUSTOM_MODE, slot, operation), attempts = 1, timeoutMs = 4_000)?.firstOrNull()?.toInt()?.and(0xFF)
        suspend fun overwritten(): Boolean {
            if (send(SLOT_OVERWRITE) != 0) return false
            // The camera lists the slot it has just stored as the one in use.
            fun shows() = d.reported(SLOT_LIST)?.let { it.getOrNull(2)?.toInt() == slot && (mode == null || DumlCommands.slotMode(it, slot) == mode.code) } == true
            waitUntil(SLOT_SETTLE_MS) { shows() }
            return shows()
        }

        var inUse = filled() == true
        if (inUse && overwrite) {
            if (overwritten()) { logger.log("C$slot overwritten"); inUse = false } else logger.log("C$slot not overwritten, deleting it first")
            if (!inUse) {
                if (load) loadSlot(d, slot).also { delay(1_000) }
                return null
            }
        }
        var code = send(SLOT_SAVE)
        // An Action 4 does not save over a slot in use: it has to be emptied first.
        val refused = code == NOT_NOW && inUse
        if (refused) {
            val removed = send(SLOT_DELETE)
            if (removed != 0) return "C$slot is in use and could not be emptied. Delete it on the camera, then try again"
            waitUntil(SLOT_SETTLE_MS) { filled() == false }
            delay(200)
            code = send(SLOT_SAVE)
        }
        if (code != 0) return (if (refused) "the old C$slot was removed, but the new one was not saved: " else "") + (code?.let { DumlCommands.refusal(it) } ?: "no answer")
        waitUntil(SLOT_SETTLE_MS) { filled() == true } // the new list follows within a second
        // Saving alone leaves a new slot out of Quick Switch. Whether this puts it in cannot be read back.
        if (overwrite) logger.log("C$slot saved, then overwritten: ${overwritten()}")
        if (load) {
            loadSlot(d, slot)
            delay(1_000)
        }
        return null
    }

    /**
     * Stores the camera's current settings in C[slot]. Returns true when the
     * camera then reports that slot as active, false when it only accepted the
     * command.
     */
    suspend fun saveCustomMode(slot: Int, prompt: (String) -> Unit): Boolean {
        require(slot in 1..5) { "slot must be 1-5" }
        withAppLink(prompt, overWifi = true) { d -> storeSlot(d, slot, status.value?.mode)?.let { throw CommandException("C$slot was not saved: $it") } }
        return status.value?.customMode == slot
    }

    /**
     * Writes everything the camera will tell about its settings to the log.
     * Comparing two of these, before and after changing something on the camera,
     * shows how it encodes that setting. Only reads. Returns what differs from
     * the previous reading, or null when this is the first.
     */
    suspend fun logSettings(prompt: (String) -> Unit): List<String>? {
        val now = linkedMapOf<String, String>()
        withAppLink(prompt, overWifi = true) { d ->
            logger.log("---- camera settings ----")
            for (pid in 0..LAST_PARAM) d.request(DumlCommands.getParam(pid), attempts = 1, timeoutMs = 400)?.let { now["parameter %04x".format(pid)] = it.toHex() }
            d.request(DumlCommands.getSharpness(), attempts = 1)?.let { now["sharpness"] = it.toHex() }
            d.request(DumlCommands.getNoiseReduction(), attempts = 1)?.let { now["noise reduction"] = it.toHex() }
            READABLE.forEachIndexed { i, name -> d.request(DumlCommands.subscribe(name, 0x6A00 + i), attempts = 1, timeoutMs = 500) }
            delay(1_500) // the values follow on their own
            // Metering changes all the time and would hide everything else.
            for (name in READABLE - "cam_expo_param") d.reported(name)?.let { now[name] = it.toHex() }
            logger.log("---- end of camera settings ----")
        }
        val before = lastReading.also { lastReading = now } ?: return null
        val changes = now.keys.filter { it in before && before[it] != now[it] }.map { "$it: ${before[it]} -> ${now[it]}" }
        logger.log("changed since the last reading: ${changes.size}")
        changes.forEach { logger.log("changed: $it") }
        return changes
    }

    /** Sets the camera's date, time and time zone. */
    suspend fun setClock(clock: CameraClock, prompt: (String) -> Unit) {
        withAppLink(prompt, overWifi = true) { d -> sendClock(d, clock)?.let { throw CommandException("clock not set: $it") } }
    }

    /** Null on success, otherwise the reason. */
    private suspend fun sendClock(d: SettingsChannel, clock: CameraClock): String? {
        var problem = "no answer"
        var close = false
        // Read the time only now: opening the link may have taken a minute.
        for (r in DumlCommands.clockCommands(clock.epochSeconds(), clock.utcOffsetMinutes, clock.zoneId)) {
            val code = d.request(r, attempts = 1)?.firstOrNull()?.toInt()?.and(0xFF) ?: continue
            if (code != 0) { problem = DumlCommands.refusal(code); continue }
            // Accepting is not the same as setting: read it back where the camera allows.
            val shown = d.request(DumlCommands.getClock(), attempts = 1)?.let { DumlCommands.clockValue(it) } ?: return null
            val off = shown - (clock.epochSeconds() + clock.utcOffsetMinutes * 60L)
            logger.log("camera clock is ${off}s from the time sent")
            // An Action 4 accepts some of these without acting on them, which shows as a lag that stays the same.
            if (off in -1..0) return null
            if (off in -CLOCK_TOLERANCE_S..CLOCK_TOLERANCE_S) close = true
            problem = "accepted, but the camera's clock did not change"
        }
        return if (close) null else problem
    }

    override suspend fun sleep() {
        val s = requireSession()
        val ready = _state.value as ConnectionState.Ready
        val helper = findHelper()
        if (helper == null) {
            s.sendOptional(Commands.powerMode(s.next(), sleep = true), timeoutMs = 2_000)
            return
        }
        logger.log("sleep: handing the camera to the ESP32")
        leaveOwnLink(ready.device)
        val before = _status.value
        var asleep: CameraStatus? = null
        var problem = "it did not go to sleep"
        try {
            asleep = viaHelper(helper, ready.device) { h ->
                withTimeoutOrNull(HELPER_STATUS_MS) { h.status.first { it != null } }
                val reply = h.sendOptional(Commands.powerMode(h.next(), sleep = true), timeoutMs = 2_000)
                val seen = withTimeoutOrNull(HELPER_STATUS_MS) { h.status.first { it?.sleeping == true } }
                seen ?: (h.status.value ?: before)?.copy(sleeping = true)?.takeIf { reply != null && Commands.returnCode(reply) == 0 }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = e.message ?: "unknown error"
        } finally {
            withContext(NonCancellable) {
                if (asleep == null) runCatching { helper.newTransport().disconnect() }
                runCatching { helper.release() }
                if (asleep == null && restoreAfterAppLink) connect(ready.device)
            }
        }
        if (asleep == null) {
            logger.log("sleep: handover failed: $problem")
            throw CommandException("the ESP32 could not take over the camera ($problem)")
        }
        if (!restoreAfterAppLink) return // disconnected meanwhile
        restoreAfterAppLink = false
        logger.log("sleep: the ESP32 holds the sleeping camera")
        parked = true
        _status.value = asleep
        _state.value = ready
    }

    override suspend fun wake() {
        val device = _state.value.device ?: throw CameraUnavailableException()
        if (_state.value is ConnectionState.Ready && status.value?.sleeping == false) return
        val helper = findHelper()
        if (helper != null) {
            wakeWith(helper, device)
        } else if (parked) {
            // Our own link comes back once the user presses the power button.
            connect(device)
            throw CommandException("ESP32 not found. Check that it has power, or press the camera's power button")
        } else if (_state.value is ConnectionState.Ready) {
            callUntilItReacts(device)
        } else {
            // Reconnecting to a sleeping camera cannot work and keeps the radio busy.
            leaveOwnLink(device)
            try {
                route().waker.wake(device)
            } finally {
                if (restoreAfterAppLink) connect(device)
            }
        }
        // The camera answers on the same link (or after a reconnect) with an awake status push.
        withTimeoutOrNull(if (helper != null) wakeConfirmMs + RECONNECT_MS else wakeConfirmMs) { status.first { it != null && !it.sleeping } }
            ?: throw CommandException("camera did not wake up")
    }

    /** A waking camera reports it on the link, or drops the link and comes back. */
    private suspend fun callUntilItReacts(device: CameraDevice) {
        val waker = route().waker
        for (attempt in 1..waker.attempts) {
            if (attempt > 1) logger.log("wake: no reaction, calling again ($attempt)")
            waker.wake(device)
            val reacted = withTimeoutOrNull(REACTION_MS) {
                merge(status.filter { it != null && !it.sleeping }, _state.filter { it !is ConnectionState.Ready }).first()
            }
            if (reacted != null) return
        }
    }

    private suspend fun findHelper(): CameraRoute? = try {
        route().helper()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.log("no helper: ${e.message}")
        null
    }

    /** Closes our link on purpose; [restoreAfterAppLink] tells whether to open it again. */
    private suspend fun leaveOwnLink(device: CameraDevice) {
        job?.cancelAndJoin()
        job = null
        parked = false
        restoreAfterAppLink = true
        _state.value = ConnectionState.Connecting(device)
    }

    private suspend fun wakeWith(helper: CameraRoute, device: CameraDevice) {
        val held = parked
        leaveOwnLink(device)
        try {
            if (!held) {
                // It went to sleep linked to the phone. Take that link over, else the broadcast is ignored.
                logger.log("wake: the ESP32 takes over the camera first")
                delay(linkSettleMs)
                try {
                    viaHelper(helper, device) { }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.log("wake: takeover failed (${e.message}), broadcasting anyway")
                }
            }
            helper.waker.wake(device)
            helper.newTransport().disconnect()
        } finally {
            withContext(NonCancellable) {
                runCatching { helper.release() }
                if (restoreAfterAppLink) connect(device)
            }
        }
    }

    /** Runs [block] on a session through [helper], and leaves the helper's link to the camera up. */
    private suspend fun <T> viaHelper(helper: CameraRoute, device: CameraDevice, block: suspend (CameraSession) -> T): T {
        val pairings = helperPairings(helper)
        val t = helper.newTransport()
        t.connect(device)
        val sScope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val s = CameraSession(t, sScope, timeouts, logger)
        try {
            s.start()
            val firstPairing = !pairings.isPaired(device.address)
            val code = codeGenerator()
            s.handshake(firstPairing, code) { _state.value = ConnectionState.AwaitingConfirmation(device, code) }
            _state.value = ConnectionState.Connecting(device)
            if (firstPairing) {
                pairings.markPaired(device)
                pairingStore.markPaired(device) // stays the last used camera
            }
            return block(s)
        } finally {
            s.close()
            sScope.cancel()
        }
    }

    /** Best effort: waits for the status push to reflect a change, never throws. */
    private suspend fun awaitStatus(timeoutMs: Long, predicate: (CameraStatus) -> Boolean) {
        withTimeoutOrNull(timeoutMs) { status.first { it != null && predicate(it) } }
    }

    private companion object {
        /** Undocumented by DJI; seen on an Action 4 when switching mode while a photo is still being saved. */
        const val BUSY = 0xE4
        const val BUSY_BACKOFF_MS = 500L
        const val PHOTO_START_MS = 2_000L
        const val MAX_COUNTDOWN_MS = 15_000L
        /** The longest exposure is 30 s; allow time to save it. */
        const val PHOTO_FINISH_MS = 45_000L
        const val CLOCK_TOLERANCE_S = 5L
        const val RESTORE_MS = 40_000L
        const val HELPER_STATUS_MS = 3_000L
        const val REACTION_MS = 1_000L
        const val RECONNECT_MS = 15_000L
        const val LAST_PARAM = 0x60
        val READABLE = listOf(
            "cam_image_effect", "cam_expo_param", "shutter_param", "cam_video_param_v2", "cam_lapse_param", "cam_photo_param_new",
            "cam_custom_mode_params", "camcap_custom_mode", "camcap_sharpness", "camcap_denoise", "camcap_color_mode", "camcap_shutter_max", "camcap_fov",
            // Places where the Quick Switch list might be.
            "cam_status", "camcap_mode_profile", "camcap_common", "gui_autorecord_param",
        )
        const val SLOT_SAVE = 0
        const val SLOT_DELETE = 2
        const val SLOT_OVERWRITE = 1
        const val SLOT_LOAD_MS = 2_000L
        const val NOT_NOW = 0xE4
        const val SLOT_LIST_ID = 0x6B00
        const val SLOT_LIST = "cam_custom_mode_params"
        const val CONFIRMED = "confirmed by the camera"
        const val UNCHANGED = "already up to date, left as it is"
        val SLOT_VALUES = listOf("cam_image_effect", "cam_expo_param", "cam_video_param_v2", "cam_lapse_param")
        const val SLOT_SETTLE_MS = 1_500L
        const val MODE_SETTLE_MS = 700L
        const val VALUES_MS = 500L
        const val SLOT_LOAD = 3
        const val MAX_QS_STEPS = 16
        const val MAX_QS_BURST = 3
        const val QS_BURST_GAP_MS = 250L
        const val QS_SETTLE_MS = 2_500L
        const val QS_CONFIRM_MS = 600L
    }
}
