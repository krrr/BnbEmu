package bnbemu.data

import org.tinylog.kotlin.Logger
import java.nio.charset.StandardCharsets

/** 角色局内基础与上限能力（源自 `resource/fx/Attr/BomberAttr.bin`）。 */
data class BomberBaseStats(
    val bomberId: Int,
    val name: String,
    val initSpeed: Int,
    val maxSpeed: Int,
    val initBomb: Int,
    val maxBomb: Int,
    val initPower: Int,
    val maxPower: Int,
) {
    companion object {
        val DEFAULT = BomberBaseStats(
            bomberId = 0,
            name = "Default",
            initSpeed = 5,
            maxSpeed = 7,
            initBomb = 1,
            maxBomb = 10,
            initPower = 1,
            maxPower = 7,
        )
    }
}

/** 局内地面道具逻辑分类，供 [bnbemu.server.BattleWorldState] 能力成长与 AI 价值评估复用。 */
enum class BattleItemCategory {
    BOMB,
    POWER,
    MAX_POWER,
    SPEED,
    MAX_SPEED,
    KICK,
    PUNCH,
    SUPERMAN,
    VEHICLE,
    LUCCI,
    NEEDLE,
    SHIELD,
    SPECIAL,
    OTHER,
}

/** 局内道具属性定义（源自 `resource/fx/Attr/ItemAttr.bin`，对应 CA.exe `sub_660974`）。 */
data class BattleItemSpec(
    val itemType: Int,
    val name: String,
    val resource: String,
    val weight: Int,
    val action: Int,
    val param0: Int,
    val category: BattleItemCategory,
)

/**
 * 对战角色属性与道具属性静态目录：
 * - `resource/fx/Attr/BomberAttr.bin`
 * - `resource/fx/Attr/ItemAttr.bin`
 */
object BattleAttrCatalog {

    private const val BOMBER_ATTR_PATH = "resource/fx/Attr/BomberAttr.bin"
    private const val ITEM_ATTR_PATH = "resource/fx/Attr/ItemAttr.bin"

    /**
     * 角色移速档位（常规 4..10）到像素/秒的换算。
     * 基准 5 档 = 140 px/s（3.5 格/秒），每升 1 档 +14 px/s，满速 10 档 = 210 px/s（5.25 格/秒）。
     */
    fun speedLevelToPxPerSec(speedLevel: Int): Long {
        val clamped = speedLevel.coerceIn(1, 12)
        return 70L + clamped * 14L
    }

    val bomberStatsByIndex: List<BomberBaseStats> by lazy { loadBomberAttrs() }

    val itemSpecs: List<BattleItemSpec> by lazy { loadItemAttrs() }

    fun bomberStats(bomberId: Int): BomberBaseStats =
        bomberStatsByIndex.getOrNull(bomberId) ?: BomberBaseStats.DEFAULT

    fun itemSpec(itemType: Int): BattleItemSpec? = itemSpecs.getOrNull(itemType)

    fun itemCategory(itemType: Int): BattleItemCategory =
        itemSpec(itemType)?.category ?: BattleItemCategory.OTHER

    /**
     * 按 `CA.exe sub_65E897` 规则将地图 `.bin` 中的道具名解析为 `ItemAttr` 下标（`-1` 表示未命中）：
     * 1. 截断末尾 `\0`；
     * 2. 先按完整 `name` 大小写无关匹配；
     * 3. 再将查询名与表项 `name` 各自剥离 `"Item/Item"`（9 字节）或 `"Item/"`（5 字节）前缀后大小写无关匹配。
     */
    fun findItemType(query: String): Int {
        val clean = query.substringBefore('\u0000')
        if (clean.isEmpty()) return -1
        val strippedQuery = stripItemNamePrefix(clean)
        for (spec in itemSpecs) {
            if (spec.name.equals(clean, ignoreCase = true)) return spec.itemType
            if (stripItemNamePrefix(spec.name).equals(strippedQuery, ignoreCase = true)) return spec.itemType
        }
        return -1
    }

    private fun stripItemNamePrefix(name: String): String = when {
        name.startsWith("Item/Item", ignoreCase = true) -> name.substring(9)
        name.startsWith("Item/", ignoreCase = true) -> name.substring(5)
        else -> name
    }

    internal fun parseBomberAttrs(data: ByteArray): List<BomberBaseStats> {
        val r = MapBinReader(data)
        val out = mutableListOf<BomberBaseStats>()
        var idx = 0
        while (r.remaining >= 44) {
            val len = r.int()
            if (len !in 1..64 || r.remaining < len + 40) break
            val name = String(r.bytes(len), StandardCharsets.ISO_8859_1)
            r.int() // entryType
            val initSpeed = r.int().coerceIn(1, 12)
            val maxSpeed = r.int().coerceIn(initSpeed, 12)
            val initBomb = r.int().coerceIn(1, 15)
            val maxBomb = r.int().coerceIn(initBomb, 15)
            val initPower = r.int().coerceIn(1, 15)
            val maxPower = r.int().coerceIn(initPower, 15)
            r.int(); r.int(); r.int() // extra stats
            out += BomberBaseStats(
                bomberId = idx,
                name = name,
                initSpeed = initSpeed,
                maxSpeed = maxSpeed,
                initBomb = initBomb,
                maxBomb = maxBomb,
                initPower = initPower,
                maxPower = maxPower,
            )
            idx++
        }
        return out
    }

    internal fun parseItemAttrs(data: ByteArray): List<BattleItemSpec> {
        val r = MapBinReader(data)
        require(r.remaining >= 12) { "ItemAttr.bin 截断: len=${data.size}" }
        r.int() // header field 0
        r.int() // header field 1
        val shipCount = r.int()
        require(shipCount in 0..256) { "ItemAttr.bin shipCount 非法: $shipCount" }
        repeat(shipCount) {
            r.int() // shipId
            val slen = r.int()
            require(slen in 1..64 && r.remaining >= slen + 32) { "ItemAttr.bin ship 条目截断" }
            r.bytes(slen)
            repeat(8) { r.int() }
        }

        val out = mutableListOf<BattleItemSpec>()
        var idx = 0
        while (r.remaining >= 40) {
            val l1 = r.int()
            if (l1 !in 1..64 || r.remaining < l1 + 4) break
            val name = String(r.bytes(l1), StandardCharsets.ISO_8859_1)
            val l2 = r.int()
            if (l2 !in 1..64 || r.remaining < l2 + 32) break
            val res = String(r.bytes(l2), StandardCharsets.ISO_8859_1)
            val weight = r.int()
            r.int() // d2
            val action = r.int()
            val p0 = r.int()
            repeat(4) { r.int() }
            out += BattleItemSpec(
                itemType = idx,
                name = name,
                resource = res,
                weight = weight,
                action = action,
                param0 = p0,
                category = classifyItem(action, p0, name),
            )
            idx++
        }
        return out
    }

    private fun classifyItem(action: Int, param0: Int, name: String): BattleItemCategory = when (action) {
        1 -> when (param0) {
            1 -> BattleItemCategory.BOMB
            2 -> BattleItemCategory.POWER
            3 -> BattleItemCategory.SPEED
            4 -> BattleItemCategory.KICK
            5 -> BattleItemCategory.PUNCH
            6 -> BattleItemCategory.MAX_POWER
            11 -> BattleItemCategory.SUPERMAN
            12 -> BattleItemCategory.MAX_SPEED
            else -> if (name.contains("Lucci", ignoreCase = true)) BattleItemCategory.LUCCI else BattleItemCategory.OTHER
        }
        2 -> BattleItemCategory.VEHICLE
        23, 45, 46 -> BattleItemCategory.NEEDLE
        29 -> BattleItemCategory.SHIELD
        97, 99 -> BattleItemCategory.LUCCI
        11, 21, 26, 27, 28 -> BattleItemCategory.SPECIAL
        else -> if (name.contains("Lucci", ignoreCase = true)) BattleItemCategory.LUCCI else BattleItemCategory.OTHER
    }

    private fun loadBomberAttrs(): List<BomberBaseStats> {
        val data = DataResource.bytes(BOMBER_ATTR_PATH)
        return parseBomberAttrs(data).also {
            Logger.info("[Attr] 载入 BomberAttr ${it.size} 条角色基础能力")
        }
    }

    private fun loadItemAttrs(): List<BattleItemSpec> {
        val data = DataResource.bytes(ITEM_ATTR_PATH)
        return parseItemAttrs(data).also {
            Logger.info("[Attr] 载入 ItemAttr ${it.size} 条局内道具定义")
        }
    }
}
