package com.retweakeverything.osmoremote.protocol

/**
 * DJI's app protocol (DUML), which shares the BLE link with R SDK. R SDK has no
 * command for exposure settings, custom modes or the clock; DUML does.
 *
 * Wire format, little-endian:
 * `55 | len:10 bits, version:6 bits | crc8 | sender | receiver | seq:2 | flags | set | id | payload | crc16`
 */
class DumlFrame(
    val sender: Int, val receiver: Int, val seq: Int, val flags: Int,
    val cmdSet: Int, val cmdId: Int, val payload: ByteArray = ByteArray(0),
) {
    val isResponse: Boolean get() = flags and 0x80 != 0
    val isRequest: Boolean get() = flags and 0xC0 == FLAG_REQUEST

    fun encode(): ByteArray {
        val size = OVERHEAD + payload.size
        require(size <= MAX_SIZE) { "DUML frame too long" }
        val out = ByteArray(size)
        out[0] = SOF.toByte()
        out[1] = size.toByte()
        out[2] = ((1 shl 2) or (size shr 8)).toByte()
        out[3] = crc8(out, 3).toByte()
        out[4] = sender.toByte()
        out[5] = receiver.toByte()
        out.putU16(6, seq)
        out[8] = flags.toByte()
        out[9] = cmdSet.toByte()
        out[10] = cmdId.toByte()
        payload.copyInto(out, 11)
        out.putU16(size - 2, crc16(out, size - 2))
        return out
    }

    /** Camera-side requests must be answered or it drops the link. */
    fun reply(payload: ByteArray = this.payload) =
        DumlFrame(receiver, sender, seq, FLAG_RESPONSE, cmdSet, cmdId, payload)

    override fun toString() = "duml %02x/%02x flags=%02x %s".format(cmdSet, cmdId, flags, payload.toHex())

    companion object {
        const val SOF = 0x55
        const val OVERHEAD = 13
        const val MAX_SIZE = 1023
        const val FLAG_REQUEST = 0x40
        const val FLAG_RESPONSE = 0xC0

        /** Reflected poly 0x31, init 0xEE. */
        internal fun crc8(data: ByteArray, count: Int): Int {
            var crc = 0x77
            for (i in 0 until count) {
                crc = crc xor data.getU8(i)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 }
            }
            return crc
        }

        /** Reflected poly 0x1021, init 0x496C. */
        internal fun crc16(data: ByteArray, count: Int): Int {
            var crc = 0x3692
            for (i in 0 until count) {
                crc = crc xor data.getU8(i)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1 }
            }
            return crc
        }
    }
}

/** Pulls DUML frames out of the notification stream, skipping interleaved R SDK frames. */
class DumlAssembler {
    private var buf = ByteArray(0)

    fun feed(chunk: ByteArray): List<DumlFrame> {
        buf += chunk
        val out = mutableListOf<DumlFrame>()
        var i = 0
        while (i < buf.size) {
            if (buf.getU8(i) != DumlFrame.SOF) { i++; continue }
            if (buf.size - i < 4) break
            val head = buf.copyOfRange(i, i + 4)
            val size = head.getU8(1) or ((head.getU8(2) and 0x03) shl 8)
            if (size < DumlFrame.OVERHEAD || DumlFrame.crc8(head, 3) != head.getU8(3)) { i++; continue }
            if (buf.size - i < size) break
            val raw = buf.copyOfRange(i, i + size)
            if (DumlFrame.crc16(raw, size - 2) != raw.getU16(size - 2)) { i++; continue }
            out += DumlFrame(
                raw.getU8(4), raw.getU8(5), raw.getU16(6), raw.getU8(8), raw.getU8(9), raw.getU8(10),
                raw.copyOfRange(11, size - 2),
            )
            i += size
        }
        buf = buf.copyOfRange(i, buf.size)
        return out
    }
}
