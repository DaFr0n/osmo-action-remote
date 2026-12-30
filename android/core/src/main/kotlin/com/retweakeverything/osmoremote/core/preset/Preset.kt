package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CameraStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A setting the camera does not report over Bluetooth, kept as a written record. */
@Serializable
data class PresetSetting(val label: String, val value: String)

/**
 * What one of the camera's custom modes should contain. The camera offers no
 * command to write these, so the app keeps the record, switches between them
 * and compares what the camera does report. A null field is not compared.
 */
@Serializable
data class Preset(
    /** 1-5 for C1-C5, or 0 for the camera's normal [mode] outside the custom modes. */
    val slot: Int,
    val name: String,
    val mode: CameraMode,
    val resolution: Int? = null,
    val fps: Int? = null,
    val eis: Int? = null,
    val intervalSeconds: Int? = null,
    val durationMinutes: Int? = null,
    val settings: List<PresetSetting> = emptyList(),
) {
    val slotLabel: String get() = if (slot == 0) mode.label else "C$slot"
}

/** Names for the codes in DJI's status push. */
object StatusLabels {
    val resolutions: Map<Int, String> = linkedMapOf(
        16 to "4K 16:9", 103 to "4K 4:3", 109 to "4K 9:16",
        45 to "2.7K 16:9", 95 to "2.7K 4:3", 67 to "2.7K 9:16",
        10 to "1080p 16:9", 66 to "1080p 9:16",
    )
    val frameRates: Map<Int, String> = linkedMapOf(
        1 to "24fps", 2 to "25fps", 3 to "30fps", 4 to "48fps", 5 to "50fps",
        6 to "60fps", 10 to "100fps", 7 to "120fps", 19 to "200fps", 8 to "240fps",
    )
    val stabilisation: Map<Int, String> = linkedMapOf(
        0 to "Off", 1 to "RockSteady", 3 to "RockSteady+", 2 to "HorizonSteady", 4 to "HorizonBalancing",
    )
}

private fun Map<Int, String>.name(code: Int) = this[code] ?: "code $code"

/** True when the camera is currently in this preset's slot. */
fun Preset.isActive(status: CameraStatus): Boolean =
    if (slot == 0) status.customMode == 0 && status.modeCode == mode.code else status.customMode == slot

/** Differences between the preset and what the camera reports, in plain words. */
fun Preset.mismatches(status: CameraStatus): List<String> = buildList {
    if (status.modeCode != mode.code) {
        add("Mode is ${status.modeLabel}, expected ${mode.label}")
        return@buildList // the other fields mean different things in another mode
    }
    if (mode == CameraMode.VIDEO) {
        resolution?.let { if (it != status.videoResolution) add("Resolution is ${StatusLabels.resolutions.name(status.videoResolution)}, expected ${StatusLabels.resolutions.name(it)}") }
        fps?.let { if (it != status.fpsIndex) add("Frame rate is ${StatusLabels.frameRates.name(status.fpsIndex)}, expected ${StatusLabels.frameRates.name(it)}") }
        eis?.let { if (it != status.eisMode) add("Stabilisation is ${StatusLabels.stabilisation.name(status.eisMode)}, expected ${StatusLabels.stabilisation.name(it)}") }
    }
    if (mode == CameraMode.TIMELAPSE) {
        intervalSeconds?.let { if (it * 10 != status.timelapseIntervalTenths) add("Interval is ${status.timelapseIntervalTenths / 10.0}s, expected ${it}s") }
        durationMinutes?.let { if (it * 60 != status.timelapseDurationSeconds) add("Duration is ${status.timelapseDurationSeconds / 60} min, expected $it min") }
    }
}

/** One line of what the camera reports for its current mode. */
fun CameraStatus.describeSettings(): String = when (mode) {
    CameraMode.VIDEO -> listOf(
        StatusLabels.resolutions.name(videoResolution), StatusLabels.frameRates.name(fpsIndex), StatusLabels.stabilisation.name(eisMode),
    ).joinToString(" · ")
    CameraMode.TIMELAPSE -> "Interval ${timelapseIntervalTenths / 10.0}s"
    else -> modeLabel
}

object PresetJson {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun encodeAll(presets: List<Preset>): String = json.encodeToString(ListSerializer(Preset.serializer()), presets)
    fun decodeAll(text: String): List<Preset> = json.decodeFromString(ListSerializer(Preset.serializer()), text)
}

/** Starting set for hill days; every field can be edited in the app. */
object DefaultPresets {
    private fun settings(vararg pairs: Pair<String, String>) = pairs.map { PresetSetting(it.first, it.second) }

    val all: List<Preset> = listOf(
        Preset(
            1, "Everyday", CameraMode.VIDEO, resolution = 16, fps = 3, eis = 1,
            settings = settings(
                "FOV" to "Wide", "Exposure" to "Auto", "EV" to "-0.3", "Shutter" to "Auto", "ISO" to "100–1600", "WB" to "5500K",
                "Colour" to "Normal", "Sharpness" to "-1", "Noise reduction" to "0", "Low-light" to "Off",
            ),
        ),
        Preset(
            2, "Scramble", CameraMode.VIDEO, resolution = 103, fps = 6, eis = 1,
            settings = settings(
                "FOV" to "Wide", "Exposure" to "Auto", "EV" to "-0.3", "Shutter" to "1/240–1/8000", "ISO" to "100–1600", "WB" to "5500K",
                "Colour" to "Normal", "Sharpness" to "-1", "Noise reduction" to "0", "Low-light" to "Off",
            ),
        ),
        Preset(
            3, "Dusk", CameraMode.VIDEO, resolution = 16, fps = 3, eis = 1,
            settings = settings(
                "FOV" to "Wide", "Exposure" to "Auto", "EV" to "0", "Shutter" to "1/120–1/8000", "ISO" to "100–3200", "WB" to "4200K",
                "Colour" to "Normal", "Sharpness" to "-1", "Noise reduction" to "+1", "Low-light" to "Off (Auto if standing still)",
            ),
        ),
        Preset(
            4, "Sunset", CameraMode.TIMELAPSE, intervalSeconds = 3, durationMinutes = 60,
            settings = settings(
                "Resolution" to "4K 16:9, 30fps", "FOV" to "Wide", "Exposure" to "Auto", "EV" to "-0.7", "Shutter" to "Auto",
                "ISO" to "100–800", "WB" to "5500K",
            ),
        ),
        Preset(
            5, "Astro", CameraMode.TIMELAPSE, intervalSeconds = 25,
            settings = settings(
                "Resolution" to "4K 16:9, 30fps", "FOV" to "Ultra Wide (or Wide)", "Exposure" to "Manual", "Shutter" to "20s",
                "ISO" to "3200 (800 with a bright moon)", "WB" to "4000K", "Duration" to "∞",
            ),
        ),
        Preset(
            0, "Summit photos", CameraMode.PHOTO,
            settings = settings(
                "Format" to "4:3, JPEG+RAW", "FOV" to "Standard (Dewarp)", "Exposure" to "Auto", "EV" to "-0.3", "ISO" to "100–800", "WB" to "Auto",
            ),
        ),
    )
}
