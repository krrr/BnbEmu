package bnbemu.server

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.InitialCellTile
import bnbemu.data.MapTemplate
import bnbemu.data.TileKind
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.sim.ActorBattleStats
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimBoard
import bnbemu.server.sim.SimBomb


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

/**
 * 在线服务端用的线程安全世界模型门面（底层委托给纯仿真内核 [SimBoard]）：
 * - 当挂载在 [BattleSession] 上时，直接共享 [BattleSimulation.board] 与槽位成长属性，实现在线与无头共用唯一规则实现；
 * - 当在单元测试中独立构造时，内部持有独立的 [SimBoard] 与槽位属性表。
 */
class BattleWorldState internal constructor(
    internal val board: SimBoard,
    private val sim: BattleSimulation? = null,
) {
    constructor(
        width: Int,
        height: Int,
        initialTiles: Array<InitialCellTile>,
        precomputedItems: PrecomputedMapItems = PrecomputedMapItems.EMPTY,
    ) : this(
        board = SimBoard(width = width, height = height).apply {
            reset(initialTiles, precomputedItems)
        },
        sim = null,
    )

    val width: Int get() = board.width
    val height: Int get() = board.height

    private val lock = Any()
    private val standaloneSlotStats: Array<ActorBattleStats>? =
        if (sim == null) Array(MAX_SESSION_SLOTS) { ActorBattleStats.fromBase() } else null

    fun inBounds(row: Int, col: Int): Boolean = board.inBounds(row, col)

    fun cellIndex(row: Int, col: Int): Int = board.cellIndex(row, col)

    // ========================================================================
    // 地形查询与动态变更
    // ========================================================================

    fun tileKindAt(row: Int, col: Int): TileKind = synchronized(lock) {
        board.tileKindAt(row, col)
    }

    fun isWalkable(row: Int, col: Int): Boolean = tileKindAt(row, col).walkable

    fun isDestructible(row: Int, col: Int): Boolean = tileKindAt(row, col).destructible

    fun onBoxDestroyed(row: Int, col: Int) = synchronized(lock) {
        board.onBoxDestroyed(row, col)
        sim?.invalidateDangerCache()
    }

    fun onBoxMoved(fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) = synchronized(lock) {
        board.onBoxMoved(fromRow, fromCol, toRow, toCol)
        sim?.invalidateDangerCache()
    }

    fun onDrill(row: Int, col: Int, nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        board.onDrill(row, col, nowMs)
        sim?.invalidateDangerCache()
    }

    fun snapshotTiles(): List<TileKind> = synchronized(lock) {
        board.snapshotTiles()
    }

    // ========================================================================
    // 精确十字水柱传播、火焰窗口与连锁危险时间图
    // ========================================================================

    fun computeFlameCells(centerRow: Int, centerCol: Int, power: Int): List<Int> = synchronized(lock) {
        board.computeFlameCells(centerRow, centerCol, power)
    }

    fun onBombExploded(
        centerRow: Int,
        centerCol: Int,
        power: Int,
        nowMs: Long,
    ): List<Int> = synchronized(lock) {
        val count = board.explodeAt(centerRow, centerCol, power, nowMs)
        sim?.invalidateDangerCache()
        ArrayList<Int>(count).apply {
            for (i in 0 until count) add(board.flameScratch[i])
        }
    }

    /** 保留空实现兼容旧调用方（[SimBoard] 火焰过期为 O(1) 时间戳比对，无需清理遍历）。 */
    fun pruneExpiredFlames(nowMs: Long) {
        // no-op: SimBoard checks `nowMs <= flameExpireAt[idx]` in O(1)
    }

    fun isCellOnFlame(row: Int, col: Int, nowMs: Long): Boolean = synchronized(lock) {
        board.isCellOnFlame(row, col, nowMs)
    }

    fun computeDangerMap(bombs: List<Bomb>, nowMs: Long): IntArray = synchronized(lock) {
        val active = bombs.filter { it.state != 0 && board.inBounds(it.gridX, it.gridY) }
        val tmp = Array(active.size) { i ->
            val src = active[i]
            SimBomb().apply {
                this.active = true
                this.id = src.id
                this.ownerSlotId = src.ownerSlotId
                this.gridRow = src.gridX
                this.gridCol = src.gridY
                this.power = src.power
                this.expireAtMs = src.expireAt
                this.isRemote = src.isRemote
                this.state = src.state
            }
        }
        board.computeDangerMapInto(tmp, tmp.size, nowMs).copyOf()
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
    ): GroundItem? = synchronized(lock) {
        if (!board.addGroundItem(itemSeq, row, col, itemType, nowMs)) return@synchronized null
        GroundItem(
            itemSeq = itemSeq,
            row = row,
            col = col,
            itemType = itemType,
            category = BattleAttrCatalog.itemCategory(itemType),
            spawnedAtMs = nowMs,
        )
    }

    fun onClientReportedGroundItem(
        itemSeq: Int,
        row: Int,
        col: Int,
        nowMs: Long,
    ): GroundItem? = synchronized(lock) {
        val resolvedType = board.onClientReportedGroundItem(itemSeq, row, col, nowMs)
        if (resolvedType == -2) return@synchronized null
        GroundItem(
            itemSeq = itemSeq,
            row = row,
            col = col,
            itemType = resolvedType,
            category = BattleAttrCatalog.itemCategory(resolvedType),
            spawnedAtMs = nowMs,
        )
    }

    fun resolveItemType(itemSeq: Int): Int? = synchronized(lock) {
        val t = board.resolveItemType(itemSeq)
        if (t >= 0) t else null
    }

    fun hiddenItemAt(row: Int, col: Int): Pair<Int, Int>? = synchronized(lock) {
        val seq = board.hiddenItemSeqAt(row, col)
        val type = board.hiddenItemTypeAt(row, col)
        if (seq >= 0 && type >= 0) seq to type else null
    }

    fun removeGroundItem(itemSeq: Int): GroundItem? = synchronized(lock) {
        for (i in 0 until board.activeItemCount) {
            if (board.activeItemSeqAt(i) == itemSeq) {
                val cell = board.activeItemCellAt(i)
                val row = board.rowOf(cell)
                val col = board.colOf(cell)
                val type = board.activeItemTypeAt(i)
                val spawned = board.activeItemSpawnedAt(i)
                board.removeGroundItemAtIndex(cell)
                return@synchronized GroundItem(
                    itemSeq = itemSeq,
                    row = row,
                    col = col,
                    itemType = type,
                    category = BattleAttrCatalog.itemCategory(type),
                    spawnedAtMs = spawned,
                )
            }
        }
        null
    }

    fun removeGroundItemAt(row: Int, col: Int, itemSeq: Int? = null): GroundItem? = synchronized(lock) {
        if (itemSeq != null) {
            removeGroundItem(itemSeq)?.let { return@synchronized it }
        }
        if (!board.inBounds(row, col)) return@synchronized null
        val seq = board.itemSeqAt(row, col)
        if (seq < 0) return@synchronized null
        val type = board.itemTypeAt(row, col)
        val spawned = board.itemSpawnedAt(row, col)
        board.removeGroundItemAtIndex(board.cellIndex(row, col))
        GroundItem(
            itemSeq = seq,
            row = row,
            col = col,
            itemType = type,
            category = BattleAttrCatalog.itemCategory(type),
            spawnedAtMs = spawned,
        )
    }

    fun groundItemAt(row: Int, col: Int): GroundItem? = synchronized(lock) {
        if (!board.inBounds(row, col)) return@synchronized null
        val seq = board.itemSeqAt(row, col)
        if (seq < 0) return@synchronized null
        val type = board.itemTypeAt(row, col)
        GroundItem(
            itemSeq = seq,
            row = row,
            col = col,
            itemType = type,
            category = BattleAttrCatalog.itemCategory(type),
            spawnedAtMs = board.itemSpawnedAt(row, col),
        )
    }

    fun snapshotGroundItems(): List<GroundItem> = synchronized(lock) {
        val count = board.activeItemCount
        val out = ArrayList<GroundItem>(count)
        for (i in 0 until count) {
            val cell = board.activeItemCellAt(i)
            val type = board.activeItemTypeAt(i)
            out += GroundItem(
                itemSeq = board.activeItemSeqAt(i),
                row = board.rowOf(cell),
                col = board.colOf(cell),
                itemType = type,
                category = BattleAttrCatalog.itemCategory(type),
                spawnedAtMs = board.activeItemSpawnedAt(i),
            )
        }
        out
    }

    fun setObstacle(row: Int, col: Int, obstacleType: Int) = synchronized(lock) {
        board.setObstacle(row, col, obstacleType)
    }

    fun removeObstacle(row: Int, col: Int): GroundObstacle? = synchronized(lock) {
        val prev = board.removeObstacle(row, col)
        if (prev >= 0) GroundObstacle(row, col, prev) else null
    }

    fun obstacleAt(row: Int, col: Int): GroundObstacle? = synchronized(lock) {
        val t = board.obstacleTypeAt(row, col)
        if (t >= 0) GroundObstacle(row, col, t) else null
    }

    // ========================================================================
    // 槽位局内成长能力
    // ========================================================================

    fun initSlotStats(slotId: Int, bomberId: Int) = synchronized(lock) {
        if (sim != null) {
            sim.initSlotStats(slotId, bomberId)
        } else if (slotId in 0 until MAX_SESSION_SLOTS) {
            standaloneSlotStats!![slotId] = ActorBattleStats.fromBase(BattleAttrCatalog.bomberStats(bomberId))
        }
    }

    fun stats(slotId: Int): ActorBattleStats = synchronized(lock) {
        if (sim != null) {
            sim.slot(slotId)?.stats?.copy() ?: ActorBattleStats.fromBase()
        } else {
            standaloneSlotStats!!.getOrNull(slotId)?.copy() ?: ActorBattleStats.fromBase()
        }
    }

    fun applyItemToSlot(slotId: Int, itemType: Int): ActorBattleStats? = synchronized(lock) {
        if (slotId !in 0 until MAX_SESSION_SLOTS) return@synchronized null
        if (sim != null) {
            sim.slot(slotId)?.stats?.apply { applyItem(itemType) }?.copy()
        } else {
            standaloneSlotStats!![slotId].apply { applyItem(itemType) }.copy()
        }
    }

    fun clearDynamicState() = synchronized(lock) {
        board.clearDynamicState()
        sim?.invalidateDangerCache()
    }

    companion object {
        fun wrapping(sim: BattleSimulation): BattleWorldState =
            BattleWorldState(board = sim.board, sim = sim)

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
