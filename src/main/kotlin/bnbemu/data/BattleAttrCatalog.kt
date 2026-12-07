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

/** 局内地面道具逻辑分类，供 [bnbemu.server.sim.ActorBattleStats] 能力成长与 AI 价值评估复用。 */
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
    DART,
    SPRING,
    SPECIAL,
    OTHER,
}

/** 局内单口袋主动道具类型（对应 `ItemAttr.bin` `d2 > 0` 的主动消耗品）。 */
enum class ActiveItemKind {
    NONE,
    DART,
    NEEDLE,
    SPRING,
    SHIELD,
    OTHER,
}

/** 载具属性定义（源自 `resource/fx/Attr/ItemAttr.bin` 头部 `ShipAttr` 段，对应 CA.exe `CShipAttr` / `sub_660974`）。 */
data class ShipSpec(
    val shipId: Int,
    val name: String,
    val tier: Int,
    val speedLevel: Int,
    val trackSpeedLevel: Int,
    val cannotEatItem: Boolean,
    val canPassBox: Boolean,
    val isKart: Boolean,
    val isTank: Boolean,
)

/** 局内道具属性定义（源自 `resource/fx/Attr/ItemAttr.bin`，对应 CA.exe `sub_660974`）。 */
data class BattleItemSpec(
    val itemType: Int,
    val name: String,
    val resource: String,
    val weight: Int,
    /** 单口袋初始使用次数（`ItemAttr.bin` `d2` 字段：`0` 为即时被动/载具，>0 为主动道具：飞镖3/弹簧3/盾2/针1）。 */
    val pocketCount: Int = 0,
    val action: Int,
    val param0: Int,
    val param1: Int = 0,
    val category: BattleItemCategory,
    /** `ItemAttr.bin` 尾部 `extra[2] != 0`：死亡时不参与爆落（如金币、任务道具、问号、复活币等；对齐 CA.exe `sub_65EBF1` +256 校验）。 */
    val noDropOnDeath: Boolean = false,
) {
    /** 映射为主动道具逻辑种类（仅 `pocketCount > 0` 时非 [ActiveItemKind.NONE]）。 */
    val activeKind: ActiveItemKind
        get() = if (pocketCount <= 0) {
            ActiveItemKind.NONE
        } else {
            when (action) {
                21 -> ActiveItemKind.DART
                23, 46 -> ActiveItemKind.NEEDLE
                26 -> ActiveItemKind.SPRING
                29 -> ActiveItemKind.SHIELD
                else -> ActiveItemKind.OTHER
            }
        }
}

/**
 * 对战角色属性与道具属性静态目录：
 * - `resource/fx/Attr/BomberAttr.bin`
 * - `resource/fx/Attr/ItemAttr.bin`
 */
object BattleAttrCatalog {

    private const val BOMBER_ATTR_PATH = "resource/fx/Attr/BomberAttr.bin"
    private const val ITEM_ATTR_PATH = "resource/fx/Attr/ItemAttr.bin"

    /**
     * 角色移速档位（1..12）到像素/秒的换算。
     *
     * 对齐客户端 `CA.exe`：
     * - `CGameStage_Update` (`0x0055ADDD`) 固定每 `30 ms`（`0x1E`）推进 1 tick（`33.333...` tick/s）；
     * - `CGOBomber_Update` -> `sub_464545` (`0x00464545`) 每 tick 移动 `speedLevel` 像素；
     * - 因此真实移速为 `speedLevel * 1000 / 30` px/s（如 4 档 ≈ 133 px/s，5 档 ≈ 167 px/s，10 档 ≈ 333 px/s）。
     */
    fun speedLevelToPxPerSec(speedLevel: Int): Long {
        val clamped = speedLevel.coerceIn(1, 12)
        return (clamped * 1000L + 15L) / 30L
    }

    val bomberStatsByIndex: List<BomberBaseStats> by lazy { loadBomberAttrs() }

    private val parsedItemAttrTable: Triple<Int, List<ShipSpec>, List<BattleItemSpec>> by lazy { loadItemAttrTableWithHeader() }

    /** `ItemAttr.bin` 头部默认的死亡爆落概率（百分比 `0..100`，EN 原版为 `60`）。 */
    val defaultDeathDropPercent: Int get() = parsedItemAttrTable.first

    val shipSpecs: List<ShipSpec> get() = parsedItemAttrTable.second

    private val shipSpecsById: Map<Int, ShipSpec> by lazy { shipSpecs.associateBy { it.shipId } }

    val itemSpecs: List<BattleItemSpec> get() = parsedItemAttrTable.third

    fun bomberStats(bomberId: Int): BomberBaseStats =
        bomberStatsByIndex.getOrNull(bomberId) ?: BomberBaseStats.DEFAULT

    fun itemSpec(itemType: Int): BattleItemSpec? = itemSpecs.getOrNull(itemType)

    fun itemCategory(itemType: Int): BattleItemCategory =
        itemSpec(itemType)?.category ?: BattleItemCategory.OTHER

    fun activeItemKind(itemType: Int): ActiveItemKind =
        itemSpec(itemType)?.activeKind ?: ActiveItemKind.NONE

    fun isPocketActiveItem(itemType: Int): Boolean =
        (itemSpec(itemType)?.pocketCount ?: 0) > 0

    /**
     * 查询护盾道具总持续时长与受击闪烁剩余时长（ms，源自 `ItemAttr.bin` `param0` / `param1`，标准值为 `2000ms / 1000ms`）。
     */
    fun shieldDurationsMs(itemType: Int): Pair<Long, Long> {
        val spec = itemSpec(itemType)
        if (spec != null && spec.action == 29 && spec.param0 > 0) {
            val total = spec.param0.toLong().coerceIn(500L, 10_000L)
            val flash = spec.param1.toLong().coerceIn(200L, total)
            return total to flash
        }
        return DEFAULT_SHIELD_DURATION_MS to DEFAULT_SHIELD_FLASH_MS
    }

    fun isVehicleItem(itemType: Int): Boolean =
        itemCategory(itemType) == BattleItemCategory.VEHICLE

    /** 该道具被吃掉后在角色阵亡时是否允许爆出（对齐 `CA.exe sub_65EBF1`：要求存在定义且 `extra[2] == 0`）。 */
    fun isDroppableOnDeath(itemType: Int): Boolean {
        val spec = itemSpec(itemType) ?: return false
        return !spec.noDropOnDeath
    }

    fun shipSpec(shipId: Int): ShipSpec? = shipSpecsById[shipId]

    fun shipSpecForItem(itemType: Int): ShipSpec? {
        val spec = itemSpec(itemType) ?: return null
        if (spec.category != BattleItemCategory.VEHICLE) return null
        return shipSpecsById[spec.param0]
    }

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

    internal fun parseItemAttrs(data: ByteArray): List<BattleItemSpec> =
        parseItemAttrTableWithHeader(data).third

    internal fun parseItemAttrTable(data: ByteArray): Pair<List<ShipSpec>, List<BattleItemSpec>> =
        parseItemAttrTableWithHeader(data).let { (_, ships, items) -> ships to items }

    internal fun parseItemAttrTableWithHeader(data: ByteArray): Triple<Int, List<ShipSpec>, List<BattleItemSpec>> {
        val r = MapBinReader(data)
        require(r.remaining >= 12) { "ItemAttr.bin 截断: len=${data.size}" }
        val headerDropPct = r.int().let { if (it in 0..100) it else DEFAULT_DEATH_DROP_PERCENT }
        r.int() // header field 1
        val shipCount = r.int()
        require(shipCount in 0..256) { "ItemAttr.bin shipCount 非法: $shipCount" }
        val ships = ArrayList<ShipSpec>(shipCount)
        repeat(shipCount) {
            val shipId = r.int()
            val slen = r.int()
            require(slen in 1..64 && r.remaining >= slen + 32) { "ItemAttr.bin ship 条目截断" }
            val name = String(r.bytes(slen), StandardCharsets.ISO_8859_1)
            val tier = r.int()
            val speedLevel = r.int().coerceIn(1, 12)
            val trackSpeedLevel = r.int().coerceIn(0, 12)
            var cannotEatItem = false
            var canPassBox = false
            var isKart = false
            var isTank = false
            repeat(5) {
                when (r.int()) {
                    1 -> cannotEatItem = true
                    2 -> canPassBox = true
                    4 -> isKart = true
                    5 -> isTank = true
                }
            }
            ships += ShipSpec(
                shipId = shipId,
                name = name,
                tier = tier,
                speedLevel = speedLevel,
                trackSpeedLevel = trackSpeedLevel,
                cannotEatItem = cannotEatItem,
                canPassBox = canPassBox,
                isKart = isKart,
                isTank = isTank,
            )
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
            val pocketCount = r.int().coerceAtLeast(0)
            val action = r.int()
            val p0 = r.int()
            val p1 = r.int()
            r.int()
            r.int()
            val extra2 = r.int()
            out += BattleItemSpec(
                itemType = idx,
                name = name,
                resource = res,
                weight = weight,
                pocketCount = pocketCount,
                action = action,
                param0 = p0,
                param1 = p1,
                category = classifyItem(action, p0, name),
                noDropOnDeath = extra2 != 0,
            )
            idx++
        }
        return Triple(headerDropPct, ships, out)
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
        21 -> BattleItemCategory.DART
        23, 45, 46 -> BattleItemCategory.NEEDLE
        26 -> BattleItemCategory.SPRING
        29 -> BattleItemCategory.SHIELD
        97, 99 -> BattleItemCategory.LUCCI
        11, 27, 28 -> BattleItemCategory.SPECIAL
        else -> if (name.contains("Lucci", ignoreCase = true)) BattleItemCategory.LUCCI else BattleItemCategory.OTHER
    }

    const val DEFAULT_SHIELD_DURATION_MS = 2_000L
    const val DEFAULT_SHIELD_FLASH_MS = 1_000L
    const val DEFAULT_DEATH_DROP_PERCENT = 60

    private fun loadBomberAttrs(): List<BomberBaseStats> {
        val data = DataResource.bytes(BOMBER_ATTR_PATH)
        return parseBomberAttrs(data).also {
            Logger.info("[Attr] 载入 BomberAttr ${it.size} 条角色基础能力")
        }
    }

    private fun loadItemAttrTableWithHeader(): Triple<Int, List<ShipSpec>, List<BattleItemSpec>> {
        val data = DataResource.bytes(ITEM_ATTR_PATH)
        return parseItemAttrTableWithHeader(data).also { (dropPct, ships, items) ->
            Logger.info("[Attr] 载入 ItemAttr ${ships.size} 条载具定义 / ${items.size} 条局内道具定义 (deathDrop=$dropPct%)")
        }
    }
}
