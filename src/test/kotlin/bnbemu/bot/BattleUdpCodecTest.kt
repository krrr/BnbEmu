package bnbemu.bot

import bnbemu.codec.CRC8
import bnbemu.netty.BattleUdpCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BattleUdpCodecTest {

    @Test
    fun `probe frame round-trips and satisfies MTUDP CRC8 zero remainder`() {
        val frame = BattleUdpCodec.encodeProbeFrame(slotId = 3)
        assertEquals(4, frame.size) // [len=3][0x00][0x03][crc8]
        assertEquals(3, frame[0].toInt() and 0xFF)
        assertEquals(0, CRC8.UpdateCRC(0, frame, frame.size))

        val decoded = BattleUdpCodec.decodeDatagram(frame)
        assertEquals(1, decoded.size)
        assertEquals(BattleUdpCodec.DecodedPeerFrame.Probe(slotId = 3), decoded.single())
    }

    @Test
    fun `move type 0 frame round-trips bit-packed coordinates, check byte and seq`() {
        val frame = BattleUdpCodec.encodeMoveFrame(
            slotId = 2,
            userId = 900_003,
            posX = 345,
            posY = 412,
            action = 22,
            seq = 129,
            sessionKey = 0x5A,
        )
        // [len=11][0x01][slot=2][u16 0][check][u32le packed][seq][crc8] = 12 bytes
        assertEquals(12, frame.size)
        assertEquals(11, frame[0].toInt() and 0xFF)
        assertEquals(0, CRC8.UpdateCRC(0, frame, frame.size))

        val decoded = BattleUdpCodec.decodeDatagram(frame)
        assertEquals(1, decoded.size)
        val move = decoded.single() as BattleUdpCodec.DecodedPeerFrame.Move
        assertEquals(2, move.senderSlot)
        assertEquals(BattleUdpCodec.INNER_TYPE_MOVE, move.innerType)
        assertEquals(BattleUdpCodec.computeCheckByte(0x5A, 900_003), move.check)
        assertEquals(2, move.slotId)
        assertEquals(345, move.posX)
        assertEquals(412, move.posY)
        assertEquals(22, move.action)
        assertEquals(129, move.seq)
    }

    @Test
    fun `decodeDatagram handles type 3 velocity move packet and chained frames`() {
        val packed = BattleUdpCodec.packPositionWord(slotId = 0, posX = 120, posY = 240, action = 20)
        val inner = ByteArray(BattleUdpCodec.MOVE_VEL_PACKET_LEN)
        inner[0] = 0
        inner[1] = BattleUdpCodec.INNER_TYPE_MOVE_VEL.toByte()
        inner[2] = BattleUdpCodec.computeCheckByte(0, 7215).toByte()
        inner[3] = (packed and 0xFF).toByte()
        inner[4] = ((packed ushr 8) and 0xFF).toByte()
        inner[5] = ((packed ushr 16) and 0xFF).toByte()
        inner[6] = ((packed ushr 24) and 0xFF).toByte()
        inner[25] = 42

        val peerPayload = byteArrayOf(BattleUdpCodec.PEER_TYPE_DATA.toByte(), 0) + inner
        val velFrame = BattleUdpCodec.wrapMtudpFrame(peerPayload)
        val probeFrame = BattleUdpCodec.encodeProbeFrame(slotId = 0)

        val decoded = BattleUdpCodec.decodeDatagram(probeFrame + velFrame)
        assertEquals(2, decoded.size)
        assertEquals(BattleUdpCodec.DecodedPeerFrame.Probe(0), decoded[0])
        val move = decoded[1] as BattleUdpCodec.DecodedPeerFrame.Move
        assertEquals(BattleUdpCodec.INNER_TYPE_MOVE_VEL, move.innerType)
        assertEquals(0, move.slotId)
        assertEquals(120, move.posX)
        assertEquals(240, move.posY)
        assertEquals(20, move.action)
        assertEquals(42, move.seq)
    }

    @Test
    fun `corrupted CRC8 frame stops decoding remaining frames`() {
        val bad = BattleUdpCodec.encodeProbeFrame(1).apply { this[size - 1] = (this[size - 1].toInt() xor 0xFF).toByte() }
        val good = BattleUdpCodec.encodeProbeFrame(2)
        assertTrue(BattleUdpCodec.decodeDatagram(bad + good).isEmpty())
    }
}
