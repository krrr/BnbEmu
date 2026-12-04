package bnbemu.server

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemSpec
import bnbemu.data.MapTemplate
import bnbemu.data.TileKind
import java.util.concurrent.ConcurrentHashMap

/** 单格或开局地面预计算道具条目。 */
data class PrecomputedItemEntry(
    val itemSeq: Int,
    val itemType: Int,
    val row: Int,
    val col: Int,
)

/**
 * 单局开局前根据地图模板与 `randomSeed` 预计算的道具分布结果：
 * - [initialGroundItems]：空地（`blockTileId == -1`）命中定点表而于开局即落地的可见道具；
 * - [cellHiddenItems]：行主序 `width * height` 数组，记录每个初始可破坏方块内隐藏的道具；
 * - [itemTypeBySeq]：`itemSeq -> itemType` 不可变映射，供可推箱位移或客户端 `op 154` 校验回查。
 */
data class PrecomputedMapItems(
    val initialGroundItems: List<PrecomputedItemEntry>,
    val cellHiddenItems: Array<PrecomputedItemEntry?>,
    val itemTypeBySeq: Map<Int, Int>,
) {
    companion object {
        val EMPTY = PrecomputedMapItems(
            initialGroundItems = emptyList(),
            cellHiddenItems = emptyArray(),
            itemTypeBySeq = emptyMap(),
        )
    }
}

/**
 * 与 `CA.exe` 1:1 对齐的开局道具预计算器（对应 `sub_565190` + `CItemMan` `sub_65F184` / `sub_65EA7A` / `sub_65EB60` / `sub_65DF2B` / `sub_65E333`）。
 *
 * 服务端与客户端使用同一个 `GameStartMapInfo (op 112).randomSeed` 运行完全相同的 MSVC LCG 与查表逻辑，
 * 从而在无真人客户端参与的无头模拟、以及 Bot 拾取箱内道具时都能准确掌握每个 `itemSeq` 对应的 `itemType`。
 */
object MapItemGenerator {

    private const val POOL_SIZE = 32_768
    private const val MAX_POOL_CURSOR = 0x7FFF
    private const val EMPTY_ITEM = 255
    private const val MAX_STATIC_ITEM_SEQ = 600
    private const val MAX_ITEM_SLOTS = 1_000
    private const val PRACTICE_EXCLUDED_ITEM_TYPE = 134 // QuestionMark
    private val ZOMBIE_COUNT_SCALE = intArrayOf(13, 25, 38, 50, 63, 75, 88, 100)

    private data class ResolvedFixedItem(
        val itemType: Int,
        val row: Int,
        val col: Int,
        val probability: Int,
    )

    private data class PoolCacheKey(
        val templateId: Int,
        val channelGrade: Int,
        val activePlayerCount: Int,
    )

    private class PreparedTemplateData(
        val template: MapTemplate,
        val fixedItems: List<ResolvedFixedItem>,
        val pool: IntArray,
    )

    private val defaultPoolCache = ConcurrentHashMap<PoolCacheKey, PreparedTemplateData>()

    fun generate(
        template: MapTemplate,
        randomSeed: Int,
        channelGrade: Int = 0,
        isPracticeMode: Boolean = false,
        activePlayerCount: Int = 2,
        itemSpecs: List<BattleItemSpec> = BattleAttrCatalog.itemSpecs,
        itemTypeResolver: (String) -> Int = BattleAttrCatalog::findItemType,
    ): PrecomputedMapItems {
        val width = template.width
        val height = template.height
        val cellCount = width * height
        if (cellCount <= 0 || itemSpecs.isEmpty()) return PrecomputedMapItems.EMPTY

        val prepared = if (itemSpecs === BattleAttrCatalog.itemSpecs && itemTypeResolver == BattleAttrCatalog::findItemType) {
            val cacheKey = PoolCacheKey(
                templateId = System.identityHashCode(template),
                channelGrade = channelGrade,
                activePlayerCount = activePlayerCount.coerceIn(1, 8),
            )
            val cached = defaultPoolCache[cacheKey]
            if (cached != null && cached.template === template) {
                cached
            } else {
                val overrides = buildOverrides(template, channelGrade, itemTypeResolver)
                val fixed = buildFixedItems(template, channelGrade, itemTypeResolver)
                val pool = buildProbabilityPool(template, channelGrade, activePlayerCount, itemSpecs, overrides)
                PreparedTemplateData(template, fixed, pool).also {
                    if (defaultPoolCache.size < 2048) {
                        defaultPoolCache[cacheKey] = it
                    }
                }
            }
        } else {
            val overrides = buildOverrides(template, channelGrade, itemTypeResolver)
            val fixed = buildFixedItems(template, channelGrade, itemTypeResolver)
            val pool = buildProbabilityPool(template, channelGrade, activePlayerCount, itemSpecs, overrides)
            PreparedTemplateData(template, fixed, pool)
        }
        val fixedItems = prepared.fixedItems
        val pool = prepared.pool

        var rngState = randomSeed
        var nextItemSeq = 0
        val initialGroundItems = mutableListOf<PrecomputedItemEntry>()
        val cellHiddenItems = arrayOfNulls<PrecomputedItemEntry>(cellCount)
        val itemTypeBySeq = LinkedHashMap<Int, Int>()

        fun nextRand15(): Int {
            rngState = rngState * 214013 + 2531011
            return (rngState ushr 16) and 0x7FFF
        }

        fun tryAllocFixed(row: Int, col: Int): PrecomputedItemEntry? {
            if (nextItemSeq >= MAX_STATIC_ITEM_SEQ || fixedItems.isEmpty()) return null
            val probTable = IntArray(100) { EMPTY_ITEM }
            var pCursor = 0
            var chosenType = EMPTY_ITEM
            for (fx in fixedItems) {
                if (fx.col != col || fx.row != row) continue
                val prob = fx.probability
                if (prob == 100) {
                    pCursor = 100
                    chosenType = fx.itemType
                    break
                }
                if (prob !in 1..99) break
                val limit = (100 - pCursor).coerceAtMost(prob)
                for (i in 0 until limit) {
                    probTable[pCursor + i] = fx.itemType
                }
                pCursor += limit
                if (pCursor >= 100) break
            }
            if (pCursor <= 0) return null
            if (chosenType == EMPTY_ITEM) {
                chosenType = probTable[nextRand15() % 100]
                if (chosenType == EMPTY_ITEM) return null
            }
            val seq = nextItemSeq++
            val entry = PrecomputedItemEntry(itemSeq = seq, itemType = chosenType, row = row, col = col)
            itemTypeBySeq[seq] = chosenType
            return entry
        }

        fun tryAllocBoxItem(row: Int, col: Int): PrecomputedItemEntry? {
            if (nextItemSeq >= MAX_ITEM_SLOTS) return null
            tryAllocFixed(row, col)?.let { return it }

            val item = pool[nextRand15()]
            if (nextItemSeq >= MAX_STATIC_ITEM_SEQ) return null
            if (item == EMPTY_ITEM) return null
            if (isPracticeMode && item == PRACTICE_EXCLUDED_ITEM_TYPE) return null
            val seq = nextItemSeq++
            val entry = PrecomputedItemEntry(itemSeq = seq, itemType = item, row = row, col = col)
            itemTypeBySeq[seq] = item
            return entry
        }

        // 严格按 CA.exe sub_565190 行主序 (row 0..height-1, col 0..width-1) 遍历棋盘
        for (row in 0 until height) {
            for (col in 0 until width) {
                val tile = template.initialTileAt(row, col)
                when {
                    tile.kind == TileKind.BOX || tile.kind == TileKind.MOVABLE_BOX -> {
                        cellHiddenItems[row * width + col] = tryAllocBoxItem(row, col)
                    }
                    tile.blockTileId == -1 -> {
                        tryAllocFixed(row, col)?.let { initialGroundItems += it }
                    }
                }
            }
        }

        return PrecomputedMapItems(
            initialGroundItems = initialGroundItems,
            cellHiddenItems = cellHiddenItems,
            itemTypeBySeq = itemTypeBySeq,
        )
    }

    private fun buildOverrides(
        template: MapTemplate,
        channelGrade: Int,
        itemTypeResolver: (String) -> Int,
    ): Map<Int, Int> {
        val overrides = HashMap<Int, Int>()
        for (ov in template.itemTable.weightOverrides) {
            val type = itemTypeResolver(ov.itemName)
            if (type != -1 && !isChannelFilteredItem(channelGrade, type)) {
                overrides[type] = ov.count
            }
        }
        return overrides
    }

    private fun buildFixedItems(
        template: MapTemplate,
        channelGrade: Int,
        itemTypeResolver: (String) -> Int,
    ): List<ResolvedFixedItem> {
        val raw = template.itemTable.fixedItems
        if (raw.isEmpty()) return emptyList()
        val out = ArrayList<ResolvedFixedItem>(raw.size)
        for (fx in raw) {
            val type = itemTypeResolver(fx.itemName)
            // 对齐 CA.exe sub_65F184: 任一定点道具未在 ItemAttr 命中时清零定点表并跳过后续条目
            if (type == -1) return emptyList()
            if (!isChannelFilteredItem(channelGrade, type)) {
                out += ResolvedFixedItem(
                    itemType = type,
                    row = fx.row,
                    col = fx.col,
                    probability = fx.probability,
                )
            }
        }
        return out
    }

    private fun buildProbabilityPool(
        template: MapTemplate,
        channelGrade: Int,
        activePlayerCount: Int,
        itemSpecs: List<BattleItemSpec>,
        overrides: Map<Int, Int>,
    ): IntArray {
        val pool = IntArray(POOL_SIZE) { EMPTY_ITEM }
        val isZombie = template.name.startsWith("Zombie", ignoreCase = true)
        val probScale = template.itemTable.itemSpawnProb
        var cursor = 0

        for (spec in itemSpecs) {
            val type = spec.itemType
            if (isChannelFilteredItem(channelGrade, type)) continue
            var count = overrides[type] ?: (spec.weight * probScale / 100)
            if (isZombie && type == 2 && count > 0 && activePlayerCount in 1..8) {
                count = count * ZOMBIE_COUNT_SCALE[activePlayerCount - 1] / 100
            }
            if (count <= 0) continue
            if (cursor + count > MAX_POOL_CURSOR) break
            for (i in 0 until count) {
                pool[cursor + i] = type
            }
            cursor += count
        }
        return pool
    }

    /** 对应 `CA.exe sub_6789E1(channelGrade, itemType)`：新手频道禁用骷髅/绿魔/飞艇/乌龟。 */
    private fun isChannelFilteredItem(channelGrade: Int, itemType: Int): Boolean =
        channelGrade == 1 && itemType >= 7 &&
            (itemType <= 8 || itemType == 11 || itemType == 25 || itemType == 27 || itemType == 29)
}
