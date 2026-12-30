package com.retweakeverything.osmoremote.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.retweakeverything.osmoremote.core.ConnectionState
import java.time.ZonedDateTime

@Composable
fun ManageScreen(vm: MainViewModel, onShowLog: () -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val state by vm.connection.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val auto by vm.autoReconnect.collectAsStateWithLifecycle()
    val autoClock by vm.autoClock.collectAsStateWithLifecycle()
    val keep by vm.keepAlive.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val route by vm.route.collectAsStateWithLifecycle()
    val ready = state as? ConnectionState.Ready
    val device = state.device ?: vm.lastDevice()
    var confirmSleep by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(Palette.bg).verticalScroll(rememberScrollState()).padding(14.dp)) {
        IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
        Title("Camera")
        Subtitle(device?.let { "${it.name} · ${it.address}" } ?: "No camera selected yet.")

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatTile("Model", ready?.model?.label ?: device?.model?.label ?: "–", Modifier.weight(1f))
            StatTile("Battery", status?.takeIf { ready != null }?.let { "${it.batteryPercent}%" } ?: "–", Modifier.weight(1f))
        }
        Spacer(Modifier.height(14.dp))

        ToggleRow("Auto-reconnect", "Re-link silently if the connection drops.", auto) { vm.setAutoReconnect(it) }
        ToggleRow(
            "Keep alive in background",
            "Keeps the link up with a notification so the camera stays connected with the screen off. Running workflows always keep it alive.",
            keep,
        ) { vm.setKeepAlive(it) }

        SectionLabel("Camera clock")
        ToggleRow(
            "Set automatically",
            "Copies this phone's date, time and time zone to the camera with each preset, and once a day on connecting. Starts after it has worked once.",
            autoClock,
        ) { vm.setAutoClock(it) }
        val canSetClock = ready != null && busy == null && status?.sleeping != true && status?.isCapturing != true
        val context = LocalContext.current
        PrimaryButton(if (busy == "Setting the clock") "Setting…" else "Set to this phone's time now", enabled = canSetClock) { vm.setCameraClock() }
        Spacer(Modifier.height(10.dp))
        GhostButton("Choose date and time", enabled = canSetClock) { pickDateTime(context) { vm.setCameraClock(it) } }
        Spacer(Modifier.height(8.dp))

        SectionLabel("Quick Switch")
        val sayNames by vm.sayNames.collectAsStateWithLifecycle()
        ToggleRow(
            "Say preset names",
            "This phone says the preset's name when the camera changes slot. The camera's own voice can only say C1 to C5; turn off its voice prompts to hear just the names.",
            sayNames,
        ) { vm.setSayNames(it) }
        Spacer(Modifier.height(8.dp))

        SectionLabel("Power")
        Text(
            "Wake uses DJI's wake broadcast, which the camera only accepts from a fixed (public) Bluetooth address. " +
                "An ESP32 on USB has one; most phones do not. Needs camera firmware 01.04.08.10 or later.",
            color = Palette.dim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(bottom = 10.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton("Sleep", Modifier.weight(1f), enabled = ready != null && busy == null && status?.sleeping != true) { confirmSleep = true }
            GhostButton("Wake", Modifier.weight(1f), enabled = device != null && busy == null && status?.sleeping == true) { vm.wakeCamera() }
        }
        Spacer(Modifier.height(18.dp))
        if (state !is ConnectionState.Idle) GhostButton("Disconnect") { vm.disconnect(); onClose() }
        Spacer(Modifier.height(10.dp))
        if (device != null) DangerButton("Forget / unpair camera") { vm.forget(); onClose() }
        Spacer(Modifier.height(10.dp))
        GhostButton("View connection log", onClick = onShowLog)
        Spacer(Modifier.height(10.dp))
        GhostButton(if (busy == "Reading the camera") "Reading…" else "Read camera settings into the log", enabled = canSetClock) { vm.logCameraSettings() }
        Spacer(Modifier.height(10.dp))
        var confirmTest by remember { mutableStateOf(false) }
        GhostButton(if (busy == "Testing C5") "Testing…" else "Test overwriting C5", enabled = canSetClock) { confirmTest = true }
        if (confirmTest) AlertDialog(
            onDismissRequest = { confirmTest = false },
            title = { Text("Test overwriting C5?") },
            text = { Text("This sends the camera a command nobody has documented, to find a way of changing a slot without losing it from Quick Switch. It may replace or empty C5. Save all to the camera puts C5 back afterwards.") },
            confirmButton = { TextButton(onClick = { confirmTest = false; vm.tryOverwrite() }) { Text("Test") } },
            dismissButton = { TextButton(onClick = { confirmTest = false }) { Text("Cancel") } },
        )
        val testResult by vm.testResult.collectAsStateWithLifecycle()
        testResult?.let { text ->
            AlertDialog(
                onDismissRequest = { vm.dismissTestResult() },
                title = { Text("Test result") },
                text = { Text(text) },
                confirmButton = { TextButton(onClick = { vm.dismissTestResult() }) { Text("Close") } },
            )
        }
        Spacer(Modifier.height(10.dp))
        val uri = LocalUriHandler.current
        GhostButton("Source code, help and ESP32 firmware") { uri.openUri(Links.REPO) }
    }

    if (confirmSleep) AlertDialog(
        onDismissRequest = { confirmSleep = false },
        title = { Text("Put the camera to sleep?") },
        text = {
            Text(
                if (route.needsPhoneBluetooth) "This phone most likely cannot wake it again. You will need to press the camera's power button."
                else "If waking from this app does not work on your setup, press the camera's power button.",
            )
        },
        confirmButton = { TextButton(onClick = { confirmSleep = false; vm.sleepCamera() }) { Text("Sleep") } },
        dismissButton = { TextButton(onClick = { confirmSleep = false }) { Text("Cancel") } },
    )
}

/** The phone's own date picker followed by its time picker. */
private fun pickDateTime(context: Context, onPicked: (ZonedDateTime) -> Unit) {
    val now = ZonedDateTime.now()
    DatePickerDialog(
        context,
        { _, year, month, day ->
            TimePickerDialog(
                context,
                { _, hour, minute -> onPicked(ZonedDateTime.of(year, month + 1, day, hour, minute, 0, 0, now.zone)) },
                now.hour, now.minute, DateFormat.is24HourFormat(context),
            ).show()
        },
        now.year, now.monthValue - 1, now.dayOfMonth,
    ).show()
}

@Composable
fun LogScreen(vm: MainViewModel, onShare: (String) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val lines by vm.logs.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.scrollToItem(lines.lastIndex) }
    Column(Modifier.fillMaxSize().background(Palette.bg).padding(14.dp)) {
        Row {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onShare(lines.joinToString("\n")) }) { Text("Share") }
        }
        Title("Connection log")
        LazyColumn(state = list, modifier = Modifier.fillMaxWidth().weight(1f)) {
            items(lines) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Palette.dim, lineHeight = 15.sp) }
        }
    }
}
