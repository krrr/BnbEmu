package bnbemu.data

import org.tinylog.kotlin.Logger
import java.nio.charset.StandardCharsets

/**
 * 棋盘格静态/动态地形语义分类（源自 `TileInfo/TileInfoList.bin` `int[0..3]`）：
 * - [EMPTY]：空地（可通行、不挡水柱）
 * - [WALL]：不可破坏墙体/建筑（不可通行、直接截断水柱，支持多格左下锚点展开）
 * - [BOX]：可破坏普通方块（不可通行、水柱覆盖该格后截断，支持多击耐久）
 * - [MOVABLE_BOX]：可推可炸方块（不可通行、可随 `op 109` 推动位移）
 * - [PASSABLE_HIDE]：可穿行躲藏块（草丛/帐篷/冰屋等，**可通行**、不阻挡角色移动）
 */
enum class TileKind(
    val walkable: Boolean,
    val destructible: Boolean,
    val blocksFlame: Boolean,
) {
    EMPTY(walkable = true, destructible = false, blocksFlame = false),
    WALL(walkable = false, destructible = false, blocksFlame = true),
    BOX(walkable = false, destructible = true, blocksFlame = true),
    MOVABLE_BOX(walkable = false, destructible = true, blocksFlame = true),
    PASSABLE_HIDE(walkable = true, destructible = false, blocksFlame = false),
}

/**
 * `TileInfo/TileInfoList.bin` 单条方块属性记录（52B = 13 × LE int32）。
 */
data class TileInfoSpec(
    val name: String,
    val rawType: Int,
    val kind: TileKind,
    /** 多格静态建筑占地宽（列数，至少 1；锚点在左下角向右展开 `col..col+widthCells-1`）。 */
    val widthCells: Int = 1,
    /** 多格静态建筑占地高（行数，至少 1；锚点在左下角向上展开 `row-(heightCells-1)..row`）。 */
    val heightCells: Int = 1,
    /** 可破坏方块耐久（0/1 = 一炸即毁；>1 如 StrongBox 需多次引爆）。 */
    val durability: Int = 1,
    val isMovable: Boolean = false,
)

/**
 * 客户端方块属性目录（`resource/fx/TileInfo/TileInfoList.bin`，对应 CA.exe `CMapObjToTileInfo` `sub_6B61AF`）。
 */
object TileInfoCatalog {

    private const val PATH = "resource/fx/TileInfo/TileInfoList.bin"

    private val TILE_REGEX = Regex("""Name="([^"]+)"\s+Data="([0-9a-fA-F]{104})"""")

    val byName: Map<String, TileInfoSpec> by lazy { load() }

    fun ofName(name: String): TileInfoSpec? = byName[name]

    fun ofObjectId(objectId: Int): TileInfoSpec? {
        if (objectId < 0) return null
        val name = ObjectTableCatalog.nameOf(objectId) ?: return null
        return byName[name]
    }

    internal fun parse(data: ByteArray): Map<String, TileInfoSpec> {
        require(data.size >= 4) { "TileInfoList.bin 截断: len=${data.size}" }
        val xmlLen = readIntLE(data, 0)
        val xmlEnd = (4 + xmlLen).coerceAtMost(data.size)
        val xml = String(data, 4, (xmlEnd - 4).coerceAtLeast(0), StandardCharsets.ISO_8859_1)

        val out = LinkedHashMap<String, TileInfoSpec>(2560)
        for (match in TILE_REGEX.findAll(xml)) {
            val name = match.groupValues[1]
            val hex = match.groupValues[2]
            val f0 = hexIntLE(hex, 0)
            val f1 = hexIntLE(hex, 8)
            val f2 = hexIntLE(hex, 16)
            val spec = when (f0) {
                0 -> TileInfoSpec(
                    name = name,
                    rawType = 0,
                    kind = TileKind.EMPTY,
                )
                1 -> TileInfoSpec(
                    name = name,
                    rawType = 1,
                    kind = TileKind.WALL,
                    widthCells = f1.coerceIn(1, 16),
                    heightCells = f2.coerceIn(1, 16),
                )
                2 -> {
                    val movable = f2 != 0
                    TileInfoSpec(
                        name = name,
                        rawType = 2,
                        kind = if (movable) TileKind.MOVABLE_BOX else TileKind.BOX,
                        durability = f1.coerceAtLeast(1),
                        isMovable = movable,
                    )
                }
                3 -> TileInfoSpec(
                    name = name,
                    rawType = 3,
                    kind = TileKind.PASSABLE_HIDE,
                )
                else -> TileInfoSpec(
                    name = name,
                    rawType = f0,
                    kind = TileKind.WALL,
                )
            }
            out[name] = spec
        }
        return out
    }

    private fun load(): Map<String, TileInfoSpec> {
        val data = DataResource.bytes(PATH)
        return parse(data).also {
            Logger.info("[Map] 载入 TileInfoList ${it.size} 条方块属性")
        }
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun hexIntLE(hex: String, charOffset: Int): Int {
        val b0 = hexByte(hex, charOffset)
        val b1 = hexByte(hex, charOffset + 2)
        val b2 = hexByte(hex, charOffset + 4)
        val b3 = hexByte(hex, charOffset + 6)
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private fun hexByte(hex: String, offset: Int): Int =
        (hexNibble(hex[offset]) shl 4) or hexNibble(hex[offset + 1])

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> 0
    }
}
