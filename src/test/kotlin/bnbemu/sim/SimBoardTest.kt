package bnbemu.sim

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.InitialCellTile
import bnbemu.data.TileKind
import bnbemu.server.sim.ActorBattleStats
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimBoard
import bnbemu.server.sim.SimBomb
import bnbemu.server.sim.SimSlotSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SimBoardTest {

    private fun buildBoard(
        width: Int = 7,
        height: Int = 7,
        setup: (Array<InitialCellTile>) -> Unit = {},
    ): SimBoard {
        val grid = Array(width * height) { InitialCellTile.EMPTY }
        setup(grid)
        return SimBoard(width = width, height = height).apply {
            reset(grid)
        }
    }

    @Test
    fun `barbed wire blocks walking but lets flame through and cannot be destroyed`() {
        val board = buildBoard { g ->
            g[3 * 7 + 4] = InitialCellTile(TileKind.BARBED_WIRE, blockTileId = 2240)
        }

        assertFalse(board.isWalkable(3, 4))

        // 水柱从 (3,3) 打向右侧：必须穿过铁丝网并继续命中 (3,5)
        val cells = board.computeFlameCells(centerRow = 3, centerCol = 3, power = 3).toSet()
        assertTrue(board.cellIndex(3, 4) in cells, "铁丝网格本身应被水柱覆盖")
        assertTrue(board.cellIndex(3, 5) in cells, "水柱应穿过铁丝网继续外扩")

        // 引爆后仍保持原地形（不可破坏）
        board.explodeAt(centerRow = 3, centerCol = 3, power = 3, nowMs = 1_000L)
        assertEquals(TileKind.BARBED_WIRE, board.tileKindAt(3, 4))
    }

    @Test
    fun `flame propagation stops at WALL and BOX but passes through PASSABLE_HIDE`() {
        val board = buildBoard { g ->
            g[3 * 7 + 4] = InitialCellTile(TileKind.WALL)          // (3,4) 墙
            g[3 * 7 + 2] = InitialCellTile(TileKind.BOX, 1)        // (3,2) 普通箱
            g[2 * 7 + 3] = InitialCellTile(TileKind.PASSABLE_HIDE) // (2,3) 草丛
        }

        val cells = board.computeFlameCells(centerRow = 3, centerCol = 3, power = 3).toSet()

        // 中心必中
        assertTrue(board.cellIndex(3, 3) in cells)
        // 右侧被 (3,4) 墙挡住，墙和墙后 (3,5) 均不受火焰
        assertFalse(board.cellIndex(3, 4) in cells)
        assertFalse(board.cellIndex(3, 5) in cells)
        // 左侧被 (3,2) 箱子挡住，箱后 (3,1) 不受火焰
        assertFalse(board.cellIndex(3, 2) in cells)
        assertFalse(board.cellIndex(3, 1) in cells)
        // 上方草丛 (2,3) 可穿透，且继续传到 (1,3) 和 (0,3)
        assertTrue(board.cellIndex(2, 3) in cells)
        assertTrue(board.cellIndex(1, 3) in cells)
        assertTrue(board.cellIndex(0, 3) in cells)
        // 下方空地传满 3 格到 (6,3)
        assertTrue(board.cellIndex(4, 3) in cells)
        assertTrue(board.cellIndex(5, 3) in cells)
        assertTrue(board.cellIndex(6, 3) in cells)
    }

    private fun simBomb(
        id: Int,
        ownerSlotId: Int,
        row: Int,
        col: Int,
        expireAtMs: Long,
        power: Int,
    ): SimBomb = SimBomb().apply {
        this.active = true
        this.id = id
        this.ownerSlotId = ownerSlotId
        this.gridRow = row
        this.gridCol = col
        this.expireAtMs = expireAtMs
        this.power = power
        this.state = 1
    }

    @Test
    fun `computeDangerMap propagates chain-reaction explosion times across linked bombs`() {
        val board = buildBoard()
        val now = 10_000L
        // 泡 A 在 (3,1) 500ms 后炸，威力 2 → 覆盖 (3,3)
        val bombA = simBomb(id = 1, ownerSlotId = 0, row = 3, col = 1, expireAtMs = now + 500L, power = 2)
        // 泡 B 在 (3,3) 2400ms 后炸，威力 2 → 覆盖 (3,5)，但会被泡 A 连锁引爆，因此危险时间应收敛到 500ms
        val bombB = simBomb(id = 2, ownerSlotId = 1, row = 3, col = 3, expireAtMs = now + 2400L, power = 2)
        // 泡 C 在 (5,5) 独立 1800ms 后炸，不受连锁影响
        val bombC = simBomb(id = 3, ownerSlotId = 1, row = 5, col = 5, expireAtMs = now + 1800L, power = 1)

        val bombs = arrayOf(bombA, bombB, bombC)
        val danger = board.computeDangerMapInto(bombs, bombs.size, now).copyOf()

        assertEquals(500, danger[board.cellIndex(3, 1)])
        assertEquals(500, danger[board.cellIndex(3, 3)])
        assertEquals(500, danger[board.cellIndex(3, 5)], "泡 B 射程末端应被泡 A 连锁提前至 500ms")
        assertEquals(1800, danger[board.cellIndex(5, 5)])
        assertEquals(SimBoard.DANGER_SAFE, danger[board.cellIndex(0, 0)])
    }

    @Test
    fun `dynamic box destroy, push and drill update walkability, obstacles and flame reach`() {
        val board = buildBoard { g ->
            g[2 * 7 + 2] = InitialCellTile(TileKind.BOX, 1)
            g[4 * 7 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
        }
        board.setObstacle(row = 2, col = 4, obstacleType = 3)

        assertFalse(board.isWalkable(2, 2))
        board.onBoxDestroyed(2, 2)
        assertTrue(board.isWalkable(2, 2))

        board.onBoxMoved(fromRow = 4, fromCol = 2, toRow = 4, toCol = 3)
        assertTrue(board.isWalkable(4, 2))
        assertFalse(board.isWalkable(4, 3))
        assertEquals(TileKind.MOVABLE_BOX, board.tileKindAt(4, 3))

        assertEquals(3, board.obstacleTypeAt(2, 4))
        board.onDrill(2, 4, nowMs = 1_000L)
        assertEquals(-1, board.obstacleTypeAt(2, 4))
    }

    @Test
    fun `ground items are destroyed by subsequent flames but not by same-tick spawn`() {
        val board = buildBoard()
        board.addGroundItem(itemSeq = 10, row = 3, col = 4, itemType = 0, nowMs = 1_000L)
        board.addGroundItem(itemSeq = 11, row = 3, col = 2, itemType = 1, nowMs = 2_000L)

        // nowMs = 2_000L 时在 (3,3) 引爆威力 2：
        // - item#10 (spawnedAt=1000 < 2000) 应被火焰烧毁
        // - item#11 (spawnedAt=2000 == nowMs) 不得被同刻引爆误烧
        board.explodeAt(centerRow = 3, centerCol = 3, power = 2, nowMs = 2_000L)

        assertEquals(-1, board.itemSeqAt(3, 4), "先前落地的道具应被火焰烧毁")
        assertEquals(11, board.itemSeqAt(3, 2), "同刻新掉落道具不应被自身引爆误烧")
        assertTrue(board.isCellOnFlame(3, 4, nowMs = 2_200L))
        assertFalse(board.isCellOnFlame(3, 4, nowMs = 2_600L))
    }

    @Test
    fun `actor battle stats grow on items and clamp to character max bounds`() {
        val stats = ActorBattleStats.fromBase(BattleAttrCatalog.bomberStats(0)) // Dao: speed 5..7, bomb 1..10, power 1..7

        assertEquals(1, stats.bombCapacity)
        assertEquals(1, stats.bombPower)
        assertEquals(5, stats.speedLevel)
        val initSpeedPx = stats.speedPxPerSec

        stats.applyItem(0) // Bomb +1
        stats.applyItem(1) // Power +1
        stats.applyItem(2) // Speed +1
        stats.applyItem(3) // Kick
        assertEquals(2, stats.bombCapacity)
        assertEquals(2, stats.bombPower)
        assertEquals(6, stats.speedLevel)
        assertTrue(stats.canKick)
        assertTrue(stats.speedPxPerSec > initSpeedPx)

        stats.applyItem(5) // MaxPower -> 7
        repeat(10) { stats.applyItem(2) } // clamp to maxSpeed 7
        assertEquals(7, stats.bombPower)
        assertEquals(7, stats.speedLevel)
    }

    @Test
    fun `ground items match client single-slot, 139 protection, seq uniqueness, and exact seq removal`() {
        val board = buildBoard { g ->
            g[4 * 7 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
        }

        // 1) 普通道具同格覆盖，旧 seq 被新 seq 顶掉后，用旧 seq 拾取不得误删同格新道具
        assertTrue(board.addGroundItem(itemSeq = 10, row = 3, col = 3, itemType = 0, nowMs = 1_000L))
        assertTrue(board.addGroundItem(itemSeq = 11, row = 3, col = 3, itemType = 1, nowMs = 2_000L))
        assertEquals(11, board.itemSeqAt(3, 3))
        assertEquals(-2, board.removeGroundItemAt(3, 3, itemSeq = 10), "旧 itemSeq 已失效时不得退回误删同格新道具")
        assertEquals(11, board.itemSeqAt(3, 3))
        assertEquals(1, board.removeGroundItemAt(3, 3, itemSeq = 11))
        assertEquals(-1, board.itemSeqAt(3, 3))

        // 2) 未指定 itemSeq 时按格删除仍可清掉该格道具
        assertTrue(board.addGroundItem(itemSeq = 12, row = 3, col = 3, itemType = 2, nowMs = 2_500L))
        assertEquals(2, board.removeGroundItemAt(3, 3, itemSeq = null))
        assertEquals(-1, board.itemSeqAt(3, 3))

        // 3) 同一 itemSeq 加到不同格时应移动而非生成两份
        assertTrue(board.addGroundItem(itemSeq = 20, row = 1, col = 1, itemType = 1, nowMs = 3_000L))
        assertTrue(board.addGroundItem(itemSeq = 20, row = 5, col = 5, itemType = 1, nowMs = 4_000L))
        assertEquals(-1, board.itemSeqAt(1, 1))
        assertEquals(20, board.itemSeqAt(5, 5))
        assertEquals(1, board.activeItemCount)

        // 4) 对齐 sub_4716A5: 格上已有 itemType=139 时拒绝覆盖，且不移动原格中的其他 itemSeq
        assertTrue(board.addGroundItem(itemSeq = 30, row = 2, col = 2, itemType = SimBoard.UNOVERRIDABLE_ITEM_TYPE, nowMs = 5_000L))
        assertFalse(board.addGroundItem(itemSeq = 20, row = 2, col = 2, itemType = 1, nowMs = 6_000L))
        assertEquals(30, board.itemSeqAt(2, 2))
        assertEquals(SimBoard.UNOVERRIDABLE_ITEM_TYPE, board.itemTypeAt(2, 2))
        assertEquals(20, board.itemSeqAt(5, 5), "目标格被 139 拒绝时，原 itemSeq=20 不得从旧格被移除")

        // 5) 推可移动箱覆盖目标格时同步销毁该格地面道具
        assertTrue(board.addGroundItem(itemSeq = 40, row = 4, col = 3, itemType = 0, nowMs = 7_000L))
        board.onBoxMoved(fromRow = 4, fromCol = 2, toRow = 4, toCol = 3)
        assertEquals(-1, board.itemSeqAt(4, 3))
        assertEquals(-2, board.removeGroundItemBySeq(40))
    }

    @Test
    fun `BattleSimulation terrain mutations invalidate cached danger map`() {
        val grid = Array(7 * 7) { InitialCellTile.EMPTY }.apply {
            this[3 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 1)
        }
        val sim = BattleSimulation(width = 7, height = 7)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 0, spawnPosY = 39)),
        )
        sim.registerBomb(bombId = 1, ownerSlotId = 0, row = 3, col = 2, power = 3, fuseMs = 1_000L)

        // 箱子 (3,3) 阻挡水柱，(3,4) 最初安全
        val view = sim.observationView(0)
        assertEquals(SimBoard.DANGER_SAFE, view.dangerAt(3, 4))

        // 外部炸毁 (3,3) 后，危险图缓存必须自动失效，(3,4) 立即变为 1000ms 危险
        sim.onBoxDestroyed(3, 3)
        assertEquals(1_000, view.dangerAt(3, 4))
    }

    @Test
    fun `flameRemainingMsAt and tileHpAt track exact flame decay boundary and multi-hit durability`() {
        val board = buildBoard { g ->
            g[3 * 7 + 4] = InitialCellTile(TileKind.BOX, durability = 2)
            g[3 * 7 + 2] = InitialCellTile(TileKind.WALL)
        }
        assertEquals(2, board.tileHpAt(3, 4))
        assertEquals(0, board.tileHpAt(3, 2))
        assertEquals(0, board.tileHpAt(3, 3))
        assertEquals(0, board.tileHpAt(-1, 0))
        assertEquals(0, board.flameRemainingMsAt(3, 3, nowMs = 1_000L))

        // t=1000 引爆，默认 flameWindowMs=570 -> expireAt=1570
        board.explodeAt(centerRow = 3, centerCol = 3, power = 2, nowMs = 1_000L)

        // 火焰剩余时间与 isCellOnFlame 严格等价
        assertEquals(570, board.flameRemainingMsAt(3, 3, nowMs = 1_000L))
        assertEquals(270, board.flameRemainingMsAt(3, 3, nowMs = 1_300L))
        assertEquals(1, board.flameRemainingMsAt(3, 3, nowMs = 1_569L))
        assertTrue(board.isCellOnFlame(3, 3, nowMs = 1_570L))
        assertEquals(1, board.flameRemainingMsAt(3, 3, nowMs = 1_570L))
        assertFalse(board.isCellOnFlame(3, 3, nowMs = 1_571L))
        assertEquals(0, board.flameRemainingMsAt(3, 3, nowMs = 1_571L))
        assertEquals(0, board.flameRemainingMsAt(-1, 0, nowMs = 1_000L))

        // 多耐久箱第一次命中血量 2 -> 1，仍不可通行；第二次命中血量 1 -> 0 且清为空地
        assertEquals(1, board.tileHpAt(3, 4))
        assertEquals(TileKind.BOX, board.tileKindAt(3, 4))
        board.explodeAt(centerRow = 3, centerCol = 3, power = 2, nowMs = 2_000L)
        assertEquals(0, board.tileHpAt(3, 4))
        assertEquals(TileKind.EMPTY, board.tileKindAt(3, 4))
    }

    @Test
    fun `pin tile survives box destruction or push and supports ray lookup`() {
        val board = buildBoard { g ->
            g[3 * 7 + 4] = InitialCellTile(TileKind.BOX, durability = 1, isPinTile = true)
            g[3 * 7 + 5] = InitialCellTile(TileKind.EMPTY, isPinTile = true)
            g[2 * 7 + 4] = InitialCellTile(TileKind.MOVABLE_BOX, durability = 1)
        }
        assertTrue(board.isPinTileAt(3, 4))
        assertTrue(board.isPinTileAt(3, 5))
        assertFalse(board.isPinTileAt(3, 3))

        // 炸毁 (3,4) 上的箱子后，钉子属性必须依然保留
        board.explodeAt(centerRow = 3, centerCol = 3, power = 1, nowMs = 1_000L)
        assertEquals(TileKind.EMPTY, board.tileKindAt(3, 4))
        assertTrue(board.isPinTileAt(3, 4))

        // 推箱进出 (3,4) 也不得抹除钉子
        board.onBoxMoved(fromRow = 2, fromCol = 4, toRow = 3, toCol = 4)
        assertEquals(TileKind.MOVABLE_BOX, board.tileKindAt(3, 4))
        assertTrue(board.isPinTileAt(3, 4))

        // 射线查找第一颗钉子格
        val hit = board.findFirstPinTileOnRay(fromRow = 3, fromCol = 1, toRow = 3, toCol = 6)
        assertTrue(hit >= 0)
        assertEquals(3, hit ushr 16)
        assertEquals(4, hit and 0xFFFF)
        assertEquals(-1, board.findFirstPinTileOnRay(fromRow = 1, fromCol = 1, toRow = 1, toCol = 6))
        assertEquals(-1, board.findFirstPinTileOnRay(fromRow = 0, fromCol = 0, toRow = 3, toCol = 5))
    }
}
