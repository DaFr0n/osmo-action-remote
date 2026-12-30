package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.protocol.CameraStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetTest {
    private fun status(mode: Int, slot: Int, res: Int = 16, fps: Int = 3, eis: Int = 1, interval: Int = 0): CameraStatus {
        val p = ByteArray(38)
        p[0] = mode.toByte(); p[1] = 1; p[2] = res.toByte(); p[3] = fps.toByte(); p[4] = eis.toByte()
        p[11] = interval.toByte(); p[12] = (interval shr 8).toByte(); p[27] = slot.toByte()
        return CameraStatus.parse(p)!!
    }

    private fun preset(slot: Int) = DefaultPresets.all.first { it.slot == slot }

    @Test fun matchingCameraHasNoMismatches() {
        val s = status(mode = 1, slot = 2, res = 103, fps = 6)
        assertTrue(preset(2).isActive(s))
        assertFalse(preset(1).isActive(s))
        assertEquals(emptyList<String>(), preset(2).mismatches(s))
    }

    @Test fun differencesAreReported() {
        assertEquals(3, preset(2).mismatches(status(mode = 1, slot = 2, eis = 3)).size)
        assertEquals(listOf("Mode is Photo, expected Video"), preset(1).mismatches(status(mode = 5, slot = 1)))
    }

    @Test fun timelapseIntervalIsChecked() {
        assertEquals(emptyList<String>(), preset(5).mismatches(status(mode = 2, slot = 5, interval = 250)))
        assertEquals(listOf("Interval is 30.0s, expected 25s"), preset(5).mismatches(status(mode = 2, slot = 5, interval = 300)))
    }

    @Test fun photoCardIsActiveOnlyOutsideCustomModes() {
        assertTrue(preset(0).isActive(status(mode = 5, slot = 0)))
        assertFalse(preset(0).isActive(status(mode = 5, slot = 3)))
        assertEquals(0, status(mode = 5, slot = 9).customMode)
    }

    @Test fun presetsSurviveSaving() {
        assertEquals(DefaultPresets.all, PresetJson.decodeAll(PresetJson.encodeAll(DefaultPresets.all)))
    }
}
