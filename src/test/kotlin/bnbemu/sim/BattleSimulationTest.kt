package bnbemu.sim

import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.PrecomputedItemEntry
import bnbemu.server.PrecomputedMapItems
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimMetricsSink
import bnbemu.server.sim.SimPhase
import bnbemu.server.sim.SimSlotSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 纯无头确定性仿真内核 [bnbemu.server.sim.BattleSimulation] 单元测试：
 * 零 Netty、零 `EmbeddedChannel`、零 `Room`、零 `OpcodeManager`、零 `Thread.sleep`。
 */
class BattleSimulationTest {

    private fun openGrid(w: Int = 7, h: Int = 7, setup: (Array<InitialCellTile>) -> Unit = {}): Array<InitialCellTile> =
        Array(w * h) { InitialCellTile.EMPTY }.also(setup)

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    @Test
    fun `virtual clock bomb fuse and BFS chain detonation trigger instantaneously without wall clock`() {
        val sim = BattleSimulation(width = 7, height = 7, config = SimConfig(bombFuseMs = 2_800L, gameOverDelayMs = 0L))
        val (p0x, p0y) = px(0, 0)
        val (p1x, p1y) = px(3, 5) // 站在泡 B 的右翼射程内（泡 A 够不到 (3,5)，只能靠连锁引爆泡 B 命中）
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = p1x, spawnPosY = p1y),
            ),
        )

        val metrics = SimMetricsSink()
        // t=0: 泡 A 放在 (3,1)，威力 2 -> 覆盖 (3,3)
        sim.registerBomb(bombId = 10, ownerSlotId = 0, row = 3, col = 1, power = 2, fuseMs = 1_000L)
        // t=0: 泡 B 放在 (3,3)，威力 2 -> 覆盖 (3,5)，自身引信高达 5000ms
        sim.registerBomb(bombId = 11, ownerSlotId = 0, row = 3, col = 3, power = 2, fuseMs = 5_000L)

        // 危险时间图应提前预测出连锁：(3,5) 的危险时间收敛为 1000ms
        val view = sim.observationView(1)
        assertEquals(1_000, view.dangerAt(3, 5))

        // 推进 990ms（30 ticks × 33ms）：两泡都未爆
        repeat(30) { sim.step(33L, metrics) }
        assertEquals(2, sim.activeBombCount)
        assertFalse(sim.slots[1].isTrapped)

        // 再推 1 tick (+33ms -> t=1023ms)：泡 A 引爆并同帧连锁引爆泡 B，火焰击中 (3,5) 困住 slot 1！
        sim.step(33L, metrics)
        assertEquals(0, sim.activeBombCount, "泡 B 应被泡 A 在同帧 BFS 连锁引爆")
        assertTrue(sim.board.isCellOnFlame(3, 5, sim.nowMs), "连锁水柱必须延伸到 (3,5)")
        assertTrue(sim.slots[1].isTrapped, "slot 1 应被连锁火焰困住")
        assertEquals(1, metrics.trapsInflicted[0], "火焰归因应将本次受困计给放泡方 slot 0")
        assertEquals(1, metrics.trapsSuffered[1])
    }

    @Test
    fun `box destruction reveals hidden item and actor picks it up to grow stats`() {
        val grid = openGrid { g ->
            g[2 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 1)
        }
        val hiddenArr = arrayOfNulls<PrecomputedItemEntry>(7 * 7)
        hiddenArr[2 * 7 + 3] = PrecomputedItemEntry(itemSeq = 5, itemType = 1, row = 2, col = 3) // Power +1
        val precomputed = PrecomputedMapItems(
            initialGroundItems = emptyList(),
            cellHiddenItems = hiddenArr,
            itemTypeBySeq = mapOf(5 to 1),
        )

        val sim = BattleSimulation(width = 7, height = 7, config = SimConfig(bombFuseMs = 500L, flameWindowMs = 200L))
        val (p0x, p0y) = px(2, 2)
        val (p1x, p1y) = px(6, 6)
        sim.reset(
            initialTiles = grid,
            precomputedItems = precomputed,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = p1x, spawnPosY = p1y),
            ),
        )
        val metrics = SimMetricsSink()
        val powerBefore = sim.slots[0].stats.bombPower

        // 在 (2,1) 放一颗威力 2 的泡炸开 (2,3) 的箱子，同时 slot 0 先站到安全的 (1,2)
        sim.slots[0].posX = px(1, 2).first
        sim.slots[0].posY = px(1, 2).second
        sim.slots[0].gridRow = 1
        sim.slots[0].gridCol = 2
        sim.registerBomb(bombId = 1, ownerSlotId = 0, row = 2, col = 1, power = 2, fuseMs = 300L)

        // 推进 600ms 让炸弹爆炸并等火焰散去
        repeat(20) { sim.step(30L, metrics) }
        assertTrue(sim.board.isWalkable(2, 3), "箱子应已被炸毁")
        assertEquals(1, metrics.boxesDestroyed[0])
        assertEquals(5, sim.board.itemSeqAt(2, 3), "箱内隐藏道具应已揭示在地面")

        // 控制 slot 0 向下走一格到 (2,2) 再向右走一格到 (2,3) 拾取道具
        sim.setIntent(0, BotMoveDirection.DOWN, placeBomb = false)
        repeat(12) { sim.step(33L, metrics) }
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        repeat(12) { sim.step(33L, metrics) }

        assertEquals(powerBefore + 1, sim.slots[0].stats.bombPower, "吃药水后威力应 +1")
        assertEquals(-1, sim.board.itemSeqAt(2, 3), "拾取后地面道具应被移除")
        assertEquals(1, metrics.itemsPicked[0])
    }

    @Test
    fun `ally touch rescues trapped teammate, enemy touch kills, and timeout kills trapped actor`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(trappedTimeoutMs = 1_000L, gameOverDelayMs = 0L),
        )
        val (p0x, p0y) = px(3, 3)
        val (p1x, p1y) = px(3, 4) // 队友在右侧 1 格
        val (p2x, p2y) = px(6, 6) // 敌人在远处
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 0, spawnPosX = p1x, spawnPosY = p1y),
                SimSlotSpec(slotId = 2, teamId = 1, spawnPosX = p2x, spawnPosY = p2y),
            ),
        )
        val metrics = SimMetricsSink()

        // 1) 困住 slot 0，队友 slot 1 向左走碰触救起
        assertTrue(sim.trapActor(0, sink = metrics))
        assertTrue(sim.slots[0].isTrapped)
        sim.setIntent(1, BotMoveDirection.LEFT, placeBomb = false)
        repeat(5) { sim.step(33L, metrics) }
        assertFalse(sim.slots[0].isTrapped, "同队靠近应救起受困队友")
        assertEquals(1, metrics.rescues[1])

        // 2) 困住敌人 slot 2 且无人施救 -> 1000ms 超时自动阵亡并判定 team 0 胜
        sim.clearIntents()
        assertTrue(sim.trapActor(2, sink = metrics))
        repeat(35) { if (!sim.isFinished) sim.step(33L, metrics) }
        assertFalse(sim.slots[2].isAlive)
        assertTrue(sim.isFinished)
        assertEquals(SimMatchOutcome.TeamWin(0), sim.outcome)
    }

    @Test
    fun `dual kill within gameOverDelayMs buffer upgrades team win to draw`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(gameOverDelayMs = 500L),
        )
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(5, 5).first, spawnPosY = px(5, 5).second),
            ),
        )

        sim.killActor(1)
        assertEquals(SimPhase.PENDING_RESULT, sim.phase)
        assertEquals(SimMatchOutcome.TeamWin(0), sim.pendingOutcome)

        // 在 500ms 缓冲期内，slot 0 也阵亡 -> 升级为平局
        sim.step(100L)
        sim.killActor(0)
        assertEquals(SimMatchOutcome.Draw, sim.pendingOutcome)

        // 推进越过 500ms 缓冲 -> 终局为平局
        repeat(15) { sim.step(33L) }
        assertTrue(sim.isFinished)
        assertEquals(SimMatchOutcome.Draw, sim.outcome)
    }

    @Test
    fun `zero-allocation observationView reflects real Village10 template, bombs and dangerMap`() {
        val tpl = MapCatalog.byName.getValue("Village10")
        val sim = BattleSimulation.fromMapTemplate(
            template = tpl,
            mapId = MapCatalog.refByName("Village10")?.mapId ?: 0,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0),
                SimSlotSpec(slotId = 1, teamId = 1),
            ),
            randomSeed = 42,
        )
        sim.tryPlaceBotBomb(0)
        sim.step(33L)

        val view = sim.observationView(0)
        assertEquals(sim.nowMs, view.nowMs)
        assertEquals(sim.elapsedMs, view.elapsedMs)
        assertEquals(0, view.selfSlotId)
        assertEquals(0, view.selfTeamId)
        assertEquals(1, view.bombCount)
        assertEquals(sim.slots[0].gridRow, view.selfGridRow)
        assertEquals(sim.slots[0].gridCol, view.selfGridCol)
        assertTrue(view.hasBombAt(view.bombRowAt(0), view.bombColAt(0)))
        assertTrue(view.dangerAt(view.bombRowAt(0), view.bombColAt(0)) >= 0)
        for (r in 0 until view.boardRows) {
            for (c in 0 until view.boardCols) {
                assertEquals(sim.board.tileKindAt(r, c), view.tileKindAt(r, c))
                assertEquals(sim.hasActiveBombAt(r, c), view.hasBombAt(r, c))
                assertEquals(sim.board.itemTypeAt(r, c), view.itemTypeAt(r, c))
            }
        }
    }

    @Test
    fun `resetFromMapTemplate restores cached tiles, resolves missing spawns, and rejects size mismatch`() {
        val tpl = MapCatalog.byName.getValue("Village10")
        val mapId = MapCatalog.refByName("Village10")?.mapId ?: 0
        val boxCell = (0 until tpl.height).asSequence().flatMap { r ->
            (0 until tpl.width).asSequence().map { c -> r to c }
        }.first { (r, c) -> tpl.initialTileAt(r, c).destructible }

        val sim = BattleSimulation(width = tpl.width, height = tpl.height, mapId = mapId)
        val explicitPx = 80 to 119
        val specs = listOf(
            SimSlotSpec(slotId = 0, teamId = 0),
            SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = explicitPx.first, spawnPosY = explicitPx.second),
        )
        sim.resetFromMapTemplate(template = tpl, slotSpecs = specs, randomSeed = 123, mapId = mapId)

        // 未显式指定坐标的槽位由模板出生点补全；显式指定的原样保留
        val expectedSpawn0 = tpl.spawnCell(0)!!.toBomberPixel()
        assertEquals(expectedSpawn0.first, sim.slots[0].posX)
        assertEquals(expectedSpawn0.second, sim.slots[0].posY)
        assertEquals(explicitPx.first, sim.slots[1].posX)
        assertEquals(explicitPx.second, sim.slots[1].posY)

        // 炸毁箱子后再次复用同一模板重置，缓存初始地形必须原样恢复箱子
        assertFalse(sim.board.isWalkable(boxCell.first, boxCell.second))
        sim.onBoxDestroyed(boxCell.first, boxCell.second)
        assertTrue(sim.board.isWalkable(boxCell.first, boxCell.second))

        sim.resetFromMapTemplate(template = tpl, slotSpecs = specs, randomSeed = 123, mapId = mapId)
        assertFalse(sim.board.isWalkable(boxCell.first, boxCell.second), "复用模板 reset 后箱子必须恢复")

        // 尺寸不匹配的模板应立即拒绝
        val smallSim = BattleSimulation(width = 7, height = 7)
        assertThrows(IllegalArgumentException::class.java) {
            smallSim.resetFromMapTemplate(template = tpl, slotSpecs = specs, randomSeed = 1)
        }
    }
}
