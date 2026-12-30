package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.protocol.CameraStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetTest {
    private fun status(mode: Int, res: Int = 16, fps: Int = 3, eis: Int = 1, interval: Int = 0): CameraStatus {
        val p = ByteArray(38)
        p[0] = mode.toByte(); p[1] = 1; p[2] = res.toByte(); p[3] = fps.toByte(); p[4] = eis.toByte()
        p[11] = interval.toByte(); p[12] = (interval shr 8).toByte()
        return CameraStatus.parse(p)!!
    }

    private fun preset(slot: Int) = DefaultPresets.all.first { it.slot == slot }

    @Test fun matchingCameraHasNoMismatches() {
        assertEquals(emptyList<String>(), preset(2).mismatches(status(mode = 1, res = 103, fps = 6)))
        assertEquals(emptyList<String>(), preset(5).mismatches(status(mode = 2, interval = 250)))
    }

    @Test fun differencesAreReported() {
        assertEquals(3, preset(2).mismatches(status(mode = 1, eis = 3)).size)
        assertEquals(listOf("Mode is Photo, expected Video"), preset(1).mismatches(status(mode = 5)))
        assertEquals(listOf("Interval is 30s, expected 25s"), preset(5).mismatches(status(mode = 2, interval = 300)))
    }

    @Test fun evLabels() {
        assertEquals(listOf("-0.7", "-0.3", "0", "+1.0"), listOf(-2, -1, 0, 3).map { SettingLabels.evLabel(it) })
    }

    @Test fun rowsShowOnlyWhatThePresetSends() {
        val rows = preset(5).rows().toMap()
        assertEquals("20s", rows["Shutter"])
        assertEquals("Unlimited", rows["Duration"])
        assertTrue("EV" !in rows && "Stabilisation" !in rows)
    }

    @Test fun presetsSurviveSaving() {
        assertEquals(DefaultPresets.all, PresetJson.decodeAll(PresetJson.encodeAll(DefaultPresets.all)))
    }
}
