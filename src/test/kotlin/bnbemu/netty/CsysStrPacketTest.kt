package bnbemu.netty

import bnbemu.codec.buildSsdBlock
import bnbemu.codec.ssdEncode
import bnbemu.data.CsysStr
import bnbemu.packet.FirstInfoInit
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * S→C op 2 FirstInfoInit（csysstr.ssd 缓存体）的自包含协议回归测试：
 *   包体 = Encode1Bool(true) + Encode4(块长) + ssdEncode(块)
 *   块   = [0x18][u32 LE plain.size + 1][compress=0][plain]
 *   plain = u16 LE count + count × [u32 LE keyLen | key | u32 LE valLen | value]
 */
class CsysStrPacketTest {

    private fun encode(pkt: PKT): ByteArray {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        val out = ByteArray(buf.readableBytes())
        buf.readBytes(out)
        return out
    }

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u32beXor(b: ByteArray, off: Int): Int {
        val be = ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
        return be xor 0x96CA5395.toInt()
    }

    /** 独立于 SsdCodec 的客户端 sub_75DAF0 逆变换，避免测试与实现共用编解码。 */
    private fun decodeSsdWire(wire: ByteArray): ByteArray {
        val out = ByteArray(wire.size)
        var i = 0
        while (i + 4 <= wire.size) {
            val dec = u32beXor(wire, i)
            out[i] = dec.toByte()
            out[i + 1] = (dec ushr 8).toByte()
            out[i + 2] = (dec ushr 16).toByte()
            out[i + 3] = (dec ushr 24).toByte()
            i += 4
        }
        if (wire.size - i >= 2) {
            val be = ((wire[i].toInt() and 0xFF) shl 8) or (wire[i + 1].toInt() and 0xFF)
            val dec = be xor 0xA569
            out[i] = dec.toByte()
            out[i + 1] = (dec ushr 8).toByte()
            i += 2
        }
        if (i < wire.size) {
            out[i] = ((wire[i].toInt() and 0xFF) xor 0x5A).toByte()
        }
        return out
    }

    /** 按客户端 sub_6C3ED6 的读法把 plain 解回条目，验证序列化可逆。 */
    private fun parsePlain(plain: ByteArray): Map<String, String> {
        val count = u16le(plain, 0)
        var off = 2
        fun readStr(): String {
            val len = u32le(plain, off)
            val s = String(plain, off + 4, len, Charsets.ISO_8859_1)
            off += 4 + len
            return s
        }
        val out = LinkedHashMap<String, String>(count)
        repeat(count) { out[readStr()] = readStr() }
        assertEquals(plain.size, off, "plain 末尾不应有多余字节")
        return out
    }

    @Test
    fun `FirstInfoInit 整包编码可按客户端协议独立解码并无损往返`() {
        val body = encode(FirstInfoInit())
        assertEquals((0x01 xor 0x5A).toByte(), body[0], "hasNew 必须为 Encode1Bool(true)")

        val wireLen = u32beXor(body, 1)
        assertEquals(body.size - 5, wireLen, "Encode4 块长须等于包体剩余字节数")

        val wire = body.copyOfRange(5, body.size)
        val block = decodeSsdWire(wire)
        assertEquals(0x18, block[0].toInt() and 0xFF, "SSD 块魔数")
        assertEquals(block.size - 5, u32le(block, 1), "块头 u32 长度 = 块长-5")
        assertEquals(0, block[5].toInt() and 0xFF, "真服发 compress=0，客户端自己压成 compress=1 存盘")

        val plain = block.copyOfRange(6, block.size)
        val decoded = parsePlain(plain)
        assertEquals(CsysStr.entries, decoded, "解码后的条目顺序与内容必须与 CsysStr.entries 一致")
        assertEquals(CsysStr.entries.keys.toList(), decoded.keys.toList(), "key 插入顺序必须保持一致")
    }

    @Test
    fun `ssdEncode 尾块 2B 与 1B 分支正确编解码`() {
        // 构造块长 % 4 == 2（16B plain + 6B header = 22B），末两字节 ". " 应走 0xA569 分支
        val mod2Plain = CsysStr.serializePlain(mapOf("k1" to "ab. "))
        assertEquals(16, mod2Plain.size)
        val mod2Wire = ssdEncode(buildSsdBlock(mod2Plain, compress = false))
        assertEquals(22, mod2Wire.size)
        assertEquals(0x85, mod2Wire[mod2Wire.size - 2].toInt() and 0xFF)
        assertEquals(0x47, mod2Wire[mod2Wire.size - 1].toInt() and 0xFF)
        assertArrayEquals(mod2Plain, decodeSsdWire(mod2Wire).copyOfRange(6, 22))

        // 块长 % 4 == 3（13B plain + 6B header = 19B）：2B + 1B 尾块
        val mod3Plain = CsysStr.serializePlain(mapOf("k" to "a."))
        assertEquals(13, mod3Plain.size)
        val mod3Wire = ssdEncode(buildSsdBlock(mod3Plain, compress = false))
        assertArrayEquals(mod3Plain, decodeSsdWire(mod3Wire).copyOfRange(6, mod3Wire.size))

        // 块长 % 4 == 1（15B plain + 6B header = 21B）：1B 尾块
        val mod1Plain = CsysStr.serializePlain(mapOf("k" to "abc."))
        assertEquals(15, mod1Plain.size)
        val mod1Wire = ssdEncode(buildSsdBlock(mod1Plain, compress = false))
        assertArrayEquals(mod1Plain, decodeSsdWire(mod1Wire).copyOfRange(6, mod1Wire.size))
    }

    @Test
    fun `激战台词与角色名 key 齐全且满足客户端格式约束`() {
        val keys = CsysStr.entries.keys.map { it.lowercase() }   // 客户端 sub_75C7E0 会把 key 小写化
        assertEquals(keys.size, keys.toSet().size, "key 不得重复（小写后比较）")

        val events = listOf(
            "AIDie", "UserDie", "AIUseItemNeedle", "AIUseItemShield",
            "AIUseItemSpring", "AIWin", "AILose",
        )
        val expectedBattleSay = buildList {
            for (e in events) for (n in 0..3) add("aibattlesay_${e}_${n}_0".lowercase())
            for (n in 0..3) for (p in 0..3) add("aibattlesay_prepare_${n}_$p")
        }
        assertEquals(44, expectedBattleSay.size)
        for (k in expectedBattleSay) assertTrue(k in keys, "缺少激战台词 key: $k")

        val expectedChars = listOf(
            "ch08", "ch09", "ch14", "ch15", "ch16", "ch17", "ch18", "ch19",
            "ch25", "ch26", "ch27", "ch28", "ch29",
        )
        for (k in expectedChars) assertTrue(k in keys, "缺少角色名 key: $k")

        for ((k, v) in CsysStr.entries) {
            assertTrue(v.isNotBlank(), "$k 的文案为空，客户端会显示成空行")
            assertTrue(
                k.all { it.code < 0x80 } && v.all { it.code < 0x80 },
                "$k 含非单字节字符，ss() 走 ACP 编码会串味",
            )
        }
    }

    @Test
    fun `改一条条目包长随之变化`() {
        val oneMore = CsysStr.entries + ("ProbeKey" to "Probe Value")
        val plain = CsysStr.serializePlain(oneMore)
        assertEquals(
            CsysStr.plain.size + 4 + "ProbeKey".length + 4 + "Probe Value".length,
            plain.size,
            "多一条就多一条的长度前缀与内容，说明包体不是硬编码常量",
        )
        assertNotEquals(CsysStr.plain.size, plain.size)
    }
}
