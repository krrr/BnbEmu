package bnbemu.sim

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.BattleConfig
import bnbemu.server.PrecomputedItemEntry
import bnbemu.server.PrecomputedMapItems
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimDeathDropEntry
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimMetricsSink
import bnbemu.server.sim.SimPhase
import bnbemu.server.sim.SimSlotSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
    fun `duplicate pickup report grows stats only once`() {
        val sim = BattleSimulation(width = 7, height = 7)
        val (p0x, p0y) = px(2, 2)
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        val powerBefore = sim.slots[0].stats.bombPower
        assertTrue(sim.board.addGroundItem(itemSeq = 600, row = 2, col = 3, itemType = 1, nowMs = 0L), "Power +1 落地")

        sim.eatGroundItem(0, 2, 3, 600, 1)
        assertEquals(powerBefore + 1, sim.slots[0].stats.bombPower, "第一次拾取要加属性")
        assertTrue(sim.board.itemSeqAt(2, 3) < 0, "拾取后格子必须清空")

        // 多端/Bot 抢吃或重复/迟到上报同一条 C→S op 110：格子已空，只回显不再加属性
        sim.eatGroundItem(0, 2, 3, 600, 1)
        assertEquals(powerBefore + 1, sim.slots[0].stats.bombPower, "重复上报不得重复加属性")
    }

    @Test
    fun `pickup of board item with unknown server type still applies caller itemType once`() {
        val sim = BattleSimulation(width = 7, height = 7)
        val (p0x, p0y) = px(2, 2)
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        val powerBefore = sim.slots[0].stats.bombPower
        // 模拟服务端仅知格子有道具序号但未掌握类型（例如 onClientReportedGroundItem 未命中预计算表，itemType = -1）
        assertTrue(sim.board.addGroundItem(itemSeq = 601, row = 2, col = 3, itemType = -1, nowMs = 0L))

        val effective = sim.eatGroundItem(0, 2, 3, 601, 1)
        assertEquals(1, effective)
        assertEquals(powerBefore + 1, sim.slots[0].stats.bombPower, "首次从棋盘移除未知类型道具时应采用调用方传入的 itemType 加属性")
        assertTrue(sim.board.itemSeqAt(2, 3) < 0, "拾取后格子必须清空")

        // 格子已空后的第二次上报（removedType == -2）不得再次加属性
        sim.eatGroundItem(0, 2, 3, 601, 1)
        assertEquals(powerBefore + 1, sim.slots[0].stats.bombPower, "格子已空后的重复上报不得再加属性")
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

        // 推进 600ms（爆炸在 300ms，破箱默认动画 360ms 至 660ms）：此时道具已揭示，但箱子仍在破坏动画中阻挡通行
        repeat(20) { sim.step(30L, metrics) }
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(2, 3), "破箱动画结束前箱子格应处于 BREAKING_BOX")
        assertFalse(sim.board.isWalkable(2, 3), "破箱动画播完前不得提前放行")
        assertEquals(1, metrics.boxesDestroyed[0])
        assertEquals(5, sim.board.itemSeqAt(2, 3), "箱内隐藏道具应已揭示在地面")

        // 再推进 2 帧至 660ms，破箱动画播完解锁通行
        repeat(2) { sim.step(30L, metrics) }
        assertTrue(sim.board.isWalkable(2, 3), "破箱动画播完后箱子应解锁通行")

        // 控制 slot 0 向下走一格到 (2,2) 再向右走一格到 (2,3) 拾取道具（5 档移速 5px/30ms -> 8 tick = 40px）
        sim.setIntent(0, BotMoveDirection.DOWN, placeBomb = false)
        repeat(8) { sim.step(30L, metrics) }
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        repeat(8) { sim.step(30L, metrics) }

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

        // 1) 困住 slot 0，队友 slot 1 向左走贴近；840ms (28 帧) 碰触保护锁内不提前救起，满锁后救起
        assertTrue(sim.trapActor(0, sink = metrics))
        assertTrue(sim.slots[0].isTrapped)
        sim.setIntent(1, BotMoveDirection.LEFT, placeBomb = false)
        repeat(5) { sim.step(33L, metrics) }
        assertTrue(sim.slots[0].isTrapped, "进泡 165ms 仍在 840ms 碰触保护锁内")
        sim.clearIntents()
        repeat(20) { sim.step(33L, metrics) }
        assertTrue(sim.slots[0].isTrapped, "进泡 825ms (< 840ms) 仍在碰触保护锁内")
        sim.step(33L, metrics)
        assertFalse(sim.slots[0].isTrapped, "同队靠近并在满 840ms 锁后应救起受困队友")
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

    @Test
    fun `observationView exposes P0 flame, obstacle, durability, stats, timers, vehicle and moving bomb states`() {
        val grid = openGrid { g ->
            g[2 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 2)
            g[2 * 7 + 4] = InitialCellTile(TileKind.WALL)
        }
        val customConfig = SimConfig(
            bombFuseMs = 2_400L,
            flameWindowMs = 600L,
            trappedTimeoutMs = 5_000L,
            dismountInvulnMs = 1_500L,
        )
        val sim = BattleSimulation(width = 7, height = 7)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second),
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = px(5, 5).first, spawnPosY = px(5, 5).second),
            ),
            config = customConfig,
            startNowMs = 1_000L,
        )

        val view = sim.observationView(0)
        // 1) 仿真时序常量与 reset 同步更新 board.flameWindowMs
        assertEquals(2_400L, view.bombFuseMs)
        assertEquals(600L, view.flameWindowMs)
        assertEquals(600L, sim.board.flameWindowMs)

        // 2) 方块耐久、地面陷阱与穿箱载具通行判定
        assertEquals(2, view.tileHpAt(2, 3))
        assertEquals(0, view.tileHpAt(2, 4))
        assertFalse(view.hasObstacleAt(4, 4))
        assertEquals(-1, view.obstacleTypeAt(4, 4))
        sim.board.setObstacle(4, 4, obstacleType = 3)
        assertTrue(view.hasObstacleAt(4, 4))
        assertEquals(3, view.obstacleTypeAt(4, 4))

        assertFalse(view.selfCanPassBox)
        assertFalse(view.isPassableForSlot(0, 2, 3))
        val passBoxVehicle = BattleAttrCatalog.itemSpecs.first {
            BattleAttrCatalog.shipSpecForItem(it.itemType)?.canPassBox == true
        }
        sim.applyItemToSlot(0, passBoxVehicle.itemType)
        assertTrue(view.selfIsRiding)
        assertTrue(view.selfCanPassBox)
        assertTrue(view.isPassableForSlot(0, 2, 3))
        assertFalse(view.isPassableForSlot(0, 2, 4), "穿箱载具仍不可穿不可破坏墙体")

        // 下马触发无敌保护窗口（本用例聚焦无敌窗口，显式设 lockMs=0）
        assertTrue(sim.dismountActor(0, lockMs = 0L))
        assertFalse(view.selfIsRiding)
        assertEquals(1_500L, view.selfInvulnRemainingMs)
        assertEquals(1_500L, view.slotInvulnRemainingMs(0))
        assertEquals(0L, view.selfRideAnimLockRemainingMs)

        // 3) 角色属性上限、被动能力、朝向与放泡可用态
        val baseStats = BattleAttrCatalog.bomberStats(0)
        assertEquals(baseStats.maxBomb, view.selfMaxBombCapacity)
        assertEquals(baseStats.maxPower, view.selfMaxBombPower)
        assertEquals(baseStats.initSpeed, view.selfSpeedLevel)
        assertEquals(baseStats.maxSpeed, view.selfMaxSpeedLevel)
        assertEquals(BotMoveDirection.DOWN, view.selfFacingDir)
        assertTrue(view.selfCanPlaceBombNow)

        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = true)
        sim.step(100L)
        assertEquals(BotMoveDirection.RIGHT, view.selfFacingDir)
        assertEquals(1_400L, view.selfInvulnRemainingMs)
        assertFalse(view.selfCanPlaceBombNow)
        assertEquals(1, view.bombCount)
        assertFalse(view.bombIsMovingAt(0))
        assertEquals(customConfig.defaultLandingFuseMs, view.bombLandingFuseMsAt(0))

        // 踢/滑行水泡状态暴露
        val bombId = view.bombIdAt(0)
        assertTrue(sim.moveBomb(bombId, toRow = 2, toCol = 2, moveDurationMs = 250L))
        assertTrue(view.bombIsMovingAt(0))
        assertEquals(250L, view.bombRemainingMsAt(0))

        // 4) 受困倒计时与单格火焰剩余时间
        assertEquals(0L, view.slotTrappedRemainingMs(1))
        assertTrue(sim.trapActor(1))
        assertEquals(5_000L, view.slotTrappedRemainingMs(1))

        sim.explodeAt(centerRow = 0, centerCol = 0, power = 1)
        assertEquals(600, view.flameRemainingMsAt(0, 0))
        sim.syncClock(sim.nowMs + 250L)
        assertEquals(350, view.flameRemainingMsAt(0, 0))
        assertEquals(4_750L, view.slotTrappedRemainingMs(1))
    }

    @Test
    fun `stepSingleActorIntent places bomb at observed cell before crossing boundary`() {
        val sim = BattleSimulation(width = 15, height = 13)
        sim.reset(
            initialTiles = Array(15 * 13) { InitialCellTile.EMPTY },
            slotSpecs = listOf(
                // 紧贴 col=12 右边界（posX=499 -> pixelToGridCol=12，右移 5px 即跨入 col=13）
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 499, spawnPosY = 1 * 40 + 39),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 0, spawnPosY = 39),
            ),
        )
        assertEquals(1, sim.slots[0].gridRow)
        assertEquals(12, sim.slots[0].gridCol)

        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = true)
        sim.step(33L)

        // 水泡必须落在决策时观测到的 (1,12)，而非先跨界后的逃生格 (1,13)
        val view = sim.observationView(0)
        assertEquals(1, view.bombCount)
        assertEquals(1, view.bombRowAt(0))
        assertEquals(12, view.bombColAt(0))
        // 角色同帧应顺利向右移动跨入 (1,13) 逃离自身水泡，不被新泡阻挡
        assertTrue(sim.slots[0].posX > 499, "放泡后应同帧向逃生方向继续移动")
        assertEquals(13, sim.slots[0].gridCol, "跨过边界后应位于逃生格 (1,13)")
    }

    @Test
    fun `server tick interval and speed levels match CA_exe 30ms client stepping without turn pullback`() {
        assertEquals(30L, BattleConfig.TICK_INTERVAL_MS)
        assertEquals(30L, SimConfig.CLIENT_TICK_MS)
        assertEquals(30L, SimConfig.DEFAULT_TICK_MS)

        assertEquals(133L, BattleAttrCatalog.speedLevelToPxPerSec(4))
        assertEquals(167L, BattleAttrCatalog.speedLevelToPxPerSec(5))
        assertEquals(200L, BattleAttrCatalog.speedLevelToPxPerSec(6))
        assertEquals(333L, BattleAttrCatalog.speedLevelToPxPerSec(10))

        // 验证各移速档位在 30ms tick 下每帧精准推进 speedLevel 像素，且不规则步长长期无漂移
        for (level in intArrayOf(4, 5, 7, 10)) {
            val sim = BattleSimulation(width = 15, height = 13)
            sim.reset(
                initialTiles = Array(15 * 13) { InitialCellTile.EMPTY },
                slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 79)),
            )
            sim.slots[0].stats.speedLevel = level
            sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
            repeat(10) { sim.step(30L) }
            assertEquals(40 + level * 10, sim.slots[0].posX, "speedLevel=$level 在 10 个 30ms tick 后应精准移动 ${level * 10}px")
        }

        // 模拟客户端 sub_4618B1 + CGOBomber_Update (30ms/tick 移动 speedLevel px) 接收服务端位置并由横转纵，验证零回退
        val sim = BattleSimulation(width = 15, height = 13)
        sim.reset(
            initialTiles = Array(15 * 13) { InitialCellTile.EMPTY },
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 79)),
        )
        val speedLevel = sim.slots[0].stats.effectiveSpeedLevel
        var clientX = 40
        var clientY = 79
        var clientAction = BotMoveDirection.DOWN.idleAction
        var targetX = clientX
        var targetY = clientY
        var lerping = false

        fun onClientReceiveUdp(pktAction: Int, pktX: Int, pktY: Int) {
            val manhattan = kotlin.math.abs(pktX - clientX) + kotlin.math.abs(pktY - clientY)
            targetX = pktX
            targetY = pktY
            if (manhattan >= 10 * speedLevel) {
                clientX = pktX
                clientY = pktY
                clientAction = pktAction
                lerping = false
                return
            }
            if (clientAction != pktAction) {
                clientAction = pktAction
                lerping = true
            } else if (pktAction in 20..23) {
                val aligned = if (pktAction == 20 || pktAction == 22) clientY == pktY else clientX == pktX
                if (!aligned) lerping = true
            }
        }

        fun stepClient30ms() {
            var budget = speedLevel
            if (lerping) {
                val dx = kotlin.math.abs(targetX - clientX)
                val dy = kotlin.math.abs(targetY - clientY)
                if (dx == 0 && dy == 0) {
                    lerping = false
                } else {
                    val lerpBudget = 5 * speedLevel / 4
                    val stepX = (dx * lerpBudget / (dx + dy) + 1).coerceAtLeast(1).coerceAtMost(dx)
                    val stepY = (dy * lerpBudget / (dx + dy) + 1).coerceAtLeast(1).coerceAtMost(dy)
                    if (dx > 0) clientX += if (targetX > clientX) stepX else -stepX
                    if (dy > 0) clientY += if (targetY > clientY) stepY else -stepY
                    budget = (budget - (if (dx > 0) stepX else 0) - (if (dy > 0) stepY else 0)).coerceAtLeast(0)
                    if (clientX == targetX && clientY == targetY) lerping = false
                }
            }
            when (clientAction) {
                20 -> clientX -= budget
                21 -> clientY -= budget
                22 -> clientX += budget
                23 -> clientY += budget
            }
        }

        // 先连续向右走 60 帧 (1.8s，约 7.5 格)，再转身向下走 30 帧
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        repeat(60) {
            sim.step(30L)
            onClientReceiveUdp(sim.slots[0].action, sim.slots[0].posX, sim.slots[0].posY)
            stepClient30ms()
        }
        val xBeforeTurn = clientX
        assertEquals(sim.slots[0].posX, clientX, "横向直行结束后客户端与服务端 X 坐标必须完全同步")

        sim.setIntent(0, BotMoveDirection.DOWN, placeBomb = false)
        repeat(30) {
            sim.step(30L)
            onClientReceiveUdp(sim.slots[0].action, sim.slots[0].posX, sim.slots[0].posY)
            stepClient30ms()
            assertEquals(xBeforeTurn, clientX, "转成纵向后不得出现任何横向回退或漂移")
        }
    }

    @Test
    fun `eaten droppable items are recorded and dropped onto valid empty floor tiles on death`() {
        assertTrue(BattleAttrCatalog.isDroppableOnDeath(0), "ItemBomb 必须可爆出")
        assertTrue(BattleAttrCatalog.isDroppableOnDeath(1), "ItemFire 必须可爆出")
        assertFalse(BattleAttrCatalog.isDroppableOnDeath(38), "LucciBronze (extra2=1) 死亡不得爆出")
        assertFalse(BattleAttrCatalog.isDroppableOnDeath(134), "QuestionMark (extra2=1) 死亡不得爆出")

        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableDeathItemDrop = true, deathDropPercent = 100),
        )
        val grid = openGrid { g ->
            // 放两处墙体，确认落点绝不选到墙上
            g[0 * 7 + 0] = InitialCellTile(TileKind.WALL)
            g[1 * 7 + 1] = InitialCellTile(TileKind.BOX, durability = 1)
        }
        val (p0x, p0y) = px(0, 1)
        val (p1x, p1y) = px(3, 3)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = p1x, spawnPosY = p1y),
            ),
        )
        // 在地上放置阻碍，确认爆落避开炸弹、障碍物与现存道具格
        sim.registerBomb(bombId = 100, ownerSlotId = 0, row = 2, col = 3, power = 1)
        sim.board.setObstacle(row = 4, col = 3, obstacleType = 3)
        assertTrue(sim.board.addGroundItem(itemSeq = 50, row = 5, col = 5, itemType = 2, nowMs = 0L))

        // 槽位 1 吃入 2 件常规道具 (seq=10/11) + 2 件 extra2!=0 不爆落道具 (seq=12/13)
        assertTrue(sim.board.addGroundItem(itemSeq = 10, row = 3, col = 4, itemType = 0, nowMs = 0L))
        assertTrue(sim.board.addGroundItem(itemSeq = 11, row = 3, col = 5, itemType = 1, nowMs = 0L))
        assertTrue(sim.board.addGroundItem(itemSeq = 12, row = 3, col = 6, itemType = 38, nowMs = 0L))
        assertTrue(sim.board.addGroundItem(itemSeq = 13, row = 4, col = 4, itemType = 134, nowMs = 0L))
        sim.eatGroundItem(1, 3, 4, 10, 0)
        sim.eatGroundItem(1, 3, 5, 11, 1)
        sim.eatGroundItem(1, 3, 6, 12, 38)
        sim.eatGroundItem(1, 4, 4, 13, 134)

        assertEquals(2, sim.slots[1].eatenItemCount, "仅 extra2==0 的 2 件道具应计入可爆落记录")

        val droppedEvents = mutableListOf<SimDeathDropEntry>()
        val sink = object : BattleEventSink {
            override fun onItemDropped(slotId: Int, itemSeq: Int, itemType: Int, row: Int, col: Int) {
                assertEquals(1, slotId)
                droppedEvents += SimDeathDropEntry(itemSeq, itemType, row, col)
            }
        }
        assertTrue(sim.killActor(slotId = 1, killerSlotId = 0, sink = sink))

        assertEquals(0, sim.slots[1].eatenItemCount, "阵亡后已吃记录必须清空")
        assertEquals(2, droppedEvents.size, "100% 爆率下应爆出全部 2 件常规道具")
        assertEquals(setOf(10, 11), droppedEvents.map { it.itemSeq }.toSet())
        assertEquals(2, droppedEvents.map { it.row to it.col }.toSet().size, "两件道具不能落到同一格")

        for (d in droppedEvents) {
            assertFalse(d.row == 3 && d.col == 3, "不能落在死者自己格子 (3,3)")
            assertTrue(sim.board.isWalkable(d.row, d.col), "落点必须是可通行地板")
            assertFalse(sim.hasActiveBombAt(d.row, d.col), "落点不能有活跃水泡")
            assertTrue(sim.board.obstacleTypeAt(d.row, d.col) < 0, "落点不能有障碍物")
            assertFalse(d.row == 5 && d.col == 5, "不能覆盖原有地面道具")
            assertEquals(d.itemSeq, sim.board.itemSeqAt(d.row, d.col), "爆落道具必须同步回写 SimBoard")
            assertEquals(d.itemType, sim.board.itemTypeAt(d.row, d.col))
        }

        // drainDeathDrops 一次性取出并清空
        val drained = sim.drainDeathDrops(1)
        assertEquals(2, drained.size)
        assertTrue(sim.drainDeathDrops(1).isEmpty())

        // 存活的 slot 0 可以重新吃掉爆出来的 seq=10 并继续记入自身吃过的列表
        val capBefore = sim.slots[0].stats.bombCapacity
        val d0 = droppedEvents.first { it.itemSeq == 10 }
        sim.eatGroundItem(0, d0.row, d0.col, d0.itemSeq, -1)
        assertEquals(capBefore + 1, sim.slots[0].stats.bombCapacity)
        assertEquals(1, sim.slots[0].eatenItemCount)
        assertEquals(10, sim.slots[0].eatenItemSeqs[0])
    }

    @Test
    fun `pin tile detonates stationary and moving bombs immediately without harming walking actors`() {
        val sim = BattleSimulation(width = 7, height = 7)
        val grid = openGrid { g ->
            g[3 * 7 + 3] = InitialCellTile(TileKind.EMPTY, isPinTile = true)
            g[3 * 7 + 4] = InitialCellTile(TileKind.BOX, durability = 1)
            g[1 * 7 + 5] = InitialCellTile(TileKind.EMPTY, isPinTile = true)
        }
        val (p0x, p0y) = px(3, 3)
        val (p1x, p1y) = px(0, 0)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = p1x, spawnPosY = p1y),
            ),
        )

        // 角色仅踩过/停在钉子格上（无水泡）不会受伤或受困
        repeat(10) { sim.step(30L) }
        assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "单独踩固定钉子不得伤人")

        // 1) 在钉子格上放泡：下一帧即爆并炸毁邻格箱子 (3,4)
        var explodedCount = 0
        val sink = object : BattleEventSink {
            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                if (row == 3 && col == 3) explodedCount++
            }
        }
        val bombId = sim.placeBotBomb(slotId = 0, row = 3, col = 3, power = 2, sink = sink)
        assertTrue(bombId >= 0)
        sim.step(16L, sink)
        assertEquals(1, explodedCount, "钉子格放泡必须在下一帧立即引爆")
        assertEquals(0, sim.activeBombCount)
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(3, 4), "引爆水柱必须正常炸毁邻格箱子并进入破坏动画")
        assertFalse(sim.board.tileKindAt(3, 4).blocksFlame, "破坏当帧即清除挡火标志")

        // 2) 踢/抛移动泡落地在钉子格 (1,5)：到达后同帧立即引爆，不等 2000ms landingFuse
        var movingExploded = false
        val moveSink = object : BattleEventSink {
            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                if (row == 1 && col == 5) movingExploded = true
            }
        }
        sim.registerBomb(bombId = 200, ownerSlotId = 1, row = 1, col = 2, power = 1, fuseMs = 2_800L, landingFuseMs = 2_000L)
        assertTrue(sim.moveBomb(bombId = 200, toRow = 1, toCol = 5, moveDurationMs = 100L))
        sim.step(50L, moveSink)
        assertFalse(movingExploded, "飞行途中未落地前不得引爆")
        sim.step(50L, moveSink)
        assertTrue(movingExploded, "落地到钉子格后必须同帧立即引爆，不得再等 landingFuse")
    }

    @Test
    fun `bot avoids placing suicide bomb on pin tile via SpaceTimeGrid`() {
        val sim = BattleSimulation(width = 7, height = 7)
        val grid = openGrid { g ->
            g[3 * 7 + 3] = InitialCellTile(TileKind.EMPTY, isPinTile = true)
            g[3 * 7 + 4] = InitialCellTile(TileKind.BOX, durability = 1)
        }
        val (p0x, p0y) = px(3, 3)
        val (p1x, p1y) = px(0, 0)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = p1x, spawnPosY = p1y),
            ),
        )
        val obs = sim.observationView(0)
        assertTrue(obs.isPinTileAt(3, 3))

        val stGrid = bnbemu.server.bot.legacy.BotSpaceTimeGrid()
        val selfCell = 3 * 7 + 3
        assertTrue(stGrid.build(obs, extraCell1 = selfCell, extraPower1 = 1, extraFuseMs1 = 2_800, extraOwner1 = 0))
        assertEquals(0, stGrid.bombExplodeMs[0], "时空图必须将钉子格上的假想泡视为 t=0 秒爆")
        assertTrue(stGrid.isUnsafeBucketRange(selfCell, 0, 1), "钉子格自身在 t=0..100ms 必须判定危险")

        val hazard = bnbemu.server.bot.model.BotHazardModel()
        assertTrue(hazard.build(obs, extraCell1 = selfCell, extraPower1 = 1, extraFuseMs1 = 2_800, extraOwner1 = 0))
        assertEquals(0, hazard.bombExplodeMs[0], "新版 1ms 危险模型必须将钉子格上的假想泡视为 t=0 秒爆")
        assertTrue(hazard.isCellUnsafeMsRange(selfCell, 0, 100), "钉子格自身在 t=0..100ms 必须判定危险")

        val brain = bnbemu.server.bot.TacticalBotBrain()
        val intent = brain.decideBattle(obs)
        assertFalse(intent.placeBomb, "Bot 站在钉子格上绝不能放泡自杀")
    }

    @Test
    fun `invalidateEatenItemSeq removes overwritten seq and avoids stale death drops`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableDeathItemDrop = true, deathDropPercent = 100),
        )
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(5, 5).first, spawnPosY = px(5, 5).second),
            ),
        )
        assertTrue(sim.board.addGroundItem(itemSeq = 600, row = 1, col = 2, itemType = 1, nowMs = 0L))
        sim.eatGroundItem(0, 1, 2, 600, 1)
        assertEquals(1, sim.slots[0].eatenItemCount)

        sim.invalidateEatenItemSeq(600)
        assertEquals(0, sim.slots[0].eatenItemCount, "动态序号被覆写失效后必须从已吃记录中剔除")

        assertTrue(sim.killActor(0))
        assertTrue(sim.drainDeathDrops(0).isEmpty(), "已失效的动态序号死亡时不得再次爆出")
    }

    @Test
    fun `enableChainDetonation chains all player and non-player bombs while false disables chaining`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(
                enableChainDetonation = true,
                enableAutoOutcome = false,
            ),
        )
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true),
            ),
        )

        // 1) advanceBombs 路径：t=1000ms 时 10(真人) 到期，同帧连锁 11(Bot)、12(非玩家槽 8) 与 13(真人)
        sim.registerBomb(bombId = 10, ownerSlotId = 0, row = 3, col = 1, power = 1, expireAtOverrideMs = 1_000L)
        sim.registerBomb(bombId = 11, ownerSlotId = 1, row = 3, col = 2, power = 1, expireAtOverrideMs = 2_800L)
        sim.registerBomb(bombId = 12, ownerSlotId = 8, row = 3, col = 3, power = 1, expireAtOverrideMs = 2_800L)
        sim.registerBomb(bombId = 13, ownerSlotId = 0, row = 3, col = 4, power = 1, expireAtOverrideMs = 2_800L)

        val detonated = mutableListOf<Int>()
        val sink = object : BattleEventSink {
            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                if (newState == 0) detonated += bombId
            }
        }
        sim.advanceBombsAt(1_000L, sink)

        assertEquals(listOf(10, 11, 12, 13), detonated, "开启全量连锁后必须同帧连锁全部在场水泡（含真人泡）")
        assertEquals(0, sim.activeBombCount)

        // 2) explodeAt(applyChain = true) 路径：直接引爆 (1,1) 时同样连锁全部相邻泡 (21 Bot + 22 真人)
        detonated.clear()
        sim.registerBomb(bombId = 21, ownerSlotId = 1, row = 1, col = 2, power = 1, expireAtOverrideMs = 3_000L)
        sim.registerBomb(bombId = 22, ownerSlotId = 0, row = 2, col = 1, power = 1, expireAtOverrideMs = 3_000L)
        sim.explodeAt(centerRow = 1, centerCol = 1, power = 1, nowMs = 1_100L, ownerSlotId = 0, sink = sink, applyChain = true)

        assertEquals(listOf(22, 21), detonated, "explodeAt(applyChain=true) 必须按水柱扩展顺序连锁引爆所有相邻泡")
        assertEquals(0, sim.activeBombCount)

        // 3) 关闭连锁时互不触发
        val noChainSim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableChainDetonation = false, enableAutoOutcome = false),
        )
        noChainSim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true),
            ),
        )
        noChainSim.registerBomb(bombId = 30, ownerSlotId = 0, row = 3, col = 1, power = 2, expireAtOverrideMs = 1_000L)
        noChainSim.registerBomb(bombId = 31, ownerSlotId = 1, row = 3, col = 2, power = 2, expireAtOverrideMs = 2_800L)
        detonated.clear()
        noChainSim.advanceBombsAt(1_000L, sink)
        assertEquals(listOf(30), detonated)
        assertTrue(noChainSim.findBombById(31) != null)
    }

    @Test
    fun `two-phase chain wave blocks chained flame at first box layer and applies single hit per multi-hp box`() {
        val grid = openGrid(w = 8, h = 7) { g ->
            // 第一层 1HP 箱 (3,4) 与第二层 1HP 箱 (3,5)
            g[3 * 8 + 4] = InitialCellTile(TileKind.BOX, durability = 1)
            g[3 * 8 + 5] = InitialCellTile(TileKind.BOX, durability = 1)
            // 多耐久 2HP 箱 (1,4)，被同一波连锁两泡命中时整波仅应扣 1 点耐久
            g[1 * 8 + 4] = InitialCellTile(TileKind.BOX, durability = 2)
        }
        val sim = BattleSimulation(
            width = 8,
            height = 7,
            config = SimConfig(enableChainDetonation = true, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true),
            ),
        )

        // (3,1) power=5 与 (3,3) power=5 同波连锁：若不两阶段，(3,1) 先拆 (3,4) 后 (3,3) 会穿透炸掉 (3,5)
        sim.registerBomb(bombId = 10, ownerSlotId = 0, row = 3, col = 1, power = 5, expireAtOverrideMs = 1_000L)
        sim.registerBomb(bombId = 11, ownerSlotId = 0, row = 3, col = 3, power = 5, expireAtOverrideMs = 2_800L)
        sim.advanceBombsAt(1_000L)

        assertEquals(0, sim.activeBombCount)
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(3, 4), "第一层箱 (3,4) 应被炸毁并进入破坏动画")
        assertEquals(TileKind.BOX, sim.board.tileKindAt(3, 5), "第二层箱 (3,5) 必须被第一层箱挡住，不得在同波穿透炸毁")
        assertFalse(sim.board.isCellOnFlame(3, 5, 1_000L), "同波水柱不得进入被首层箱阻挡后的 (3,5)")

        // 推进满破箱动画时长后第一层箱解锁为空地
        sim.advanceBombsAt(1_000L + SimConfig.DEFAULT_BOX_BREAK_MS)
        assertEquals(TileKind.EMPTY, sim.board.tileKindAt(3, 4), "破箱动画结束后第一层箱应解锁为空地")

        // explodeAt(applyChain=true) 同理：两泡 (1,1) 与 (1,3) 同波命中 2HP 箱 (1,4)，整波只扣 1 点耐久
        sim.registerBomb(bombId = 20, ownerSlotId = 1, row = 1, col = 3, power = 5, expireAtOverrideMs = 3_000L)
        sim.explodeAt(centerRow = 1, centerCol = 1, power = 5, nowMs = 1_500L, ownerSlotId = 0, applyChain = true)

        assertEquals(0, sim.activeBombCount)
        assertEquals(TileKind.BOX, sim.board.tileKindAt(1, 4), "2HP 箱 (1,4) 在同一波两次命中后仍应保留")
        assertEquals(1, sim.board.tileHpAt(1, 4), "对齐 CA.exe sub_565E9F：每格每波至多受击一次 (hp 2 -> 1)")
    }

    @Test
    fun `registerLaunchedBomb handles pin truncation without state 1 and non-pin landing activation preserving total fuse`() {
        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(
                bombFuseMs = 2_800L,
                launchedBombActivationDelayMs = 500L,
            ),
        )
        val grid = openGrid { g ->
            g[3 * 9 + 4] = InitialCellTile(TileKind.EMPTY, isPinTile = true)
        }
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = true),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true),
            ),
        )

        val stateEvents = mutableListOf<Pair<Int, Int>>()
        val sink = object : BattleEventSink {
            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                stateEvents += bombId to newState
            }
        }

        // 1) 未命中钉子的发射泡：飞行 500ms 触发 state=1 落地激活，总引信保持 2800ms
        val normalBomb = sim.registerLaunchedBomb(
            bombId = 100,
            ownerSlotId = 0,
            originRow = 1,
            originCol = 1,
            landingRow = 1,
            landingCol = 6,
            power = 2,
        )
        assertNotNull(normalBomb)
        assertEquals(1, normalBomb!!.gridRow)
        assertEquals(6, normalBomb.gridCol)
        assertTrue(normalBomb.isMoving)
        assertEquals(2_300L, normalBomb.landingFuseMs)
        // 飞行未结束前，危险图仍按落地+剩余引信=2800ms 计
        assertEquals(2_800, sim.observationView(0).dangerAt(1, 6))

        sim.advanceBombsAt(499L, sink)
        assertTrue(stateEvents.isEmpty(), "飞行未满 activationDelayMs 前不得触发 state=1")
        sim.advanceBombsAt(500L, sink)
        assertEquals(listOf(100 to 1), stateEvents, "飞行结束必须由仿真内核触发 state=1 落地激活")
        val activated = sim.findBombById(100)!!
        assertFalse(activated.isMoving)
        assertEquals(1, activated.state)

        sim.advanceBombsAt(2_799L, sink)
        assertNotNull(sim.findBombById(100), "总引信 2800ms 到点前不得提前引爆")
        sim.advanceBombsAt(2_800L, sink)
        assertEquals(listOf(100 to 1, 100 to 0), stateEvents, "总引信 2800ms 到点必须正常引爆")
        assertEquals(null, sim.findBombById(100))

        // 2) 途中经过 (3,4) 钉子格的发射泡：截断到 (3,4) 且命中后只发 state=0（绝不发 state=1）
        stateEvents.clear()
        val baseNow = sim.nowMs
        val expectedHitMs = BattleSimulation.estimateClientLaunchedBombPinHitMs(3, 1, 3, 7, 3, 4)
        val pinBomb = sim.registerLaunchedBomb(
            bombId = 101,
            ownerSlotId = 0,
            originRow = 3,
            originCol = 1,
            landingRow = 3,
            landingCol = 7,
            power = 1,
        )
        assertNotNull(pinBomb)
        assertEquals(3, pinBomb!!.gridRow)
        assertEquals(4, pinBomb.gridCol)
        assertTrue(pinBomb.isMoving)
        assertEquals(0L, pinBomb.landingFuseMs)

        sim.advanceBombsAt(baseNow + expectedHitMs - 1L, sink)
        assertTrue(stateEvents.isEmpty())
        sim.advanceBombsAt(baseNow + expectedHitMs, sink)
        assertEquals(listOf(101 to 0), stateEvents, "命中钉子格的发射泡必须跳过 state=1 直接引爆")
        assertNull(sim.findBombById(101))
    }

    @Test
    fun `chain detonation clears all stacked bombs occupying the same cell in a single wave`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableChainDetonation = true, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = openGrid(w = 7, h = 7),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false)),
        )

        val exploded = mutableListOf<Int>()
        val sink = object : BattleEventSink {
            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                exploded += bombId
            }
        }

        // 同格 (3,3) 叠放 3 颗水泡，最早一颗到期时应在同一波全部引爆，不得遗留第 3 颗
        sim.registerBomb(bombId = 1038, ownerSlotId = 0, row = 3, col = 3, power = 5, expireAtOverrideMs = 1_000L)
        sim.registerBomb(bombId = 1040, ownerSlotId = 0, row = 3, col = 3, power = 5, expireAtOverrideMs = 2_000L)
        sim.registerBomb(bombId = 1042, ownerSlotId = 0, row = 3, col = 3, power = 5, expireAtOverrideMs = 3_000L)
        sim.advanceBombsAt(1_000L, sink)

        assertEquals(setOf(1038, 1040, 1042), exploded.toSet())
        assertEquals(0, sim.activeBombCount)

        // explodeAt(applyChain=true) 从远格扫过同格叠泡时同样一次清空
        exploded.clear()
        sim.registerBomb(bombId = 2001, ownerSlotId = 0, row = 3, col = 4, power = 4, expireAtOverrideMs = 4_000L)
        sim.registerBomb(bombId = 2002, ownerSlotId = 0, row = 3, col = 4, power = 4, expireAtOverrideMs = 5_000L)
        sim.explodeAt(centerRow = 3, centerCol = 1, power = 5, nowMs = 1_500L, ownerSlotId = 0, sink = sink, applyChain = true)

        assertEquals(setOf(2001, 2002), exploded.toSet())
        assertEquals(0, sim.activeBombCount)
    }

    @Test
    fun `flame hitbox area matches CA client 32x15 two-thirds threshold and multi-cell sum`() {
        fun areaFor(posX: Int, posY: Int, vararg burning: Pair<Int, Int>): Int {
            val set = burning.toSet()
            return SimConfig.flameOverlapArea(posX, posY, rows = 4, cols = 4) { r, c -> (r to c) in set }
        }

        // 单侧水平边界（烧 (0,1): x in [40,80)）
        assertEquals(315, areaFor(25, 39, 0 to 1))
        assertEquals(330, areaFor(26, 39, 0 to 1))
        assertEquals(315, areaFor(55, 39, 0 to 1))
        assertEquals(330, areaFor(54, 39, 0 to 1))
        assertEquals(1, SimConfig.pixelToGridCol(25, 4))
        assertEquals(1, SimConfig.pixelToGridCol(55, 4))

        // 单侧垂直边界（烧 (1,0): y in [40,80)）
        assertEquals(288, areaFor(0, 49, 1 to 0))
        assertEquals(320, areaFor(0, 50, 1 to 0))
        assertEquals(0, SimConfig.pixelToGridRow(50, 4)) // 假安全带：gridRow 仍在 0，但脚底重叠 32×10=320 受击
        assertEquals(288, areaFor(0, 86, 1 to 0))
        assertEquals(320, areaFor(0, 85, 1 to 0))
        assertEquals(1, SimConfig.pixelToGridRow(86, 4)) // 上沿半身：gridRow 仍在 1，但脚底仅重叠 32×9=288 安全

        // 多格半开交集累加：单格均不足 320，相加 >= 320 仍受击
        assertEquals(160, areaFor(20, 50, 1 to 0))
        assertEquals(320, areaFor(20, 50, 1 to 0, 1 to 1))
        assertEquals(320, areaFor(16, 47, 0 to 1, 1 to 0, 1 to 1))
        assertEquals(330, areaFor(30, 43, 0 to 1, 1 to 0))
    }

    @Test
    fun `BattleSimulation flame phase traps strictly by 32x15 hitbox and attributes column-major owner`() {
        fun wallBoxExcept(w: Int, h: Int, openCells: Set<Pair<Int, Int>>): Array<InitialCellTile> =
            Array(w * h) { idx ->
                val rc = (idx / w) to (idx % w)
                if (rc in openCells) InitialCellTile.EMPTY else InitialCellTile(TileKind.WALL)
            }

        // 1) 水平半身：单烧 (0,1)，(25,39) 安全、(26,39) 受困（两者 gridCol 均为 1；分场测试避免双方相邻直接碰杀）
        for ((posX, expectTrapped) in listOf(25 to false, 26 to true)) {
            val horizSim = BattleSimulation(width = 4, height = 4, config = SimConfig(flameWindowMs = 600L))
            horizSim.reset(
                initialTiles = wallBoxExcept(4, 4, setOf(0 to 1)),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = posX, spawnPosY = 39),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 120, spawnPosY = 159),
                ),
            )
            horizSim.explodeAt(centerRow = 0, centerCol = 1, power = 1, ownerSlotId = 1, applyChain = false)
            horizSim.step(30L)
            assertEquals(expectTrapped, horizSim.slots[0].isTrapped, "($posX,39) 受困结果不符")
        }

        // 2) 垂直假安全带与单格半身：仅烧 (1,0)，分场验证避免相邻碰杀
        for ((pos, expectTrapped) in listOf((0 to 49) to false, (0 to 50) to true, (20 to 50) to false)) {
            val vertSim = BattleSimulation(width = 4, height = 4, config = SimConfig(flameWindowMs = 600L))
            vertSim.reset(
                initialTiles = wallBoxExcept(4, 4, setOf(1 to 0)),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = pos.first, spawnPosY = pos.second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 120, spawnPosY = 159),
                ),
            )
            vertSim.explodeAt(centerRow = 1, centerCol = 0, power = 1, ownerSlotId = 1, applyChain = false)
            vertSim.step(30L)
            assertEquals(expectTrapped, vertSim.slots[0].isTrapped, "仅烧 (1,0) 时 $pos 受困结果不符")
        }

        val multiSim = BattleSimulation(width = 4, height = 4, config = SimConfig(flameWindowMs = 600L))
        multiSim.reset(
            initialTiles = wallBoxExcept(4, 4, setOf(2 to 0, 1 to 0, 1 to 1, 1 to 2)),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 20, spawnPosY = 50),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 120, spawnPosY = 159),
            ),
        )
        val metrics = SimMetricsSink()
        multiSim.explodeAt(centerRow = 2, centerCol = 0, power = 1, ownerSlotId = 0, applyChain = false)
        multiSim.explodeAt(centerRow = 1, centerCol = 2, power = 1, ownerSlotId = 1, applyChain = false)
        assertEquals(0, multiSim.board.flameOwnerAt(1, 0, multiSim.nowMs))
        assertEquals(1, multiSim.board.flameOwnerAt(1, 1, multiSim.nowMs))
        assertFalse(multiSim.board.isCellOnFlame(0, 0, multiSim.nowMs))
        assertFalse(multiSim.board.isCellOnFlame(0, 1, multiSim.nowMs))
        assertEquals(1, multiSim.board.flameHitOwnerAt(20, 50, multiSim.nowMs))
        multiSim.step(30L, metrics)
        assertTrue(multiSim.slots[0].isTrapped, "两格 (1,0)+(1,1) 各 160 px² 累加 320 px² 应受困")
        assertEquals(1, metrics.trapsInflicted[1], "列优先扫描应将归因记给 (1,1) 的放泡方 slot 1")
    }

    @Test
    fun `bubble touch lock spans 840ms while only needle and couple needle grant 990ms rescue invuln`() {
        // 1) 队友重叠站位：进泡前 840ms (12 帧包裹 + 16 帧末帧 = 28 帧) 禁止碰触救援，满 840ms 救起后不赋予无敌（留在火焰内会再次进泡）
        val allySim = BattleSimulation(
            width = 5,
            height = 5,
            config = SimConfig(flameWindowMs = 1_000L, rescueInvulnMs = 990L),
        )
        assertEquals(840L, allySim.config.bubbleTouchLockMs)
        allySim.reset(
            initialTiles = openGrid(5, 5),
            slotSpecs = listOf(
                // 爆炸中心 (2,1) power=1 会烧到 (1,1) (y∈[40,80)) 但不烧 (0,1)
                // slot 0 在 (40,54)：脚框 y∈[39,54) 压入 (1,1) 14px = 448 px² >= 320
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 40, spawnPosY = 54),
                // slot 1 同队在 (40,39)：脚框 y∈[24,39) 在火外，dy=15 <= 32
                SimSlotSpec(slotId = 1, teamId = 0, spawnPosX = 40, spawnPosY = 39),
                SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = 160, spawnPosY = 199),
            ),
            startNowMs = 1_000L,
        )
        val allyMetrics = SimMetricsSink()
        allySim.explodeAt(centerRow = 2, centerCol = 1, power = 1, nowMs = 1_000L, ownerSlotId = 2, applyChain = false)
        allySim.step(30L, allyMetrics) // t=1030 进泡
        assertTrue(allySim.slots[0].isTrapped)
        assertEquals(0, allyMetrics.rescues[1], "进泡同拍不得被重叠队友瞬救")

        // 推进到 t=1840（受困 810ms = 27 帧 < 840ms）：仍处于碰触保护锁内
        repeat(27) { allySim.step(30L, allyMetrics) }
        assertEquals(1_840L, allySim.nowMs)
        assertTrue(allySim.slots[0].isTrapped, "受困 810ms 仍在 840ms 碰触锁内")
        assertEquals(0, allyMetrics.rescues[1])

        // 推进到 t=1870（受困 840ms = 28 帧 == bubbleTouchLockMs）：获救但无无敌，不赋予 rescueInvulnUntilMs
        allySim.step(30L, allyMetrics)
        assertEquals(1_870L, allySim.nowMs)
        assertFalse(allySim.slots[0].isTrapped, "受困满 840ms 应被队友救起")
        assertEquals(1, allyMetrics.rescues[1])
        assertEquals(0L, allySim.observationView(0).slotInvulnRemainingMs(0), "队友触碰救援不得赋予 990ms 无敌")

        // 下一拍 t=1900 火焰仍未熄灭（1000+1000=2000），因无无敌会再次受困，并重新进入 840ms 保护锁
        allySim.step(30L, allyMetrics)
        assertTrue(allySim.slots[0].isTrapped, "触碰救起后仍留在残余火焰中应再次进泡")
        assertEquals(1, allyMetrics.rescues[1], "二次进泡后应重新受 840ms 锁保护，不再同拍连环瞬救")

        // 2) 敌方碰触补刀同样遵守默认 840ms (28 帧) 锁
        val enemySim = BattleSimulation(width = 5, height = 5)
        enemySim.reset(
            initialTiles = openGrid(5, 5),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 40, spawnPosY = 79),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 48, spawnPosY = 79),
            ),
            startNowMs = 2_000L,
        )
        assertTrue(enemySim.trapActor(0, x = 40, y = 79, attackerSlotId = 1))
        repeat(27) { enemySim.step(30L) }
        assertTrue(enemySim.slots[0].isAlive && enemySim.slots[0].isTrapped, "敌方在 840ms (27 帧) 锁内不得碰触补刀")
        enemySim.step(30L)
        assertFalse(enemySim.slots[0].isAlive, "满 840ms (28 帧) 后敌方应成功补刀")

        // 3) 自救针不受 840ms 锁限制，且赋予 990ms (33 帧) 脱困无敌（期间留火不进泡，过期后恢复受击）
        val needleItem = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        val needleSim = BattleSimulation(
            width = 5,
            height = 5,
            config = SimConfig(flameWindowMs = 1_200L, rescueInvulnMs = 990L),
        )
        needleSim.reset(
            initialTiles = openGrid(5, 5),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 160, spawnPosY = 199),
            ),
            startNowMs = 3_000L,
        )
        needleSim.applyItemToSlot(0, needleItem)
        needleSim.explodeAt(centerRow = 2, centerCol = 2, power = 1, nowMs = 3_000L, ownerSlotId = 1, applyChain = false)
        assertTrue(needleSim.trapActor(0, x = 80, y = 119, attackerSlotId = 1))
        assertTrue(needleSim.tryUseNeedle(0), "自救针应可无视 840ms 碰触锁立即脱困")
        assertEquals(990L, needleSim.observationView(0).slotInvulnRemainingMs(0))

        // 960ms 仍在无敌期内：站在火焰上不受困
        repeat(32) { needleSim.step(30L) }
        assertEquals(3_960L, needleSim.nowMs)
        assertFalse(needleSim.slots[0].isTrapped, "自救针 990ms 无敌期内站在火中不得再次进泡")
        assertEquals(30L, needleSim.observationView(0).slotInvulnRemainingMs(0))

        // 满 990ms（t=3990）无敌到期：火焰仍在（3000+1200=4200），立刻重新受困
        needleSim.step(30L)
        assertEquals(3_990L, needleSim.nowMs)
        assertTrue(needleSim.slots[0].isTrapped, "自救针 990ms 无敌到期后站在火中应恢复受击")

        // 4) 情侣针 rescueActor(grantInvuln = true) 同样赋予 990ms 无敌
        assertTrue(needleSim.rescueActor(0, saverSlotId = 0, x = 80, y = 119, grantInvuln = true))
        assertEquals(990L, needleSim.observationView(0).slotInvulnRemainingMs(0))
    }

    @Test
    fun `bomb collision uses CA_exe dual-layer box (40x40 solid outside + 15px inset no-reverse)`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        // 水泡放在 (2, 3)：格范围 x=[120,159], y=[80,119]
        // 1) 完全在泡泡外（四向靠近）时，水泡按 40×40 完整方块阻挡，1px 都不能探入
        sim.reset(
            initialTiles = openGrid(7, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 120, spawnPosY = 179),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        sim.registerBomb(bombId = 401, ownerSlotId = 1, row = 2, col = 3, power = 1, fuseMs = 10_000L)
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(120, sim.slots[0].posX)
        assertEquals(159, sim.slots[0].posY, "外部向上靠近水泡 (2,3) 应停在格线 posY = 159（同普通方块）")

        // 从上方 (1, 3) 向下靠近水泡 (2, 3)，应停在格线 posY = 79
        sim.slots[0].posX = 120
        sim.slots[0].posY = 59
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.DOWN, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(79, sim.slots[0].posY, "外部向下靠近水泡 (2,3) 应停在格线 posY = 79（同普通方块）")

        // 从右侧 (2, 4) 向左靠近水泡 (2, 3)，应停在格线 posX = 160
        sim.slots[0].posX = 180
        sim.slots[0].posY = 119
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.LEFT, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(160, sim.slots[0].posX, "外部向左靠近水泡 (2,3) 应停在格线 posX = 160（同普通方块）")

        // 从左侧 (2, 2) 向右靠近水泡 (2, 3)，应停在格线 posX = 80
        sim.slots[0].posX = 60
        sim.slots[0].posY = 119
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(80, sim.slots[0].posX, "外部向右靠近水泡 (2,3) 应停在格线 posX = 80（同普通方块）")

        // 2) 从水泡内 (2,3) 向下走出至完全离开（posY=159）后掉头向上，被挡死在格线 posY=159
        sim.slots[0].posX = 120
        sim.slots[0].posY = 119
        repeat(12) {
            sim.setIntent(0, move = BotMoveDirection.DOWN, placeBomb = false)
            sim.step(30L)
        }
        assertTrue(sim.slots[0].posY >= 159)
        repeat(12) {
            sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(159, sim.slots[0].posY, "完全走出水泡后折返应挡在格线 posY = 159")

        // 3) 走出 25~39px（posY = 154，40x40 盒仍重叠 5px，但 10x10 中心盒已脱离 row 2）再折返，最多退到 posY = 144，禁止穿回水泡
        sim.slots[0].posX = 120
        sim.slots[0].posY = 154
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(144, sim.slots[0].posY, "中心盒已脱离但 40x40 仍重叠时折返应被第二段碰撞挡在 posY = 144")

        // 4) 仅走出 <= 24px（posY = 143，中心盒仍在 row 2）时允许回走
        sim.slots[0].posX = 120
        sim.slots[0].posY = 143
        sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
        sim.step(30L)
        assertTrue(sim.slots[0].posY < 143, "中心盒仍与水泡重叠时（posY=143）允许继续回走")

        // 5) 贴水泡边缘拐角滑移：位于 (140, 159)，上方 (2,3) 有水泡、(2,4) 空地，按 UP 应向右滑齐绕过水泡
        sim.slots[0].posX = 140
        sim.slots[0].posY = 159
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
            sim.step(30L)
        }
        assertTrue(sim.slots[0].posX >= 160 && sim.slots[0].posY < 159, "贴水泡边按 UP 应拐角滑齐并绕入空地 (2,4)")
    }

    @Test
    fun `default config has no bomb placement cooldown and allows immediate placement on adjacent cells`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = openGrid(7, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        sim.slots[0].stats.bombCapacity = 3
        sim.slots[0].stats.speedLevel = 10

        // 第 1 颗泡放在 (2, 2)
        assertTrue(sim.tryPlaceBotBomb(0) >= 0)
        assertEquals(1, sim.activeBombCountForSlot(0))
        // 同格不能重复放
        assertEquals(-1, sim.tryPlaceBotBomb(0))

        // 仅前进 2 tick（60ms < 原先 350ms 冷却）切到 (2, 3)，容量允许时应立即可以放第 2 颗泡
        repeat(2) {
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(3, sim.slots[0].gridCol)
        assertTrue(sim.observationView(0).selfCanPlaceBombNow, "默认无冷却，跨格后应立即允许放泡")
        assertTrue(sim.tryPlaceBotBomb(0) >= 0, "60ms 后在邻格应能立即连放第 2 颗泡")
        assertEquals(2, sim.activeBombCountForSlot(0))
    }

    @Test
    fun `blocked movement keeps walk action and corner sliding preserves held walking direction`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        val grid = openGrid(7, 7)
        // 在 (2, 3) 放置实心方块
        grid[2 * 7 + 3] = InitialCellTile(TileKind.WALL)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                // 紧贴 (2, 3) 左侧：(2, 2) 格心 (80, 119)
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )

        // 1) 顶住墙一直按 RIGHT：坐标不动，但动作保持向右行走，朝向为 RIGHT
        repeat(5) {
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
            assertEquals(80, sim.slots[0].posX)
            assertEquals(119, sim.slots[0].posY)
            assertEquals(BotMoveDirection.RIGHT, sim.slots[0].lastMoveDir)
            assertEquals(
                BotMoveDirection.RIGHT.moveActionFor(riding = false),
                sim.slots[0].action,
                "被方块顶住但仍按住方向键时应保持行走状态动画",
            )
        }

        // 松开方向键后恢复待机动作
        sim.setIntent(0, move = BotMoveDirection.NONE, placeBomb = false)
        sim.step(30L)
        assertEquals(BotMoveDirection.RIGHT.idleActionFor(riding = false), sim.slots[0].action)

        // 2) 墙角滑行：位于 (80, 130)，前方 (2, 3) 为墙、(3, 3) 为空地，按 RIGHT 向下滑行时朝向与动作均保持 RIGHT
        sim.slots[0].posX = 80
        sim.slots[0].posY = 130
        sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L)
        assertEquals(80, sim.slots[0].posX)
        assertTrue(sim.slots[0].posY > 130, "应触发向下拐角滑行")
        assertEquals(BotMoveDirection.RIGHT, sim.slots[0].lastMoveDir, "滑行时角色朝向应保持当前行走方向 RIGHT")
        assertEquals(
            BotMoveDirection.RIGHT.moveActionFor(riding = false),
            sim.slots[0].action,
            "滑行时动作应保持当前行走方向 RIGHT",
        )
    }

    @Test
    fun `partial exit from own bomb blocks return without corner sliding until completely exited`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        // 水泡放在 (2, 3)：格范围 x=[120,159], y=[80,119]
        sim.reset(
            initialTiles = openGrid(7, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 120, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        sim.registerBomb(bombId = 451, ownerSlotId = 0, row = 2, col = 3, power = 1, fuseMs = 10_000L)

        // 1) 未完全离开水泡（向下走 31px、向右偏 20px -> pos=(140, 150)，40x40 盒仍与 (2,3) 重叠），
        //    按 UP 朝水泡中心走：应被挡在 posY=144 且绝不向右滑行，同时保持 UP 朝向与行走动作
        sim.slots[0].posX = 140
        sim.slots[0].posY = 150
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(140, sim.slots[0].posX, "未完全走出水泡时朝水泡中心走不应触发横向滑行")
        assertEquals(144, sim.slots[0].posY, "应停在 15px 内缩碰撞边界 posY=144")
        assertEquals(BotMoveDirection.UP, sim.slots[0].lastMoveDir)
        assertEquals(BotMoveDirection.UP.moveActionFor(riding = false), sim.slots[0].action)

        // 2) 横向同理：向右走 30px、向下偏 10px -> pos=(150, 129)，按 LEFT 朝水泡中心走停在 posX=145 且不向下滑行
        sim.slots[0].posX = 150
        sim.slots[0].posY = 129
        repeat(10) {
            sim.setIntent(0, move = BotMoveDirection.LEFT, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(145, sim.slots[0].posX, "应停在 15px 内缩碰撞边界 posX=145")
        assertEquals(129, sim.slots[0].posY, "未完全走出水泡时朝水泡中心走不应触发纵向滑行")
        assertEquals(BotMoveDirection.LEFT, sim.slots[0].lastMoveDir)
        assertEquals(BotMoveDirection.LEFT.moveActionFor(riding = false), sim.slots[0].action)

        // 3) 完全走出水泡后（pos=(140, 159)，topY=120 贴齐格线）按 UP：当作普通方块触发向右滑行，且滑行期间朝向保持 UP
        sim.slots[0].posX = 140
        sim.slots[0].posY = 159
        sim.setIntent(0, move = BotMoveDirection.UP, placeBomb = false)
        sim.step(30L)
        assertTrue(sim.slots[0].posX > 140, "完全走出水泡后按 UP 应在边角触发向右滑行")
        assertEquals(BotMoveDirection.UP, sim.slots[0].lastMoveDir, "水泡边角滑行时朝向应保持当前行走方向 UP")
        assertEquals(BotMoveDirection.UP.moveActionFor(riding = false), sim.slots[0].action)
    }

    @Test
    fun `corner sliding deadzones match original CA exe thresholds`() {
        fun makeSim(wallRow: Int, wallCol: Int): BattleSimulation {
            val sim = BattleSimulation(
                width = 7,
                height = 7,
                config = SimConfig(enableAutoOutcome = false),
            )
            val tiles = openGrid(7, 7)
            tiles[wallRow * 7 + wallCol] = InitialCellTile(TileKind.WALL)
            sim.reset(
                initialTiles = tiles,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 119),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
                ),
            )
            return sim
        }

        // 1) 横向移动（sub_467599）：上方 (2,3) 通畅、下方 (3,3) 为墙 -> 向上滑阈值 remY <= 23（死区 24..39）
        run {
            val sim = makeSim(wallRow = 3, wallCol = 3)
            sim.slots[0].posX = 80
            sim.slots[0].posY = 80 + 24 + 39 // topY = 104, remY = 24 (死区边界)
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
            assertEquals(143, sim.slots[0].posY, "横向向上滑 remY=24 属于原版死区，不得滑动")

            sim.slots[0].posX = 80
            sim.slots[0].posY = 80 + 23 + 39 // topY = 103, remY = 23 (临界触发)
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
            assertTrue(sim.slots[0].posY < 142, "横向向上滑 remY=23 应触发向上滑行")
        }

        // 2) 横向移动（sub_467599）：上方 (2,3) 为墙、下方 (3,3) 通畅 -> 向下滑无死区（remY = 1 即滑）
        run {
            val sim = makeSim(wallRow = 2, wallCol = 3)
            sim.slots[0].posX = 80
            sim.slots[0].posY = 80 + 1 + 39 // topY = 81, remY = 1
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
            assertTrue(sim.slots[0].posY > 120, "横向向下滑 remY=1 应立即触发向下滑行")
        }

        // 3) 纵向移动（sub_467741）：左侧 (3,2) 通畅、右侧 (3,3) 为墙 -> 向左滑阈值 remX <= 33（死区 34..39）
        run {
            val sim = makeSim(wallRow = 3, wallCol = 3)
            sim.slots[0].posX = 80 + 34 // remX = 34 (死区边界)
            sim.slots[0].posY = 119     // topY = 80 贴齐格线
            sim.setIntent(0, move = BotMoveDirection.DOWN, placeBomb = false)
            sim.step(30L)
            assertEquals(114, sim.slots[0].posX, "纵向向左滑 remX=34 属于原版死区，不得滑动")

            sim.slots[0].posX = 80 + 33 // remX = 33 (临界触发)
            sim.slots[0].posY = 119
            sim.setIntent(0, move = BotMoveDirection.DOWN, placeBomb = false)
            sim.step(30L)
            assertTrue(sim.slots[0].posX < 113, "纵向向左滑 remX=33 应触发向左滑行")
        }

        // 4) 纵向移动（sub_467741）：左侧 (3,2) 为墙、右侧 (3,3) 通畅 -> 向右滑阈值 remX >= 6（死区 1..5）
        run {
            val sim = makeSim(wallRow = 3, wallCol = 2)
            sim.slots[0].posX = 80 + 5 // remX = 5 (死区边界)
            sim.slots[0].posY = 119
            sim.setIntent(0, move = BotMoveDirection.DOWN, placeBomb = false)
            sim.step(30L)
            assertEquals(85, sim.slots[0].posX, "纵向向右滑 remX=5 属于原版死区，不得滑动")

            sim.slots[0].posX = 80 + 6 // remX = 6 (临界触发)
            sim.slots[0].posY = 119
            sim.setIntent(0, move = BotMoveDirection.DOWN, placeBomb = false)
            sim.step(30L)
            assertTrue(sim.slots[0].posX > 86, "纵向向右滑 remX=6 应触发向右滑行")
        }

        // 5) 前方为可移动箱子、上方为空地，横向偏上落在死区 (remY=35)：
        //    既不向上滑入空地，也不向下滑齐当前格中心（原版无 tryAlignTowardMovableBox），顶满蓄力后可推箱
        run {
            val sim = BattleSimulation(
                width = 7,
                height = 7,
                config = SimConfig(enableAutoOutcome = false, boxPushHoldMs = 180L, boxSlideMs = 300L),
            )
            val tiles = openGrid(7, 7)
            tiles[3 * 7 + 3] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
            sim.reset(
                initialTiles = tiles,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 154), // topY=115, remY=35
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
                ),
            )
            sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
            assertEquals(80, sim.slots[0].posX, "顶住可移动箱子时 X 不应前移")
            assertEquals(154, sim.slots[0].posY, "横向偏上落入死区顶可移动箱子时，不得向下滑齐当前格中心")

            repeat(5) {
                sim.setIntent(0, move = BotMoveDirection.RIGHT, placeBomb = false)
                sim.step(30L)
            }
            assertEquals(TileKind.EMPTY, sim.board.tileKindAt(3, 3), "顶满 180ms 后应成功推动可移动箱子")
            assertEquals(TileKind.MOVABLE_BOX, sim.board.tileKindAt(3, 4))
        }
    }

    @Test
    fun `walking actor is blocked during exact per-tile Broken animation while UFO passes and BotHazardModel separates flame vs walk unlock`() {
        // 1) BoxGray (#307, 7 帧 = 210ms) 与 BoxOrange (#308, 15 帧 = 450ms) 精确逐砖阻挡角色步行
        val grid = openGrid(7, 7) { g ->
            g[3 * 7 + 3] = InitialCellTile(TileKind.MOVABLE_BOX, durability = 1, blockTileId = 307) // 210ms
            g[1 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 1, blockTileId = 308)         // 450ms
        }
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, flameWindowMs = 0L),
        )
        val (p0x, p0y) = px(3, 2)
        val (p1x, p1y) = px(1, 2)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = p1x, spawnPosY = p1y),
            ),
        )

        // 先在 BotHazardModel 验证未炸前就能预测「火焰穿透时刻 != 角色解锁时刻」
        sim.registerBomb(bombId = 10, ownerSlotId = 0, row = 3, col = 4, power = 1, fuseMs = 1_000L)
        val hazardBefore = bnbemu.server.bot.model.BotHazardModel()
        assertTrue(hazardBefore.build(sim.observationView(0)))
        val grayCell = 3 * 7 + 3
        assertEquals(1_000, hazardBefore.boxDestroyMs[grayCell], "火焰穿透时刻应为引爆当帧 1000ms")
        assertEquals(1_210, hazardBefore.boxWalkableMs[grayCell], "角色可通行时刻应叠加 BoxGray 210ms Broken 动画")
        assertFalse(hazardBefore.isWalkableAt(3, 3, timeMs = 1_200))
        assertTrue(hazardBefore.isWalkableAt(3, 3, timeMs = 1_210))

        // 在 t=0 直接用爆炸引爆两处箱子，验证角色步行阻挡边界
        sim.explodeAt(centerRow = 3, centerCol = 4, power = 1, nowMs = 0L, ownerSlotId = 0, applyChain = false)
        sim.explodeAt(centerRow = 1, centerCol = 4, power = 1, nowMs = 0L, ownerSlotId = 1, applyChain = false)
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(3, 3))
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(1, 3))

        // 客户端在动画中途补报 op 154:4 (onBoxDestroyed with nowMs) 不得提前清掉 BREAKING_BOX
        sim.onBoxDestroyed(3, 3, nowMs = 30L)
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(3, 3), "已处于 BREAKING_BOX 时客户端上报不得提前解锁")

        // 校验正在碎裂状态下 BotHazardModel 读取剩余阻塞时间且不挡火
        val hazardDuring = bnbemu.server.bot.model.BotHazardModel()
        assertTrue(hazardDuring.build(sim.observationView(0)))
        assertEquals(bnbemu.server.bot.model.BotHazardModel.TERRAIN_BREAKING_BOX, hazardDuring.terrain[grayCell])
        assertEquals(210, hazardDuring.boxWalkableMs[grayCell])
        assertFalse(hazardDuring.isWalkableAt(3, 3, timeMs = 180))
        assertTrue(hazardDuring.isWalkableAt(3, 3, timeMs = 210))

        // 前 6 tick (30..180ms)：两个角色均被各自 BREAKING_BOX 挡在 col=2（x=80）
        repeat(6) {
            sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
            sim.setIntent(1, BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(p0x, sim.slots[0].posX, "BoxGray 第 6 帧 (180ms) 尚未结束，slot0 仍应被阻挡")
        assertEquals(p1x, sim.slots[1].posX, "BoxOrange 第 6 帧 (180ms) 尚未结束，slot1 仍应被阻挡")

        // 第 7 tick (210ms)：BoxGray 播完解锁，slot0 立即向右迈出，而 BoxOrange 仍阻挡 slot1
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.setIntent(1, BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L)
        assertEquals(TileKind.EMPTY, sim.board.tileKindAt(3, 3))
        assertTrue(sim.slots[0].posX > p0x, "BoxGray 第 7 帧 (210ms) 播完后 slot0 应立即踏入")
        assertEquals(TileKind.BREAKING_BOX, sim.board.tileKindAt(1, 3))
        assertEquals(p1x, sim.slots[1].posX, "BoxOrange 在 210ms 时仍应阻挡 slot1")

        // 推进至第 14 tick (420ms) slot1 仍受阻，第 15 tick (450ms) BoxOrange 播完后 slot1 踏入
        repeat(7) {
            sim.setIntent(1, BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L)
        }
        assertEquals(p1x, sim.slots[1].posX, "BoxOrange 第 14 帧 (420ms) 仍应阻挡 slot1")
        sim.setIntent(1, BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L)
        assertEquals(TileKind.EMPTY, sim.board.tileKindAt(1, 3))
        assertTrue(sim.slots[1].posX > p1x, "BoxOrange 第 15 帧 (450ms) 播完后 slot1 应立即踏入")

        // 2) 穿箱载具（飞艇 canPassBox=true）应可顺畅穿过 BREAKING_BOX，不得撞隐形墙
        val ufoGrid = openGrid(7, 7) { g ->
            g[3 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 1, blockTileId = 308)
        }
        val ufoSim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, flameWindowMs = 0L),
        )
        ufoSim.reset(
            initialTiles = ufoGrid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = p0x, spawnPosY = p0y),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        // 骑乘飞艇 (vehicleItemType=29, 破飞艇, canPassBox=true)
        ufoSim.setRiding(0, riding = true, vehicleItemType = 29)
        assertTrue(ufoSim.slots[0].stats.canPassBox, "飞艇载具应具备穿箱能力")
        ufoSim.explodeAt(centerRow = 3, centerCol = 4, power = 1, nowMs = 0L, ownerSlotId = 1, applyChain = false)
        assertEquals(TileKind.BREAKING_BOX, ufoSim.board.tileKindAt(3, 3))
        ufoSim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        ufoSim.step(30L)
        assertTrue(ufoSim.slots[0].posX > p0x, "飞艇载具应能直接飞越正在播放破坏动画的 BREAKING_BOX")
    }

    @Test
    fun `eating RedDevil adds 3 speed capped at max and grants kick ability`() {
        val redDevilType = BattleAttrCatalog.findItemType("RedDevil")
        assertTrue(redDevilType >= 0, "ItemAttr.bin 应包含 RedDevil")

        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        // bomberId=1 (C01: initSpeed=4, maxSpeed=8) 吃 RedDevil 后应为 4+3=7，而非直接拉满到 8
        // bomberId=0 (C00: initSpeed=5, maxSpeed=7) 吃 RedDevil 后受上限截断为 7
        sim.reset(
            initialTiles = openGrid(7, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 1, spawnPosX = 80, spawnPosY = 159), // (row=3, col=2)
                SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        val initSpeed0 = sim.slots[0].stats.speedLevel
        val initBomb0 = sim.slots[0].stats.bombCapacity
        val initPower0 = sim.slots[0].stats.bombPower
        assertTrue(initSpeed0 + 3 < sim.slots[0].stats.maxSpeedLevel)
        assertFalse(sim.slots[0].stats.canKick)

        sim.board.addGroundItem(itemSeq = 500, row = 3, col = 2, itemType = redDevilType, nowMs = 0L)
        val eatenType = sim.eatGroundItem(slotId = 0, row = 3, col = 2, itemSeq = 500, itemType = redDevilType)
        assertEquals(redDevilType, eatenType)

        assertEquals(initSpeed0 + 3, sim.slots[0].stats.speedLevel, "吃 RedDevil 应仅 +3 移速（对齐 p=(4,3,3,3)）")
        assertTrue(sim.slots[0].stats.canKick, "吃 RedDevil 应赋予踢泡能力")
        assertEquals(initBomb0, sim.slots[0].stats.bombCapacity, "吃 RedDevil 不应改动放泡上限")
        assertEquals(initPower0, sim.slots[0].stats.bombPower, "吃 RedDevil 不应改动水泡威力")

        // 截断验证：slot 1 (init=5, max=7) +3 应截断在 7
        sim.board.addGroundItem(itemSeq = 501, row = 6, col = 6, itemType = redDevilType, nowMs = 0L)
        sim.eatGroundItem(slotId = 1, row = 6, col = 6, itemSeq = 501, itemType = redDevilType)
        assertEquals(sim.slots[1].stats.maxSpeedLevel, sim.slots[1].stats.speedLevel, "RedDevil +3 超过上限时应截断至 maxSpeedLevel")
        assertTrue(sim.slots[1].stats.canKick)
    }

    @Test
    fun `eating GreenDevil and MoonWalk does not alter permanent stats while Skate maxes speed`() {
        val greenDevilType = BattleAttrCatalog.findItemType("Item/ItemGreenDevil")
        val moonWalkType = BattleAttrCatalog.findItemType("Item/ItemMoonWalk")
        val skateType = BattleAttrCatalog.findItemType("Skate")
        assertTrue(greenDevilType >= 0 && moonWalkType >= 0 && skateType >= 0)

        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = openGrid(7, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 1, spawnPosX = 80, spawnPosY = 159),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        val baseSpeed = sim.slots[0].stats.speedLevel
        val baseBomb = sim.slots[0].stats.bombCapacity
        val basePower = sim.slots[0].stats.bombPower

        for ((seq, itemType) in listOf(511 to greenDevilType, 512 to moonWalkType)) {
            sim.board.addGroundItem(itemSeq = seq, row = 3, col = 2, itemType = itemType, nowMs = 0L)
            sim.eatGroundItem(slotId = 0, row = 3, col = 2, itemSeq = seq, itemType = itemType)
            assertEquals(baseSpeed, sim.slots[0].stats.speedLevel, "itemType=$itemType 不应改动永久移速")
            assertEquals(baseBomb, sim.slots[0].stats.bombCapacity, "itemType=$itemType 不应改动放泡上限")
            assertEquals(basePower, sim.slots[0].stats.bombPower, "itemType=$itemType 不应改动水泡威力")
        }

        sim.board.addGroundItem(itemSeq = 513, row = 3, col = 2, itemType = skateType, nowMs = 0L)
        sim.eatGroundItem(slotId = 0, row = 3, col = 2, itemSeq = 513, itemType = skateType)
        assertEquals(sim.slots[0].stats.maxSpeedLevel, sim.slots[0].stats.speedLevel, "Skate (p0=15) 应将移速拉满至 maxSpeedLevel")
    }

    @Test
    fun `eating SuperMan temporarily maxes speed bomb capacity and power for 4320ms then reverts`() {
        val superManType = BattleAttrCatalog.findItemType("Item/ItemSuperMan")
        val turtleType = BattleAttrCatalog.findItemType("Item/ItemTurtle0")
        assertTrue(superManType >= 0, "ItemAttr.bin 应包含 Item/ItemSuperMan")
        assertTrue(turtleType >= 0, "ItemAttr.bin 应包含 Item/ItemTurtle0")

        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, bombFuseMs = 10_000L),
        )
        sim.reset(
            initialTiles = openGrid(9, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 1, spawnPosX = 80, spawnPosY = 159), // (3, 2)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 320, spawnPosY = 279),
            ),
        )
        val s0 = sim.slots[0]
        val baseSpeed = s0.stats.speedLevel
        val baseBomb = s0.stats.bombCapacity
        val basePower = s0.stats.bombPower
        assertTrue(baseSpeed < s0.stats.maxSpeedLevel)
        assertTrue(baseBomb < s0.stats.maxBombCapacity)
        assertTrue(basePower < s0.stats.maxBombPower)

        // 拾取超人：永久底值不变，有效属性临时拉满 4320ms
        sim.board.addGroundItem(itemSeq = 520, row = 3, col = 2, itemType = superManType, nowMs = 0L)
        sim.eatGroundItem(slotId = 0, row = 3, col = 2, itemSeq = 520, itemType = superManType)
        assertTrue(sim.isSupermanActive(0))
        assertEquals(SimConfig.DEFAULT_SUPERMAN_DURATION_MS, s0.supermanUntilMs)
        assertEquals(baseSpeed, s0.stats.speedLevel, "超人不应改写永久移速底值")
        assertEquals(baseBomb, s0.stats.bombCapacity, "超人不应改写永久放泡量底值")
        assertEquals(basePower, s0.stats.bombPower, "超人不应改写永久威力底值")

        val obs = sim.observationView(0)
        assertEquals(s0.stats.maxSpeedLevel, obs.slotSpeedLevel(0), "超人期间有效移速应为 maxSpeedLevel")
        assertEquals(baseSpeed, obs.slotBaseSpeedLevel(0), "slotBaseSpeedLevel 仍应保持底值")
        assertEquals(s0.stats.maxBombCapacity, obs.slotBombCapacity(0), "超人期间有效水泡量应为 maxBombCapacity")
        assertEquals(s0.stats.maxBombPower, obs.slotBombPower(0), "超人期间有效威力应为 maxBombPower")

        // 实测运动步进按 maxSpeedLevel 移动（1 个 30ms tick = maxSpeedLevel px）
        val startX = s0.posX
        s0.intentMove = BotMoveDirection.RIGHT
        sim.step(SimConfig.CLIENT_TICK_MS)
        assertEquals(startX + s0.stats.maxSpeedLevel, s0.posX, "超人期间单 tick 步进应等于 maxSpeedLevel")

        // 实测放泡威力等于 maxBombPower
        val bombId = sim.tryPlaceBotBomb(0)
        assertTrue(bombId >= 0)
        assertEquals(s0.stats.maxBombPower, sim.findBombById(bombId)?.power, "超人期间放出的水泡威力应为 maxBombPower")

        // 骑乘坐骑时，超人期间移速仍按坐骑速度（对齐 CA.exe sub_464545）
        sim.setRiding(0, true, turtleType)
        val turtleSpeed = BattleAttrCatalog.shipSpecForItem(turtleType)!!.speedLevel
        assertEquals(turtleSpeed, obs.slotSpeedLevel(0), "骑乘坐骑时超人不应覆盖坐骑移速")
        assertEquals(s0.stats.maxBombPower, obs.slotBombPower(0), "骑乘坐骑时超人仍保持满威力")
        sim.setRiding(0, false)

        // 推进至 4320ms 到期后自动恢复原属性
        s0.intentMove = BotMoveDirection.NONE
        while (sim.nowMs < SimConfig.DEFAULT_SUPERMAN_DURATION_MS) {
            sim.step(SimConfig.CLIENT_TICK_MS)
        }
        assertFalse(sim.isSupermanActive(0), "4320ms 到期后超人状态应自动结束")
        assertEquals(baseSpeed, obs.slotSpeedLevel(0), "到期后有效移速应恢复底值")
        assertEquals(baseBomb, obs.slotBombCapacity(0), "到期后有效水泡量应恢复底值")
        assertEquals(basePower, obs.slotBombPower(0), "到期后有效威力应恢复底值")

        // 被泡困住时立即清除超人状态（对齐 CA.exe CGOBomber_TrapInBubble）
        sim.applyItemToSlot(0, superManType)
        assertTrue(sim.isSupermanActive(0))
        assertTrue(sim.trapActor(0))
        assertFalse(sim.isSupermanActive(0), "进入水泡受困态应立即清除超人计时器")
    }

    @Test
    fun `walking into bomb with kick ability slides bomb until obstacle and extends landing fuse`() {
        val grid = openGrid(7, 7) { g ->
            g[3 * 7 + 5] = InitialCellTile(TileKind.WALL) // (3, 5) 为墙，水泡应停在 (3, 4)
        }
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, bombFuseMs = 2_800L, defaultLandingFuseMs = 2_000L),
        )
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159), // (row=3, col=1)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        // 在 (3, 2) 放一颗静止水泡
        val bombId = sim.registerBomb(bombId = 1001, ownerSlotId = 1, row = 3, col = 2, power = 1, fuseMs = 2_800L)!!.id

        val kickedEvents = mutableListOf<List<Int>>()
        val stateChanges = mutableListOf<Pair<Int, Int>>()
        val explodedAt = mutableListOf<Triple<Int, Int, Long>>()
        val sink = object : BattleEventSink {
            override fun onBombKicked(
                slotId: Int,
                bombId: Int,
                fromRow: Int,
                fromCol: Int,
                toRow: Int,
                toCol: Int,
                dirIndex: Int,
                moveDurationMs: Long,
            ) {
                kickedEvents += listOf(slotId, bombId, fromRow, fromCol, toRow, toCol, dirIndex, moveDurationMs.toInt())
            }

            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                stateChanges += bombId to newState
            }

            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                explodedAt += Triple(row, col, sim.nowMs)
            }
        }

        // 1) 无踢泡能力时顶泡不会踢动
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L, sink)
        assertTrue(kickedEvents.isEmpty(), "无踢泡能力时不得踢动水泡")
        assertTrue(sim.hasActiveBombAt(3, 2))

        // 2) 赋予踢泡能力后继续向右顶泡：前 90ms（3 帧）水泡保持占位造成短暂阻力，到期后踢至墙前一格 (3, 4) 且角色顺势向前通过
        sim.applyItemToSlot(0, 3) // ItemShoe
        assertTrue(sim.slots[0].stats.canKick)
        val blockedPosX = sim.slots[0].posX
        repeat(3) {
            sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
            sim.step(30L, sink)
        }
        assertTrue(kickedEvents.isEmpty(), "踢泡起脚阻力期内水泡尚未飞出")
        assertEquals(blockedPosX, sim.slots[0].posX, "阻力期内角色应被水泡短暂挡住")
        assertTrue(sim.hasActiveBombAt(3, 2))

        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L, sink)
        assertTrue(sim.slots[0].posX > blockedPosX, "阻力期结束水泡踢出后，角色应立即顺势向前移动")

        assertEquals(1, kickedEvents.size, "应触发一次 onBombKicked 回调")
        assertEquals(listOf(0, bombId, 3, 2, 3, 4, BotMoveDirection.RIGHT.dirIndex), kickedEvents[0].subList(0, 7))
        val slideMs = kickedEvents[0][7].toLong()
        assertTrue(slideMs > 0L)
        assertFalse(sim.hasActiveBombAt(3, 2), "原格水泡应已移走")
        assertTrue(sim.hasActiveBombAt(3, 4), "目标格 (3,4) 应登记该水泡")
        val movingBomb = sim.findBombById(bombId)!!
        assertTrue(movingBomb.isMoving)
        assertEquals(3, movingBomb.gridRow)
        assertEquals(4, movingBomb.gridCol)

        // 3) 推进至滑行结束：落地激活并续命 2000ms
        sim.setIntent(0, BotMoveDirection.NONE, placeBomb = false)
        sim.advanceBombsAt(sim.nowMs + slideMs, sink)
        assertTrue(stateChanges.any { it.first == bombId && it.second == 1 }, "滑行落地后应触发 state=1 激活")
        val landedBomb = sim.findBombById(bombId)!!
        assertFalse(landedBomb.isMoving)
        assertEquals(1, landedBomb.state)
        assertTrue(explodedAt.isEmpty(), "刚落地续命期间不应提前引爆")

        // 4) 再推进 2000ms 正常在 (3, 4) 引爆
        sim.advanceBombsAt(sim.nowMs + 2_000L, sink)
        assertEquals(1, explodedAt.size)
        assertEquals(3, explodedAt[0].first)
        assertEquals(4, explodedAt[0].second)
    }

    @Test
    fun `kicked bomb truncates and detonates immediately on pin tile and respects riding or blocked restrictions`() {
        val grid = openGrid(7, 7) { g ->
            g[3 * 7 + 4] = InitialCellTile(TileKind.EMPTY, isPinTile = true) // (3, 4) 固定钉子格
            g[3 * 7 + 6] = InitialCellTile(TileKind.WALL)
        }
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159), // (3, 1)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        sim.applyItemToSlot(0, 3) // canKick = true
        val bombId = sim.registerBomb(bombId = 1002, ownerSlotId = 1, row = 3, col = 2, power = 1)!!.id

        // 骑乘时禁止踢泡
        sim.setRiding(0, riding = true, vehicleItemType = 26)
        assertEquals(-1, sim.tryKickBomb(0, BotMoveDirection.RIGHT), "骑乘状态下不得踢泡")
        sim.setRiding(0, riding = false)

        val stateChanges = mutableListOf<Int>()
        val exploded = mutableListOf<Pair<Int, Int>>()
        val sink = object : BattleEventSink {
            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                stateChanges += newState
            }

            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                exploded += row to col
            }
        }

        val kickedId = sim.tryKickBomb(0, BotMoveDirection.RIGHT, sink)
        assertEquals(bombId, kickedId)
        val b = sim.findBombById(bombId)!!
        assertEquals(3, b.gridRow)
        assertEquals(4, b.gridCol, "途经固定钉子格时 sim 落点应截断到 (3,4)")
        assertEquals(0L, b.landingFuseMs)

        // 推进至撞钉时刻：直接引爆且不发 state=1
        sim.advanceBombsAt(b.expireAtMs, sink)
        assertFalse(1 in stateChanges, "撞钉截停引爆不得广播 state=1")
        assertEquals(listOf(3 to 4), exploded)
    }

    @Test
    fun `tank riding launches bomb along facing ray, stops before actors or walls, and detonates on pin tiles`() {
        val grid = openGrid(9, 7) { g ->
            g[3 * 9 + 7] = InitialCellTile(TileKind.WALL) // (3, 7) 为墙
            g[1 * 9 + 4] = InitialCellTile(TileKind.EMPTY, isPinTile = true) // (1, 4) 固定钉子格
        }
        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, bombFuseMs = 2_800L),
        )
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159), // (row=3, col=1)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 200, spawnPosY = 159), // (row=3, col=5)
            ),
        )
        sim.applyItemToSlot(0, 0) // bombCapacity = 2
        sim.setRiding(0, riding = true, vehicleItemType = 36) // Tank (isTank=true)
        assertTrue(sim.slots[0].stats.activeShipSpec?.isTank == true)

        val launched = mutableListOf<List<Int>>()
        val placed = mutableListOf<Pair<Int, Int>>()
        val stateChanges = mutableListOf<Pair<Int, Int>>()
        val exploded = mutableListOf<Triple<Int, Int, Long>>()
        val sink = object : BattleEventSink {
            override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
                placed += row to col
            }

            override fun onBombLaunched(
                slotId: Int,
                bombId: Int,
                originRow: Int,
                originCol: Int,
                landingRow: Int,
                landingCol: Int,
                launchDirIndex: Int,
                power: Int,
            ) {
                launched += listOf(slotId, bombId, originRow, originCol, landingRow, landingCol, launchDirIndex, power)
            }

            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                stateChanges += bombId to newState
            }

            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                exploded += Triple(row, col, sim.nowMs)
            }
        }

        // 1) 向右发射：slot1 站在 (3, 5)，炮泡先在炮口格 (3, 1) 驻留 bombKickDelayMs(90ms)，再射出并停在角色前一格 (3, 4)
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = true)
        sim.step(30L, sink)
        assertTrue(launched.isEmpty(), "起手驻留期内炮泡应暂留在炮口格尚未射出")
        assertTrue(placed.isEmpty())
        assertTrue(sim.hasActiveBombAt(3, 1), "驻留期内炮泡应停留在炮口格 (3, 1)")

        // 推进 60ms 仍在驻留期内
        sim.advanceBombsAt(sim.nowMs + 60L, sink)
        assertTrue(launched.isEmpty(), "驻留期未满时炮泡仍未射出")
        assertTrue(sim.hasActiveBombAt(3, 1))

        // 满驻留期：正式射出，触发 onBombLaunched
        val launchAtMs = sim.nowMs + 30L
        sim.advanceBombsAt(launchAtMs, sink)
        assertEquals(1, launched.size, "驻留满后应触发 onBombLaunched")
        val firstBombId = launched[0][1]
        assertEquals(listOf(0, firstBombId, 3, 1, 3, 4, BotMoveDirection.RIGHT.dirIndex, 1), launched[0])
        val b1 = sim.findBombById(firstBombId)!!
        assertTrue(b1.isMoving)
        assertTrue(b1.isSpecial)
        assertEquals(3, b1.gridRow)
        assertEquals(4, b1.gridCol)

        // 短距飞行结束落地时（flightMs < launchedBombActivationDelayMs）：停止滑行但仍处于未激活态，暂不发 state=1
        val landAtMs = b1.expireAtMs
        val activateAtMs = b1.activateAtMs
        assertTrue(activateAtMs > landAtMs, "短距坦克泡落地后应保留未激活窗口至 launchedBombActivationDelayMs")
        sim.advanceBombsAt(landAtMs, sink)
        val landed = sim.findBombById(firstBombId)!!
        assertFalse(landed.isMoving)
        assertTrue(landed.isUnactivated(landAtMs))
        assertFalse(stateChanges.any { it.first == firstBombId && it.second == 1 }, "未满激活延时前不得发 state=1")
        assertEquals(launchAtMs + 2_800L, landed.expireAtMs, "坦克炮泡总引信应保持 2800ms")

        // 达到 activateAtMs 后正式激活（state=1），总引信仍保持 2800ms（自发射起算）
        sim.advanceBombsAt(activateAtMs, sink)
        assertFalse(sim.findBombById(firstBombId)!!.isUnactivated(activateAtMs))
        assertTrue(stateChanges.any { it.first == firstBombId && it.second == 1 })
        assertEquals(launchAtMs + 2_800L, sim.findBombById(firstBombId)!!.expireAtMs, "坦克炮泡总引信应保持 2800ms")
        sim.advanceBombsAt(launchAtMs + 2_800L, sink)
        assertEquals(1, exploded.size)
        assertEquals(3, exploded[0].first)
        assertEquals(4, exploded[0].second)

        // 2) 移至 (1, 1) 向右发射穿过 (1, 4) 固定钉子格：驻留满 90ms 后射出并截断在 (1, 4) 撞钉即爆
        sim.slots[0].posX = 40
        sim.slots[0].posY = 79 // row=1, col=1
        sim.slots[0].gridRow = 1
        sim.slots[0].gridCol = 1
        stateChanges.clear()
        exploded.clear()
        val pinBombId = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink)
        assertTrue(pinBombId >= 0)
        assertEquals(1, sim.findBombById(pinBombId)!!.gridRow)
        assertEquals(1, sim.findBombById(pinBombId)!!.gridCol, "驻留期内应暂留在炮口格 (1,1)")
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        val bPin = sim.findBombById(pinBombId)!!
        assertEquals(1, bPin.gridRow)
        assertEquals(4, bPin.gridCol, "穿过钉子格的坦克炮泡射出后应截断至钉子格 (1,4)")
        assertEquals(0L, bPin.landingFuseMs)
        sim.advanceBombsAt(bPin.expireAtMs, sink)
        assertFalse(stateChanges.any { it.first == pinBombId && it.second == 1 }, "撞钉炮泡不得发 state=1")
        assertEquals(1, exploded.size)
        assertEquals(1 to 4, exploded[0].first to exploded[0].second)

        // 3) 贴墙 (3, 6) 向右朝墙 (3, 7) 放泡：飞行距离 0 格，退回炮口格原地落泡
        sim.slots[0].posX = 240
        sim.slots[0].posY = 159 // row=3, col=6
        sim.slots[0].gridRow = 3
        sim.slots[0].gridCol = 6
        val wallBombId = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink)
        assertTrue(wallBombId >= 0)
        assertEquals(listOf(3 to 6), placed, "贴墙 0 格发射应退回炮口格原地落泡")

        // 4) 驻留期间盘面变化时，到期射出按实时盘面重算落点（而非锁定按下瞬间）
        sim.slots[0].posX = 40
        sim.slots[0].posY = 159 // (3, 1)
        sim.slots[0].gridRow = 3
        sim.slots[0].gridCol = 1
        sim.slots[1].posX = 200
        sim.slots[1].posY = 159 // (3, 5)
        sim.slots[1].gridRow = 3
        sim.slots[1].gridCol = 5
        launched.clear()
        placed.clear()

        val dynamicBombId = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink)
        assertTrue(dynamicBombId >= 0)
        // 驻留期间 slot1 移动到 (3, 3)，到期射出应实时截停在 (3, 2)
        sim.slots[1].posX = 120
        sim.slots[1].posY = 159
        sim.slots[1].gridRow = 3
        sim.slots[1].gridCol = 3
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(1, launched.size)
        assertEquals(listOf(0, dynamicBombId, 3, 1, 3, 2, BotMoveDirection.RIGHT.dirIndex, 1), launched[0])
        assertEquals(3 to 2, sim.findBombById(dynamicBombId)!!.let { it.gridRow to it.gridCol })

        // 5) 驻留期间相邻格 (3, 2) 已被占住，到期射出退回原地静止泡并触发 onBombPlaced
        launched.clear()
        placed.clear()
        sim.slots[1].posX = 200
        sim.slots[1].posY = 159 // 先让开 (3, 5)
        sim.slots[1].gridRow = 3
        sim.slots[1].gridCol = 5
        // 清掉 (3, 2) 的水泡后重新在 (3, 1) 发泡
        sim.advanceBombsAt(sim.nowMs + 3_500L, sink)
        val blockedBombId = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink)
        assertTrue(blockedBombId >= 0)
        // 驻留期间 slot1 站到紧邻格 (3, 2)
        sim.slots[1].posX = 80
        sim.slots[1].posY = 159
        sim.slots[1].gridRow = 3
        sim.slots[1].gridCol = 2
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertTrue(launched.isEmpty(), "驻留期间相邻格被堵住不应再触发 onBombLaunched")
        assertEquals(listOf(3 to 1), placed, "驻留期间相邻格被堵住应退回原地落泡并触发 onBombPlaced")
        val fallbackBomb = sim.findBombById(blockedBombId)!!
        assertFalse(fallbackBomb.isMoving)
        assertFalse(fallbackBomb.isSpecial)
    }

    @Test
    fun `kicking bomb corner triggers both corner slide and bomb kick on the same tick like CA_exe`() {
        val grid = openGrid(7, 7) { g ->
            g[3 * 7 + 5] = InitialCellTile(TileKind.WALL) // (3, 5) 为墙，(3, 2) 踢出后应停在 (3, 4)
        }
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        // slot0 站在 col=1 右边缘 (posX=40)，纵坐标跨 row=2 和 row=3：
        // posY=135 -> topY=96 (remY=16 <= 23，在上方 (2,2) 通畅时触发向上拐角滑行，同时前缘撞到 (3,2) 水泡边角)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 135),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 240, spawnPosY = 279),
            ),
        )
        sim.applyItemToSlot(0, 3) // ItemShoe (canKick=true)
        val bombId = sim.registerBomb(bombId = 2001, ownerSlotId = 1, row = 3, col = 2, power = 1)!!.id

        val kicked = mutableListOf<Triple<Int, Int, Int>>()
        val sink = object : BattleEventSink {
            override fun onBombKicked(
                slotId: Int,
                bombId: Int,
                fromRow: Int,
                fromCol: Int,
                toRow: Int,
                toCol: Int,
                dirIndex: Int,
                moveDurationMs: Long,
            ) {
                kicked += Triple(bombId, toRow, toCol)
            }
        }

        // 1) 横向踢到水泡上边角：首帧发生向上拐角滑行并锁存待踢水泡；即使松手，90ms 阻力延时到期后仍将 (3, 2) 踢至 (3, 4)
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L, sink)
        assertTrue(sim.slots[0].posY < 135, "踢到水泡边角时应保留原版向上拐角滑行")
        assertTrue(kicked.isEmpty(), "首帧仅锁存踢泡请求，阻力期内尚未起飞")
        sim.setIntent(0, BotMoveDirection.NONE, placeBomb = false)
        repeat(3) { sim.step(30L, sink) }
        assertEquals(listOf(Triple(bombId, 3, 4)), kicked, "拐角触碰锁存的边角水泡在阻力延时到期后必须踢出")
        assertTrue(sim.findBombById(bombId)!!.isMoving)

        // 2) 纵向踢到水泡左边角：slot0 跨 col=2 和 col=3 (posX=90, posY=79 -> row=1 贴边)，
        //    (2, 2) 通畅、(2, 3) 有水泡，向下走首帧向左拐角滑行并锁存，延时到期后将 (2, 3) 踢至 (6, 3)
        sim.slots[0].posX = 90
        sim.slots[0].posY = 79
        sim.slots[0].gridRow = 1
        sim.slots[0].gridCol = 2
        val vBombId = sim.registerBomb(bombId = 2002, ownerSlotId = 1, row = 2, col = 3, power = 1)!!.id
        kicked.clear()
        sim.setIntent(0, BotMoveDirection.DOWN, placeBomb = false)
        sim.step(30L, sink)
        assertTrue(sim.slots[0].posX < 90, "纵向踢到水泡边角时应保留原版向左拐角滑行")
        sim.setIntent(0, BotMoveDirection.NONE, placeBomb = false)
        repeat(3) { sim.step(30L, sink) }
        assertEquals(listOf(Triple(vBombId, 6, 3)), kicked, "纵向拐角触碰锁存的边角水泡在延时到期后必须踢出")

        // 3) 第二段碰撞（15px 内缩中心盒）：角色 40×40 盒仍轻微重叠 (4, 2) 水泡（posX=52，中心盒在 col=1），
        //    折返向右撞泡应锁存并在 90ms 延时到期后将 (4, 2) 水泡踢至 (4, 6)（对齐 CA.exe sub_4636D2 a6=1）
        sim.slots[0].posX = 52
        sim.slots[0].posY = 199 // row=4
        sim.slots[0].gridRow = 4
        sim.slots[0].gridCol = 1
        val insetBombId = sim.registerBomb(bombId = 2003, ownerSlotId = 1, row = 4, col = 2, power = 1)!!.id
        kicked.clear()
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.step(30L, sink)
        sim.setIntent(0, BotMoveDirection.NONE, placeBomb = false)
        repeat(3) { sim.step(30L, sink) }
        assertEquals(listOf(Triple(insetBombId, 4, 6)), kicked, "离开 15px 内缩中心盒后折返撞泡应在延时到期后踢出")
    }

    @Test
    fun `riding tank temporarily raises bomb capacity to maxBombCapacity and restores on dismount`() {
        val sim = BattleSimulation(
            width = 11,
            height = 7,
            config = SimConfig(enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = openGrid(11, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 119), // (2, 1)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 400, spawnPosY = 279),
            ),
        )
        val s = sim.slots[0]
        val baseCap = s.stats.bombCapacity
        val maxCap = s.stats.maxBombCapacity
        assertTrue(maxCap > baseCap, "Expected bomber maxBombCapacity ($maxCap) > init bombCapacity ($baseCap)")
        assertEquals(baseCap, s.stats.effectiveBombCapacity)
        assertEquals(baseCap, sim.observationView(0).slotBombCapacity(0))

        // 1) 骑乘普通载具（如乌龟）不改变有效水泡上限
        val turtleType = bnbemu.data.BattleAttrCatalog.findItemType("Item/ItemTurtle0")
        assertTrue(turtleType >= 0, "Expected Item/ItemTurtle0 in BattleAttrCatalog")
        sim.applyItemToSlot(0, turtleType)
        assertEquals(baseCap, s.stats.effectiveBombCapacity, "非坦克载具不应提升有效水泡上限")

        // 2) 骑乘坦克（Tank）：有效水泡上限临时升至 maxBombCapacity，基础 bombCapacity 保持不变
        val tankType = bnbemu.data.BattleAttrCatalog.findItemType("Tank")
        assertTrue(tankType >= 0, "Expected Tank in BattleAttrCatalog")
        sim.applyItemToSlot(0, tankType)
        assertEquals(baseCap, s.stats.bombCapacity, "骑乘坦克不应覆盖角色基础 bombCapacity")
        assertEquals(maxCap, s.stats.effectiveBombCapacity, "骑乘坦克期间有效水泡上限应等于 maxBombCapacity")
        assertEquals(maxCap, sim.observationView(0).slotBombCapacity(0))

        // 坦克可连续发射满 maxCap 颗水泡（发射前当前格短暂停留期间禁止同格叠加），第 maxCap + 1 颗被上限拦截
        s.lastMoveDir = BotMoveDirection.RIGHT
        var fired = 0
        repeat(maxCap) { idx ->
            if (sim.tryPlaceBotBomb(0) >= 0) fired++
            if (idx == 0) {
                assertEquals(-1, sim.tryPlaceBotBomb(0), "当前格水泡尚未射出前不应允许同格继续发射")
            }
            sim.step(sim.config.bombKickDelayMs)
        }
        assertEquals(maxCap, fired, "骑乘坦克应允许同时发射满 maxBombCapacity 颗水泡")
        assertEquals(-1, sim.tryPlaceBotBomb(0), "达到 maxBombCapacity 后应禁止继续发泡")

        // 3) 骑乘期间若再吃到普通水泡道具，基础 bombCapacity 仍正常累加；下马后恢复为累加后的基础值
        val bombItemType = bnbemu.data.BattleAttrCatalog.findItemType("Item/ItemBomb")
        assertTrue(bombItemType >= 0)
        sim.applyItemToSlot(0, bombItemType)
        assertEquals(baseCap + 1, s.stats.bombCapacity)
        assertEquals(maxCap, s.stats.effectiveBombCapacity)

        assertTrue(sim.dismountActor(0, lockMs = 0L))
        assertEquals(baseCap + 1, s.stats.effectiveBombCapacity, "下马后有效水泡上限应恢复为基础 bombCapacity")
        assertEquals(baseCap + 1, sim.observationView(0).slotBombCapacity(0))
    }

    @Test
    fun `tank bomb passes through barbed wire and stops one cell before it when opposite cell is blocked`() {
        val grid = openGrid(9, 7) { g ->
            // row 1: 铁丝网在 (1, 4)，对面通畅，墙在 (1, 7) -> 应穿过 (1, 4) 落在 (1, 6)
            g[1 * 9 + 4] = InitialCellTile(TileKind.BARBED_WIRE)
            g[1 * 9 + 7] = InitialCellTile(TileKind.WALL)
            // row 2: 铁丝网在 (2, 4)，对面紧贴墙 (2, 5) -> 应挡在铁丝网前一格 (2, 3)
            g[2 * 9 + 4] = InitialCellTile(TileKind.BARBED_WIRE)
            g[2 * 9 + 5] = InitialCellTile(TileKind.WALL)
            // row 3: 铁丝网在 (3, 4)，对面 (3, 5) 动态测试角色/水泡/地面障碍物阻挡
            g[3 * 9 + 4] = InitialCellTile(TileKind.BARBED_WIRE)
            // row 4: 铁丝网在最右边界 (4, 8)，对面越界 -> 应挡在铁丝网前一格 (4, 7)
            g[4 * 9 + 8] = InitialCellTile(TileKind.BARBED_WIRE)
            // row 5: 实心变体（如 IceHouse00，passProjectileMask = NONE）在 (5, 4)，对面空地 -> 仍应挡在 (5, 3)
            g[5 * 9 + 4] = InitialCellTile(
                kind = TileKind.BARBED_WIRE,
                passMoveMask = bnbemu.data.TileDirMask.NONE,
                passProjectileMask = bnbemu.data.TileDirMask.NONE,
                passFlameMask = bnbemu.data.TileDirMask.NONE,
            )
        }
        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, bombFuseMs = 2_800L),
        )
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 79), // (1, 1)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = 200, spawnPosY = 159), // (3, 5)
            ),
        )
        sim.setRiding(0, riding = true, vehicleItemType = 36) // Tank

        val launched = mutableListOf<Pair<Int, Int>>()
        val placed = mutableListOf<Pair<Int, Int>>()
        val sink = object : BattleEventSink {
            override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
                placed += row to col
            }

            override fun onBombLaunched(
                slotId: Int,
                bombId: Int,
                originRow: Int,
                originCol: Int,
                landingRow: Int,
                landingCol: Int,
                launchDirIndex: Int,
                power: Int,
            ) {
                launched += landingRow to landingCol
            }
        }

        fun moveTankTo(row: Int, col: Int) {
            sim.slots[0].posX = col * SimConfig.CELL_PX
            sim.slots[0].posY = row * SimConfig.CELL_PX + (SimConfig.CELL_PX - 1)
            sim.slots[0].gridRow = row
            sim.slots[0].gridCol = col
        }

        fun clearAllBombs() {
            // 先让飞行中水泡落地激活，再推进超过引信引爆，最后清掉残余火焰
            sim.advanceBombsAt(sim.nowMs + 1_000L, sink)
            sim.advanceBombsAt(sim.nowMs + 3_500L, sink)
            sim.advanceBombsAt(sim.nowMs + 1_000L, sink)
        }

        // 1) 铁丝网对面通畅：从 (1, 1) 向右射出，穿过 (1, 4) 铁丝网落在 (1, 6)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(1 to 6), launched, "铁丝网对面无障碍物时，坦克炮泡应穿过铁丝网落到远端 (1, 6)")

        // 2) 铁丝网对面有墙 (2, 5)：从 (2, 1) 向右射出，挡在铁丝网前一格 (2, 3)
        launched.clear()
        moveTankTo(2, 1)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(2 to 3), launched, "铁丝网对面有墙时，坦克炮泡应挡在铁丝网前一格 (2, 3)")

        // 3) 坦克紧贴铁丝网 (2, 3) 且对面有墙 (2, 5)：飞行距离 0 格，应退回原地落泡
        launched.clear()
        placed.clear()
        clearAllBombs()
        moveTankTo(2, 3)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        assertTrue(launched.isEmpty())
        assertEquals(listOf(2 to 3), placed, "紧贴铁丝网且对面有障碍时，应退回炮口格 (2, 3) 原地落泡")

        // 4) 铁丝网对面有存活角色 (3, 5)：从 (3, 1) 向右射出，挡在铁丝网前一格 (3, 3)
        launched.clear()
        placed.clear()
        clearAllBombs()
        moveTankTo(3, 1)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(3 to 3), launched, "铁丝网对面有角色时，坦克炮泡应挡在铁丝网前一格 (3, 3)")

        // 5) 铁丝网对面有地面障碍物 (3, 5)（角色移开后）：仍挡在铁丝网前一格 (3, 3)
        launched.clear()
        clearAllBombs()
        sim.slots[1].posX = 0
        sim.slots[1].posY = 39
        sim.slots[1].gridRow = 0
        sim.slots[1].gridCol = 0
        sim.board.setObstacle(3, 5, obstacleType = 1)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(3 to 3), launched, "铁丝网对面有地面障碍物时，坦克炮泡应挡在铁丝网前一格 (3, 3)")

        // 6) 铁丝网在地图边缘 (4, 8)，对面越界：挡在铁丝网前一格 (4, 7)
        launched.clear()
        clearAllBombs()
        moveTankTo(4, 5)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(4 to 7), launched, "铁丝网紧贴边界时，坦克炮泡应挡在铁丝网前一格 (4, 7)")

        // 7) 实心变体（passProjectileMask = NONE）在 (5, 4)，对面空地：仍应挡在 (5, 3)
        launched.clear()
        clearAllBombs()
        moveTankTo(5, 1)
        assertTrue(sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink) >= 0)
        sim.advanceBombsAt(sim.nowMs + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(5 to 3), launched, "投射物掩码封闭的实心 BARBED_WIRE 变体应直接挡在 (5, 3)")
    }

    @Test
    fun `pending tank bomb during dwell delay is immune to chain detonation and still launches`() {
        val grid = Array(9 * 7) { InitialCellTile(TileKind.EMPTY) }
        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(enableAutoOutcome = false, bombFuseMs = 2_800L),
        )
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159), // (3, 1)
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true, spawnPosX = 0, spawnPosY = 39),
            ),
        )
        sim.setRiding(0, riding = true, vehicleItemType = 36) // Tank

        val explodedIds = mutableListOf<Int>()
        val launchedIds = mutableListOf<Int>()
        val sink = object : BattleEventSink {
            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                explodedIds += bombId
            }

            override fun onBombLaunched(
                slotId: Int,
                bombId: Int,
                originRow: Int,
                originCol: Int,
                landingRow: Int,
                landingCol: Int,
                launchDirIndex: Int,
                power: Int,
            ) {
                launchedIds += bombId
            }
        }

        // 在 (2, 1) 放一颗即将引爆的普通水泡，其向下水柱会覆盖炮口格 (3, 1)，同时保持右侧发射通道畅通
        val triggerBombId = sim.placeBotBomb(1, row = 2, col = 1, power = 3, sink = sink)
        assertTrue(triggerBombId >= 0)
        val triggerExpireMs = (0 until sim.activeBombCount)
            .map { sim.activeBombAt(it) }
            .first { it.id == triggerBombId }
            .expireAtMs

        // 在 triggerBomb 引爆前 30ms 发射坦克炮泡，使 triggerBomb 引爆时炮泡正处于 90ms 驻留期
        sim.advanceBombsAt(triggerExpireMs - 30L, sink)
        val tankBombId = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink)
        assertTrue(tankBombId >= 0)

        // triggerBomb 在驻留期内引爆：水柱扫过 (3, 1)，但驻留期坦克炮泡不得被连锁引爆
        sim.advanceBombsAt(triggerExpireMs, sink)
        assertEquals(listOf(triggerBombId), explodedIds, "仅触发泡应引爆，驻留期坦克炮泡不应被连锁引爆")
        assertTrue(
            (0 until sim.activeBombCount)
                .map { sim.activeBombAt(it) }
                .any { it.id == tankBombId && it.pendingLaunchAtMs > 0L },
        )

        // 驻留期满后，该坦克炮泡应照常起飞滑行
        sim.advanceBombsAt(triggerExpireMs - 30L + sim.config.bombKickDelayMs, sink)
        assertEquals(listOf(tankBombId), launchedIds, "驻留期满后坦克炮泡应正常发射")
    }

    @Test
    fun `launched tank bomb is immune to chain detonation during flight and post-landing unactivated window until activateAtMs`() {
        val tankItemType = BattleAttrCatalog.findItemType("Tank")
        assertTrue(tankItemType >= 0, "Expected Tank item type in catalog")

        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(
                bombFuseMs = 2_800L,
                bombKickDelayMs = 90L,
                launchedBombActivationDelayMs = 500L,
            ),
        )
        // 在 (3, 5) 放不可破坏墙，使 (3, 1) 向右发射的坦克泡短距滑行至 (3, 4)（flightMs < 500ms）
        val grid = openGrid { g ->
            g[3 * 9 + 5] = InitialCellTile(TileKind.WALL)
        }
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = true, spawnPosX = 40, spawnPosY = 159),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true, spawnPosX = 40, spawnPosY = 39),
            ),
        )
        sim.setRiding(0, riding = true, vehicleItemType = tankItemType)
        sim.slots[0].lastMoveDir = BotMoveDirection.RIGHT

        val stateEvents = mutableListOf<Pair<Int, Int>>()
        val explodedIds = mutableListOf<Int>()
        val sink = object : BattleEventSink {
            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                stateEvents += bombId to newState
            }
            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                explodedIds += bombId
            }
        }

        val tankBombId = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT, sink)
        assertTrue(tankBombId >= 0)

        // 驻留 90ms 到期正式射出，落点 (3, 4)
        val launchAtMs = 90L
        sim.advanceBombsAt(launchAtMs, sink)
        val tankBomb = sim.findBombById(tankBombId)!!
        assertEquals(3, tankBomb.gridRow)
        assertEquals(4, tankBomb.gridCol)
        assertTrue(tankBomb.isMoving)
        val landAtMs = tankBomb.expireAtMs
        val activateAtMs = tankBomb.activateAtMs
        assertEquals(launchAtMs + 500L, activateAtMs)
        assertTrue(landAtMs < activateAtMs, "Expected short-range flight ($landAtMs) to finish before activateAtMs ($activateAtMs)")

        // 1) 滑行期内（landAtMs - 30ms）：相邻 (2, 4) 爆炸，水柱扫过 (3, 4)，坦克泡不得被连锁引爆
        sim.registerBomb(
            bombId = 2001,
            ownerSlotId = 1,
            row = 2,
            col = 4,
            power = 2,
            fuseMs = 0L,
            expireAtOverrideMs = landAtMs - 30L,
        )
        sim.advanceBombsAt(landAtMs - 30L, sink)
        assertEquals(listOf(2001), explodedIds, "滑行期坦克泡不可被连锁引爆")
        assertNotNull(sim.findBombById(tankBombId))
        assertTrue(sim.findBombById(tankBombId)!!.isMoving)

        // 2) 已落地但仍在未激活窗口内（landAtMs + 30ms < activateAtMs）：相邻 (4, 4) 爆炸，仍不得被连锁引爆
        val postLandMs = (landAtMs + 30L).coerceAtMost(activateAtMs - 10L)
        sim.advanceBombsAt(landAtMs, sink)
        assertFalse(sim.findBombById(tankBombId)!!.isMoving, "到达 landAtMs 后应已停止滑行")
        assertTrue(sim.findBombById(tankBombId)!!.isUnactivated(landAtMs), "落地后仍应处于未激活期")

        sim.registerBomb(
            bombId = 2002,
            ownerSlotId = 1,
            row = 4,
            col = 4,
            power = 2,
            fuseMs = 0L,
            expireAtOverrideMs = postLandMs,
        )
        sim.advanceBombsAt(postLandMs, sink)
        assertEquals(listOf(2001, 2002), explodedIds, "落地后未激活窗口内的坦克泡不可被连锁引爆")
        assertNotNull(sim.findBombById(tankBombId))
        assertFalse(stateEvents.any { it.first == tankBombId && it.second == 1 })

        // 3) 达到 activateAtMs：触发 state=1 正式激活；随后相邻 (2, 4) 爆炸应正常将其连锁引爆
        sim.advanceBombsAt(activateAtMs, sink)
        assertFalse(sim.findBombById(tankBombId)!!.isUnactivated(activateAtMs))
        assertTrue(stateEvents.any { it.first == tankBombId && it.second == 1 })

        sim.registerBomb(
            bombId = 2003,
            ownerSlotId = 1,
            row = 2,
            col = 4,
            power = 2,
            fuseMs = 0L,
            expireAtOverrideMs = activateAtMs + 30L,
        )
        sim.advanceBombsAt(activateAtMs + 30L, sink)
        assertEquals(listOf(2001, 2002, 2003, tankBombId), explodedIds, "激活后坦克泡应正常被连锁引爆")
        assertNull(sim.findBombById(tankBombId))
    }

    @Test
    fun `registerLaunchedBomb blocks chain before activateAtMs and emits state 1 once on activation`() {
        val sim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(
                bombFuseMs = 2_800L,
                launchedBombActivationDelayMs = 500L,
            ),
        )
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false),
            ),
        )

        val stateEvents = mutableListOf<Pair<Int, Int>>()
        val explodedIds = mutableListOf<Int>()
        val sink = object : BattleEventSink {
            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                stateEvents += bombId to newState
            }
            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                explodedIds += bombId
            }
        }

        val bomb = sim.registerLaunchedBomb(
            bombId = 3000,
            ownerSlotId = 0,
            originRow = 3,
            originCol = 1,
            landingRow = 3,
            landingCol = 4,
            power = 2,
        )!!
        assertTrue(bomb.isMoving)
        assertTrue(bomb.isUnactivated(0L))
        assertEquals(500L, bomb.activateAtMs)

        // 激活前（400ms）相邻爆炸不得连锁引爆
        sim.registerBomb(bombId = 3001, ownerSlotId = 1, row = 2, col = 4, power = 2, fuseMs = 0L, expireAtOverrideMs = 400L)
        sim.advanceBombsAt(400L, sink)
        assertEquals(listOf(3001), explodedIds)
        assertNotNull(sim.findBombById(3000))

        // 达到 500ms 由仿真内核统一发出唯一一次 state=1 并清除未激活态
        sim.advanceBombsAt(500L, sink)
        assertFalse(sim.findBombById(3000)!!.isUnactivated(500L))
        assertEquals(1, stateEvents.count { it.first == 3000 && it.second == 1 })

        // 激活后（530ms）相邻爆炸正常连锁引爆
        sim.registerBomb(bombId = 3002, ownerSlotId = 1, row = 2, col = 4, power = 2, fuseMs = 0L, expireAtOverrideMs = 530L)
        sim.advanceBombsAt(530L, sink)
        assertEquals(listOf(3001, 3002, 3000), explodedIds)
        assertNull(sim.findBombById(3000))
    }

    @Test
    fun `dismount animation lock prevents touching trapped enemy during mutual blast until 1500ms finishes`() {
        val sim = BattleSimulation(
            width = 5,
            height = 5,
            config = SimConfig(
                flameWindowMs = 570L,
                bubbleTouchLockMs = 480L,
                dismountInvulnMs = 1_500L,
                dismountLockMs = 1_500L,
                gameOverDelayMs = 0L,
                enableAutoOutcome = false,
            ),
        )
        val turtleType = BattleAttrCatalog.findItemType("Item/ItemTurtle0")
        sim.reset(
            initialTiles = openGrid(5, 5),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 80, spawnPosY = 119),
            ),
            startNowMs = 1_000L,
        )
        sim.setRiding(0, riding = true, vehicleItemType = turtleType)

        val metrics = SimMetricsSink()
        // 同格自爆：slot 0 受击下马（1500ms 下马硬直），slot 1 同时进泡（480ms 碰触保护）
        sim.explodeAt(centerRow = 2, centerCol = 2, power = 1, nowMs = 1_000L, ownerSlotId = 0, applyChain = false)
        sim.step(30L, metrics) // t = 1030
        assertFalse(sim.slots[0].isRiding, "骑乘方受击应触发下马")
        assertTrue(sim.isRideAnimLocked(0), "下马后应处于 1500ms 动画硬直期")
        assertTrue(sim.slots[1].isAlive && sim.slots[1].isTrapped, "敌方应被水泡困住")

        // 推进 49 帧（共 1470ms，已远超 480ms bubbleTouchLockMs，但仍处于 1500ms 下马动画内）
        repeat(49) {
            sim.step(30L, metrics)
            assertTrue(
                sim.slots[1].isAlive && sim.slots[1].isTrapped,
                "下马动画未结束（nowMs=${sim.nowMs}）时，handleTrappedActor 不得直接补刀杀死敌人",
            )
        }
        assertEquals(0, metrics.kills[0])

        // 再推进 1 帧（满 1500ms）：下马硬直结束，若仍重叠则正常触发补刀
        sim.step(30L, metrics) // t = 2530
        assertFalse(sim.isRideAnimLocked(0))
        assertFalse(sim.slots[1].isAlive, "下马动画结束后重叠应正常补刀")
        assertEquals(1, metrics.kills[0])
    }

    @Test
    fun `release animation lock and airborne spring jump prevent touching trapped bubble`() {
        // 1) 脱困 26 Release 动画硬直期间（480ms）不得补刀已过碰触保护锁的受困敌人
        val releaseSim = BattleSimulation(
            width = 5,
            height = 5,
            config = SimConfig(
                bubbleTouchLockMs = 480L,
                releaseAnimLockMs = 480L,
                enableAutoOutcome = false,
            ),
        )
        val needleType = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        releaseSim.reset(
            initialTiles = openGrid(5, 5),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 80, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 80, spawnPosY = 119),
            ),
            startNowMs = 1_000L,
        )
        releaseSim.applyItemToSlot(0, needleType)
        assertTrue(releaseSim.trapActor(0, x = 80, y = 119, attackerSlotId = 1))
        assertTrue(releaseSim.trapActor(1, x = 80, y = 119, attackerSlotId = 0))

        // 先推进 480ms，使 slot 1 超过水泡碰触保护锁（此时 slot 0 仍受困）
        repeat(16) { releaseSim.step(30L) }
        assertTrue(releaseSim.slots[1].isAlive && releaseSim.slots[1].isTrapped)

        // slot 0 扎针脱困进入 480ms Release 硬直
        assertTrue(releaseSim.tryUseNeedle(0))
        assertTrue(releaseSim.isReleaseAnimLocked(0))

        // 硬直期间（450ms）不得补刀重叠的受困敌人
        repeat(15) {
            releaseSim.step(30L)
            assertTrue(
                releaseSim.slots[1].isAlive && releaseSim.slots[1].isTrapped,
                "脱困动画硬直期间（nowMs=${releaseSim.nowMs}）不得补刀受困敌人",
            )
        }
        // 满 480ms 脱困动画结束，允许补刀
        releaseSim.step(30L)
        assertFalse(releaseSim.isReleaseAnimLocked(0))
        assertFalse(releaseSim.slots[1].isAlive, "脱困动画结束后应正常补刀")

        // 2) 弹簧鞋滞空期间不得被 handleTrappedActor 判定为碰触补刀
        val springSim = BattleSimulation(
            width = 5,
            height = 5,
            config = SimConfig(bubbleTouchLockMs = 480L, enableAutoOutcome = false),
        )
        val springType = BattleAttrCatalog.findItemType("Spring")
        val tiles = openGrid(5, 5)
        tiles[2 * 5 + 2] = InitialCellTile(TileKind.BOX, durability = 1)
        springSim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 40, spawnPosY = 119),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 40, spawnPosY = 119),
            ),
            startNowMs = 1_000L,
        )
        springSim.applyItemToSlot(0, springType)
        assertTrue(springSim.trapActor(1, x = 40, y = 119, attackerSlotId = 0))
        // 在 slot 1 尚处于 480ms 碰触锁内时，slot 0 起跳（滞空 400ms+，起跳点坐标仍与 slot 1 重叠）
        repeat(14) { springSim.step(30L) } // 已过 420ms
        assertTrue(springSim.tryUseSpring(0, BotMoveDirection.RIGHT) > 0)
        assertTrue(springSim.isSpringJumping(0))

        // 推进 3 帧（+90ms -> slot 1 受困已达 510ms > 480ms，且 slot 0 仍在滞空）
        repeat(3) {
            springSim.step(30L)
            assertTrue(springSim.isSpringJumping(0), "slot 0 应仍在弹簧鞋滞空期")
            assertTrue(
                springSim.slots[1].isAlive && springSim.slots[1].isTrapped,
                "弹簧鞋滞空期间（nowMs=${springSim.nowMs}）不得补刀起跳点重叠的受困敌人",
            )
        }
    }

    @Test
    fun `tank launch and bomb kick block by 40x40 actor bbox matching CA exe sub_55E32C`() {
        val tankItemType = BattleAttrCatalog.findItemType("Tank")
        assertTrue(tankItemType >= 0, "Tank item type should exist")

        fun runTankLaunchRight(enemyX: Int, enemyY: Int): Pair<Int, Int> {
            val sim = BattleSimulation(
                width = 9,
                height = 7,
                config = SimConfig(
                    bombFuseMs = 2_800L,
                    bombKickDelayMs = 90L,
                    enableAutoOutcome = false,
                ),
            )
            sim.reset(
                initialTiles = openGrid(9, 7),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 40, spawnPosY = 159), // cell (3, 1)
                    SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = enemyX, spawnPosY = enemyY),
                ),
                startNowMs = 0L,
            )
            sim.applyItemToSlot(0, tankItemType)
            val id = sim.tryLaunchTankBomb(0, BotMoveDirection.RIGHT)
            assertTrue(id >= 0)
            sim.advanceBombsAt(90L)
            val b = sim.findBombById(id)!!
            return b.gridRow to b.gridCol
        }

        // 1) 横向 1px 蹭边：弹道在第 3 行（y in [120, 159]）
        assertEquals(3 to 3, runTankLaunchRight(enemyX = 160, enemyY = 120))
        assertEquals(3 to 8, runTankLaunchRight(enemyX = 160, enemyY = 119))
        assertEquals(3 to 3, runTankLaunchRight(enemyX = 160, enemyY = 198))
        assertEquals(3 to 8, runTankLaunchRight(enemyX = 160, enemyY = 199))

        // 2) 沿弹道远侧 1px 蹭边：提前一格停在 (3, 3)
        assertEquals(3 to 3, runTankLaunchRight(enemyX = 199, enemyY = 159))

        // 3) 跨在源格与目标格之间：overlapsSrc=true 被放行，直飞右墙 (3, 8)
        assertEquals(3 to 8, runTankLaunchRight(enemyX = 60, enemyY = 159))

        // 4) 踢泡同样遵循 40×40 包围盒
        val kickSim = BattleSimulation(
            width = 9,
            height = 7,
            config = SimConfig(
                bombFuseMs = 2_800L,
                bombKickDelayMs = 90L,
                enableAutoOutcome = false,
            ),
        )
        kickSim.reset(
            initialTiles = openGrid(9, 7),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 40, spawnPosY = 159),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = 200, spawnPosY = 120),
            ),
            startNowMs = 0L,
        )
        kickSim.applyItemToSlot(0, 3) // ItemShoe (canKick=true)
        assertNotNull(
            kickSim.registerBomb(
                bombId = 1001,
                ownerSlotId = 0,
                row = 3,
                col = 2,
                power = 2,
                fuseMs = 2_800L,
            ),
        )
        kickSim.slots[0].intentMove = BotMoveDirection.RIGHT
        repeat(8) { kickSim.step(30L) }
        val kickedBomb = kickSim.findBombById(1001)!!
        assertEquals(3, kickedBomb.gridRow)
        assertEquals(4, kickedBomb.gridCol, "踢泡应被第 2 行向下蹭入第 3 行 1px 的敌人挡在 (3, 4)")
    }
}
