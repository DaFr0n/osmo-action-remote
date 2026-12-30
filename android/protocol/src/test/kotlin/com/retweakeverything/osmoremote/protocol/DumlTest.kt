package com.retweakeverything.osmoremote.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Expected bytes are frames captured from DJI Mimo, as published by the Osmosis project. */
class DumlTest {
    private fun frame(r: DumlRequest, seq: Int) =
        DumlFrame(DumlCommands.APP, r.receiver, seq, DumlFrame.FLAG_REQUEST, r.cmdSet, r.cmdId, r.payload).encode().toHex()

    @Test fun clockMatchesCapture() = assertEquals(
        "55270415022828f740006a0100ce2a666a0000000078000d4575726f70652f4d61647269640c0e",
        frame(DumlCommands.unixClock(0x6A662ACE, 120, "Europe/Madrid"), 0xF728),
    )

    /** Layout from a Pocket 2 capture and from DJI's older drones. */
    @Test fun clockAsLocalTime() {
        val t = 1_798_628_730L // 2026-12-30 11:05:30 UTC
        assertEquals("ea070c1e0b051e", DumlCommands.localTime(t, 0).toHex())
        assertEquals("ea070c1e0c051e3c00", DumlCommands.clockCommands(t, 60, "Europe/Paris")[2].payload.toHex())
    }

    /** Replies recorded from an Action 4. */
    @Test fun readsWhatAnActionFourReports() {
        assertEquals(DumlCommands.clockValue("00ea070c1e0c08110000".hexToBytes()), 1_798_632_497L) // 2026-12-30 12:08:17
        val (name, value) = DumlCommands.namedValue("02060000c40000000000002a00100063616d5f696d6167655f656666656374000000000000100000000000062a000100062a0000000000".hexToBytes())!!
        assertEquals("cam_image_effect", name)
        assertEquals("00000000062a000100062a0000000000", value.toHex())
    }

    @Test fun subscriptionNamesTheValue() = assertEquals(
        "02020000df690000000000" + "10000a00" + "63616d5f737461747573" + "00000000",
        DumlCommands.subscribe("cam_status", 0x69DF).payload.toHex(),
    )

    @Test fun parametersMatchCapture() {
        assertEquals("551304030201020440028e01010f00010537d9", frame(DumlCommands.setParam(0x000F, 5), 0x0402))
        assertEquals("551104920201020440028e00010900778d", frame(DumlCommands.getParam(0x0009), 0x0402))
    }

    @Test fun assemblerSkipsOtherTrafficAndSplits() {
        val a = DumlAssembler()
        val duml = frame(DumlCommands.keepAlive(), 7).hexToBytes()
        val stream = byteArrayOf(0x55, 0x01, 0x02) + Commands.powerMode(1, true).encode() + duml + duml
        val frames = stream.toList().chunked(7).flatMap { a.feed(it.toByteArray()) }
        assertEquals(listOf(7, 7), frames.map { it.seq })
    }

    @Test fun registrationMatchesCapture() = assertEquals(
        "554b0402024800a08000810041505000000000000000000000000000000000000000000000000000000000000000000000000000020000000000000000020800000000000000000000ad80",
        DumlCommands.appInfo().let { DumlFrame(DumlCommands.APP, it.receiver, 0xA000, 0x80, it.cmdSet, it.cmdId, it.payload).encode().toHex() },
    )

    @Test fun udpPacketsCheckTheirHeader() {
        val p = UdpPacket.build(UdpPacket.COMMAND, UdpPacket.routing(0x1008, 3), 0x1234, 0x1008)
        assertEquals("14803412081005af00100810000000000301" + "0000", p.toHex())
        assertEquals(true, UdpPacket.belongsTo(p, 0x1234))
        assertEquals(false, UdpPacket.belongsTo(p, 0x1235))
        assertEquals(40, UdpPacket.handshake(0xB888).size)
    }

    @Test fun shutterForms() {
        assertEquals(Shutter(240, 0, true), Shutter.parse("1/240"))
        assertEquals(Shutter(12, 5, true), Shutter.parse("1/12.5"))
        assertEquals(Shutter(20, 0, false), Shutter.parse("20s"))
        for (bad in listOf("20", "1/0", "1/240s", "40s", "fast")) assertNull(bad, Shutter.parse(bad))
    }

    @Test fun storedSlotsAreReadFromARealAction4() {
        val before = "000100010301ff00010302ff00010303ff00010304ff00010305ff00".hexToBytes()
        val after = "00010101030101010209010100050000000100090201000406011000067c150b02010305050103010000010302ff00010303ff00010304ff00010305ff00".hexToBytes()
        assertEquals(listOf(false, false), listOf(1, 2).map { DumlCommands.slotFilled(before, it) })
        assertEquals(listOf(true, false), listOf(1, 2).map { DumlCommands.slotFilled(after, it) })
    }

    @Test fun storedModesAreReadFromARealAction4() {
        val list = "00010501030101010209010100050000000100090201000406011000067c150b0201030505010301000001030201010209020100050000000100090202000406026700067c150b02020605050206010000010303010102090301000600000001000902030004060310000668100b0203030505030301000001030402010209040100040000000100090204000406041000067c150b020403070804001e00100e00000103050201020905040804140000010009020500040605100006a00f0b02050307080500fa0000000000".hexToBytes()
        assertEquals(listOf(1, 1, 1, 2, 2), (1..5).map { DumlCommands.slotMode(list, it) })
        assertEquals(listOf<Int?>(null), listOf(DumlCommands.slotMode("000100010301ff00010302ff00010303ff00010304ff00010305ff00".hexToBytes(), 2)))
    }
}
