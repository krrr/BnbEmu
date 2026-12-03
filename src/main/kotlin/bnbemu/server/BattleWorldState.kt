package bnbemu.server

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.BomberBaseStats
import bnbemu.data.InitialCellTile
import bnbemu.data.MapTemplate
import bnbemu.data.TileKind
import bnbemu.domain.MAX_SESSION_SLOTS

/** 单局棋盘可变单格状态。 */
data class CellTile(
    var kind: TileKind = TileKind.EMPTY,
    var hp: Int = 0,
    var blockTileId: Int = -1,
    var hiddenItemSeq: Int = -1,
    var hiddenItemType: Int = -1,
) {
    val walkable: Boolean get() = kind.walkable
    val destructible: Boolean get() = kind.destructible
    val blocksFlame: Boolean get() = kind.blocksFlame
}

/** 地面待拾取道具实例（由 `op 154 action=4` 炸箱或 `op 295 DynamicItemDrop` 产生）。 */
data class GroundItem(
    val itemSeq: Int,
    val row: Int,
    val col: Int,
    /** `ItemAttr` 下标（`0..142`）；`-1` 表示仅知箱子已爆出但未知具体类型。 */
    val itemType: Int,
    val category: BattleItemCategory,
    val spawnedAtMs: Long,
)

/** 地面陷阱/障碍物实例（香蕉皮 / 图钉 / 地雷 / 陷阱）。 */
data class GroundObstacle(
    val row: Int,
    val col: Int,
    val obstacleType: Int,
)

/** 单个槽位在局内的实时成长属性（开局由 `BomberAttr` 初始化，吃道具实时更新）。 */
data class ActorBattleStats(
    var bombCapacity: Int,
    val maxBombCapacity: Int,
    var bombPower: Int,
    val maxBombPower: Int,
    var speedLevel: Int,
    val maxSpeedLevel: Int,
    var canKick: Boolean = false,
    var canPunch: Boolean = false,
    var hasShield: Boolean = false,
    var needleCount: Int = 0,
) {
    val speedPxPerSec: Long
        get() = BattleAttrCatalog.speedLevelToPxPerSec(speedLevel)

    fun applyItem(itemType: Int) {
        if (itemType < 0) return
        when (BattleAttrCatalog.itemCategory(itemType)) {
            BattleItemCategory.BOMB -> bombCapacity = (bombCapacity + 1).coerceAtMost(maxBombCapacity)
            BattleItemCategory.POWER -> bombPower = (bombPower + 1).coerceAtMost(maxBombPower)
            BattleItemCategory.MAX_POWER -> bombPower = maxBombPower
            BattleItemCategory.SPEED -> speedLevel = (speedLevel + 1).coerceAtMost(maxSpeedLevel)
            BattleItemCategory.MAX_SPEED -> speedLevel = maxSpeedLevel
            BattleItemCategory.KICK -> canKick = true
            BattleItemCategory.PUNCH -> canPunch = true
            BattleItemCategory.SUPERMAN -> {
                bombCapacity = maxBombCapacity
                bombPower = maxBombPower
                speedLevel = maxSpeedLevel
            }
            BattleItemCategory.NEEDLE -> needleCount = (needleCount + 1).coerceAtMost(9)
            BattleItemCategory.SHIELD -> hasShield = true
            BattleItemCategory.VEHICLE,
            BattleItemCategory.LUCCI,
            BattleItemCategory.SPECIAL,
            BattleItemCategory.OTHER -> Unit
        }
    }

    companion object {
        fun fromBase(base: BomberBaseStats = BomberBaseStats.DEFAULT): ActorBattleStats =
            ActorBattleStats(
                bombCapacity = base.initBomb,
                maxBombCapacity = base.maxBomb,
                bombPower = base.initPower,
                maxBombPower = base.maxPower,
                speedLevel = base.initSpeed,
                maxSpeedLevel = base.maxSpeed,
            )
    }
}

/**
 * 单局战斗的权威世界模型（纯内存、零 Netty/协议依赖）：
 * - 动态棋盘地形（区分空地、不可破坏墙、可破坏箱、可推箱、可穿行躲藏块如草丛）；
 * - 精确十字水柱传播（遇墙/箱截断，不穿墙）与活跃火焰时间窗口；
 * - 含连锁引爆传导的逐格危险时间图（`DangerMap`）；
 * - 地面道具池、地面陷阱池、以及各槽位的局内成长能力。
 */
class BattleWorldState(
    val width: Int,
    val height: Int,
    initialTiles: Array<InitialCellTile>,
    precomputedItems: PrecomputedMapItems = PrecomputedMapItems.EMPTY,
) {
    private val lock = Any()

    private val tiles: Array<CellTile> = Array(width * height) { idx ->
        val src = initialTiles.getOrNull(idx) ?: InitialCellTile.EMPTY
        val hidden = precomputedItems.cellHiddenItems.getOrNull(idx)
        CellTile(
            kind = src.kind,
            hp = src.durability,
            blockTileId = src.blockTileId,
            hiddenItemSeq = hidden?.itemSeq ?: -1,
            hiddenItemType = hidden?.itemType ?: -1,
        )
    }

    /** `cellIndex -> flameExpiresAtMs`（单格级精确火焰窗口，已做墙体与方块截断）。 */
    private val activeFlames = HashMap<Int, Long>()

    /** `itemSeq -> GroundItem`（炸箱或 op 295 掉落的地面道具池）。 */
    private val groundItems = LinkedHashMap<Int, GroundItem>()

    /** 已在地面揭示/生成过的 `itemSeq` 集合，防止服务端自行爆箱与客户端 `op 154` 重复生成或复活已被吃掉的道具。 */
    private val revealedItemSeqs = HashSet<Int>()

    /** 预计算阶段的 `itemSeq -> itemType` 权威查找表（不可变）。 */
    private val itemTypeBySeq: Map<Int, Int> = precomputedItems.itemTypeBySeq

    /** `cellIndex -> GroundObstacle`（地面障碍物/陷阱池）。 */
    private val groundObstacles = LinkedHashMap<Int, GroundObstacle>()

    /** 槽位 `0..7` 的实时成长属性。 */
    private val slotStats = Array(MAX_SESSION_SLOTS) { ActorBattleStats.fromBase() }

    init {
        for (entry in precomputedItems.initialGroundItems) {
            if (entry.itemSeq >= 0 && inBounds(entry.row, entry.col)) {
                groundItems[entry.itemSeq] = GroundItem(
                    itemSeq = entry.itemSeq,
                    row = entry.row,
                    col = entry.col,
                    itemType = entry.itemType,
                    category = BattleAttrCatalog.itemCategory(entry.itemType),
                    spawnedAtMs = 0L,
                )
                revealedItemSeqs += entry.itemSeq
            }
        }
    }

    fun inBounds(row: Int, col: Int): Boolean = row in 0 until height && col in 0 until width

    fun cellIndex(row: Int, col: Int): Int = row * width + col

    // ========================================================================
    // 地形查询与动态变更
    // ========================================================================

    fun tileKindAt(row: Int, col: Int): TileKind {
        if (!inBounds(row, col)) return TileKind.WALL
        return synchronized(lock) { tiles[cellIndex(row, col)].kind }
    }

    fun isWalkable(row: Int, col: Int): Boolean = tileKindAt(row, col).walkable

    fun isDestructible(row: Int, col: Int): Boolean = tileKindAt(row, col).destructible

    fun onBoxDestroyed(row: Int, col: Int) {
        if (!inBounds(row, col)) return
        synchronized(lock) {
            val tile = tiles[cellIndex(row, col)]
            if (tile.kind == TileKind.BOX || tile.kind == TileKind.MOVABLE_BOX || tile.kind == TileKind.WALL) {
                // 客户端 op 126 已明确回报方块彻底销毁（-1），无论原分类是否为耐久箱均清为空地
                tile.kind = TileKind.EMPTY
                tile.hp = 0
                tile.blockTileId = -1
                tile.hiddenItemSeq = -1
                tile.hiddenItemType = -1
            }
        }
    }

    fun onBoxMoved(fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {
        if (!inBounds(fromRow, fromCol) || !inBounds(toRow, toCol)) return
        synchronized(lock) {
            val src = tiles[cellIndex(fromRow, fromCol)]
            val dst = tiles[cellIndex(toRow, toCol)]
            val movedHp = if (src.hp > 0) src.hp else 1
            val movedBlockId = src.blockTileId
            val movedItemSeq = src.hiddenItemSeq
            val movedItemType = src.hiddenItemType
            src.kind = TileKind.EMPTY
            src.hp = 0
            src.blockTileId = -1
            src.hiddenItemSeq = -1
            src.hiddenItemType = -1
            dst.kind = TileKind.MOVABLE_BOX
            dst.hp = movedHp
            dst.blockTileId = movedBlockId
            dst.hiddenItemSeq = movedItemSeq
            dst.hiddenItemType = movedItemType
        }
    }

    fun onDrill(row: Int, col: Int, nowMs: Long = System.currentTimeMillis()) {
        if (!inBounds(row, col)) return
        synchronized(lock) {
            val idx = cellIndex(row, col)
            val tile = tiles[idx]
            if (tile.kind.destructible) {
                destroyBoxAndRevealLocked(row, col, tile, nowMs)
            }
            groundObstacles.remove(idx)
        }
    }

    fun snapshotTiles(): List<TileKind> = synchronized(lock) {
        ArrayList<TileKind>(tiles.size).apply {
            for (t in tiles) add(t.kind)
        }
    }

    // ========================================================================
    // 精确十字水柱传播、火焰窗口与连锁危险时间图
    // ========================================================================

    /**
     * 计算一颗水泡在当前地形下的精确十字水柱影响格列表（格索引 `row * width + col`）：
     * - 中心格始终计入（若在棋盘内）；
     * - 向四向各延伸至多 [power] 格，遇到 [TileKind.WALL] / [TileKind.BOX] / [TileKind.MOVABLE_BOX]
     *   即刻截断（不穿墙，也不把正在被炸的箱格记为开放火格，与 CA.exe `sub_565E9F` 一致）；
     * - [TileKind.PASSABLE_HIDE]（草丛等）不阻挡火焰传播。
     */
    fun computeFlameCells(centerRow: Int, centerCol: Int, power: Int): List<Int> = synchronized(lock) {
        computeFlameCellsLocked(centerRow, centerCol, power)
    }

    private fun computeFlameCellsLocked(centerRow: Int, centerCol: Int, power: Int): List<Int> {
        if (!inBounds(centerRow, centerCol)) return emptyList()
        val effPower = power.coerceAtLeast(1)
        val out = ArrayList<Int>(1 + effPower * 4)
        out += cellIndex(centerRow, centerCol)
        for (d in CARDINAL_DIRS) {
            val dr = d[0]
            val dc = d[1]
            for (step in 1..effPower) {
                val r = centerRow + dr * step
                val c = centerCol + dc * step
                if (!inBounds(r, c)) break
                val idx = cellIndex(r, c)
                if (tiles[idx].blocksFlame) break
                out += idx
            }
        }
        return out
    }

    /**
     * 水泡引爆登记：
     * 1. 按当前地形计算精确水柱格并写入 [activeFlames] 过期窗口；
     * 2. 烧毁已存在于火焰格上的地面道具（`spawnedAtMs < nowMs`，不误烧本次新炸出的隐藏道具）；
     * 3. 扣减被水柱末端命中的可破坏方块耐久，耐久归零时清为空地并立刻揭晓其预计算的隐藏道具（支持无真人客户端的无头模拟）。
     */
    fun onBombExploded(
        centerRow: Int,
        centerCol: Int,
        power: Int,
        nowMs: Long,
    ): List<Int> = synchronized(lock) {
        val cells = computeFlameCellsLocked(centerRow, centerCol, power)
        val expiresAt = nowMs + DEFAULT_FLAME_WINDOW_MS
        for (idx in cells) {
            val prev = activeFlames[idx]
            if (prev == null || expiresAt > prev) {
                activeFlames[idx] = expiresAt
            }
        }
        if (groundItems.isNotEmpty() && cells.isNotEmpty()) {
            val flameSet = cells.toHashSet()
            val it = groundItems.entries.iterator()
            while (it.hasNext()) {
                val item = it.next().value
                if (item.spawnedAtMs < nowMs && cellIndex(item.row, item.col) in flameSet) {
                    it.remove()
                }
            }
        }
        if (inBounds(centerRow, centerCol)) {
            val effPower = power.coerceAtLeast(1)
            for (d in CARDINAL_DIRS) {
                val dr = d[0]
                val dc = d[1]
                for (step in 1..effPower) {
                    val r = centerRow + dr * step
                    val c = centerCol + dc * step
                    if (!inBounds(r, c)) break
                    val tile = tiles[cellIndex(r, c)]
                    if (!tile.blocksFlame) continue
                    if (tile.kind == TileKind.BOX || tile.kind == TileKind.MOVABLE_BOX) {
                        if (tile.hp > 1) {
                            tile.hp -= 1
                        } else {
                            destroyBoxAndRevealLocked(r, c, tile, nowMs)
                        }
                    }
                    break
                }
            }
        }
        cells
    }

    private fun destroyBoxAndRevealLocked(row: Int, col: Int, tile: CellTile, nowMs: Long) {
        val seq = tile.hiddenItemSeq
        val type = tile.hiddenItemType
        tile.kind = TileKind.EMPTY
        tile.hp = 0
        tile.blockTileId = -1
        tile.hiddenItemSeq = -1
        tile.hiddenItemType = -1
        if (seq >= 0 && type >= 0 && revealedItemSeqs.add(seq)) {
            groundItems[seq] = GroundItem(
                itemSeq = seq,
                row = row,
                col = col,
                itemType = type,
                category = BattleAttrCatalog.itemCategory(type),
                spawnedAtMs = nowMs,
            )
        }
    }

    fun pruneExpiredFlames(nowMs: Long) {
        synchronized(lock) {
            activeFlames.entries.removeIf { nowMs > it.value }
        }
    }

    fun isCellOnFlame(row: Int, col: Int, nowMs: Long): Boolean {
        if (!inBounds(row, col)) return false
        return synchronized(lock) {
            val exp = activeFlames[cellIndex(row, col)] ?: return@synchronized false
            nowMs <= exp
        }
    }

    /**
     * 计算整张棋盘的逐格危险时间图（行主序 `width * height`）：
     * - [DANGER_SAFE] (`-1`)：当前安全，无活跃火焰也无在途水泡波及；
     * - `0`：当前正在燃烧或即将同帧引爆；
     * - `> 0`：距最早水柱（含连锁引爆传导）到达该格的剩余毫秒数。
     */
    fun computeDangerMap(bombs: List<Bomb>, nowMs: Long): IntArray = synchronized(lock) {
        val danger = IntArray(width * height) { DANGER_SAFE }

        // 1) 当前活跃火焰格直接标 0
        for ((idx, exp) in activeFlames) {
            if (nowMs <= exp && idx in danger.indices) {
                danger[idx] = 0
            }
        }

        val activeBombs = bombs.filter { it.state != 0 && inBounds(it.gridX, it.gridY) }
        if (activeBombs.isEmpty()) return danger

        val n = activeBombs.size
        val bombCells = IntArray(n) { i -> cellIndex(activeBombs[i].gridX, activeBombs[i].gridY) }
        val blasts = Array(n) { i ->
            val b = activeBombs[i]
            computeFlameCellsLocked(b.gridX, b.gridY, b.power)
        }
        val blastSets = Array(n) { i -> blasts[i].toHashSet() }
        val effectiveExpire = LongArray(n) { i ->
            val b = activeBombs[i]
            when {
                danger[bombCells[i]] == 0 -> nowMs
                b.isRemote -> nowMs + REMOTE_BOMB_ASSUMED_DANGER_MS
                else -> b.expireAt
            }
        }

        // 2) 不动点连锁传导：若 A 泡水柱覆盖 B 泡格，则 B 泡不会晚于 A 泡爆炸
        var changed = true
        var guard = 0
        while (changed && guard < n) {
            changed = false
            guard++
            for (i in 0 until n) {
                val ti = effectiveExpire[i]
                val reach = blastSets[i]
                for (j in 0 until n) {
                    if (i == j) continue
                    if (bombCells[j] in reach && ti < effectiveExpire[j]) {
                        effectiveExpire[j] = ti
                        changed = true
                    }
                }
            }
        }

        // 3) 投影每颗水泡的最早危险时间到棋盘
        for (i in 0 until n) {
            val remainMs = (effectiveExpire[i] - nowMs).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            for (idx in blasts[i]) {
                val cur = danger[idx]
                if (cur == DANGER_SAFE || remainMs < cur) {
                    danger[idx] = remainMs
                }
            }
        }

        danger
    }

    // ========================================================================
    // 地面道具池 & 地面陷阱池
    // ========================================================================

    fun addGroundItem(
        itemSeq: Int,
        row: Int,
        col: Int,
        itemType: Int,
        nowMs: Long,
    ): GroundItem? {
        if (itemSeq < 0 || !inBounds(row, col)) return null
        val item = GroundItem(
            itemSeq = itemSeq,
            row = row,
            col = col,
            itemType = itemType,
            category = BattleAttrCatalog.itemCategory(itemType),
            spawnedAtMs = nowMs,
        )
        synchronized(lock) {
            groundItems[itemSeq] = item
            revealedItemSeqs += itemSeq
        }
        return item
    }

    /**
     * 处理客户端 `C→S op 154 action=4` 上报的炸箱掉落（仅含 `itemSeq` 无 `itemType`）：
     * - 若该 `itemSeq` 已由服务端爆箱/钻头或之前上报过（已在 [revealedItemSeqs] 中），幂等跳过，防止已被 Bot 吃掉或烧毁的道具复活；
     * - 否则优先从预计算表 [itemTypeBySeq] 还原真实 `itemType`，再落入地面道具池。
     */
    fun onClientReportedGroundItem(
        itemSeq: Int,
        row: Int,
        col: Int,
        nowMs: Long,
    ): GroundItem? {
        if (itemSeq !in 0 until 0xFFFF || !inBounds(row, col)) return null
        synchronized(lock) {
            if (!revealedItemSeqs.add(itemSeq)) return null
            val resolvedType = itemTypeBySeq[itemSeq] ?: -1
            val item = GroundItem(
                itemSeq = itemSeq,
                row = row,
                col = col,
                itemType = resolvedType,
                category = BattleAttrCatalog.itemCategory(resolvedType),
                spawnedAtMs = nowMs,
            )
            groundItems[itemSeq] = item
            return item
        }
    }

    fun resolveItemType(itemSeq: Int): Int? = synchronized(lock) {
        itemTypeBySeq[itemSeq] ?: groundItems[itemSeq]?.itemType
    }

    fun hiddenItemAt(row: Int, col: Int): Pair<Int, Int>? {
        if (!inBounds(row, col)) return null
        return synchronized(lock) {
            val t = tiles[cellIndex(row, col)]
            if (t.hiddenItemSeq >= 0 && t.hiddenItemType >= 0) t.hiddenItemSeq to t.hiddenItemType else null
        }
    }

    fun removeGroundItem(itemSeq: Int): GroundItem? = synchronized(lock) {
        groundItems.remove(itemSeq)
    }

    fun removeGroundItemAt(row: Int, col: Int, itemSeq: Int? = null): GroundItem? = synchronized(lock) {
        if (itemSeq != null) {
            groundItems.remove(itemSeq)?.let { return@synchronized it }
        }
        val match = groundItems.values.firstOrNull { it.row == row && it.col == col } ?: return@synchronized null
        groundItems.remove(match.itemSeq)
    }

    fun groundItemAt(row: Int, col: Int): GroundItem? {
        if (!inBounds(row, col)) return null
        return synchronized(lock) {
            groundItems.values.firstOrNull { it.row == row && it.col == col }
        }
    }

    fun snapshotGroundItems(): List<GroundItem> = synchronized(lock) {
        groundItems.values.toList()
    }

    fun setObstacle(row: Int, col: Int, obstacleType: Int) {
        if (!inBounds(row, col)) return
        synchronized(lock) {
            groundObstacles[cellIndex(row, col)] = GroundObstacle(row, col, obstacleType)
        }
    }

    fun removeObstacle(row: Int, col: Int): GroundObstacle? {
        if (!inBounds(row, col)) return null
        return synchronized(lock) {
            groundObstacles.remove(cellIndex(row, col))
        }
    }

    fun obstacleAt(row: Int, col: Int): GroundObstacle? {
        if (!inBounds(row, col)) return null
        return synchronized(lock) {
            groundObstacles[cellIndex(row, col)]
        }
    }

    // ========================================================================
    // 槽位局内成长能力
    // ========================================================================

    fun initSlotStats(slotId: Int, bomberId: Int) {
        if (slotId !in slotStats.indices) return
        val base = BattleAttrCatalog.bomberStats(bomberId)
        synchronized(lock) {
            slotStats[slotId] = ActorBattleStats.fromBase(base)
        }
    }

    fun stats(slotId: Int): ActorBattleStats = synchronized(lock) {
        slotStats.getOrNull(slotId)?.copy() ?: ActorBattleStats.fromBase()
    }

    fun applyItemToSlot(slotId: Int, itemType: Int): ActorBattleStats? {
        if (slotId !in slotStats.indices) return null
        return synchronized(lock) {
            slotStats[slotId].apply { applyItem(itemType) }.copy()
        }
    }

    fun clearDynamicState() {
        synchronized(lock) {
            activeFlames.clear()
            groundItems.clear()
            groundObstacles.clear()
            revealedItemSeqs.clear()
        }
    }

    companion object {
        const val DANGER_SAFE = -1
        /** 水柱伤害持续窗口（对应客户端 Fire00 19 帧 ≈ 570ms）。 */
        const val DEFAULT_FLAME_WINDOW_MS = 570L
        const val REMOTE_BOMB_ASSUMED_DANGER_MS = 500L

        private val CARDINAL_DIRS = arrayOf(
            intArrayOf(-1, 0),
            intArrayOf(1, 0),
            intArrayOf(0, -1),
            intArrayOf(0, 1),
        )

        fun fromMapTemplate(
            template: MapTemplate?,
            precomputedItems: PrecomputedMapItems = PrecomputedMapItems.EMPTY,
            defaultWidth: Int = 15,
            defaultHeight: Int = 13,
        ): BattleWorldState {
            val w = template?.width ?: defaultWidth
            val h = template?.height ?: defaultHeight
            val tiles = template?.copyInitialTileGrid() ?: Array(w * h) { InitialCellTile.EMPTY }
            return BattleWorldState(
                width = w,
                height = h,
                initialTiles = tiles,
                precomputedItems = precomputedItems,
            )
        }
    }
}
