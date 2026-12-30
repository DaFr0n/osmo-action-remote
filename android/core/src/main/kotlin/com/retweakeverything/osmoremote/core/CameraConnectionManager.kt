package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.core.preset.Preset
import com.retweakeverything.osmoremote.core.preset.PresetApplier
import com.retweakeverything.osmoremote.core.preset.SettingResult
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CameraStatus
import com.retweakeverything.osmoremote.protocol.CaptureState
import com.retweakeverything.osmoremote.protocol.Commands
import com.retweakeverything.osmoremote.protocol.DumlCommands
import com.retweakeverything.osmoremote.protocol.KeyCode
import com.retweakeverything.osmoremote.protocol.RsdkFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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
    private val wakeConfirmMs: Long = 10_000,
    /** How long to keep retrying a command the camera refuses because it is busy. */
    private val busyRetryMs: Long = 6_000,
    /** 32 characters, kept per install: the camera remembers it as the approved app. */
    private val appIdentity: () -> String = { "00000000000000000000000000000000" },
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
    private var duml: DumlSession? = null
    private var sessionScope: CoroutineScope? = null
    private var transport: CameraTransport? = null

    fun connect(device: CameraDevice) {
        val previous = job
        job = scope.launch {
            previous?.cancelAndJoin()
            run(device)
        }
    }

    suspend fun disconnect() {
        job?.cancelAndJoin()
        job = null
        teardown()
        _status.value = null
        _state.value = ConnectionState.Idle
    }

    suspend fun forget(device: CameraDevice) {
        if (_state.value.device?.address == device.address) disconnect()
        pairingStore.forget(device.address)
    }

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
        sScope.launch { s.status.collect { if (it != null) _status.value = it } }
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
        duml = null
        sessionScope?.cancel()
        sessionScope = null
        transport?.let { runCatching { it.disconnect() } }
        transport = null
    }

    // ---- CameraActions ---------------------------------------------------

    private fun requireSession(): CameraSession =
        session?.takeIf { _state.value is ConnectionState.Ready } ?: throw CameraUnavailableException()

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
        awaitStatus(4_000) { it.modeCode == mode.code }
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
        // Only when settings access is already approved: this must not raise a prompt by itself.
        duml?.let { d ->
            val loaded = runCatching { d.ensurePaired(null); loadSlot(d, slot) }.getOrElse { if (it is CancellationException) throw it else false }
            if (loaded) return
        }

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

    /** The app-protocol session on the current link, created and paired on first use. */
    private suspend fun appSession(onApprovalNeeded: (() -> Unit)?): DumlSession {
        val s = requireSession()
        val d = duml ?: DumlSession(transport!!, s::writeRaw, sessionScope!!, appIdentity(), logger).also { duml = it }
        d.ensurePaired(onApprovalNeeded)
        return d
    }

    private fun requireIdle() {
        requireAwake()
        if (status.value?.isCapturing == true) throw CommandException("stop recording first")
        if (status.value?.captureState == CaptureState.PLAYBACK) throw CommandException("leave playback on the camera first")
    }

    /** Sends every setting in [preset] and reports what the camera said to each. */
    suspend fun applyPreset(preset: Preset, onApprovalNeeded: () -> Unit): List<SettingResult> {
        requireIdle()
        val d = appSession(onApprovalNeeded)
        return PresetApplier({ d.request(it) }, ::setMode, status).apply(preset)
    }

    /**
     * Stores the camera's current settings in C[slot]. Returns true when the
     * camera then reports that slot as active, false when it only accepted the
     * command.
     */
    suspend fun saveCustomMode(slot: Int, onApprovalNeeded: () -> Unit): Boolean {
        require(slot in 1..5) { "slot must be 1-5" }
        requireIdle()
        val d = appSession(onApprovalNeeded)
        val reply = d.request(DumlCommands.setParam(DumlCommands.Param.CUSTOM_MODE, slot, SLOT_SAVE), attempts = 1, timeoutMs = 4_000)
            ?: throw CommandException("the camera did not answer; check C$slot on the camera")
        val code = reply.firstOrNull()?.toInt()?.and(0xFF) ?: -1
        if (code != 0) throw CommandException("C$slot was not saved: ${DumlCommands.refusal(code)}")
        return loadSlot(d, slot)
    }

    private suspend fun loadSlot(d: DumlSession, slot: Int): Boolean {
        val reply = d.request(DumlCommands.setParam(DumlCommands.Param.CUSTOM_MODE, slot, SLOT_LOAD), attempts = 1)
        if (reply?.firstOrNull()?.toInt() != 0) return false
        return withTimeoutOrNull(QS_SETTLE_MS) { status.first { it?.customMode == slot } } != null
    }

    /** Sets the camera's date, time and time zone. */
    suspend fun setClock(epochSeconds: () -> Long, utcOffsetMinutes: Int, zoneId: String, onApprovalNeeded: () -> Unit) {
        requireIdle()
        val d = appSession(onApprovalNeeded)
        // Read the time only now: approving on the camera may have taken a minute.
        val reply = d.request(DumlCommands.setClock(epochSeconds(), utcOffsetMinutes, zoneId))
            ?: throw CommandException("the camera did not answer the clock command")
        val code = reply.firstOrNull()?.toInt()?.and(0xFF) ?: -1
        if (code != 0) throw CommandException("clock not set: ${DumlCommands.refusal(code)}")
    }

    override suspend fun sleep() {
        val s = requireSession()
        s.sendOptional(Commands.powerMode(s.next(), sleep = true), timeoutMs = 2_000)
    }

    override suspend fun wake() {
        val device = _state.value.device ?: throw CameraUnavailableException()
        if (_state.value is ConnectionState.Ready && status.value?.sleeping == false) return
        // DJI's app wakes some cameras over the open link, which a phone can do. Try that first.
        if (_state.value is ConnectionState.Ready) {
            runCatching {
                val s = requireSession()
                val d = duml ?: DumlSession(transport!!, s::writeRaw, sessionScope!!, appIdentity(), logger).also { duml = it }
                d.request(DumlCommands.openSession(), attempts = 1, timeoutMs = 700)
                d.request(DumlCommands.wake(), timeoutMs = 700)
            }.onFailure { if (it is CancellationException) throw it }
            if (withTimeoutOrNull(1_500) { status.first { it?.sleeping == false } } != null) return
        }
        route().waker.wake(device)
        // The camera answers on the same link (or after a reconnect) with an awake status push.
        withTimeoutOrNull(wakeConfirmMs) { status.first { it != null && !it.sleeping } }
            ?: throw CommandException("camera did not wake up")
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
        const val SLOT_SAVE = 0
        const val SLOT_LOAD = 3
        const val MAX_QS_STEPS = 16
        const val MAX_QS_BURST = 3
        const val QS_BURST_GAP_MS = 250L
        const val QS_SETTLE_MS = 2_500L
        const val QS_CONFIRM_MS = 600L
    }
}
