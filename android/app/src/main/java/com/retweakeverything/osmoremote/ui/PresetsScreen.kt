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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.MoreVert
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.retweakeverything.osmoremote.core.ConnectionState
import com.retweakeverything.osmoremote.core.preset.Preset
import com.retweakeverything.osmoremote.core.preset.SettingLabels
import com.retweakeverything.osmoremote.core.preset.describeSettings
import com.retweakeverything.osmoremote.core.preset.mismatches
import com.retweakeverything.osmoremote.core.preset.rows
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CameraStatus
import com.retweakeverything.osmoremote.protocol.Shutter

@Composable
fun PresetsScreen(vm: MainViewModel, onEdit: (Preset) -> Unit) {
    val presets by vm.presets.collectAsStateWithLifecycle()
    val state by vm.connection.collectAsStateWithLifecycle()
    val latest by vm.status.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val report by vm.report.collectAsStateWithLifecycle()
    val allReport by vm.allReport.collectAsStateWithLifecycle()
    var confirmAll by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var confirmSave by remember { mutableStateOf<Int?>(null) }
    var confirmStore by remember { mutableStateOf<Preset?>(null) }
    // Presets can be edited without a camera; only sending them needs one.
    val status = latest.takeIf { state is ConnectionState.Ready }
    val canSend = status != null && busy == null && !status.isCapturing && !status.sleeping

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Title("Presets")
        Subtitle("Save sends a preset to the camera and stores it in its C slot. Apply sends it without storing it. Both use the camera's Wi-Fi and take about half a minute.")

        if (status == null) {
            Text(busy?.let { "$it… The remote reconnects by itself afterwards." } ?: "Connect to the camera to apply a preset.", color = Palette.dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp))
        } else {
            val slot = if (status.customMode == 0) "no C slot" else "C${status.customMode}"
            Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column {
                    Text((busy ?: "Camera now").uppercase(), fontSize = 11.sp, color = if (busy != null) Palette.accent else Palette.dim, letterSpacing = 0.4.sp)
                    Text("${status.modeLabel} · $slot", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(status.describeSettings(), fontSize = 13.sp, color = Palette.dim)
                }
            }
        }

        val slots = presets.map { it.slot }.filter { it != 0 }.distinct().sorted()
        if (slots.isNotEmpty()) {
            PrimaryButton("Save all to the camera", enabled = canSend) { confirmAll = true }
            Spacer(Modifier.height(12.dp))
        }
        presets.forEach { preset ->
            PresetCard(
                preset, canSend,
                onStore = { confirmStore = preset },
                onApply = { vm.applyPreset(preset) },
                onEdit = { onEdit(preset) },
                menu = buildList {
                    if (preset.slot != 0) add("Switch camera to C${preset.slot}" to { vm.switchToSlot(preset.slot) })
                    add("Duplicate" to { onEdit(vm.newPreset(preset)) })
                    add("Delete" to { vm.deletePreset(preset) })
                },
            )
        }
        Spacer(Modifier.height(4.dp))
        PrimaryButton("Add preset") { onEdit(vm.newPreset()) }
        Spacer(Modifier.height(10.dp))
        GhostButton("Reset to the original presets") { confirmReset = true }
    }

    report?.let { r ->
        ReportDialog(
            r, status,
            onSaveToSlot = { vm.dismissReport(); confirmSave = r.preset.slot },
            onDismiss = { vm.dismissReport() },
        )
    }
    confirmSave?.let { slot ->
        AlertDialog(
            onDismissRequest = { confirmSave = null },
            title = { Text("Save to C$slot?") },
            text = { Text("The camera's current settings are stored in C$slot, replacing what is there.") },
            confirmButton = { TextButton(onClick = { confirmSave = null; vm.saveToSlot(slot) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { confirmSave = null }) { Text("Cancel") } },
        )
    }
    allReport?.let { all ->
        AlertDialog(
            onDismissRequest = { vm.dismissAllReport() },
            title = { Text("${all.count { it.stored }} of ${all.size} presets on the camera") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    all.forEach { r ->
                        Text(
                            "${if (r.stored) "✓" else "✗"} C${r.preset.slot} ${r.preset.name}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            color = if (r.stored) Palette.text else Palette.warn, modifier = Modifier.padding(top = 6.dp),
                        )
                        if (r.stored) Text(if (r.rewritten) "Saved" else "Already up to date", color = Palette.dim, fontSize = 13.sp)
                        r.results.filterNot { it.ok }.forEach { Text("✗ ${it.name}: ${it.detail}", color = Palette.warn, fontSize = 13.sp, lineHeight = 18.sp) }
                    }
                    val rewritten = all.filter { it.stored && it.rewritten }
                    if (rewritten.isNotEmpty()) Text(
                        "Check Quick Switch on the camera for ${rewritten.joinToString(", ") { "C${it.preset.slot}" }}.",
                        color = Palette.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp),
                    )
                }
            },
            confirmButton = { TextButton(onClick = { vm.dismissAllReport() }) { Text("Close") } },
        )
    }
    if (confirmAll) AlertDialog(
        onDismissRequest = { confirmAll = false },
        title = { Text("Save all presets to the camera?") },
        text = { Text("Save changes only writes the slots that differ from your presets. Rewrite all writes every slot again, which may put them back in Quick Switch. Both replace what the camera has in ${presets.map { it.slot }.filter { it != 0 }.distinct().sorted().joinToString(", ") { "C$it" }}. Keep the app open and the camera on.") },
        confirmButton = { TextButton(onClick = { confirmAll = false; vm.saveAllToCamera() }) { Text("Save changes") } },
        dismissButton = { TextButton(onClick = { confirmAll = false; vm.saveAllToCamera(rewrite = true) }) { Text("Rewrite all") } },
    )
    confirmStore?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmStore = null },
            title = { Text("Save ${p.name} to C${p.slot}?") },
            text = { Text("This replaces what the camera has in C${p.slot}.") },
            confirmButton = { TextButton(onClick = { confirmStore = null; vm.applyPreset(p, store = true) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { confirmStore = null }) { Text("Cancel") } },
        )
    }
    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("Reset all presets?") },
        text = { Text("Your edits and added presets in the app will be lost. The camera is not changed.") },
        confirmButton = { TextButton(onClick = { confirmReset = false; vm.resetPresets() }) { Text("Reset") } },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
    )
}

@Composable
private fun ReportDialog(report: MainViewModel.ApplyReport, status: CameraStatus?, onSaveToSlot: () -> Unit, onDismiss: () -> Unit) {
    val failed = report.results.filterNot { it.ok }
    val differences = status?.let { report.preset.mismatches(it) }.orEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    report.stored && failed.isNotEmpty() -> "Saved to C${report.preset.slot} without ${failed.size} of the settings"
                    report.stored -> "${report.preset.name} saved to C${report.preset.slot}"
                    failed.isNotEmpty() -> "${failed.size} of ${report.results.size} settings not applied"
                    differences.isNotEmpty() -> "Accepted, but the camera shows something else"
                    else -> "${report.preset.name} applied"
                },
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // Failures first: they are what the user has to act on.
                (failed + report.results.filter { it.ok }).forEach { r ->
                    Text(
                        "${if (r.ok) "✓" else "✗"} ${r.name}: ${r.detail}",
                        color = if (r.ok) Palette.text else Palette.warn, fontSize = 13.sp, lineHeight = 18.sp,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                differences.forEach { Text(it, color = Palette.warn, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
                if (failed.isNotEmpty()) Text(
                    if (report.stored) "To include the ones marked ✗, set them on the camera, then tap Save again." else "Set the ones marked ✗ on the camera itself.", color = Palette.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            if (report.preset.slot != 0) TextButton(onClick = onSaveToSlot) { Text(if (report.stored) "Save again" else "Save to C${report.preset.slot}") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun PresetCard(preset: Preset, canSend: Boolean, onStore: () -> Unit, onApply: () -> Unit, onEdit: () -> Unit, menu: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(bottom = 10.dp), onClick = { open = !open }) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(AppIcons.mode(preset.mode))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (preset.slot == 0) preset.name else "C${preset.slot} · ${preset.name}", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(preset.summary(), fontSize = 12.sp, color = Palette.dim)
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More", tint = Palette.dim) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        menu.forEach { (label, action) -> DropdownMenuItem(text = { Text(label) }, onClick = { menuOpen = false; action() }) }
                    }
                }
            }
            if (open) {
                Spacer(Modifier.height(10.dp))
                preset.rows().forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(label, color = Palette.dim, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.2f))
                    }
                }
                if (preset.notes.isNotBlank()) Text(preset.notes, color = Palette.dim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 6.dp))
            }
            Spacer(Modifier.height(10.dp))
            if (preset.slot != 0) {
                GhostButton("Save to C${preset.slot}", Modifier.fillMaxWidth(), enabled = canSend, onClick = onStore)
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GhostButton("Apply", Modifier.weight(1f), enabled = canSend, onClick = onApply)
                GhostButton("Edit", Modifier.weight(1f), onClick = onEdit)
            }
        }
    }
}

private fun Preset.summary(): String = (listOf(mode.label) + rows().take(3).map { it.second }).joinToString(" · ")

@Composable
fun PresetEditorScreen(initial: Preset, onSave: (Preset) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    var draft by remember { mutableStateOf(initial) }
    val video = draft.mode == CameraMode.VIDEO
    val timelapse = draft.mode == CameraMode.TIMELAPSE
    val shutterOk = !draft.manual || draft.shutter.isNullOrBlank() || Shutter.parse(draft.shutter.orEmpty()) != null
    val save = {
        onSave(draft.copy(name = draft.name.trim().ifEmpty { "Untitled" }, shutter = draft.shutter?.trim()?.ifEmpty { null }, notes = draft.notes.trim()))
    }

    Column(Modifier.fillMaxSize().background(Palette.bg).verticalScroll(rememberScrollState()).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = save, enabled = shutterOk) { Text("Save", fontWeight = FontWeight.SemiBold) }
        }
        Title("Edit preset")
        OutlinedTextField(
            draft.name, { draft = draft.copy(name = it) }, singleLine = true, label = { Text("Name") },
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        )
        Choice("Camera slot", if (draft.slot == 0) "None" else "C${draft.slot}", (0..5).map { n -> (if (n == 0) "None" else "C$n") to { draft = draft.copy(slot = n) } })

        SectionLabel("Shooting")
        Choice("Mode", draft.mode.label, listOf(CameraMode.VIDEO, CameraMode.TIMELAPSE, CameraMode.PHOTO).map { it.label to { draft = draft.copy(mode = it) } })
        if (video || timelapse) {
            CodeChoice("Resolution", draft.resolution, SettingLabels.resolutions) { draft = draft.copy(resolution = it) }
            CodeChoice("Frame rate", draft.fps, SettingLabels.frameRates) { draft = draft.copy(fps = it) }
        }
        if (video) CodeChoice("Stabilisation", draft.eis, SettingLabels.stabilisation) { draft = draft.copy(eis = it) }
        CodeChoice("FOV", draft.fov, SettingLabels.fov) { draft = draft.copy(fov = it) }
        if (timelapse) {
            CodeChoice("Interval", draft.intervalTenths, SettingLabels.intervals) { draft = draft.copy(intervalTenths = it) }
            CodeChoice("Duration", draft.durationSeconds, SettingLabels.durations) { draft = draft.copy(durationSeconds = it) }
        }
        if (draft.mode == CameraMode.PHOTO) {
            Choice(
                "Format", draft.raw?.let { if (it) "JPEG+RAW" else "JPEG" } ?: LEAVE,
                listOf(LEAVE to { draft = draft.copy(raw = null) }, "JPEG" to { draft = draft.copy(raw = false) }, "JPEG+RAW" to { draft = draft.copy(raw = true) }),
            )
        }

        SectionLabel("Exposure")
        Choice("Exposure", if (draft.manual) "Manual" else "Auto", listOf("Auto" to { draft = draft.copy(manual = false) }, "Manual" to { draft = draft.copy(manual = true) }))
        if (draft.manual) {
            OutlinedTextField(
                draft.shutter.orEmpty(), { draft = draft.copy(shutter = it) }, singleLine = true, isError = !shutterOk,
                label = { Text("Shutter, for example 1/240 or 20s") }, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            CodeChoice("ISO", draft.iso, SettingLabels.iso) { draft = draft.copy(iso = it) }
        } else {
            CodeChoice("EV", draft.evThirds, SettingLabels.ev) { draft = draft.copy(evThirds = it) }
            CodeChoice("Max ISO", draft.isoMax, SettingLabels.isoMax) { draft = draft.copy(isoMax = it) }
            if (video) CodeChoice("Slowest shutter", draft.shutterLimit, SettingLabels.shutterLimits) { draft = draft.copy(shutterLimit = it) }
        }

        SectionLabel("Image")
        CodeChoice("White balance", draft.kelvin, kelvins) { draft = draft.copy(kelvin = it) }
        if (video || timelapse) {
            CodeChoice("Sharpness", draft.sharpness, SettingLabels.adjust) { draft = draft.copy(sharpness = it) }
            CodeChoice("Noise reduction", draft.noiseReduction, SettingLabels.adjust.filterKeys { it < 2 }) { draft = draft.copy(noiseReduction = it) }
        }
        OutlinedTextField(
            draft.notes, { draft = draft.copy(notes = it) }, label = { Text("Notes") }, minLines = 2,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
        Spacer(Modifier.height(8.dp))
        PrimaryButton("Save preset", enabled = shutterOk, onClick = save)
    }
}

private const val LEAVE = "Leave as is"

private val kelvins: Map<Int, String> = mapOf(0 to "Auto") +
    (listOf(2500, 3000, 3200, 3500, 3800, 4000, 4200, 4500, 4800, 5000, 5200, 5500, 5800, 6000, 6500, 7000, 7500, 8000, 9000, 10000).associateWith { "${it}K" })

@Composable
private fun CodeChoice(label: String, value: Int?, names: Map<Int, String>, onPick: (Int?) -> Unit) {
    val options = listOf<Pair<String, () -> Unit>>(LEAVE to { onPick(null) }) +
        names.map { (code, name) -> name to { onPick(code) } }
    Choice(label, value?.let { names[it] ?: "$it" } ?: LEAVE, options)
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
