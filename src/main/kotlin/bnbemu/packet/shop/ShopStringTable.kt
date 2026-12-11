package bnbemu.packet.shop

import bnbemu.codec.Adler32
import bnbemu.codec.buildSsdBlock
import bnbemu.codec.ssdEncode
import bnbemu.codec.u16le
import bnbemu.codec.u32le
import bnbemu.netty.PKT
import bnbemu.utils.ACP
import java.io.ByteArrayOutputStream

/**
 * S→C op 204: 商城字串表 (ShopStringTable / stringtable.ini 快取)
 *
 * 客户端链 (CA.exe EN v18):
 *   CStage::OnPacket 的 op 204 分支 → sub_4F8183 → CShopItemMan::sub_670A9D (0x00670A9D)
 *   → 写 stringtable.ini、刷新版本；回应 C→S op 278。
 *
 * 包体布局与 op 66 同构：`E4(块大小) + ssdEncode(0x18 智能流块)`；
 * 流数据 = `u16le(条数) + N × [u32le(id) + 字串]`，字串 = `u32le(长度) + 原文`
 * （客户端 sub_78CE60 先读 u32 长度再拷字节）。
 *
 * 目前只掌握空表样本：cap/chan_s2c_op204_14B_0.bin 与 op66 抓包除 opcode 外完全相同，
 * 故这里默认下发 0 条（空表 SSD 块 Adler-32 为 0，客户端每次进商城仍会重发 op 278）；
 * 将来填入真实字串表条目后，`SHOP_STRING_TABLE_HASH` 会自动变为非 0 并命中本地缓存。
 */
data class StringTableEntry(
    val id: Int,
    val text: String,
)

fun buildShopStringTableBlock(entries: List<StringTableEntry> = emptyList()): ByteArray {
    require(entries.size <= 0xFFFF) { "StringTable 条数超出 u16 上限: ${entries.size}" }
    val body = ByteArrayOutputStream().apply {
        u16le(entries.size)
        entries.forEach { entry ->
            val bytes = entry.text.toByteArray(ACP)
            u32le(entry.id)
            u32le(bytes.size)
            write(bytes)
        }
    }.toByteArray()
    return buildSsdBlock(body)
}

val SHOP_STRING_TABLE_CACHE_BLOCK: ByteArray by lazy { buildShopStringTableBlock() }

val SHOP_STRING_TABLE_HASH: Int by lazy { Adler32.computeSsdBlock(SHOP_STRING_TABLE_CACHE_BLOCK) }

fun ShopStringTable(entries: List<StringTableEntry> = emptyList()) = PKT {
    val block = if (entries.isEmpty()) SHOP_STRING_TABLE_CACHE_BLOCK else buildShopStringTableBlock(entries)
    Encode4(block.size)
    EncodeBuffer(ssdEncode(block))
}
