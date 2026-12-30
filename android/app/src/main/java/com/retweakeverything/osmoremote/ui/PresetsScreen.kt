package com.retweakeverything.osmoremote.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.retweakeverything.osmoremote.core.ConnectionState
import com.retweakeverything.osmoremote.core.preset.Preset
import com.retweakeverything.osmoremote.core.preset.PresetSetting
import com.retweakeverything.osmoremote.core.preset.StatusLabels
import com.retweakeverything.osmoremote.core.preset.describeSettings
import com.retweakeverything.osmoremote.core.preset.isActive
import com.retweakeverything.osmoremote.core.preset.mismatches
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CameraStatus

@Composable
fun PresetsScreen(vm: MainViewModel, onEdit: (Preset) -> Unit) {
    val presets by vm.presets.collectAsStateWithLifecycle()
    val state by vm.connection.collectAsStateWithLifecycle()
    val latest by vm.status.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    var confirmReset by remember { mutableStateOf(false) }
    // Presets stay readable without a camera; only switching and checking need one.
    val status = latest.takeIf { state is ConnectionState.Ready }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Title("Presets")
        Subtitle("Tap a card for its full settings. Edits here are your record: change them on the camera as well, then save them to the same C slot.")

        if (status == null) {
            Text("Connect to the camera to switch and check presets.", color = Palette.dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp))
        } else {
            val slot = if (status.customMode == 0) "no C preset" else "C${status.customMode}"
            Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column {
                    Text("CAMERA NOW", fontSize = 11.sp, color = Palette.dim, letterSpacing = 0.4.sp)
                    Text("${status.modeLabel} · $slot", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(status.describeSettings(), fontSize = 13.sp, color = Palette.dim)
                }
            }
        }

        presets.forEach { preset ->
            PresetCard(
                preset, status,
                switchEnabled = status != null && busy == null && !status.isCapturing && !status.sleeping,
                onSwitch = { vm.switchTo(preset) },
                onEdit = { onEdit(preset) },
            )
        }
        Text(
            "Checked automatically: mode, plus resolution, frame rate and stabilisation for video, or interval and duration for timelapse. " +
                "The camera does not report ISO, shutter, EV or white balance. Switching only reaches presets ticked in the camera's Quick Switch list.",
            color = Palette.dim2, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
        )
        GhostButton("Reset to the original presets") { confirmReset = true }
    }

    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("Reset all presets?") },
        text = { Text("Your edits in the app will be lost. The camera is not changed.") },
        confirmButton = { TextButton(onClick = { confirmReset = false; vm.resetPresets() }) { Text("Reset") } },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
    )
}

@Composable
private fun PresetCard(preset: Preset, status: CameraStatus?, switchEnabled: Boolean, onSwitch: () -> Unit, onEdit: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val active = status != null && preset.isActive(status)
    val problems = if (status != null && active) preset.mismatches(status) else emptyList()
    val border = when {
        problems.isNotEmpty() -> Palette.warn
        active -> Palette.ok
        else -> Palette.line
    }
    Card(Modifier.fillMaxWidth().padding(bottom = 10.dp), borderColor = border, onClick = { open = !open }) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(AppIcons.mode(preset.mode), tint = if (active) Palette.ok else Palette.text)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("${preset.slotLabel} · ${preset.name}", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(preset.summary(), fontSize = 12.sp, color = Palette.dim)
                }
                if (active) Text(if (problems.isEmpty()) "ACTIVE" else "CHECK", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = border)
            }
            problems.forEach { Text(it, color = Palette.warn, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
            if (open) {
                Spacer(Modifier.height(10.dp))
                preset.settings.forEach { s ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(s.label, color = Palette.dim, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text(s.value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.4f))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GhostButton(if (active) "In use" else "Switch", Modifier.weight(1f), enabled = switchEnabled && !active, onClick = onSwitch)
                GhostButton("Edit", Modifier.weight(1f), onClick = onEdit)
            }
        }
    }
}

private fun Preset.summary(): String = listOfNotNull(
    mode.label,
    resolution?.let { StatusLabels.resolutions[it] },
    fps?.let { StatusLabels.frameRates[it] },
    eis?.let { StatusLabels.stabilisation[it] },
    intervalSeconds?.let { "every ${it}s" },
    durationMinutes?.let { "$it min" },
).joinToString(" · ")

@Composable
fun PresetEditorScreen(initial: Preset, onSave: (Preset) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    var draft by remember { mutableStateOf(initial) }
    var interval by remember { mutableStateOf(initial.intervalSeconds?.toString().orEmpty()) }
    var duration by remember { mutableStateOf(initial.durationMinutes?.toString().orEmpty()) }

    val save = {
        val video = draft.mode == CameraMode.VIDEO
        val timelapse = draft.mode == CameraMode.TIMELAPSE
        onSave(
            draft.copy(
                name = draft.name.trim().ifEmpty { "Untitled" },
                resolution = draft.resolution.takeIf { video },
                fps = draft.fps.takeIf { video },
                eis = draft.eis.takeIf { video },
                intervalSeconds = interval.toIntOrNull().takeIf { timelapse },
                durationMinutes = duration.toIntOrNull().takeIf { timelapse },
                settings = draft.settings.filter { it.label.isNotBlank() },
            ),
        )
    }

    Column(Modifier.fillMaxSize().background(Palette.bg).verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = save) { Text("Save", fontWeight = FontWeight.SemiBold) }
        }
        Title("Edit ${initial.slotLabel}")
        Subtitle("This changes the app's record only. Set the same values on the camera.")
        OutlinedTextField(
            draft.name, { draft = draft.copy(name = it) }, singleLine = true, label = { Text("Name") },
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        )

        SectionLabel("Checked against the camera")
        // The Photo card is defined by its mode, so only the C slots can change it.
        if (initial.slot != 0) {
            Choice("Mode", draft.mode.label, CameraMode.selectable.map { it.label to { draft = draft.copy(mode = it) } })
        }
        when (draft.mode) {
            CameraMode.VIDEO -> {
                CodeChoice("Resolution", draft.resolution, StatusLabels.resolutions) { draft = draft.copy(resolution = it) }
                CodeChoice("Frame rate", draft.fps, StatusLabels.frameRates) { draft = draft.copy(fps = it) }
                CodeChoice("Stabilisation", draft.eis, StatusLabels.stabilisation) { draft = draft.copy(eis = it) }
            }
            CameraMode.TIMELAPSE -> {
                Digits("Interval (seconds)", interval) { interval = it }
                Digits("Duration (minutes, blank = not checked)", duration) { duration = it }
            }
            else -> Text("Only the mode is checked for ${draft.mode.label}.", color = Palette.dim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
        }

        SectionLabel("Other settings")
        draft.settings.forEachIndexed { i, setting ->
            fun update(changed: PresetSetting) {
                draft = draft.copy(settings = draft.settings.toMutableList().also { it[i] = changed })
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
                OutlinedTextField(setting.label, { update(setting.copy(label = it)) }, singleLine = true, label = { Text("Setting") }, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(setting.value, { update(setting.copy(value = it)) }, singleLine = true, label = { Text("Value") }, modifier = Modifier.weight(1.2f))
                IconButton(onClick = { draft = draft.copy(settings = draft.settings.filterIndexed { n, _ -> n != i }) }) {
                    Icon(Icons.Rounded.Close, contentDescription = "Remove ${setting.label}", tint = Palette.dim)
                }
            }
        }
        GhostButton("Add setting") { draft = draft.copy(settings = draft.settings + PresetSetting("", "")) }
        Spacer(Modifier.height(12.dp))
        PrimaryButton("Save preset", onClick = save)
    }
}

@Composable
private fun CodeChoice(label: String, value: Int?, names: Map<Int, String>, onPick: (Int?) -> Unit) {
    val options = listOf<Pair<String, () -> Unit>>("Not checked" to { onPick(null) }) +
        names.map { (code, name) -> name to { onPick(code) } }
    Choice(label, value?.let { names[it] ?: "Code $it" } ?: "Not checked", options)
}

@Composable
private fun Choice(label: String, current: String, options: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Card(Modifier.fillMaxWidth(), onClick = { open = true }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = Palette.dim, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text(current, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (name, pick) -> DropdownMenuItem(text = { Text(name) }, onClick = { open = false; pick() }) }
        }
    }
}

@Composable
private fun Digits(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = { v -> onChange(v.filter { it.isDigit() }.take(4)) },
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    )
}
