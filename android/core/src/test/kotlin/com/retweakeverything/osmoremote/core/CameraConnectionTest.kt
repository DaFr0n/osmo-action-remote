package com.retweakeverything.osmoremote.core

import com.retweakeverything.osmoremote.protocol.CameraMode
import com.retweakeverything.osmoremote.protocol.Command
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraConnectionTest {
    private val device = CameraDevice("AA:BB:CC:DD:EE:FF", "OsmoAction5Pro0000")

    @Test fun pairedHandshakeAcksCameraAndSubscribes() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        fake.connect(device)
        val session = CameraSession(fake, backgroundScope)
        session.start()
        val id = session.handshake(firstPairing = false, verifyCode = 1234)
        assertEquals(0xFF44L, id)
        assertTrue("camera request must be acked", fake.acksReceived >= 1)
        assertTrue(fake.received.any { it.command == Command.STATUS_SUBSCRIBE })
        val status = withTimeout(2_000) { session.status.first { it != null } }!!
        assertEquals(63, status.batteryPercent)
    }

    @Test fun ackStopsCameraRetransmitting() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        fake.connect(device)
        val session = CameraSession(fake, backgroundScope).also { it.start() }
        session.handshake(firstPairing = false, verifyCode = 1)
        val sentAfterHandshake = fake.cameraRequestsSent
        advanceTimeBy(2_000)
        assertTrue("camera kept retransmitting after ack", fake.cameraRequestsSent <= sentAfterHandshake + 1)
    }

    @Test fun firstPairingReportsAwaitingConfirmation() = runTest {
        val fake = FakeCameraTransport(backgroundScope, confirmDelayMs = 5_000)
        fake.connect(device)
        val session = CameraSession(fake, backgroundScope).also { it.start() }
        var awaited = false
        session.handshake(firstPairing = true, verifyCode = 4821) { awaited = true }
        assertTrue(awaited)
        val req = fake.received.first { it.command == Command.CONNECTION && !it.isResponse }
        assertEquals("verify_mode=1 on first pairing", 1, req.payload[26].toInt())
    }

    @Test fun rejectionIsNotRetryable() = runTest {
        val fake = FakeCameraTransport(backgroundScope, allowConnection = false)
        fake.connect(device)
        val session = CameraSession(fake, backgroundScope).also { it.start() }
        try {
            session.handshake(firstPairing = true, verifyCode = 1)
            fail("expected rejection")
        } catch (e: HandshakeException) {
            assertEquals(false, e.retryable)
        }
    }

    @Test fun managerConnectsRecordsAndSwitchesMode() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val store = InMemoryPairingStore()
        val mgr = CameraConnectionManager({ FakeRoute({ fake }) }, store, backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        assertTrue(store.isPaired(device.address))

        mgr.startRecording()
        assertTrue(mgr.status.value!!.isCapturing)
        mgr.stopRecording()
        assertTrue(!mgr.status.value!!.isCapturing)

        mgr.setMode(CameraMode.PHOTO)
        assertEquals(CameraMode.PHOTO, mgr.status.value!!.mode)
        mgr.disconnect()
        assertEquals(ConnectionState.Idle, mgr.state.value)
    }

    @Test fun managerReconnectsAfterLinkDrop() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val mgr = CameraConnectionManager({ FakeRoute({ fake }) }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }

        fake.dropLink()
        withTimeout(1_000) { mgr.state.first { it is ConnectionState.Reconnecting } }
        withTimeout(10_000) { mgr.state.first { it is ConnectionState.Ready } }
        mgr.disconnect()
    }

    @Test fun commandsFailFastWhenNotConnected() = runTest {
        val mgr = CameraConnectionManager({ FakeRoute({ FakeCameraTransport(backgroundScope) }) }, InMemoryPairingStore(), backgroundScope)
        try {
            mgr.startRecording()
            fail("expected CameraUnavailableException")
        } catch (_: CameraUnavailableException) {
        }
    }

    @Test fun sleepThenWakeGoesThroughTheRoute() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val route = FakeRoute({ fake }, wakes = { fake.hearWakeAdvert() })
        val mgr = CameraConnectionManager({ route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }

        mgr.sleep()
        withTimeout(2_000) { mgr.status.first { it?.sleeping == true } }
        try {
            mgr.startRecording()
            fail("commands must be refused while asleep")
        } catch (_: CommandException) {
        }

        mgr.wake()
        assertEquals(1, route.wakeCalls)
        assertEquals(false, mgr.status.value!!.sleeping)
        mgr.startRecording()
        mgr.disconnect()
    }

    @Test fun wakeFailsWhenCameraDoesNotRespond() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val route = FakeRoute({ fake }) // advert never reaches the camera, like a random-address advertiser
        val mgr = CameraConnectionManager({ route }, InMemoryPairingStore(), backgroundScope, wakeConfirmMs = 3_000)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.sleep()
        withTimeout(2_000) { mgr.status.first { it?.sleeping == true } }
        try {
            mgr.wake()
            fail("expected CommandException")
        } catch (e: CommandException) {
            assertEquals("camera did not wake up", e.message)
        }
        mgr.disconnect()
    }

    /** As seen on an Action 4: it only wakes for the remote it was linked to when it went to sleep. */
    private class Handover(scope: kotlinx.coroutines.CoroutineScope, var helperReaches: Boolean = true) {
        val phone = FakeCameraTransport(scope)
        val esp = FakeCameraTransport(scope)
        val wakesHeard = mutableListOf<Boolean>()
        val helper = FakeRoute(
            { if (helperReaches) esp else object : CameraTransport by esp { override suspend fun connect(device: CameraDevice) = throw TransportException("connect failed") } },
            wakes = {
                val hears = esp.linkState.value is LinkState.Connected && phone.linkState.value !is LinkState.Connected
                wakesHeard += hears
                if (hears) { esp.hearWakeAdvert(); phone.sleeping = false }
            },
            id = "usb",
        )
        val route = FakeRoute({ phone }, id = "phone").also { it.helperRoute = helper }
    }

    @Test fun theHelperPutsTheCameraToSleepAndWakesIt() = runTest {
        val h = Handover(backgroundScope)
        val mgr = CameraConnectionManager({ h.route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.sleep()
        assertTrue(h.esp.sleeping)
        assertTrue(mgr.status.value!!.sleeping)
        assertTrue(mgr.state.value is ConnectionState.Ready)
        assertTrue("the ESP32 keeps the camera", h.esp.linkState.value is LinkState.Connected)
        assertEquals(1, h.helper.releases)
        try {
            mgr.startRecording()
            fail("commands must be refused while asleep")
        } catch (e: CommandException) {
            assertEquals("camera is asleep: wake it first", e.message)
        }
        mgr.wake()
        assertEquals(listOf(true), h.wakesHeard)
        assertEquals(false, mgr.status.value!!.sleeping)
        mgr.startRecording()
        assertTrue(h.phone.capturing)
        mgr.disconnect()
    }

    @Test fun theHelperTakesOverACameraThatSleptWithThePhone() = runTest {
        val h = Handover(backgroundScope)
        h.route.helperRoute = null
        val mgr = CameraConnectionManager({ h.route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.sleep()
        withTimeout(2_000) { mgr.status.first { it?.sleeping == true } }
        h.route.helperRoute = h.helper
        mgr.wake()
        assertEquals(listOf(true), h.wakesHeard)
        assertEquals(false, mgr.status.value!!.sleeping)
        mgr.disconnect()
    }

    @Test fun aFailedHandoverLeavesTheCameraAwakeAndConnected() = runTest {
        val h = Handover(backgroundScope, helperReaches = false)
        val mgr = CameraConnectionManager({ h.route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        try {
            mgr.sleep()
            fail("expected CommandException")
        } catch (e: CommandException) {
            assertTrue(e.message!!.contains("connect failed"))
        }
        withTimeout(10_000) { mgr.state.first { it is ConnectionState.Ready } }
        assertEquals(false, h.phone.sleeping)
        mgr.startRecording()
        mgr.disconnect()
    }

    @Test fun aLostHelperIsReported() = runTest {
        val h = Handover(backgroundScope)
        val mgr = CameraConnectionManager({ h.route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.sleep()
        h.route.helperRoute = null
        try {
            mgr.wake()
            fail("expected CommandException")
        } catch (e: CommandException) {
            assertTrue(e.message!!.startsWith("ESP32 not found"))
        }
        mgr.disconnect()
    }

    /** The relay went out of range while the camera slept: reconnecting fails until it wakes. */
    @Test fun wakeWorksWhileReconnecting() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val t = object : CameraTransport by fake {
            override suspend fun connect(device: CameraDevice) { if (fake.sleeping) throw TransportException("connect failed"); fake.connect(device) }
        }
        val mgr = CameraConnectionManager({ FakeRoute({ t }, wakes = { fake.sleeping = false }) }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.sleep()
        withTimeout(2_000) { mgr.status.first { it?.sleeping == true } }
        fake.dropLink()
        withTimeout(5_000) { mgr.state.first { it is ConnectionState.Reconnecting } }
        mgr.wake()
        assertTrue(mgr.state.value is ConnectionState.Ready)
        assertEquals(false, mgr.status.value!!.sleeping)
        mgr.disconnect()
    }

    @Test fun aCameraThatIgnoresTheFirstCallIsCalledAgain() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val route = FakeRoute({ fake }).apply { wakeAttempts = 10 }
        // As an Action 4 does it: the link drops, and it is awake on the next one.
        route.wakes = { if (route.wakeCalls == 3) { fake.sleeping = false; fake.dropLink() } }
        val mgr = CameraConnectionManager({ route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.sleep()
        withTimeout(2_000) { mgr.status.first { it?.sleeping == true } }
        mgr.wake()
        assertEquals("no calls once it is awake", 3, route.wakeCalls)
        assertEquals(false, mgr.status.value!!.sleeping)
        mgr.disconnect()
    }

    @Test fun wakeIsANoOpWhenAwake() = runTest {
        val fake = FakeCameraTransport(backgroundScope)
        val route = FakeRoute({ fake })
        val mgr = CameraConnectionManager({ route }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        withTimeout(2_000) { mgr.status.first { it != null } }
        mgr.wake()
        assertEquals(0, route.wakeCalls)
        mgr.disconnect()
    }

    @Test fun pairingsAreKeptPerRoute() {
        val inner = InMemoryPairingStore()
        var route: CameraRoute = FakeRoute({ error("unused") }, id = "phone")
        val store = RoutePairingStore(inner) { route }
        store.markPaired(device)
        assertTrue(store.isPaired(device.address))
        assertEquals(device, store.lastDevice())
        route = FakeRoute({ error("unused") }, id = "usb")
        assertEquals(false, store.isPaired(device.address))
        assertEquals(null, store.lastDevice())
    }

    @Test fun takePhotoWaitsForALongExposure() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { photoMs = 20_000 }
        val mgr = CameraConnectionManager({ FakeRoute({ fake }) }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        mgr.setMode(CameraMode.PHOTO)
        repeat(3) { mgr.takePhoto() }
        assertEquals(3, fake.photosTaken)
        mgr.setMode(CameraMode.VIDEO)
        assertEquals(CameraMode.VIDEO.code, fake.modeCode)
        mgr.disconnect()
    }

    @Test fun busyCameraIsRetried() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { modeCode = CameraMode.PHOTO.code; capturing = true }
        val mgr = CameraConnectionManager({ FakeRoute({ fake }) }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        backgroundScope.launch { delay(2_000); fake.capturing = false }
        mgr.setMode(CameraMode.VIDEO)
        assertEquals(CameraMode.VIDEO.code, fake.modeCode)
        mgr.disconnect()
    }

    @Test fun quickSwitchReachesACustomMode() = runTest {
        for (presses in 1..2) {
            val fake = FakeCameraTransport(backgroundScope).apply { quickSwitch = listOf(0, 1, 2, 3); pressesPerStep = presses }
            val mgr = CameraConnectionManager({ FakeRoute({ fake }) }, InMemoryPairingStore(), backgroundScope)
            mgr.connect(device)
            withTimeout(5_000) { mgr.ready.first { it } }
            withTimeout(2_000) { mgr.status.first { it != null } }
            mgr.selectCustomMode(3)
            assertEquals(3, fake.customMode)
            mgr.disconnect()
        }
    }

    @Test fun quickSwitchReportsAnUntickedCustomMode() = runTest {
        val fake = FakeCameraTransport(backgroundScope).apply { quickSwitch = listOf(0, 1, 2) }
        val mgr = CameraConnectionManager({ FakeRoute({ fake }) }, InMemoryPairingStore(), backgroundScope)
        mgr.connect(device)
        withTimeout(5_000) { mgr.ready.first { it } }
        withTimeout(2_000) { mgr.status.first { it != null } }
        try {
            mgr.selectCustomMode(5)
            fail("expected CommandException")
        } catch (e: CommandException) {
            assertTrue(e.message!!.contains("Quick Switch list"))
        }
        mgr.disconnect()
    }
}
