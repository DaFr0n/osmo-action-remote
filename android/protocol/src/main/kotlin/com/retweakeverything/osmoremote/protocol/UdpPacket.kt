package com.retweakeverything.osmoremote.protocol

/** Packets of the camera's UDP link. Layouts from Osmosis' MEDIA_PROTOCOL.md. */
object UdpPacket {
    const val HANDSHAKE = 0x00
    const val STATUS = 0x01
    const val ACK = 0x04
    const val COMMAND = 0x05

    /** `length|0x8000 :2 | session:2 | seq:2 | type | xor of the seven bytes before it | payload` */
    fun build(type: Int, payload: ByteArray, sessionId: Int, seq: Int): ByteArray {
        val out = ByteArray(8 + payload.size)
        out.putU16(0, out.size or 0x8000)
        out.putU16(2, sessionId)
        out.putU16(4, seq)
        out[6] = type.toByte()
        out[7] = checksum(out).toByte()
        payload.copyInto(out, 8)
        return out
    }

    fun belongsTo(p: ByteArray, sessionId: Int): Boolean =
        p.size >= 8 && p.getU16(0) and 0x3FFF == p.size && p.getU16(2) == sessionId && checksum(p) == p.getU8(7)

    fun isStatus(p: ByteArray): Boolean = p.size == 34 && p.getU8(6) == STATUS

    fun u16(p: ByteArray, at: Int): Int = p.getU16(at)

    fun handshake(baseSeq: Int): ByteArray =
        "000064006400c005140000640000019001c005140000640014006400c00514000064000101040102".hexToBytes().also { it.putU16(0, baseSeq) }

    /** Precedes each command: the previous sequence number, then this one. */
    fun routing(seq: Int, count: Int): ByteArray = ByteArray(12).also {
        it.putU16(0, (seq - 8) and 0xFFFF)
        it.putU16(2, seq)
        it[8] = count.toByte()
        it[9] = 1
    }

    /** Three windows (video, download, control), each as start and end. */
    fun acknowledgement(video: Int, download: Int, control: Int): ByteArray = ByteArray(26).also {
        listOf(video, download, control).forEachIndexed { i, v -> it.putU16(8 * i, v); it.putU16(8 * i + 2, v) }
    }

    private fun checksum(p: ByteArray): Int = (0..6).fold(0) { x, i -> x xor p.getU8(i) }
}
