package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.core.CommandException
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.DumlCommands
import com.retweakeverything.osmoremote.protocol.DumlCommands.Param
import com.retweakeverything.osmoremote.protocol.DumlRequest
import com.retweakeverything.osmoremote.protocol.Shutter
import kotlinx.coroutines.delay

/** What happened to one setting. */
data class SettingResult(val name: String, val ok: Boolean, val detail: String)

/**
 * Sends a preset one setting at a time and records the camera's answer to each.
 * The commands come from other Osmo cameras, so nothing is assumed to work: a
 * parameter is read before it is written and read again afterwards. The camera
 * must already be in the preset's mode.
 */
class PresetApplier(private val request: suspend (DumlRequest) -> ByteArray?) {
    private val results = mutableListOf<SettingResult>()
    private var answered = false
    private var silent = 0

    suspend fun apply(p: Preset): List<SettingResult> {
        results.clear()
        results += SettingResult("Mode", true, p.mode.label)

        val video = p.mode == CameraMode.VIDEO
        val timelapse = p.mode == CameraMode.TIMELAPSE
        param("Pro mode", Param.PRO_MODE, 1)
        if ((video || timelapse) && p.resolution != null && p.fps != null) {
            command(
                "Resolution and frame rate",
                "${SettingLabels.resolutions[p.resolution]}, ${SettingLabels.frameRates[p.fps]}",
                DumlCommands.format(p.resolution, p.fps),
            )
        }
        if (video) p.eis?.let { param("Stabilisation", Param.STABILISATION, it, names = SettingLabels.stabilisation) }
        // Ultra Wide is not offered in every mode; Wide is the closest.
        p.fov?.let { param("FOV", Param.FOV, it, fallback = if (it == 0) 1 else null, names = SettingLabels.fov) }
        if (video) command("Colour", "Normal", DumlCommands.colour(0x3F), DumlCommands.colour(0x00))

        command("Exposure", if (p.manual) "Manual" else "Auto", DumlCommands.exposureMode(p.manual))
        if (p.manual) {
            p.shutter?.let { text ->
                val s = Shutter.parse(text)
                if (s == null) results += SettingResult("Shutter", false, "\"$text\" is not a shutter speed")
                else command("Shutter", text, DumlCommands.shutter(s))
            }
            p.iso?.let { command("ISO", "$it", DumlCommands.iso(3 + doublings(it, 100))) }
        } else {
            command("ISO", "Auto", DumlCommands.iso(0))
            p.isoMax?.let { param("Max ISO", Param.ISO_LIMIT, 4 + doublings(it, 800), names = SettingLabels.isoMax.mapKeys { e -> 4 + doublings(e.key, 800) }) }
            p.evThirds?.let { command("EV", SettingLabels.evLabel(it), DumlCommands.ev(it)) }
            if (video) p.shutterLimit?.let { param("Slowest shutter", Param.SHUTTER_LIMIT, it, names = SettingLabels.shutterLimits) }
        }
        p.kelvin?.let { command("White balance", if (it == 0) "Auto" else "${it}K", DumlCommands.whiteBalance(it)) }
        if (video) {
            p.sharpness?.let { sharpness(it) }
            p.noiseReduction?.let { command("Noise reduction", "$it", DumlCommands.noiseReduction(it)) }
        }
        if (timelapse && p.intervalTenths != null) {
            val duration = p.durationSeconds ?: 0
            command(
                "Interval and duration",
                "${SettingLabels.secondsLabel(p.intervalTenths)}, ${SettingLabels.durations[duration] ?: "${duration / 60} min"}",
                DumlCommands.timelapse(p.intervalTenths, duration),
            )
        }
        if (p.mode == CameraMode.PHOTO) {
            command("Photo size", "Large, 4:3", DumlCommands.photoLarge43())
            p.raw?.let { command("Photo format", if (it) "JPEG+RAW" else "JPEG", DumlCommands.photoStorage(it)) }
        }
        return results.toList()
    }

    private suspend fun ask(r: DumlRequest): ByteArray? {
        val reply = request(r)
        if (reply != null) answered = true
        else if (!answered && ++silent >= 3) {
            throw CommandException("the camera paired but ignores settings commands")
        }
        return reply
    }

    /**
     * An Action 4 knows the one-byte command but refused its value. When that
     * happens, use the shape the camera itself reports, and ask what it offers so
     * the log shows it.
     */
    private suspend fun sharpness(value: Int) {
        val refused = ask(DumlCommands.sharpness(value))?.firstOrNull()?.toInt()?.and(0xFF)
        if (refused == 0) { results += SettingResult("Sharpness", true, "$value"); return }
        val body = ask(DumlCommands.getSharpness())?.takeIf { it.size > 2 && it[0].toInt() == 0 }?.drop(1)?.toByteArray()
        if (body != null) {
            body[0] = value.toByte()
            if (ask(DumlCommands.sharpnessRaw(body))?.firstOrNull()?.toInt() == 0) { results += SettingResult("Sharpness", true, "$value"); return }
        }
        ask(DumlCommands.subscribe("camcap_sharpness", 0x69DF))
        ask(DumlCommands.subscribe("cam_image_effect", 0x69E0))
        delay(LISTEN_MS)
        results += SettingResult("Sharpness", false, refused?.let { DumlCommands.refusal(it) } ?: "no answer")
    }

    /** Sends [alternatives] in turn until one is accepted. */
    private suspend fun command(name: String, value: String, vararg alternatives: DumlRequest) {
        var problem = "no answer"
        for (r in alternatives) {
            val code = ask(r)?.firstOrNull()?.toInt()?.and(0xFF)
            if (code == 0) { results += SettingResult(name, true, value); return }
            problem = code?.let { DumlCommands.refusal(it) } ?: "no answer"
        }
        results += SettingResult(name, false, problem)
    }

    private suspend fun param(name: String, pid: Int, value: Int, fallback: Int? = null, names: Map<Int, String> = mapOf(0 to "Off", 1 to "On")) {
        fun label(v: Int) = names[v] ?: "code $v"
        suspend fun read() = ask(DumlCommands.getParam(pid))?.let { it to DumlCommands.paramValue(it, pid) }

        val before = read()
        // A camera that cannot report the parameter may use that number for something else: leave it alone.
        if (before?.second?.size != 1) {
            results += SettingResult(name, false, before?.let { DumlCommands.refusal(it.first.firstOrNull()?.toInt()?.and(0xFF) ?: 0) } ?: "no answer")
            return
        }
        if (before.second == listOf(value)) { results += SettingResult(name, true, "${label(value)}, already set"); return }
        var problem = "no answer"
        for (v in listOfNotNull(value, fallback)) {
            val code = ask(DumlCommands.setParam(pid, v))?.firstOrNull()?.toInt()?.and(0xFF)
            val after = read()?.second?.singleOrNull()
            if (after == v) { results += SettingResult(name, true, "${label(v)}, confirmed"); return }
            problem = when {
                code != null && code != 0 -> DumlCommands.refusal(code)
                after != null -> "still ${label(after)}"
                else -> "no answer"
            }
        }
        results += SettingResult(name, false, problem)
    }

    private fun doublings(value: Int, base: Int): Int = (value / base).countTrailingZeroBits()

    private companion object { const val LISTEN_MS = 800L }
}
