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
        frame(DumlCommands.setClock(0x6A662ACE, 120, "Europe/Madrid"), 0xF728),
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
}
