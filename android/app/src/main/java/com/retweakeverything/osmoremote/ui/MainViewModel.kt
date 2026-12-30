package com.retweakeverything.osmoremote.ui

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.retweakeverything.osmoremote.AppContainer
import com.retweakeverything.osmoremote.core.ACCEPT_ON_CAMERA
import com.retweakeverything.osmoremote.core.CameraClock
import com.retweakeverything.osmoremote.core.CameraDevice
import com.retweakeverything.osmoremote.core.CommandException
import com.retweakeverything.osmoremote.core.ConnectionState
import com.retweakeverything.osmoremote.core.DiscoveredCamera
import com.retweakeverything.osmoremote.core.preset.Preset
import com.retweakeverything.osmoremote.core.preset.SettingResult
import com.retweakeverything.osmoremote.core.workflow.Templates
import com.retweakeverything.osmoremote.core.workflow.Workflow
import com.retweakeverything.osmoremote.core.workflow.WorkflowJson
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CaptureState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.util.UUID

/** Thin adapter between the UI and the app container. No protocol logic here. */
class MainViewModel(private val c: AppContainer) : ViewModel() {
    val connection = c.connection.state
    val status = c.connection.status
    val runState = c.runner.state
    val userWorkflows = c.workflows.workflows
    val presets = c.presets.presets
    val templates: List<Workflow> = Templates.all
    val logs = c.logger.lines
    val bluetoothOn = c.bluetooth.enabled
    val routes = c.routes.options
    val route = c.routes.current

    private val _discovered = MutableStateFlow<List<DiscoveredCamera>>(emptyList())
    val discovered: StateFlow<List<DiscoveredCamera>> = _discovered
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    private val _busy = MutableStateFlow<String?>(null)
    /** Label of the camera command currently in flight, if any. */
    val busy: StateFlow<String?> = _busy

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    private val _autoReconnect = MutableStateFlow(c.settings.autoReconnect)
    val autoReconnect: StateFlow<Boolean> = _autoReconnect
    private val _keepAlive = MutableStateFlow(c.settings.keepAliveInBackground)
    val keepAlive: StateFlow<Boolean> = _keepAlive

    private val _autoClock = MutableStateFlow(c.settings.autoClock)
    val autoClock: StateFlow<Boolean> = _autoClock

    private val _sayNames = MutableStateFlow(c.settings.sayPresetNames)
    val sayNames: StateFlow<Boolean> = _sayNames
    fun setSayNames(on: Boolean) {
        c.settings.sayPresetNames = on
        _sayNames.value = on
        if (on) c.announcer.say("Preset names on")
    }

    private var scanJob: Job? = null
    private var clockTriedAt: Long? = null

    init {
        viewModelScope.launch {
            connection.map { it is ConnectionState.Ready }.distinctUntilChanged().collectLatest { if (it) syncClock() }
        }
    }

    fun isPaired(address: String) = c.pairingStore.isPaired(address)
    fun lastDevice(): CameraDevice? = c.pairingStore.lastDevice()

    // ---- connection ----

    fun startScan() {
        if (scanJob?.isActive == true) return
        _discovered.value = emptyList()
        _scanning.value = true
        scanJob = viewModelScope.launch {
            try {
                c.scanner.scan()
                    .catch { e -> say(e.message ?: "scan failed") }
                    .collect { _discovered.value = it }
            } finally {
                _scanning.value = false
            }
        }
    }

    fun stopScan() { scanJob?.cancel() }

    fun connect(device: CameraDevice) {
        stopScan()
        c.connection.connect(device)
    }

    fun disconnect() = viewModelScope.launch {
        if (c.runner.isRunning) c.runner.stop()
        c.connection.disconnect()
    }

    fun forget() = viewModelScope.launch {
        val device = connection.value.device ?: c.pairingStore.lastDevice() ?: return@launch
        if (c.runner.isRunning) c.runner.stop()
        c.connection.forget(device)
        say("Forgot ${device.name}. Next connection will ask for confirmation on the camera.")
    }

    /** Switching routes drops the current link; the next scan uses the new route. */
    fun selectRoute(id: String) = viewModelScope.launch {
        if (route.value.route.id == id) return@launch
        stopScan()
        if (c.runner.isRunning) c.runner.stop()
        c.connection.disconnect()
        c.routes.select(id)
        _discovered.value = emptyList()
    }

    fun setAutoReconnect(on: Boolean) {
        c.settings.autoReconnect = on
        c.connection.autoReconnect = on
        _autoReconnect.value = on
    }

    fun setKeepAlive(on: Boolean) {
        c.settings.keepAliveInBackground = on
        _keepAlive.value = on
    }

    // ---- remote ----

    fun toggleRecord() = command(if (status.value?.isCapturing == true) "Stopping" else "Starting") {
        if (status.value?.isCapturing == true) c.connection.stopRecording() else c.connection.startRecording()
    }

    fun takePhoto() = command("Photo") { c.connection.takePhoto() }
    fun setMode(mode: CameraMode) = command("Switching to ${mode.label}") { c.connection.setMode(mode) }

    fun highlight() = command("Highlight") {
        c.connection.highlight()
        say("Highlight sent. The camera does not confirm highlights.")
    }

    fun sleepCamera() = command("Sleep") {
        c.connection.sleep()
        say("Camera is asleep")
    }

    fun wakeCamera() = command("Waking") {
        c.connection.wake()
        say("Camera is awake")
    }

    // ---- presets ----

    /** Result of the last preset sent to the camera, until dismissed. */
    data class ApplyReport(val preset: Preset, val results: List<SettingResult>, val stored: Boolean = false) {
        /** False when the slot already held the preset. A slot with settings sent to it has more than its save result. */
        val rewritten: Boolean get() = results.any { it.name == "Mode" }
    }

    private val _report = MutableStateFlow<ApplyReport?>(null)
    val report: StateFlow<ApplyReport?> = _report

    /** True while the camera shows a request that the user has to accept. It gives up after 20 seconds. */
    private val _acceptOnCamera = MutableStateFlow(false)
    val acceptOnCamera: StateFlow<Boolean> = _acceptOnCamera

    private val prompt: (String) -> Unit = {
        _acceptOnCamera.value = it == ACCEPT_ON_CAMERA
        if (it != ACCEPT_ON_CAMERA) say(it)
    }

    /** A running workflow sends its own commands; do not interleave with it. */
    private fun settingsCommand(label: String, block: suspend () -> Unit) {
        if (c.runner.isRunning) say("Stop the workflow first") else command(label, block)
    }

    fun applyPreset(preset: Preset, store: Boolean = false) = settingsCommand(if (store) "Saving ${preset.name} to C${preset.slot}" else "Sending ${preset.name}") {
        val now = phoneClock()
        val time = now.takeIf { _autoClock.value }
        // Going through storeAll leaves a slot alone that already matches, which keeps it in Quick Switch.
        val results = if (store) c.connection.storeAll(listOf(preset), time, prompt = prompt).single().second else c.connection.applyPreset(preset, time, prompt = prompt)
        if (results.any { it.name == "Date and time" && it.ok }) clockWasSet()
        _report.value = ApplyReport(preset, results, stored = results.any { it.name.startsWith("Save to C") && it.ok })
    }

    fun dismissReport() { _report.value = null }

    /** Results of saving every preset, until dismissed. */
    private val _allReport = MutableStateFlow<List<ApplyReport>?>(null)
    val allReport: StateFlow<List<ApplyReport>?> = _allReport
    fun dismissAllReport() { _allReport.value = null }

    fun saveAllToCamera() = settingsCommand("Saving all presets") {
        val all = c.connection.storeAll(presets.value, phoneClock().takeIf { _autoClock.value }, progress = { say("Saving C${it.slot} ${it.name}…") }, prompt = prompt)
        if (all.any { (_, r) -> r.any { it.name == "Date and time" && it.ok } }) clockWasSet()
        _allReport.value = all.map { (p, r) -> ApplyReport(p, r, stored = r.any { it.name.startsWith("Save to C") && it.ok }) }
    }

    fun saveToSlot(slot: Int) = settingsCommand("Saving to C$slot") {
        val confirmed = c.connection.saveCustomMode(slot, prompt)
        say(if (confirmed) "Saved to C$slot on the camera" else "The camera accepted it, but C$slot is not confirmed. Check it on the camera.")
    }

    fun logCameraSettings() = settingsCommand("Reading the camera") {
        val changes = c.connection.logSettings(prompt)
        say(
            when {
                changes == null -> "First reading done. Change one thing on the camera, then read again."
                changes.isEmpty() -> "Done. Nothing changed since the last reading."
                else -> "Done. ${changes.size} changed since the last reading. Share the connection log."
            },
        )
    }

    /** Result of [tryOverwrite], until dismissed. */
    private val _testResult = MutableStateFlow<String?>(null)
    val testResult: StateFlow<String?> = _testResult
    fun dismissTestResult() { _testResult.value = null }

    fun tryOverwrite() = settingsCommand("Testing C5") { _testResult.value = c.connection.tryOverwrite(5, prompt) }

    fun switchToSlot(slot: Int) = settingsCommand("Switching to C$slot") {
        c.connection.selectCustomMode(slot)
        say("Camera is on C$slot")
    }

    fun newPreset(from: Preset? = null): Preset {
        val id = UUID.randomUUID().toString()
        return from?.copy(id = id, name = "${from.name} copy", slot = 0)
            ?: Preset(
                id, "New preset", CameraMode.VIDEO, resolution = 16, fps = 3, eis = 1, fov = 1,
                evThirds = 0, isoMax = 1600, kelvin = 0,
            )
    }

    fun savePreset(preset: Preset) = viewModelScope.launch {
        c.presets.save(preset)
        say("Saved \"${preset.name}\"")
    }

    fun deletePreset(preset: Preset) = viewModelScope.launch { c.presets.delete(preset.id) }

    fun resetPresets() = viewModelScope.launch {
        c.presets.reset()
        say("Presets reset")
    }

    // ---- clock ----

    fun setAutoClock(on: Boolean) {
        c.settings.autoClock = on
        _autoClock.value = on
    }

    /**
     * Runs on connecting. Setting the clock interrupts the remote and uses the
     * camera's Wi-Fi, so it waits until that has worked once by hand, happens
     * once a day or when the time zone changes, and never disturbs a recording
     * or workflow.
     */
    private suspend fun syncClock() {
        delay(CLOCK_DELAY_MS) // let a status from this connection arrive
        val s = status.value ?: return
        val triedRecently = clockTriedAt?.let { SystemClock.elapsedRealtime() - it < CLOCK_REPEAT_MS } ?: false
        if (!_autoClock.value || triedRecently || c.runner.isRunning || _busy.value != null) return
        if (s.isCapturing || s.sleeping || s.captureState == CaptureState.PLAYBACK) return
        val last = c.settings.clockSetAt
        val due = System.currentTimeMillis() - last !in 0 until CLOCK_DUE_MS || c.settings.clockOffset != phoneClock().utcOffsetMinutes
        if (last == 0L || !due) return
        command("Setting the clock") {
            try {
                sendClock(null)
                say("Camera clock set from this phone")
            } catch (e: CommandException) {
                say("Camera clock not set: ${e.message}")
            }
        }
    }

    private fun phoneClock(): CameraClock = ZonedDateTime.now().let { now ->
        CameraClock(now.offset.totalSeconds / 60, now.zone.id) { System.currentTimeMillis() / 1_000 }
    }

    private fun clockWasSet() {
        c.settings.clockSetAt = System.currentTimeMillis()
        c.settings.clockOffset = phoneClock().utcOffsetMinutes
    }

    private suspend fun sendClock(time: ZonedDateTime?) {
        clockTriedAt = SystemClock.elapsedRealtime()
        val clock = time?.let { CameraClock(it.offset.totalSeconds / 60, it.zone.id) { it.toEpochSecond() } } ?: phoneClock()
        c.connection.setClock(clock, prompt)
        clockWasSet()
    }

    /** Sets the camera to [time], or to the phone's time at the moment of sending when null. */
    fun setCameraClock(time: ZonedDateTime? = null) = settingsCommand("Setting the clock") {
        sendClock(time)
        say("The camera accepted the new date and time. Check its screen.")
    }

    private fun command(label: String, block: suspend () -> Unit) {
        if (_busy.value != null) return
        viewModelScope.launch {
            _busy.value = label
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.message ?: "command failed")
            } finally {
                _acceptOnCamera.value = false
                _busy.value = null
            }
        }
    }

    // ---- workflows ----

    fun run(workflow: Workflow) {
        if (connection.value !is ConnectionState.Ready) { say("Connect to the camera first"); return }
        if (c.runner.isRunning) { say("A workflow is already running"); return }
        c.runner.start(workflow)
    }

    fun pause() = c.runner.pause()
    fun resume() = c.runner.resume()
    fun stopRun() = c.runner.stop()
    fun dismissRun() = c.runner.dismiss()

    fun newDraft(from: Workflow? = null): Workflow = Workflow(
        id = UUID.randomUUID().toString(),
        name = from?.let { if (it.template) it.name else "${it.name} copy" } ?: "My workflow",
        steps = from?.steps ?: emptyList(),
    )

    fun save(workflow: Workflow) = viewModelScope.launch {
        c.workflows.save(workflow.copy(template = false))
        say("Saved \"${workflow.name}\"")
    }

    fun delete(workflow: Workflow) = viewModelScope.launch { c.workflows.delete(workflow.id) }

    fun exportJson(workflow: Workflow): String = WorkflowJson.encode(workflow.copy(template = false))

    /** Imports a shared workflow under a fresh id so it never overwrites an existing one. */
    fun importJson(text: String): Boolean = try {
        val wf = WorkflowJson.decode(text.trim())
        save(wf.copy(id = UUID.randomUUID().toString(), template = false))
        true
    } catch (e: Exception) {
        say("Not a valid workflow: ${e.message?.take(80)}")
        false
    }

    fun say(message: String) { _messages.tryEmit(message) }

    private companion object {
        const val CLOCK_DELAY_MS = 1_500L
        const val CLOCK_REPEAT_MS = 60 * 60 * 1_000L
        const val CLOCK_DUE_MS = 24 * 60 * 60 * 1_000L
    }

    class Factory(private val c: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = MainViewModel(c) as T
    }
}
