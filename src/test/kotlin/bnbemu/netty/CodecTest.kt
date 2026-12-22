package bnbemu.netty

import bnbemu.codec.CRC8
import bnbemu.packet.ChannelsGameState
import bnbemu.packet.ConnEstablished
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.EncoderException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CodecTest {

    @Test
    fun `Encoder sends plaintext 20-byte EN banner first then encrypted CRC8 frames`() {
        OpcodeManager // ensure YAML opcodes are loaded
        val ch = EmbeddedChannel(Encoder())

        // 1st packet (seq=40): plaintext handshake banner = [0x00][len:2 BE=20][20B body]
        assertTrue(ch.writeOutbound(ConnEstablished()))
        val bannerBuf = ch.readOutbound<ByteBuf>()
        try {
            val banner = ByteArray(bannerBuf.readableBytes()).also { bannerBuf.readBytes(it) }
            val expectedFrame = "00 00 14 00 00 12 00 12 00 00 00 00 01 00 00 00 00 00 00 37 00 00 00".toBA()
            assertArrayEquals(expectedFrame, banner)
        } finally {
            bannerBuf.release()
        }

        // 2nd packet (seq=43): encrypted frame with 6B header + CRC8
        val pkt = ChannelsGameState()
        assertTrue(ch.writeOutbound(pkt))
        val frameBuf = ch.readOutbound<ByteBuf>()
        try {
            val seq = 43
            val expectedHc = (231 xor (102 + seq)).toByte()
            assertEquals(expectedHc, frameBuf.readByte())
            assertEquals(0.toByte(), frameBuf.readByte())
            val payloadLen = frameBuf.readInt() xor 0x96CA5395.toInt()
            // 2B opcode (14) + 8B ChannelsGameState body = 10B
            assertEquals(10, payloadLen)

            val payload = frameBuf.readRetainedSlice(payloadLen)
            try {
                payload.simpleStreamDecrypt3(seq)
                val wireCrc = frameBuf.readByte()
                val expectedCrc = CRC8.UpdateCRC(dwCrcKey = seq, payload).toByte()
                assertEquals(expectedCrc, wireCrc)
                assertEquals(0, frameBuf.readableBytes())

                val opcode = payload.Decode2
                assertEquals(OpcodeManager.getSendOp(pkt.javaClass), opcode)
            } finally {
                payload.release()
            }
        } finally {
            frameBuf.release()
            ch.finishAndReleaseAll()
        }
    }

    private fun buildC2SFrame(
        seq: Int,
        plain: ByteBuf,
        reserved: Int = 0x64,
        corruptCrc: Boolean = false
    ): ByteBuf {
        val payloadLen = plain.readableBytes()
        val crc = CRC8.UpdateCRC(dwCrcKey = seq, plain).let { if (corruptCrc) it xor 0xFF else it }
        plain.simpleStreamEncrypt3(seq)

        return Unpooled.buffer(5 + payloadLen).apply {
            writeByte(231 xor (192 + seq))
            writeByte(reserved)
            writeShort(payloadLen xor 0xA569)
            writeBytes(plain)
            writeByte(crc)
            plain.release()
        }
    }

    @Test
    fun `Decoder verifies headerCode and CRC8 and decrypts C2S frame`() {
        val ch = EmbeddedChannel(Decoder())
        val plain = Unpooled.buffer()
        SendPacketBase(plain).apply {
            Encode2(15)
            Encode1(1)
        }
        val frame = buildC2SFrame(seq = 40, plain = plain, reserved = 0x64)

        assertTrue(ch.writeInbound(frame))
        val decoded = ch.readInbound<ByteBuf>()
        assertNotNull(decoded)
        try {
            assertEquals(15, decoded.Decode2)
            assertEquals(1, decoded.Decode1)
            assertEquals(0, decoded.readableBytes())
        } finally {
            decoded.release()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `Decoder decodes C2S frames at and above 256 bytes`() {
        val ch = EmbeddedChannel(Decoder())
        var seq = 40
        try {
            for (targetLen in listOf(255, 256, 398)) {
                val plain = Unpooled.buffer(targetLen)
                SendPacketBase(plain).apply {
                    Encode2(113)
                    repeat(targetLen - 2) { i -> Encode1(i and 0xFF) }
                }
                assertEquals(targetLen, plain.readableBytes())

                val frame = buildC2SFrame(seq = seq, plain = plain, reserved = 0xAF)
                assertTrue(ch.writeInbound(frame), "expected decoded frame for payloadLen=$targetLen")
                val decoded = ch.readInbound<ByteBuf>()
                assertNotNull(decoded)
                try {
                    assertEquals(targetLen, decoded.readableBytes())
                    assertEquals(113, decoded.Decode2)
                    repeat(targetLen - 2) { i ->
                        assertEquals(i and 0xFF, decoded.Decode1, "mismatch at byte $i for payloadLen=$targetLen")
                    }
                } finally {
                    decoded.release()
                }
                seq += 3
            }
            assertTrue(ch.isOpen)
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `Decoder reassembles fragmented 398-byte C2S frame`() {
        val ch = EmbeddedChannel(Decoder())
        val tileCount = 195
        val plain = Unpooled.buffer()
        SendPacketBase(plain).apply {
            Encode2(113)
            Encode2(300)
            Encode2(220)
            Encode2(tileCount)
            repeat(tileCount) { i ->
                Encode1(i % 15)
                Encode1(i / 15)
            }
        }
        assertEquals(398, plain.readableBytes())
        val frame = buildC2SFrame(seq = 40, plain = plain, reserved = 0x8F)
        try {
            assertFalse(ch.writeInbound(frame.readRetainedSlice(200)))
            assertTrue(ch.writeInbound(frame.retain()))
            val decoded = ch.readInbound<ByteBuf>()
            assertNotNull(decoded)
            try {
                assertEquals(113, decoded.Decode2)
                assertEquals(300, decoded.Decode2)
                assertEquals(220, decoded.Decode2)
                assertEquals(tileCount, decoded.Decode2)
                repeat(tileCount) { i ->
                    assertEquals(i % 15, decoded.Decode1)
                    assertEquals(i / 15, decoded.Decode1)
                }
                assertEquals(0, decoded.readableBytes())
            } finally {
                decoded.release()
            }
        } finally {
            frame.release()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `Decoder closes channel on invalid CRC8 without leaving unread tail`() {
        val ch = EmbeddedChannel(Decoder())
        val plain = Unpooled.buffer()
        SendPacketBase(plain).apply { Encode2(15) }
        val frame = buildC2SFrame(seq = 40, plain = plain, corruptCrc = true)
        frame.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7))

        ch.writeInbound(frame)
        assertFalse(ch.isOpen)
        assertNull(ch.readInbound<ByteBuf>())
        ch.finishAndReleaseAll()
    }

    @Test
    fun `Decoder closes channel when payload length is below opcode size`() {
        val ch = EmbeddedChannel(Decoder())
        val frame = Unpooled.buffer(7).apply {
            writeByte(231 xor (192 + 40))
            writeByte(0x64)
            writeShort(1 xor 0xA569)
            writeZero(3)
        }

        ch.writeInbound(frame)
        assertFalse(ch.isOpen)
        assertNull(ch.readInbound<ByteBuf>())
        ch.finishAndReleaseAll()
    }

    @Test
    fun `Encoder rejects unregistered PKT instead of emitting -1 opcode`() {
        OpcodeManager.init()
        val ch = EmbeddedChannel(Encoder())
        try {
            val unregistered = PKT { out -> out.Encode1(1) }
            val ex = assertThrows(EncoderException::class.java) {
                ch.writeOutbound(unregistered)
            }
            assertTrue(ex.cause is IllegalArgumentException)
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `ClientSocket ignores out-of-range opcode safely`() {
        OpcodeManager.init()
        val ch = EmbeddedChannel(ClientSocket())
        try {
            val buf = Unpooled.buffer()
            SendPacketBase(buf).apply { Encode2(65535) }
            assertFalse(ch.writeInbound(buf))
            assertTrue(ch.isOpen)
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `OpcodeManager getRecvOpName handles valid and out-of-range opcodes`() {
        OpcodeManager.init()
        assertEquals("PingReq", OpcodeManager.getRecvOpName(15))
        assertNull(OpcodeManager.getRecvOpName(-1))
        assertNull(OpcodeManager.getRecvOpName(handlerArray.size))
        assertNull(OpcodeManager.getRecvOpName(65535))
    }
}
