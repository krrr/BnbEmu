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

        // 推进 600ms 让炸弹爆炸并等火焰散去
        repeat(20) { sim.step(30L, metrics) }
        assertTrue(sim.board.isWalkable(2, 3), "箱子应已被炸毁")
        assertEquals(1, metrics.boxesDestroyed[0])
        assertEquals(5, sim.board.itemSeqAt(2, 3), "箱内隐藏道具应已揭示在地面")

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

    @Test
    fun `observationView exposes P0 flame, obstacle, durability, stats, timers, vehicle and moving bomb states`() {
        val grid = openGrid { g ->
            g[2 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 2)
            g[2 * 7 + 4] = InitialCellTile(TileKind.WALL)
        }
        val customConfig = SimConfig(
            bombFuseMs = 2_400L,
            flameWindowMs = 600L,
            minBombCooldownMs = 400L,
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
        assertEquals(400L, view.minBombCooldownMs)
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

        // 下马触发无敌保护窗口（本用例聚焦无敌窗口与放泡冷却联动，显式设 lockMs=0）
        assertTrue(sim.dismountActor(0, lockMs = 0L))
        assertFalse(view.selfIsRiding)
        assertEquals(1_500L, view.selfInvulnRemainingMs)
        assertEquals(1_500L, view.slotInvulnRemainingMs(0))
        assertEquals(0L, view.selfRideAnimLockRemainingMs)

        // 3) 角色属性上限、被动能力、朝向与放泡冷却
        val baseStats = BattleAttrCatalog.bomberStats(0)
        assertEquals(baseStats.maxBomb, view.selfMaxBombCapacity)
        assertEquals(baseStats.maxPower, view.selfMaxBombPower)
        assertEquals(baseStats.initSpeed, view.selfSpeedLevel)
        assertEquals(baseStats.maxSpeed, view.selfMaxSpeedLevel)
        assertEquals(BotMoveDirection.DOWN, view.selfFacingDir)
        assertTrue(view.selfCanPlaceBombNow)
        assertEquals(0L, view.selfBombCooldownRemainingMs)

        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = true)
        sim.step(100L)
        assertEquals(BotMoveDirection.RIGHT, view.selfFacingDir)
        assertEquals(1_400L, view.selfInvulnRemainingMs)
        assertEquals(400L, view.selfBombCooldownRemainingMs)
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
        assertEquals(150L, view.selfBombCooldownRemainingMs)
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
        assertEquals(TileKind.EMPTY, sim.board.tileKindAt(3, 4), "引爆水柱必须正常炸毁邻格箱子")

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

        val stGrid = bnbemu.server.bot.BotSpaceTimeGrid()
        val selfCell = 3 * 7 + 3
        assertTrue(stGrid.build(obs, extraCell1 = selfCell, extraPower1 = 1, extraFuseMs1 = 2_800, extraOwner1 = 0))
        assertEquals(0, stGrid.bombExplodeMs[0], "时空图必须将钉子格上的假想泡视为 t=0 秒爆")
        assertTrue(stGrid.isUnsafeBucketRange(selfCell, 0, 1), "钉子格自身在 t=0..100ms 必须判定危险")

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
        assertEquals(TileKind.EMPTY, sim.board.tileKindAt(3, 4), "第一层箱 (3,4) 应被炸毁")
        assertEquals(TileKind.BOX, sim.board.tileKindAt(3, 5), "第二层箱 (3,5) 必须被第一层箱挡住，不得在同波穿透炸毁")
        assertFalse(sim.board.isCellOnFlame(3, 5, 1_000L), "同波水柱不得进入被首层箱阻挡后的 (3,5)")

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
}
