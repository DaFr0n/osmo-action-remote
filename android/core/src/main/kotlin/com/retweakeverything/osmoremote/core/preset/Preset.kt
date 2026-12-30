package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.CameraStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A complete set of camera settings the app can send. A null field is left as it is on the camera. */
@Serializable
data class Preset(
    val id: String,
    val name: String,
    val mode: CameraMode,
    /** 1-5 when this preset belongs in C1-C5 on the camera, or 0. */
    val slot: Int = 0,
    val resolution: Int? = null,
    val fps: Int? = null,
    val eis: Int? = null,
    val fov: Int? = null,
    val manual: Boolean = false,
    /** Auto exposure: compensation in thirds of a stop. */
    val evThirds: Int? = null,
    /** Auto exposure: highest ISO. */
    val isoMax: Int? = null,
    /** Auto exposure: slowest shutter, a key of [SettingLabels.shutterLimits]. */
    val shutterLimit: Int? = null,
    /** Manual exposure: "1/240" or "20s". */
    val shutter: String? = null,
    /** Manual exposure: ISO. */
    val iso: Int? = null,
    /** 0 is Auto. */
    val kelvin: Int? = null,
    val sharpness: Int? = null,
    val noiseReduction: Int? = null,
    val intervalTenths: Int? = null,
    /** 0 is unlimited. */
    val durationSeconds: Int? = null,
    val raw: Boolean? = null,
    val notes: String = "",
)

/** Names for the camera's setting codes. */
object SettingLabels {
    val resolutions: Map<Int, String> = linkedMapOf(
        16 to "4K 16:9", 103 to "4K 4:3", 109 to "4K 9:16",
        45 to "2.7K 16:9", 95 to "2.7K 4:3", 67 to "2.7K 9:16",
        10 to "1080p 16:9", 66 to "1080p 9:16",
    )
    val frameRates: Map<Int, String> = linkedMapOf(
        1 to "24fps", 2 to "25fps", 3 to "30fps", 4 to "48fps", 5 to "50fps", 6 to "60fps", 10 to "100fps", 7 to "120fps",
    )
    val stabilisation: Map<Int, String> = linkedMapOf(
        0 to "Off", 1 to "RockSteady", 3 to "RockSteady+", 2 to "HorizonSteady", 4 to "HorizonBalancing",
    )
    val fov: Map<Int, String> = linkedMapOf(0 to "Ultra Wide", 1 to "Wide", 2 to "Standard (Dewarp)")
    val shutterLimits: Map<Int, String> = linkedMapOf(0 to "Auto", 1 to "1/100", 2 to "1/200", 3 to "1/400", 4 to "1/800", 5 to "1/1600")
    val isoMax: Map<Int, String> = listOf(800, 1600, 3200, 6400, 12800).associateWith { "$it" }
    val iso: Map<Int, String> = listOf(100, 200, 400, 800, 1600, 3200, 6400, 12800).associateWith { "$it" }
    val ev: Map<Int, String> = (6 downTo -6).associateWith { evLabel(it) }
    val adjust: Map<Int, String> = (2 downTo -2).associateWith { if (it > 0) "+$it" else "$it" }

    /** Intervals the camera offers, in tenths of a second. */
    val intervals: Map<Int, String> = listOf(5, 10, 20, 30, 40, 50, 60, 80, 100, 150, 200, 250, 300, 400).associateWith { secondsLabel(it) }
    val durations: Map<Int, String> = linkedMapOf(
        0 to "Unlimited", 300 to "5 min", 600 to "10 min", 1200 to "20 min", 1800 to "30 min",
        3600 to "1 hour", 7200 to "2 hours", 10800 to "3 hours", 18000 to "5 hours",
    )

    fun evLabel(thirds: Int): String {
        val a = kotlin.math.abs(thirds)
        val text = "${a / 3}" + listOf(".0", ".3", ".7")[a % 3]
        return if (thirds > 0) "+$text" else if (thirds < 0) "-$text" else "0"
    }

    fun secondsLabel(tenths: Int): String = if (tenths % 10 == 0) "${tenths / 10}s" else "${tenths / 10.0}s"
}

private fun Map<Int, String>.name(code: Int) = this[code] ?: "code $code"

/** Differences between the preset and what the camera reports, in plain words. */
fun Preset.mismatches(status: CameraStatus): List<String> = buildList {
    if (status.modeCode != mode.code) {
        add("Mode is ${status.modeLabel}, expected ${mode.label}")
        return@buildList // the other fields mean different things in another mode
    }
    if (mode == CameraMode.VIDEO) {
        resolution?.let { if (it != status.videoResolution) add("Resolution is ${SettingLabels.resolutions.name(status.videoResolution)}, expected ${SettingLabels.resolutions.name(it)}") }
        fps?.let { if (it != status.fpsIndex) add("Frame rate is ${SettingLabels.frameRates.name(status.fpsIndex)}, expected ${SettingLabels.frameRates.name(it)}") }
        eis?.let { if (it != status.eisMode) add("Stabilisation is ${SettingLabels.stabilisation.name(status.eisMode)}, expected ${SettingLabels.stabilisation.name(it)}") }
    }
    if (mode == CameraMode.TIMELAPSE) {
        intervalTenths?.let { if (it != status.timelapseIntervalTenths) add("Interval is ${SettingLabels.secondsLabel(status.timelapseIntervalTenths)}, expected ${SettingLabels.secondsLabel(it)}") }
        // How the camera reports "unlimited" is not documented, so 0 is not compared.
        durationSeconds?.takeIf { it > 0 }?.let { if (it != status.timelapseDurationSeconds) add("Duration is ${status.timelapseDurationSeconds / 60} min, expected ${it / 60} min") }
    }
}

/** One line of what the camera reports for its current mode. */
fun CameraStatus.describeSettings(): String = when (mode) {
    CameraMode.VIDEO -> listOf(
        SettingLabels.resolutions.name(videoResolution), SettingLabels.frameRates.name(fpsIndex), SettingLabels.stabilisation.name(eisMode),
    ).joinToString(" · ")
    CameraMode.TIMELAPSE -> "Interval ${SettingLabels.secondsLabel(timelapseIntervalTenths)}"
    else -> modeLabel
}

/** Label and value of every setting this preset sends, for display. */
fun Preset.rows(): List<Pair<String, String>> = buildList {
    fun row(label: String, value: String?) { if (value != null) add(label to value) }
    val video = mode == CameraMode.VIDEO
    if (mode != CameraMode.PHOTO) {
        row("Resolution", resolution?.let { SettingLabels.resolutions.name(it) })
        row("Frame rate", fps?.let { SettingLabels.frameRates.name(it) })
    }
    if (video) row("Stabilisation", eis?.let { SettingLabels.stabilisation.name(it) })
    row("FOV", fov?.let { SettingLabels.fov.name(it) })
    if (mode == CameraMode.TIMELAPSE) {
        row("Interval", intervalTenths?.let { SettingLabels.secondsLabel(it) })
        row("Duration", durationSeconds?.let { SettingLabels.durations[it] ?: "${it / 60} min" })
    }
    if (mode == CameraMode.PHOTO) row("Format", raw?.let { if (it) "JPEG+RAW" else "JPEG" })
    row("Exposure", if (manual) "Manual" else "Auto")
    if (manual) {
        row("Shutter", shutter)
        row("ISO", iso?.toString())
    } else {
        row("EV", evThirds?.let { SettingLabels.evLabel(it) })
        row("Max ISO", isoMax?.toString())
        if (video) row("Slowest shutter", shutterLimit?.let { SettingLabels.shutterLimits.name(it) })
    }
    row("White balance", kelvin?.let { if (it == 0) "Auto" else "${it}K" })
    if (mode != CameraMode.PHOTO) {
        row("Sharpness", sharpness?.toString())
        row("Noise reduction", noiseReduction?.toString())
    }
}

object PresetJson {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun encodeAll(presets: List<Preset>): String = json.encodeToString(ListSerializer(Preset.serializer()), presets)
    fun decodeAll(text: String): List<Preset> = json.decodeFromString(ListSerializer(Preset.serializer()), text)
}

/** Starting set for hill days; every field can be edited in the app. */
object DefaultPresets {
    val all: List<Preset> = listOf(
        Preset(
            "everyday", "Everyday", CameraMode.VIDEO, slot = 1, resolution = 16, fps = 3, eis = 1, fov = 1,
            evThirds = -1, isoMax = 1600, shutterLimit = 0, kelvin = 5500, sharpness = -1, noiseReduction = 0,
        ),
        Preset(
            "scramble", "Scramble", CameraMode.VIDEO, slot = 2, resolution = 103, fps = 6, eis = 1, fov = 1,
            evThirds = -1, isoMax = 1600, shutterLimit = 2, kelvin = 5500, sharpness = -1, noiseReduction = 0,
        ),
        Preset(
            "dusk", "Dusk", CameraMode.VIDEO, slot = 3, resolution = 16, fps = 3, eis = 1, fov = 1,
            evThirds = 0, isoMax = 3200, shutterLimit = 1, kelvin = 4200, sharpness = -1, noiseReduction = 1,
            notes = "Low-light enhancement: off when walking, Auto when standing still. Set it on the camera.",
        ),
        Preset(
            "sunset", "Sunset", CameraMode.TIMELAPSE, slot = 4, resolution = 16, fps = 3, fov = 1,
            evThirds = -2, isoMax = 800, kelvin = 5500, sharpness = -1, noiseReduction = 0, intervalTenths = 30, durationSeconds = 3600,
        ),
        Preset(
            "astro", "Astro", CameraMode.TIMELAPSE, slot = 5, resolution = 16, fps = 3, fov = 0,
            manual = true, shutter = "20s", iso = 3200, kelvin = 4000, sharpness = -1, noiseReduction = 0, intervalTenths = 250, durationSeconds = 0,
            notes = "ISO 800 with a bright moon. Use a USB power bank overnight.",
        ),
        Preset(
            "summit", "Summit photos", CameraMode.PHOTO, fov = 2,
            evThirds = -1, isoMax = 800, kelvin = 0, raw = true,
        ),
    )
}
