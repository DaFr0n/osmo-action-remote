package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.core.CommandException
import com.retweakeverything.osmoremote.core.SettingsChannel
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
class PresetApplier(private val channel: SettingsChannel) {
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
        if (video) colourNormal()

        command("Exposure", if (p.manual) "Manual" else "Auto", DumlCommands.exposureMode(p.manual))
        if (p.manual) {
            p.shutter?.let { text ->
                val s = Shutter.parse(text)
                if (s == null) results += SettingResult("Shutter", false, "\"$text\" is not a shutter speed")
                else command("Shutter", text, DumlCommands.shutter(s), alreadySet = {
                    val v = channel.reported("cam_expo_param")
                    v != null && v.size > 7 && v[7].toInt() == 4 && shows(v, s)
                })
            }
            p.iso?.let { command("ISO", "$it", DumlCommands.iso(3 + doublings(it, 100))) }
        } else {
            command("ISO", "Auto", DumlCommands.iso(0))
            p.isoMax?.let { param("Max ISO", Param.ISO_LIMIT, 4 + doublings(it, 800), names = SettingLabels.isoMax.mapKeys { e -> 4 + doublings(e.key, 800) }) }
            p.evThirds?.let { command("EV", SettingLabels.evLabel(it), DumlCommands.ev(it)) }
            if (video) p.shutterLimit?.let { param("Slowest shutter", Param.SHUTTER_LIMIT, it, names = SettingLabels.shutterLimits) }
        }
        p.kelvin?.let { command("White balance", if (it == 0) "Auto" else "${it}K", DumlCommands.whiteBalance(it)) }
        if (p.mode != CameraMode.PHOTO && (p.sharpness != null || p.noiseReduction != null) && customAdjustment(required = video)) {
            p.sharpness?.let { command("Sharpness", "$it", DumlCommands.sharpness(it)) }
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
            // An Action 4 has a single 4:3 size and refuses the Action 6's code for L.
            command("Photo size", "4:3", DumlCommands.photo43(4), DumlCommands.photo43(3))
            p.raw?.let { command("Photo format", if (it) "JPEG+RAW" else "JPEG", DumlCommands.photoStorage(it)) }
        }
        return results.toList()
    }

    /**
     * True only when the camera confirms every value of [p]: anything it does not
     * report counts as different.
     */
    suspend fun holds(p: Preset): Boolean {
        fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
        fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        if (p.mode != CameraMode.VIDEO && p.mode != CameraMode.TIMELAPSE) return false
        val format = channel.reported("cam_video_param_v2")?.takeIf { it.size > 1 } ?: return false
        if (format.u8(0) != p.resolution || format.u8(1) != p.fps) return false
        val exposure = channel.reported("cam_expo_param")?.takeIf { it.size > 7 } ?: return false
        if (p.manual) {
            val s = p.shutter?.let { Shutter.parse(it) } ?: return false
            if (!shows(exposure, s)) return false
            if (p.iso == null || exposure.u8(5) != 3 + doublings(p.iso, 100)) return false
        }
        if (p.kelvin != 0 && (channel.reported("cam_image_effect")?.size ?: 0) <= 11) return false
        if (p.kelvin == 0 && channel.reported("cam_image_effect")?.takeIf { it.size > 9 }?.u8(9) != 0) return false
        if (p.mode == CameraMode.TIMELAPSE) {
            val lapse = channel.reported("cam_lapse_param")?.takeIf { it.size > 8 } ?: return false
            if (lapse.u16(1) != p.intervalTenths || lapse.u16(5) + (lapse.u16(7) shl 16) != (p.durationSeconds ?: 0)) return false
        } else {
            val answers = listOf(Param.STABILISATION, Param.FOV, Param.SHUTTER_LIMIT).map { pid -> channel.request(DumlCommands.getParam(pid), attempts = 1)?.let { DumlCommands.paramValue(it, pid) } }
            if (answers.any { it?.size != 1 }) return false
        }
        return differences(p).isEmpty()
    }

    /** Whether a `cam_expo_param` value holds shutter speed [s]. */
    private fun shows(exposure: ByteArray, s: Shutter): Boolean {
        val whole = (exposure[2].toInt() and 0xFF) or ((exposure[3].toInt() and 0xFF) shl 8)
        return whole == (s.whole or if (s.reciprocal) 0x8000 else 0) && (exposure[4].toInt() and 0xFF) == s.decimal
    }

    /** What the camera shows now that differs from [p]. Only compares what it reports; changes nothing. */
    suspend fun differences(p: Preset): List<String> = buildList {
        suspend fun compare(name: String, pid: Int, want: Int?) {
            val now = want?.let { channel.request(DumlCommands.getParam(pid), attempts = 1)?.let { DumlCommands.paramValue(it, pid) }?.singleOrNull() } ?: return
            if (now != want) add("$name (code $now, expected $want)")
        }
        suspend fun compareSigned(name: String, r: DumlRequest, want: Int?) {
            val now = want?.let { channel.request(r, attempts = 1)?.takeIf { it.size >= 2 && it[0].toInt() == 0 }?.get(1)?.toInt() } ?: return
            if (now != want) add("$name is $now, expected $want")
        }
        if (p.mode == CameraMode.VIDEO) {
            compare("Stabilisation", Param.STABILISATION, p.eis)
            compare("FOV", Param.FOV, p.fov?.takeIf { it != 0 })
            if (!p.manual) compare("Slowest shutter", Param.SHUTTER_LIMIT, p.shutterLimit)
            if (p.sharpness != null || p.noiseReduction != null) compare("Image adjustment", Param.IMAGE_ADJUSTMENT, 1)
            compareSigned("Sharpness", DumlCommands.getSharpness(), p.sharpness)
            compareSigned("Noise reduction", DumlCommands.getNoiseReduction(), p.noiseReduction)
        }
        if (!p.manual) compare("Max ISO", Param.ISO_LIMIT, p.isoMax?.let { 4 + doublings(it, 800) })
        channel.reported("cam_expo_param")?.takeIf { it.size > 7 }?.let { v ->
            val mode = if (p.manual) 4 else 1
            if (v[7].toInt() != mode) add("Exposure is not ${if (p.manual) "Manual" else "Auto"}")
            else if (!p.manual && p.evThirds != null && v[6].toInt() != 0x10 + p.evThirds) add("EV is ${SettingLabels.evLabel(v[6] - 0x10)}, expected ${SettingLabels.evLabel(p.evThirds)}")
        }
        channel.reported("cam_image_effect")?.takeIf { it.size > 11 }?.let { v ->
            if (p.kelvin != null && p.kelvin > 0 && (v[9].toInt() != 6 || (v[10].toInt() and 0xFF) != p.kelvin / 100)) add("White balance, expected ${p.kelvin}K")
        }
    }

    private suspend fun ask(r: DumlRequest): ByteArray? {
        val reply = channel.request(r)
        if (reply != null) answered = true
        else if (!answered && ++silent >= 3) {
            throw CommandException("the camera paired but ignores settings commands")
        }
        return reply
    }

    /** Sends [alternatives] in turn until one is accepted. */
    private suspend fun command(name: String, value: String, vararg alternatives: DumlRequest, alreadySet: () -> Boolean = { false }) {
        var problem = "no answer"
        for (r in alternatives) {
            var code = codeOf(r)
            var tries = 1
            while (code == DumlCommands.TRY_AGAIN && tries++ < 5) {
                // An Action 4 also says "not now" to a value that it already has.
                if (alreadySet()) { results += SettingResult(name, true, "$value, already set"); return }
                delay(RETRY_MS)
                code = codeOf(r)
            }
            if (code == 0) { results += SettingResult(name, true, value); return }
            problem = code?.let { DumlCommands.refusal(it) } ?: "no answer"
        }
        results += SettingResult(name, false, problem)
    }

    private suspend fun codeOf(r: DumlRequest) = ask(r)?.firstOrNull()?.toInt()?.and(0xFF)

    /** An Action 4 refuses to set the colour it already has, so look first. */
    private suspend fun colourNormal() {
        // The camera sends this about twice a second, so the first one may still be on its way.
        repeat(6) { if (channel.reported("cam_image_effect") == null) delay(200) }
        val now = channel.reported("cam_image_effect")?.getOrNull(2)?.toInt()?.and(0xFF)
        if (now == 0x00 || now == 0x3F) results += SettingResult("Colour", true, "Normal, already set")
        else command("Colour", "Normal", DumlCommands.colour(0x3F), DumlCommands.colour(0x00))
    }

    /**
     * On Default an Action 4 refuses every sharpness and noise reduction except 0.
     * Returns false where the mode has no such setting, which only matters when [required].
     */
    private suspend fun customAdjustment(required: Boolean): Boolean {
        if (!required && ask(DumlCommands.getParam(Param.IMAGE_ADJUSTMENT))?.let { DumlCommands.paramValue(it, Param.IMAGE_ADJUSTMENT) }?.size != 1) {
            results += SettingResult("Image adjustment", true, "not available in this mode, left out")
            return false
        }
        param("Image adjustment", Param.IMAGE_ADJUSTMENT, 1, names = mapOf(0 to "Default", 1 to "Custom"))
        return true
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

    private companion object { const val RETRY_MS = 400L }
}
