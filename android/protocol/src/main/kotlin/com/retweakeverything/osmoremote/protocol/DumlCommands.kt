package com.retweakeverything.osmoremote.protocol

import java.time.LocalDateTime
import java.time.ZoneOffset

/** One DUML request, without the session's sequence number. */
class DumlRequest(val receiver: Int, val cmdSet: Int, val cmdId: Int, val payload: ByteArray)

/**
 * Requests decoded from DJI Mimo by OpenPocketCine and Osmosis, see
 * docs/PROTOCOL.md. Most were captured on other Osmo cameras, so callers must
 * check every reply and never assume a value was applied.
 */
object DumlCommands {
    const val APP = 0x02
    private const val CAMERA = 0x01
    private const val WIFI = 0x07
    private const val SYSTEM = 0x28
    private const val SESSION = 0xF0

    /** Parameter ids for [getParam] and [setParam]. */
    object Param {
        const val PRO_MODE = 0x0000
        const val STABILISATION = 0x0008
        const val FOV = 0x0009
        const val ISO_LIMIT = 0x000F
        const val CUSTOM_MODE = 0x002F
        /** Image adjustment on an Action 4: 0 Default, 1 Custom. Only Custom accepts sharpness and noise reduction other than 0. */
        const val IMAGE_ADJUSTMENT = 0x0033
        const val SHUTTER_LIMIT = 0x0034
    }

    private fun camera(id: Int, vararg bytes: Int) = DumlRequest(CAMERA, 0x02, id, bytes(*bytes))
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun lo(v: Int) = v and 0xFF
    private fun hi(v: Int) = (v shr 8) and 0xFF

    // ---- session ----
    fun openSession() = DumlRequest(SESSION, 0x00, 0x2B, bytes(0x04, 0x00))
    fun keepAlive() = DumlRequest(SESSION, 0x00, 0x2B, bytes(0x01, 0x01))
    fun pair(identity: String) = DumlRequest(WIFI, 0x07, 0x45, packString(identity) + packString("osmo"))

    /** Part of how Mimo brings the camera's Wi-Fi up. */
    fun wake() = DumlRequest(0x1C, 0x53, 0x10, ByteArray(4))

    private fun packString(s: String) = s.toByteArray().let { byteArrayOf(it.size.toByte()) + it }

    /** Reply payload is a status byte and a length-prefixed string, see [stringValue]. */
    fun wifiName() = DumlRequest(WIFI, 0x07, 0x07, ByteArray(0))
    fun wifiPassword() = DumlRequest(WIFI, 0x07, 0x0E, ByteArray(0))

    fun stringValue(reply: ByteArray): String? {
        if (reply.size < 2 || reply.getU8(0) != 0) return null
        val n = reply.getU8(1)
        return if (n == 0 || reply.size < 2 + n) null else String(reply, 2, n, Charsets.UTF_8)
    }

    /** How an app introduces itself on the Wi-Fi link, and how it stays registered. */
    fun appInfo() = DumlRequest(0x48, 0x00, 0x81, byteArrayOf(0, 0x41, 0x50, 0x50) + ByteArray(37) + byteArrayOf(2) + ByteArray(8) + byteArrayOf(2, 8) + ByteArray(10))
    fun appPresence() = DumlRequest(SYSTEM, 0x00, 0x88, "170046237c415050000000000002".hexToBytes())

    // ---- parameters ----
    fun getParam(pid: Int) = camera(0x8E, 0x00, 0x01, lo(pid), hi(pid))
    fun setParam(pid: Int, vararg value: Int) = camera(0x8E, 0x01, 0x01, lo(pid), hi(pid), value.size, *value)

    /** The value bytes of a [getParam] reply, or null when the camera refused it. */
    fun paramValue(reply: ByteArray, pid: Int): List<Int>? {
        if (reply.size < 6 || reply.getU8(0) != 0 || reply.getU16(3) != pid) return null
        val n = reply.getU8(5)
        return if (reply.size < 6 + n) null else List(n) { reply.getU8(6 + it) }
    }

    // ---- shooting settings ----
    fun format(resolution: Int, fps: Int) = camera(0x18, resolution, fps, 0, 0, 0)
    fun exposureMode(manual: Boolean) = camera(0x1E, if (manual) 4 else 1, 0)

    /** [index]: 0 is Auto, 3 is ISO 100, and each step doubles. */
    fun iso(index: Int) = camera(0x2A, index)
    fun shutter(s: Shutter) = camera(0x28, 0x01, lo(s.whole), hi(s.whole) or (if (s.reciprocal) 0x80 else 0), s.decimal, 0, 0, 0x40)

    /** Exposure compensation in thirds of a stop, -9..9. */
    fun ev(thirds: Int) = camera(0x2E, 16 + thirds)

    /** [kelvin] 0 is Auto. */
    fun whiteBalance(kelvin: Int) =
        if (kelvin == 0) camera(0x2C, 0, 0, 0, 0, 0) else camera(0x2C, 6, lo(kelvin / 100), hi(kelvin / 100), 0, 0)
    fun colour(code: Int) = camera(0x42, code)
    /** Shooting mode, with the same codes as R SDK for video, timelapse and photo. An Action 4 accepts video and timelapse. */
    fun mode(code: Int) = camera(0xE1, code)
    fun sharpness(v: Int) = camera(0x38, v)
    fun noiseReduction(v: Int) = camera(0x44, v)

    /** Video only; [durationSeconds] 0 is unlimited. */
    fun timelapse(intervalTenths: Int, durationSeconds: Int) = camera(
        0x6C, 0x04, 0x00, 0x00, lo(intervalTenths), hi(intervalTenths),
        lo(durationSeconds), hi(durationSeconds), hi(durationSeconds shr 8), hi(durationSeconds shr 16),
        0, 0, 0, 0, 0, 0, 0,
    )
    /** Size code, then 0 for 4:3. An Action 6 uses 4 for L and 3 for M. */
    fun photo43(size: Int) = camera(0x12, size, 0x00)
    fun photoStorage(raw: Boolean) = camera(0x16, if (raw) 2 else 1)

    // ---- clock ----

    /**
     * Ways to set the clock, best first. Which one a camera knows depends on its
     * age: an Action 4 answers `E0` to the first, which newer models use.
     */
    fun clockCommands(epochSeconds: Long, utcOffsetMinutes: Int, zoneId: String): List<DumlRequest> {
        val local = localTime(epochSeconds, utcOffsetMinutes)
        val offset = byteArrayOf(lo(utcOffsetMinutes).toByte(), hi(utcOffsetMinutes).toByte())
        return listOf(
            unixClock(epochSeconds, utcOffsetMinutes, zoneId),
            DumlRequest(SYSTEM, 0x00, 0x4A, local), // DJI's older drones; the one that moves an Action 4's clock
            DumlRequest(CAMERA, 0x02, 0x54, local + offset), // Mimo to a Pocket 2; an Action 4 accepts it without effect
            DumlRequest(CAMERA, 0x02, 0x54, local),
            DumlRequest(CAMERA, 0x00, 0x4A, local),
        )
    }

    fun getClock() = camera(0x55)

    /** Year:2, month, day, hour, minute, second, in the camera's own time zone. */
    fun localTime(epochSeconds: Long, utcOffsetMinutes: Int): ByteArray {
        val t = LocalDateTime.ofEpochSecond(epochSeconds, 0, ZoneOffset.ofTotalSeconds(utcOffsetMinutes * 60))
        return bytes(lo(t.year), hi(t.year), t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
    }

    fun unixClock(epochSeconds: Long, utcOffsetMinutes: Int, zoneId: String): DumlRequest {
        val zone = zoneId.toByteArray(Charsets.US_ASCII)
        val p = ByteArray(13 + zone.size)
        p[0] = 1
        for (i in 0 until 8) p[2 + i] = (epochSeconds shr (8 * i)).toByte()
        p.putU16(10, utcOffsetMinutes)
        p[12] = zone.size.toByte()
        zone.copyInto(p, 13)
        return DumlRequest(SYSTEM, 0x00, 0x6A, p)
    }

    // ---- finding out what a camera supports ----
    fun getSharpness() = camera(0x39)
    fun getNoiseReduction() = camera(0x45)

    /**
     * Whether C[slot] holds something, from a `cam_custom_mode_params` value.
     * An empty slot is listed as `01 03 <slot> FF`, then 00 or 10.
     */
    fun slotFilled(list: ByteArray, slot: Int): Boolean {
        val empty = byteArrayOf(1, 3, slot.toByte(), 0xFF.toByte())
        return list.size > 3 && (0..list.size - empty.size).none { i -> empty.indices.all { list[i + it] == empty[it] } }
    }

    /** The shooting mode stored in C[slot], or null when it is empty or not listed. */
    fun slotMode(list: ByteArray, slot: Int): Int? {
        // Entries differ in length and can contain the same bytes, so walk through them in order.
        var at = 0
        for (n in 1..slot) {
            at = (at..list.size - 5).firstOrNull { list[it].toInt() == 1 && list[it + 1].toInt() == 3 && list[it + 2].toInt() == n } ?: return null
            if (n < slot) at += 3
        }
        return list.getU8(at + 3).takeIf { it != 0xFF }
    }

    /** Name and content of a `00/99` message, or null for other kinds. */
    fun namedValue(p: ByteArray): Pair<String, ByteArray>? {
        if (p.size < 23 || p.getU8(0) != 2 || p.getU8(1) != 6) return null
        val nameEnd = 15 + p.getU16(13)
        val start = nameEnd + 8
        if (p.size < start) return null
        val n = p.getU16(nameEnd + 6)
        return if (p.size < start + n) null else String(p, 15, nameEnd - 15, Charsets.US_ASCII) to p.copyOfRange(start, start + n)
    }

    /** The clock in a [getClock] reply as seconds since 1970 in the camera's local time, or null. */
    fun clockValue(reply: ByteArray): Long? {
        if (reply.size < 8 || reply.getU8(0) != 0) return null
        return runCatching {
            LocalDateTime.of(reply.getU16(1), reply.getU8(3), reply.getU8(4), reply.getU8(5), reply.getU8(6), reply.getU8(7)).toEpochSecond(ZoneOffset.UTC)
        }.getOrNull()
    }

    /** Asks for a named value, such as `camcap_sharpness`. It arrives as separate `00/99` messages. */
    fun subscribe(name: String, id: Int): DumlRequest {
        val n = name.toByteArray(Charsets.US_ASCII)
        val head = ByteArray(15)
        head[0] = 2; head[1] = 2
        head.putU32(4, id.toLong())
        head.putU16(11, n.size + 6)
        head.putU16(13, n.size)
        return DumlRequest(SYSTEM, 0x00, 0x99, head + n + ByteArray(4))
    }

    /** Seen when a command follows the previous one too closely, and also for settings that cannot change now. */
    const val TRY_AGAIN = 0xE1

    fun refusal(code: Int): String = when (code) {
        TRY_AGAIN -> "not possible right now"
        0xD8 -> "not ready"
        0xD9 -> "not possible in this mode"
        0xDF, 0xE3 -> "value not accepted"
        0xE0 -> "not supported by this camera"
        else -> "refused"
    } + " (0x%02x)".format(code)
}

/** A shutter speed in the camera's form: "1/240", "1/12.5", "20s" or "1.3s". */
data class Shutter(val whole: Int, val decimal: Int, val reciprocal: Boolean) {
    companion object {
        private val pattern = Regex("""(1/)?(\d{1,5})(?:\.(\d{1,2}))?(s?)""")

        fun parse(text: String): Shutter? {
            val m = pattern.matchEntire(text.trim().lowercase()) ?: return null
            val reciprocal = m.groupValues[1].isNotEmpty()
            if (reciprocal == m.groupValues[4].isNotEmpty()) return null
            val whole = m.groupValues[2].toInt()
            if (whole == 0 || whole > if (reciprocal) 8000 else 30) return null
            return Shutter(whole, m.groupValues[3].ifEmpty { "0" }.toInt(), reciprocal)
        }
    }
}
