package bnbemu.bot

import bnbemu.data.InitialCellTile
import bnbemu.data.TileKind
import bnbemu.server.BattleWorldState
import bnbemu.server.sim.SimBoard
import bnbemu.server.sim.SimBomb
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BattleWorldStateTest {

    private fun buildWorld(
        width: Int = 7,
        height: Int = 7,
        setup: (Array<InitialCellTile>) -> Unit = {},
    ): BattleWorldState {
        val grid = Array(width * height) { InitialCellTile.EMPTY }
        setup(grid)
        return BattleWorldState(width = width, height = height, initialTiles = grid)
    }

    @Test
    fun `flame propagation stops at WALL and BOX but passes through PASSABLE_HIDE`() {
        val world = buildWorld { g ->
            g[3 * 7 + 4] = InitialCellTile(TileKind.WALL)          // (3,4) 墙
            g[3 * 7 + 2] = InitialCellTile(TileKind.BOX, 1)        // (3,2) 普通箱
            g[2 * 7 + 3] = InitialCellTile(TileKind.PASSABLE_HIDE) // (2,3) 草丛
        }

        val cells = world.computeFlameCells(centerRow = 3, centerCol = 3, power = 3).toSet()

        // 中心必中
        assertTrue(world.cellIndex(3, 3) in cells)
        // 右侧被 (3,4) 墙挡住，墙和墙后 (3,5) 均不受火焰
        assertFalse(world.cellIndex(3, 4) in cells)
        assertFalse(world.cellIndex(3, 5) in cells)
        // 左侧被 (3,2) 箱子挡住，箱后 (3,1) 不受火焰
        assertFalse(world.cellIndex(3, 2) in cells)
        assertFalse(world.cellIndex(3, 1) in cells)
        // 上方草丛 (2,3) 可穿透，且继续传到 (1,3) 和 (0,3)
        assertTrue(world.cellIndex(2, 3) in cells)
        assertTrue(world.cellIndex(1, 3) in cells)
        assertTrue(world.cellIndex(0, 3) in cells)
        // 下方空地传满 3 格到 (6,3)
        assertTrue(world.cellIndex(4, 3) in cells)
        assertTrue(world.cellIndex(5, 3) in cells)
        assertTrue(world.cellIndex(6, 3) in cells)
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
        val world = buildWorld()
        val now = 10_000L
        // 泡 A 在 (3,1) 500ms 后炸，威力 2 → 覆盖 (3,3)
        val bombA = simBomb(id = 1, ownerSlotId = 0, row = 3, col = 1, expireAtMs = now + 500L, power = 2)
        // 泡 B 在 (3,3) 2400ms 后炸，威力 2 → 覆盖 (3,5)，但会被泡 A 连锁引爆，因此危险时间应收敛到 500ms
        val bombB = simBomb(id = 2, ownerSlotId = 1, row = 3, col = 3, expireAtMs = now + 2400L, power = 2)
        // 泡 C 在 (5,5) 独立 1800ms 后炸，不受连锁影响
        val bombC = simBomb(id = 3, ownerSlotId = 1, row = 5, col = 5, expireAtMs = now + 1800L, power = 1)

        val danger = world.computeDangerMap(listOf(bombA, bombB, bombC), now)

        assertEquals(500, danger[world.cellIndex(3, 1)])
        assertEquals(500, danger[world.cellIndex(3, 3)])
        assertEquals(500, danger[world.cellIndex(3, 5)], "泡 B 射程末端应被泡 A 连锁提前至 500ms")
        assertEquals(1800, danger[world.cellIndex(5, 5)])
        assertEquals(SimBoard.DANGER_SAFE, danger[world.cellIndex(0, 0)])
    }

    @Test
    fun `dynamic box destroy, push and drill update walkability, obstacles and flame reach`() {
        val world = buildWorld { g ->
            g[2 * 7 + 2] = InitialCellTile(TileKind.BOX, 1)
            g[4 * 7 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
        }
        world.setObstacle(row = 2, col = 4, obstacleType = 3)

        assertFalse(world.isWalkable(2, 2))
        world.onBoxDestroyed(2, 2)
        assertTrue(world.isWalkable(2, 2))

        world.onBoxMoved(fromRow = 4, fromCol = 2, toRow = 4, toCol = 3)
        assertTrue(world.isWalkable(4, 2))
        assertFalse(world.isWalkable(4, 3))
        assertEquals(TileKind.MOVABLE_BOX, world.tileKindAt(4, 3))

        assertNotNull(world.obstacleAt(2, 4))
        world.onDrill(2, 4)
        assertNull(world.obstacleAt(2, 4))
    }

    @Test
    fun `ground items are destroyed by subsequent flames but not by same-tick spawn`() {
        val world = buildWorld()
        world.addGroundItem(itemSeq = 10, row = 3, col = 4, itemType = 0, nowMs = 1_000L)
        world.addGroundItem(itemSeq = 11, row = 3, col = 2, itemType = 1, nowMs = 2_000L)

        // nowMs = 2_000L 时在 (3,3) 引爆威力 2：
        // - item#10 (spawnedAt=1000 < 2000) 应被火焰烧毁
        // - item#11 (spawnedAt=2000 == nowMs) 不得被同刻引爆误烧
        world.onBombExploded(centerRow = 3, centerCol = 3, power = 2, nowMs = 2_000L)

        assertNull(world.groundItemAt(3, 4), "先前落地的道具应被火焰烧毁")
        assertNotNull(world.groundItemAt(3, 2), "同刻新掉落道具不应被自身引爆误烧")
        assertTrue(world.isCellOnFlame(3, 4, nowMs = 2_200L))
        assertFalse(world.isCellOnFlame(3, 4, nowMs = 2_600L))
    }

    @Test
    fun `actor battle stats grow on items and clamp to character max bounds`() {
        val world = buildWorld()
        world.initSlotStats(slotId = 1, bomberId = 0) // Dao: speed 5..7, bomb 1..10, power 1..7

        val init = world.stats(1)
        assertEquals(1, init.bombCapacity)
        assertEquals(1, init.bombPower)
        assertEquals(5, init.speedLevel)

        world.applyItemToSlot(1, itemType = 0) // Bomb +1
        world.applyItemToSlot(1, itemType = 1) // Power +1
        world.applyItemToSlot(1, itemType = 2) // Speed +1
        world.applyItemToSlot(1, itemType = 3) // Kick
        val mid = world.stats(1)
        assertEquals(2, mid.bombCapacity)
        assertEquals(2, mid.bombPower)
        assertEquals(6, mid.speedLevel)
        assertTrue(mid.canKick)
        assertTrue(mid.speedPxPerSec > init.speedPxPerSec)

        world.applyItemToSlot(1, itemType = 5) // MaxPower -> 7
        repeat(10) { world.applyItemToSlot(1, itemType = 2) } // clamp to maxSpeed 7
        val maxed = world.stats(1)
        assertEquals(7, maxed.bombPower)
        assertEquals(7, maxed.speedLevel)
    }

    @Test
    fun `ground items match client single-slot, 139 protection, seq uniqueness, and exact seq removal`() {
        val world = buildWorld { g ->
            g[4 * 7 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
        }

        // 1) 普通道具同格覆盖，旧 seq 被新 seq 顶掉后，用旧 seq 拾取不得误删同格新道具
        assertNotNull(world.addGroundItem(itemSeq = 10, row = 3, col = 3, itemType = 0, nowMs = 1_000L))
        assertNotNull(world.addGroundItem(itemSeq = 11, row = 3, col = 3, itemType = 1, nowMs = 2_000L))
        assertEquals(11, world.groundItemAt(3, 3)?.itemSeq)
        assertNull(world.removeGroundItemAt(3, 3, itemSeq = 10), "旧 itemSeq 已失效时不得退回误删同格新道具")
        assertEquals(11, world.groundItemAt(3, 3)?.itemSeq)
        assertEquals(1, world.removeGroundItemAt(3, 3, itemSeq = 11)?.itemType)
        assertNull(world.groundItemAt(3, 3))

        // 2) 未指定 itemSeq 时按格删除仍可清掉该格道具
        assertNotNull(world.addGroundItem(itemSeq = 12, row = 3, col = 3, itemType = 2, nowMs = 2_500L))
        assertEquals(12, world.removeGroundItemAt(3, 3, itemSeq = null)?.itemSeq)
        assertNull(world.groundItemAt(3, 3))

        // 3) 同一 itemSeq 加到不同格时应移动而非生成两份
        assertNotNull(world.addGroundItem(itemSeq = 20, row = 1, col = 1, itemType = 1, nowMs = 3_000L))
        assertNotNull(world.addGroundItem(itemSeq = 20, row = 5, col = 5, itemType = 1, nowMs = 4_000L))
        assertNull(world.groundItemAt(1, 1))
        assertEquals(20, world.groundItemAt(5, 5)?.itemSeq)
        assertEquals(1, world.snapshotGroundItems().size)

        // 4) 对齐 sub_4716A5: 格上已有 itemType=139 时拒绝覆盖，且不移动原格中的其他 itemSeq
        assertNotNull(world.addGroundItem(itemSeq = 30, row = 2, col = 2, itemType = SimBoard.UNOVERRIDABLE_ITEM_TYPE, nowMs = 5_000L))
        assertNull(world.addGroundItem(itemSeq = 20, row = 2, col = 2, itemType = 1, nowMs = 6_000L))
        assertEquals(30, world.groundItemAt(2, 2)?.itemSeq)
        assertEquals(SimBoard.UNOVERRIDABLE_ITEM_TYPE, world.groundItemAt(2, 2)?.itemType)
        assertEquals(20, world.groundItemAt(5, 5)?.itemSeq, "目标格被 139 拒绝时，原 itemSeq=20 不得从旧格被移除")

        // 5) 推可移动箱覆盖目标格时同步销毁该格地面道具
        assertNotNull(world.addGroundItem(itemSeq = 40, row = 4, col = 3, itemType = 0, nowMs = 7_000L))
        world.onBoxMoved(fromRow = 4, fromCol = 2, toRow = 4, toCol = 3)
        assertNull(world.groundItemAt(4, 3))
        assertNull(world.removeGroundItem(40))
    }
}
