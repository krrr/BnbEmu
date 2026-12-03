package bnbemu.data

import org.tinylog.kotlin.Logger
import java.nio.charset.StandardCharsets

/**
 * 客户端对象名索引表（`resource/fx/ObjectTable/ObjectTable.bin`）。
 *
 * 地图 `.bin` 中的 `blockTileId` / `groundTileId` 均是本表的 0-based 下标，
 * 用于将整数 ID 解析为对象名（如 `"Tile00_Box/BoxGray"`、`"Tile00_Passable/Herb00"`），
 * 进而查 [TileInfoCatalog] 获取真实方块语义。
 */
object ObjectTableCatalog {

    private const val PATH = "resource/fx/ObjectTable/ObjectTable.bin"

    val names: List<String> by lazy { load() }

    fun nameOf(objectId: Int): String? = names.getOrNull(objectId)

    internal fun parse(data: ByteArray): List<String> {
        val r = MapBinReader(data)
        val count = r.int()
        require(count >= 0) { "ObjectTable 条目数非法: $count" }
        val out = ArrayList<String>(count)
        repeat(count) {
            val strLen = r.int()
            require(strLen >= 0 && r.remaining >= strLen + 4) {
                "ObjectTable 字符串截断: len=$strLen rem=${r.remaining}"
            }
            val bytes = r.bytes(strLen)
            r.int() // resource offset (-1 for category folder)
            out += String(bytes, StandardCharsets.ISO_8859_1)
        }
        return out
    }

    private fun load(): List<String> {
        val data = DataResource.bytes(PATH)
        return parse(data).also {
            Logger.info("[Map] 载入 ObjectTable ${it.size} 条对象名")
        }
    }
}
