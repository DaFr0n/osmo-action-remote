package com.retweakeverything.osmoremote.core.preset

import com.retweakeverything.osmoremote.core.CameraClock
import com.retweakeverything.osmoremote.core.CameraConnectionManager
import com.retweakeverything.osmoremote.core.CameraDevice
import com.retweakeverything.osmoremote.core.CommandException
import com.retweakeverything.osmoremote.core.FakeCameraTransport
import com.retweakeverything.osmoremote.core.FakeRoute
import com.retweakeverything.osmoremote.core.InMemoryPairingStore
import com.retweakeverything.osmoremote.core.LinkState
import com.retweakeverything.osmoremote.core.bridge.SplitTransport
import com.retweakeverything.osmoremote.core.NotApprovedException
import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.toHex
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApplyPresetTest {
    private suspend fun TestScope.connect(fake: FakeCameraTransport): CameraConnectionManager {
        val mgr = CameraConnectionManager({ FakeRoute({ fake }, network = fake.wifi) }, InMemoryPairingStore(), backgroundScope, linkSettleMs = 200)
        mgr.connect(CameraDevice("AA:BB:CC:DD:EE:FF", "OsmoAction4"))
        withTimeout(5_000) { mgr.ready.first { it } }
        withTimeout(2_000) { mgr.status.first { it != null } }
        return mgr
    }

    private fun preset(id: String) = DefaultPresets.all.first { it.id == id }
    private fun FakeCameraTransport.sent(cmd: Int) = dumlReceived.last { it.cmdSet == 0x02 && it.cmdId == cmd }.payload.toHex()

    @Test fun everyDefaultPresetIsSent() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        for (p in DefaultPresets.all) {
            val failed = mgr.applyPreset(p) {}.filterNot { it.ok }
            assertEquals("${p.name}: $failed", 0, failed.size)
            assertEquals(emptyList<String>(), p.mismatches(mgr.status.value!!))
        }
        mgr.disconnect()
    }

    @Test fun presetsGoThroughThePhoneWhileAnEsp32HoldsTheCamera() = runTest {
        val esp = FakeCameraTransport(backgroundScope)
        val phone = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = CameraConnectionManager({ FakeRoute({ SplitTransport(esp, phone) }, network = phone.wifi) }, InMemoryPairingStore(), backgroundScope, linkSettleMs = 200)
        mgr.connect(CameraDevice("AA:BB:CC:DD:EE:FF", "OsmoAction4"))
        withTimeout(5_000) { mgr.ready.first { it } }
        withTimeout(2_000) { mgr.status.first { it != null } }
        val failed = mgr.applyPreset(preset("everyday")) {}.filterNot { it.ok }
        assertEquals("$failed", 0, failed.size)
        assertEquals(0, phone.received.size)
        assertEquals(0, esp.dumlReceived.size)
        assertTrue("the ESP32 is the last remote again", esp.linkState.value is LinkState.Connected && phone.linkState.value is LinkState.Disconnected)
        mgr.disconnect()
    }

    @Test fun valuesAreEncodedAsCaptured() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.applyPreset(preset("astro")) {}
        assertEquals("01140000000040", fake.sent(0x28))
        assertEquals("08", fake.sent(0x2A))
        assertEquals("0628000000", fake.sent(0x2C))
        assertEquals("040000fa000000000000000000000000", fake.sent(0x6C))
        mgr.applyPreset(preset("sunset")) {}
        assertEquals("0400001e00100e000000000000000000", fake.sent(0x6C))
        assertEquals("0e", fake.sent(0x2E))
        assertEquals(4, fake.params[0x0F])
        val clock = mgr.applyPreset(preset("everyday"), CameraClock(0, "Europe/London") { 1L }) {}.last()
        assertEquals("Date and time" to true, clock.name to clock.ok)
        mgr.disconnect()
    }

    @Test fun refusalsAreReportedAndUnknownParametersAreNotWritten() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; params.remove(0x34); refusedCommands += 0x38 }
        val mgr = connect(fake)
        val failed = mgr.applyPreset(preset("scramble")) {}.filterNot { it.ok }.map { it.name }
        assertEquals(listOf("Slowest shutter", "Sharpness"), failed)
        assertTrue(fake.dumlReceived.none { it.cmdId == 0x8E && it.payload[0].toInt() == 1 && it.payload[2].toInt() == 0x34 })
        mgr.disconnect()
    }

    @Test fun approvalAndASlowCameraAreHandled() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; needsApproval = true; refuseAppLinks = 1 }
        val mgr = connect(fake)
        var asked = 0
        fake.wifi.staleSessions = 2
        mgr.setClock(CameraClock(120, "Europe/Madrid") { 1_785_080_526L }) { asked++ }
        assertEquals("camera approval, then Wi-Fi", 2, asked)
        assertTrue(fake.dumlReceived.any { it.cmdSet == 0x00 && it.cmdId == 0x4A && it.payload.size == 7 })
        // The remote works again afterwards.
        mgr.startRecording()
        assertTrue(mgr.status.value!!.isCapturing)
        mgr.disconnect()
    }

    @Test fun aMomentarilyBusyCameraIsAskedAgain() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; evBusy = 2 }
        val mgr = connect(fake)
        assertEquals(emptyList<String>(), mgr.applyPreset(preset("sunset")) {}.filterNot { it.ok }.map { it.name })
        mgr.disconnect()
    }

    @Test fun aClockThatDoesNotChangeIsReported() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; clockWorks = false }
        val mgr = connect(fake)
        try {
            mgr.setClock(CameraClock(0, "Europe/London") { 1_798_628_730L }) {}
            fail("expected CommandException")
        } catch (e: CommandException) {
            assertTrue(e.message!!, e.message!!.contains("did not change"))
        }
        mgr.disconnect()
    }

    @Test fun readingSettingsChangesNothing() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        val before = fake.params.toMap()
        mgr.logSettings {}
        assertEquals(before, fake.params.toMap())
        assertTrue(fake.dumlReceived.filter { it.cmdSet == 0x02 }.all { (it.cmdId == 0x8E && it.payload[0].toInt() == 0) || it.cmdId == 0x39 || it.cmdId == 0x45 })
        mgr.disconnect()
    }

    @Test fun savingASlotIsConfirmedByTheCamera() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.applyPreset(preset("scramble")) {}
        assertTrue(mgr.saveCustomMode(2) {})
        assertEquals(setOf(2), fake.savedSlots)
        assertEquals(2, mgr.status.value!!.customMode)
        mgr.disconnect()
    }

    @Test fun aPresetIsSentAndStoredInOneGo() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; refusedCommands += 0x38 }
        val mgr = connect(fake)
        val results = mgr.applyPreset(preset("scramble"), store = true) {}
        assertEquals("a refused setting does not stop it", listOf("Sharpness"), results.filterNot { it.ok }.map { it.name })
        assertEquals("confirmed by the camera", results.last().detail)
        assertEquals(setOf(2), fake.savedSlots)
        assertEquals(1, fake.wifi.joins)
        // Stored only after every setting was sent.
        val save = fake.dumlReceived.indexOfFirst { it.cmdId == 0x8E && it.payload[2].toInt() == 0x2F }
        assertTrue(save > fake.dumlReceived.indexOfLast { it.cmdSet == 0x02 && it.cmdId == 0x44 })
        mgr.applyPreset(preset("dusk")) {}
        assertEquals("Apply alone stores nothing", setOf(2), fake.savedSlots)
        mgr.disconnect()
    }

    @Test fun allPresetsAreStoredWithCustomImageAdjustment() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        val all = mgr.storeAll(DefaultPresets.all) {}
        assertEquals(listOf(1, 2, 3, 4, 5), all.map { it.first.slot })
        assertEquals(emptyList<String>(), all.flatMap { (p, r) -> r.filterNot { it.ok }.map { "${p.name}: ${it.name} ${it.detail}" } })
        assertEquals(setOf(1, 2, 3, 4, 5), fake.savedSlots)
        assertEquals("everything goes over one connection", 1, fake.wifi.joins)
        // Custom comes before the first value that needs it.
        val custom = fake.dumlReceived.indexOfFirst { it.cmdId == 0x8E && it.payload[0].toInt() == 1 && it.payload[2].toInt() == 0x33 }
        assertTrue(custom in 0 until fake.dumlReceived.indexOfFirst { it.cmdSet == 0x02 && it.cmdId == 0x38 })
        mgr.disconnect()
    }

    @Test fun aSlotInUseIsReplaced() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        repeat(2) {
            val failed = mgr.applyPreset(preset("everyday"), store = true) {}.filterNot { it.ok }
            assertEquals(emptyList<SettingResult>(), failed)
        }
        fun operations() = fake.dumlReceived.filter { it.cmdId == 0x8E && it.payload[2].toInt() == 0x2F }.map { it.payload[6].toInt() }
        assertEquals("save and load, then refused, delete, save, load", listOf(0, 3, 0, 2, 0, 3), operations())
        assertEquals(setOf(1), fake.savedSlots)
        mgr.disconnect()
    }

    @Test fun aShutterSpeedThatIsAlreadySetIsNotAFailure() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.applyPreset(preset("astro")) {}
        fake.refusesSameShutter = true
        val shutter = mgr.applyPreset(preset("astro")) {}.single { it.name == "Shutter" }
        assertEquals(true to "20s, already set", shutter.ok to shutter.detail)
        mgr.disconnect()
    }

    @Test fun emptySlotsAreNotCheckedFirst() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.storeAll(listOf(preset("everyday"))) {}
        assertTrue("no mode switch is needed", fake.dumlReceived.none { it.cmdSet == 0x02 && it.cmdId == 0xE1 })
        mgr.disconnect()
    }

    @Test fun slotsOverwrittenWithPhotoAreRestored() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.storeAll(DefaultPresets.all) {}
        // What the camera's own menu does while it is in Photo mode.
        for (slot in 1..5) { mgr.setMode(CameraMode.PHOTO); mgr.saveCustomMode(slot) {} }
        assertEquals(setOf(CameraMode.PHOTO.code), (1..5).map { fake.storedMode(it) }.toSet())
        val all = mgr.storeAll(DefaultPresets.all) {}
        assertEquals(emptyList<String>(), all.flatMap { (p, r) -> r.filterNot { it.ok }.map { "${p.name}: ${it.name} ${it.detail}" } })
        assertEquals(DefaultPresets.all.filter { it.slot != 0 }.sortedBy { it.slot }.map { it.mode.code }, (1..5).map { fake.storedMode(it) })
        mgr.disconnect()
    }

    @Test fun rewritingPutsEverySlotInQuickSwitch() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.storeAll(DefaultPresets.all) {}
        assertEquals("new slots", setOf(1, 2, 3, 4, 5), fake.ticked)
        fake.ticked.clear()
        mgr.storeAll(DefaultPresets.all) {}
        assertEquals("matching slots are left alone", emptySet<Int>(), fake.ticked)
        val all = mgr.storeAll(DefaultPresets.all, rewrite = true) {}
        assertEquals(setOf(1, 2, 3, 4, 5), fake.ticked)
        assertTrue(all.all { (_, r) -> r.all { it.ok } })
        mgr.disconnect()
    }

    @Test fun slotsAreRightWhenOverwritingDoesNotWork() = runTest {
        for (how in listOf(FakeCameraTransport.Overwrite.REFUSED, FakeCameraTransport.Overwrite.IGNORED)) {
            val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; overwrite = how }
            val mgr = connect(fake)
            mgr.storeAll(DefaultPresets.all) {}
            val changed = DefaultPresets.all.map { it.copy(kelvin = 5000) }
            val failed = mgr.storeAll(changed) {}.flatMap { (p, r) -> r.filterNot { it.ok }.map { "$how ${p.name}: ${it.name} ${it.detail}" } }
            assertEquals(emptyList<String>(), failed)
            mgr.disconnect()
        }
    }

    @Test fun aMissedApprovalChangesNothing() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.storeAll(DefaultPresets.all) {}
        fake.needsApproval = true
        fake.missedApprovals = 1
        val joins = fake.wifi.joins
        try {
            mgr.storeAll(DefaultPresets.all.map { it.copy(kelvin = 5000) }) {}
            fail("expected NotApprovedException")
        } catch (e: NotApprovedException) {
            assertEquals("it must not go on without approval", joins, fake.wifi.joins)
        }
        assertEquals(setOf(1, 2, 3, 4, 5), fake.savedSlots)
        assertTrue("the remote must come back", mgr.ready.value)
        mgr.disconnect()
    }

    @Test fun slotsThatAlreadyMatchAreLeftAlone() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        mgr.storeAll(DefaultPresets.all) {}
        fun deleted() = fake.dumlReceived.filter { it.cmdId == 0x8E && it.payload[2].toInt() == 0x2F && it.payload[6].toInt() == 2 }.map { it.payload[5].toInt() }
        fun overwritten() = fake.dumlReceived.filter { it.cmdId == 0x8E && it.payload[2].toInt() == 0x2F && it.payload[6].toInt() == 1 }.map { it.payload[5].toInt() }
        assertEquals(emptyList<Int>(), deleted())

        fake.modeBusy = 2 // a busy camera must not lead to deleting good slots
        fake.loadBusy = 2
        val before = overwritten().size
        val same = mgr.storeAll(DefaultPresets.all) {}
        assertEquals(emptyList<Int>(), deleted())
        assertTrue(same.all { (_, r) -> r.all { it.ok } })

        // Every kind of value counts, and only the changed slots are rewritten.
        val changed = DefaultPresets.all.map {
            when (it.slot) { 2 -> it.copy(fps = 3); 4 -> it.copy(intervalTenths = 50); 5 -> it.copy(iso = 800); else -> it }
        }
        val results = mgr.storeAll(changed) {}
        assertEquals(listOf(2, 4, 5), overwritten().drop(before))
        assertEquals("overwriting needs no deleting", emptyList<Int>(), deleted())
        assertEquals(emptyList<String>(), results.flatMap { (p, r) -> r.filterNot { it.ok }.map { "${p.name}: ${it.name} ${it.detail}" } })
        mgr.disconnect()
    }

    @Test fun twoReadingsAreCompared() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true }
        val mgr = connect(fake)
        assertEquals(null as Any?, mgr.logSettings {} as Any?)
        fake.params[0x33] = 1
        val changes = mgr.logSettings {}.orEmpty()
        assertEquals("$changes", 1, changes.size)
        assertTrue(changes.single().startsWith("parameter 0033"))
        mgr.disconnect()
    }

    @Test fun withoutAModeCommandEachModeGetsItsConnection() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; modeOverWifi = false }
        val mgr = connect(fake)
        val all = mgr.storeAll(DefaultPresets.all) {}
        assertEquals(emptyList<String>(), all.flatMap { (p, r) -> r.filterNot { it.ok }.map { "${p.name}: ${it.name} ${it.detail}" } })
        assertEquals("video, then timelapse", 2, fake.wifi.joins)
        mgr.disconnect()
    }

    @Test fun slotsSpoiledByTheFastWayAreSavedAgain() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; modeOverWifi = false; changesReachTheSlotInUse = true }
        val mgr = connect(fake)
        val all = mgr.storeAll(DefaultPresets.all) {}
        assertEquals(emptyList<String>(), all.flatMap { (p, r) -> r.filterNot { it.ok }.map { "${p.name}: ${it.name} ${it.detail}" } })
        assertTrue("the slow way must have been used", fake.wifi.joins > 2)
        mgr.disconnect()
    }

    @Test fun aSlotThatForgetsASettingIsReported() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; slotsForgetSharpness = true }
        val mgr = connect(fake)
        val failed = mgr.storeAll(DefaultPresets.all) {}.first { it.first.slot == 1 }.second.filterNot { it.ok }
        assertTrue("$failed", failed.any { it.name == "C1 kept another value" && it.detail.startsWith("Sharpness") })
        mgr.disconnect()
    }

    @Test fun aModeWithoutImageAdjustmentIsNotAnError() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { appProtocol = true; params.remove(0x33) }
        val mgr = connect(fake)
        assertEquals(emptyList<String>(), mgr.applyPreset(preset("sunset")) {}.filterNot { it.ok }.map { it.name })
        assertTrue(fake.dumlReceived.none { it.cmdSet == 0x02 && it.cmdId == 0x38 })
        mgr.disconnect()
    }

    @Test fun aSilentCameraGivesAClearError() = runTest {
        val mgr = connect(FakeCameraTransport(backgroundScope))
        try {
            mgr.applyPreset(preset("everyday")) {}
            fail("expected CommandException")
        } catch (e: CommandException) {
            assertTrue(e.message!!.contains("does not answer"))
        }
        assertTrue("the remote must come back after a failure", mgr.ready.value)
        mgr.disconnect()
    }
}
