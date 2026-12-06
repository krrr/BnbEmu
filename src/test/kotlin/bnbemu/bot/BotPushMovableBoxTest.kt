package bnbemu.bot

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.bot.BasicBotBrain
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimBoard
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMetricsSink
import bnbemu.server.sim.SimSlotSpec
import bnbemu.utils.headless.HeadlessMatchRunner
import bnbemu.utils.headless.HeadlessMatchSpec
import bnbemu.utils.headless.HeadlessSlotConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BotPushMovableBoxTest {

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    @Test
    fun `SimBoard assigns row-major movableBoxSeq matching CA LoadMap on Patrit14 and tracks slide state`() {
        val patrit14 = MapCatalog.byName.getValue("Patrit14")
        val board = SimBoard.fromMapTemplate(patrit14)

        // Patrit14 共有 26 个可移动箱，行主序 0..25；Spawn 3 (7,4) 旁是 (7,3)#17 与 (8,4)#19，Spawn 2 (7,10) 旁是 (7,11)#18 与 (8,10)#20
        var count = 0
        for (r in 0 until patrit14.height) {
            for (c in 0 until patrit14.width) {
                if (board.tileKindAt(r, c) == TileKind.MOVABLE_BOX) {
                    assertEquals(count, board.movableBoxSeqAt(r, c), "($r,$c) 的 boxSeq 必须按行主序递增")
                    count++
                } else {
                    assertEquals(-1, board.movableBoxSeqAt(r, c))
                }
            }
        }
        assertEquals(26, count)
        assertEquals(17, board.movableBoxSeqAt(7, 3))
        assertEquals(18, board.movableBoxSeqAt(7, 11))
        assertEquals(19, board.movableBoxSeqAt(8, 4))
        assertEquals(20, board.movableBoxSeqAt(8, 10))

        // 推动 (7,3) -> (7,2)：序号 #17 随箱迁移，滑行窗内标记 sliding，到期解除
        board.onBoxMoved(fromRow = 7, fromCol = 3, toRow = 7, toCol = 2, slideUntilMs = 1_300L)
        assertEquals(TileKind.EMPTY, board.tileKindAt(7, 3))
        assertEquals(-1, board.movableBoxSeqAt(7, 3))
        assertEquals(TileKind.MOVABLE_BOX, board.tileKindAt(7, 2))
        assertEquals(17, board.movableBoxSeqAt(7, 2))
        assertTrue(board.isMovableBoxSliding(7, 2, nowMs = 1_299L))
        assertEquals(1, board.boxSlideRemainingMsAt(7, 2, nowMs = 1_299L))
        assertFalse(board.isMovableBoxSliding(7, 2, nowMs = 1_300L))
        assertEquals(0, board.boxSlideRemainingMsAt(7, 2, nowMs = 1_300L))

        // 炸毁可移动箱时清空 boxSeq 与滑行态
        board.onBoxDestroyed(7, 2)
        assertEquals(-1, board.movableBoxSeqAt(7, 2))
        assertFalse(board.isMovableBoxSliding(7, 2, nowMs = 1_000L))
    }

    @Test
    fun `BattleSimulation push physics enforces hold time, slide lock, blockers, item crush, UFO pass-through and lane alignment`() {
        val grid = Array(5 * 7) { InitialCellTile.EMPTY }.apply {
            this[2 * 7 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1) // seq=0
            this[1 * 7 + 2] = InitialCellTile(TileKind.WALL)
        }
        val sim = BattleSimulation(
            width = 7,
            height = 5,
            config = SimConfig(boxPushHoldMs = 180L, boxSlideMs = 300L),
        )
        // 起点偏离行中心 6px，验证自动对齐垂直轴后再蓄力推箱
        val (sx, sy) = px(2, 1)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = sx, spawnPosY = sy - 6)),
            startNowMs = 0L,
        )
        // 目标格放一颗普通道具：应可推入且压毁该道具
        sim.board.addGroundItem(itemSeq = 50, row = 2, col = 3, itemType = 1, nowMs = 0L)

        data class PushEvt(val slot: Int, val seq: Int, val fr: Int, val fc: Int, val tr: Int, val tc: Int)
        val events = mutableListOf<PushEvt>()
        val sink = object : BattleEventSink {
            override fun onBoxPushed(slotId: Int, boxSeq: Int, fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {
                events += PushEvt(slotId, boxSeq, fromRow, fromCol, toRow, toCol)
            }
        }

        // 先对齐 6px（2 帧）+ 蓄力 180ms（6 帧）= 8 帧左右触发推箱
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        repeat(4) { sim.step(30L, sink) }
        assertTrue(events.isEmpty(), "未满 180ms 蓄力前不应提前推箱")
        assertEquals(BotMoveDirection.RIGHT.moveAction, sim.slots[0].action, "顶箱蓄力期应维持推动方向动作")

        repeat(6) { sim.step(30L, sink) }
        assertEquals(1, events.size, "满 180ms 蓄力后必须触发一次推箱")
        assertEquals(PushEvt(0, 0, 2, 2, 2, 3), events[0])
        assertEquals(TileKind.EMPTY, sim.board.tileKindAt(2, 2))
        assertEquals(TileKind.MOVABLE_BOX, sim.board.tileKindAt(2, 3))
        assertEquals(-1, sim.board.itemSeqAt(2, 3), "推箱盖住普通道具必须压毁之")

        // 300ms 滑行动画期内不得再次推动该箱
        assertFalse(sim.canPushMovableBox(0, 2, 3, BotMoveDirection.RIGHT), "滑行期内不可二次推箱")

        // 推箱后角色走进 (2,2)，等滑行结束；此时在 (2,4) 放障碍/水泡/不可覆盖道具/角色均应阻止推动
        sim.syncClock(sim.nowMs + 400L)
        assertTrue(sim.canPushMovableBox(0, 2, 3, BotMoveDirection.RIGHT))

        sim.board.setObstacle(2, 4, 3)
        assertFalse(sim.canPushMovableBox(0, 2, 3, BotMoveDirection.RIGHT), "目标格有地面陷阱时不可推箱")
        sim.board.removeObstacle(2, 4)

        sim.board.addGroundItem(itemSeq = 51, row = 2, col = 4, itemType = SimBoard.UNOVERRIDABLE_ITEM_TYPE, nowMs = sim.nowMs)
        assertFalse(sim.canPushMovableBox(0, 2, 3, BotMoveDirection.RIGHT), "目标格有 139 不可覆盖道具时不可推箱")
        sim.board.removeGroundItemAt(2, 4)

        sim.registerBomb(bombId = 100, ownerSlotId = 0, row = 2, col = 4, power = 1, fuseMs = 2_000L)
        assertFalse(sim.canPushMovableBox(0, 2, 3, BotMoveDirection.RIGHT), "目标格有活跃水泡时不可推箱")
        sim.clearBombs()

        // 目标格有存活角色占位时不可推箱（CA.exe sub_55E32C）
        val simWithBlocker = BattleSimulation(width = 7, height = 5)
        simWithBlocker.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(2, 3).first, spawnPosY = px(2, 3).second),
            ),
        )
        assertFalse(simWithBlocker.canPushMovableBox(0, 2, 2, BotMoveDirection.RIGHT), "目标格有存活角色占位时不可推箱")

        // 飞艇载具（canPassBox = true）应直接飞过箱顶而非推箱
        val ufoItem = BattleAttrCatalog.itemSpecs.first { spec ->
            BattleAttrCatalog.shipSpecForItem(spec.itemType)?.canPassBox == true
        }.itemType
        simWithBlocker.applyItemToSlot(0, ufoItem)
        assertFalse(simWithBlocker.canPushMovableBox(0, 2, 2, BotMoveDirection.RIGHT), "穿箱载具不应推箱")
    }

    @Test
    fun `Basic and Tactical break out of all 8 Patrit14 spawns including 1x1 movable-box traps and high-power corridors`() {
        val patrit14 = MapCatalog.byName.getValue("Patrit14")
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )

        // 覆盖全部 8 个出生点；另额外测试 Spawn 0/1 在 2 威力、Spawn 4/5 在 3 威力下直廊无法直接放泡必须推箱破局
        data class Case(val spawnIdx: Int, val enemyIdx: Int, val extraPower: Int, val mustPush: Boolean)
        val cases = listOf(
            Case(spawnIdx = 0, enemyIdx = 1, extraPower = 0, mustPush = false),
            Case(spawnIdx = 0, enemyIdx = 1, extraPower = 1, mustPush = true),  // 1x3 直廊 + 2 威力必推箱
            Case(spawnIdx = 1, enemyIdx = 0, extraPower = 1, mustPush = true),  // 1x3 直廊镜像 + 2 威力必推箱
            Case(spawnIdx = 2, enemyIdx = 3, extraPower = 0, mustPush = true),  // (7,10) 1x1 纯推箱锁闭点
            Case(spawnIdx = 3, enemyIdx = 2, extraPower = 0, mustPush = true),  // (7,4)  1x1 纯推箱锁闭点
            Case(spawnIdx = 4, enemyIdx = 5, extraPower = 2, mustPush = true),  // 1x4 直廊 + 3 威力必推箱
            Case(spawnIdx = 5, enemyIdx = 4, extraPower = 2, mustPush = true),  // 1x4 直廊镜像 + 3 威力必推箱
            Case(spawnIdx = 6, enemyIdx = 7, extraPower = 0, mustPush = false),
            Case(spawnIdx = 7, enemyIdx = 6, extraPower = 0, mustPush = false),
        )

        for ((name, factory) in brains) {
            for (c in cases) {
                val sp = patrit14.spawns[c.spawnIdx]
                val esp = patrit14.spawns[c.enemyIdx]
                val sim = BattleSimulation(
                    width = patrit14.width,
                    height = patrit14.height,
                    config = SimConfig(matchTimeoutMs = 30_000L),
                )
                sim.reset(
                    initialTiles = patrit14.copyInitialTileGrid(),
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = sp.toBomberPixel().first, spawnPosY = sp.toBomberPixel().second),
                        SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = esp.toBomberPixel().first, spawnPosY = esp.toBomberPixel().second),
                    ),
                )
                sim.slots[0].stats.bombPower = (sim.slots[0].stats.bombPower + c.extraPower).coerceAtMost(sim.slots[0].stats.maxBombPower)
                val brain = factory().also { it.reset() }
                val metrics = SimMetricsSink()

                val visitedCells = HashSet<Int>()
                repeat(450) { // 约 13.5 秒
                    val slot = sim.slots[0]
                    if (!slot.isAlive || slot.isTrapped) return@repeat
                    visitedCells += slot.gridRow * patrit14.width + slot.gridCol
                    sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                    sim.step(30L, metrics)
                }

                val label = "$name@Patrit14 spawn=${c.spawnIdx}(${sp.row},${sp.col}) power=${sim.slots[0].stats.bombPower}"
                assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "$label 破局过程不得自杀/受困")
                if (c.mustPush) {
                    assertTrue(metrics.boxesPushed[0] >= 1, "$label 必须主动推开可移动箱子 (boxesPushed=${metrics.boxesPushed[0]})")
                }
                assertTrue(visitedCells.size >= 4, "$label 必须走出出生封锁区 (visited=${visitedCells.size})")
                assertTrue(metrics.boxesDestroyed[0] >= 1, "$label 推箱开出安全空间后应继续炸箱发育 (destroyed=${metrics.boxesDestroyed[0]})")
            }
        }
    }

    @Test
    fun `Basic and Tactical perform chained multi-push breakout in narrow tunnel`() {
        // 窄道二次推箱破局：
        // row 1: # 0 M . . #
        // row 2: # # # . # #
        // 必须先把 M 从 (1,2) 推到 (1,3)，走进 (1,2)，再把 M 从 (1,3) 推到 (1,4)，才能拐进 (2,3) 形成安全 L 型空间
        val grid = Array(5 * 6) { InitialCellTile(TileKind.WALL) }.apply {
            this[1 * 6 + 1] = InitialCellTile.EMPTY
            this[1 * 6 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
            this[1 * 6 + 3] = InitialCellTile.EMPTY
            this[1 * 6 + 4] = InitialCellTile.EMPTY
            this[2 * 6 + 3] = InitialCellTile.EMPTY
            this[3 * 6 + 3] = InitialCellTile(TileKind.BOX, 1)
            this[4 * 6 + 3] = InitialCellTile.EMPTY
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(width = 6, height = 5, config = SimConfig(matchTimeoutMs = 30_000L))
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(4, 3).first, spawnPosY = px(4, 3).second),
                ),
            )
            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            var reachedTurn = false
            repeat(240) {
                if (sim.slots[0].gridRow == 2 && sim.slots[0].gridCol == 3) reachedTurn = true
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "$name 连续推箱不得死亡")
            assertTrue(metrics.boxesPushed[0] >= 2, "$name 必须完成至少 2 次连续推箱 (actual=${metrics.boxesPushed[0]})")
            assertTrue(reachedTurn || sim.board.isWalkable(3, 3), "$name 应经连续推箱成功抵达拐角并开路")
        }
    }

    @Test
    fun `Basic and Tactical push adjacent movable box to escape lethal bomb trap`() {
        // 绝境推箱逃生：Bot 在 (2,2)，左侧 (2,1) 有一颗 1.4s 威力 3 水泡，上下为墙，右侧 (2,3) 为可推箱且 (2,4) 为空地；
        // 唯一活路是向右顶开 (2,3)->(2,4) 并钻进 (2,3) 后继续向下拐到 (3,3) 避开水柱
        val grid = Array(5 * 6) { InitialCellTile(TileKind.WALL) }.apply {
            this[2 * 6 + 1] = InitialCellTile.EMPTY
            this[2 * 6 + 2] = InitialCellTile.EMPTY
            this[2 * 6 + 3] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
            this[2 * 6 + 4] = InitialCellTile.EMPTY
            this[3 * 6 + 3] = InitialCellTile.EMPTY
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(width = 6, height = 5)
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 2).first, spawnPosY = px(2, 2).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second),
                ),
            )
            sim.registerBomb(bombId = 1, ownerSlotId = 1, row = 2, col = 1, power = 3, fuseMs = 1_400L)
            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            repeat(90) { // 2.7s，覆盖引爆+火焰窗
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertTrue(metrics.boxesPushed[0] >= 1, "$name 绝境下必须触发推箱逃生")
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "$name 推箱逃生后必须存活")
        }
    }

    @Test
    fun `Basic and Tactical break out of all 1x1 movable-box locked spawns across standard 15x13 maps`() {
        val dr = intArrayOf(0, -1, 0, 1)
        val dc = intArrayOf(-1, 0, 1, 0)

        data class LockedSpawn(val mapName: String, val spawnIdx: Int, val enemyIdx: Int)
        val lockedSpawns = mutableListOf<LockedSpawn>()
        for (tpl in MapCatalog.all) {
            if (tpl.width != 15 || tpl.height != 13 || tpl.monsterStage != null || tpl.spawns.size < 2) continue
            for (si in tpl.spawns.indices) {
                val sp = tpl.spawns[si]
                val enemyIdx = (si + 1) % tpl.spawns.size
                if (sp == tpl.spawns[enemyIdx]) continue
                var openAdj = 0
                var pushableAdj = 0
                for (d in 0 until 4) {
                    val nr = sp.row + dr[d]
                    val nc = sp.col + dc[d]
                    if (!tpl.containsCell(nc, nr)) continue
                    val tile = tpl.initialTileAt(nr, nc)
                    if (tile.walkable) openAdj++
                    if (tile.kind == TileKind.MOVABLE_BOX) {
                        val tr = nr + dr[d]
                        val tc = nc + dc[d]
                        if (tpl.containsCell(tc, tr) && tpl.initialTileAt(tr, tc).walkable) {
                            pushableAdj++
                        }
                    }
                }
                if (openAdj == 0 && pushableAdj > 0) {
                    lockedSpawns += LockedSpawn(tpl.name, si, enemyIdx)
                }
            }
        }
        assertTrue(lockedSpawns.isNotEmpty(), "应至少扫描到包括 Patrit14 在内的纯推箱锁闭出生点")

        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val failures = mutableListOf<String>()
            for (ls in lockedSpawns) {
                val tpl = MapCatalog.byName.getValue(ls.mapName)
                val sp = tpl.spawns[ls.spawnIdx]
                val esp = tpl.spawns[ls.enemyIdx]
                val sim = BattleSimulation(width = tpl.width, height = tpl.height, config = SimConfig(matchTimeoutMs = 20_000L))
                sim.reset(
                    initialTiles = tpl.copyInitialTileGrid(),
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = sp.toBomberPixel().first, spawnPosY = sp.toBomberPixel().second),
                        SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = esp.toBomberPixel().first, spawnPosY = esp.toBomberPixel().second),
                    ),
                )
                val brain = factory().also { it.reset() }
                val metrics = SimMetricsSink()
                var leftSpawn = false
                repeat(200) { // 6 秒内必须推开箱子并走出锁闭格
                    val slot = sim.slots[0]
                    if (!slot.isAlive || slot.isTrapped) return@repeat
                    if (slot.gridRow != sp.row || slot.gridCol != sp.col) leftSpawn = true
                    sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                    sim.step(30L, metrics)
                }
                if (metrics.boxesPushed[0] < 1 || !leftSpawn || !sim.slots[0].isAlive || sim.slots[0].isTrapped) {
                    failures += "${ls.mapName}#${ls.spawnIdx}(${sp.row},${sp.col}): pushed=${metrics.boxesPushed[0]} left=$leftSpawn alive=${sim.slots[0].isAlive} trapped=${sim.slots[0].isTrapped}"
                }
            }
            assertTrue(failures.isEmpty(), "$name 在全部 ${lockedSpawns.size} 个纯推箱锁闭出生点必须全部成功破局，失败项: $failures")
        }
    }

    @Test
    fun `Patrit14 4-bot headless match actively pushes movable boxes without spawn deadlock`() {
        val spec = HeadlessMatchSpec.forMapName(
            mapName = "Patrit14",
            slots = listOf(
                HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = { TacticalBotBrain() }),
                HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = { TacticalBotBrain() }),
                HeadlessSlotConfig(slotId = 2, teamId = 0, brainFactory = { BasicBotBrain() }),
                HeadlessSlotConfig(slotId = 3, teamId = 1, brainFactory = { BasicBotBrain() }),
            ),
            seed = 42,
            config = SimConfig(matchTimeoutMs = 60_000L),
            maxTicks = 1_500,
        )
        val res = HeadlessMatchRunner.runMatch(spec)
        // slot 2 (spawn 2 = (7,10)) 与 slot 3 (spawn 3 = (7,4)) 均为 1x1 锁闭出生点，必须推箱并活动
        val m2 = res.slotMetrics.getValue(2)
        val m3 = res.slotMetrics.getValue(3)
        assertTrue(m2.boxesPushed >= 1, "Patrit14 spawn 2 Bot 必须推箱破局 (metrics=$m2)")
        assertTrue(m3.boxesPushed >= 1, "Patrit14 spawn 3 Bot 必须推箱破局 (metrics=$m3)")
        assertTrue(m2.stepsMoved >= 20 && m3.stepsMoved >= 20, "Patrit14 锁闭出生点 Bot 破局后应持续活跃移动")
        assertTrue(m2.boxesDestroyed + m3.boxesDestroyed >= 2, "Patrit14 锁闭出生点 Bot 破局后应正常炸箱发育")
    }

    @Test
    fun `Basic and Tactical align to lane center before perpendicular push without corner-assist oscillation`() {
        // 复现跨格推箱高频抽搐现场：
        // row 1: # . . # # #
        // row 2: # 0 M . # #
        // row 3: # # A # # #  (受困队友 A 在 (3,2)，推开 (2,2)->(2,3) 即可直通营救)
        // 角色位于 (2,1) 但 posY 偏上 20px（跨 (1,1)/(2,1)），且 (1,2) 为空地；
        // 若不先对齐到 (2,1) 中心就直接向右推 (2,2)，拐角辅助会把角色滑回 (1,1) 形成无限抽搐。
        val grid = Array(5 * 6) { InitialCellTile(TileKind.WALL) }.apply {
            this[1 * 6 + 1] = InitialCellTile.EMPTY
            this[1 * 6 + 2] = InitialCellTile.EMPTY
            this[2 * 6 + 1] = InitialCellTile.EMPTY
            this[2 * 6 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
            this[2 * 6 + 3] = InitialCellTile.EMPTY
            this[3 * 6 + 2] = InitialCellTile.EMPTY
            this[4 * 6 + 4] = InitialCellTile.EMPTY
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(width = 6, height = 5, config = SimConfig(trappedTimeoutMs = 10_000L))
            val (sx, sy) = px(2, 1)
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = sx, spawnPosY = sy - 20),
                    SimSlotSpec(slotId = 1, teamId = 0, isSimulated = false, spawnPosX = px(3, 2).first, spawnPosY = px(3, 2).second),
                    SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = px(4, 4).first, spawnPosY = px(4, 4).second),
                ),
            )
            // 禁止放泡确保走推箱破壁救队友路径
            sim.slots[0].stats.bombCapacity = 0
            assertTrue(sim.trapActor(1))
            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            var rowFlips = 0
            var prevRow = sim.slots[0].gridRow
            repeat(60) { // 1.8 秒内必须顺利对齐并推开箱子救出队友
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
                val r = sim.slots[0].gridRow
                if (r != prevRow) {
                    rowFlips++
                    prevRow = r
                }
            }
            assertTrue(metrics.boxesPushed[0] >= 1, "$name 跨格位置应先归位再成功推箱 (pushed=${metrics.boxesPushed[0]})")
            assertFalse(sim.slots[1].isTrapped, "$name 推箱破壁后应成功营救受困队友")
            assertTrue(rowFlips <= 3, "$name 不应发生跨格高频抽搐 (rowFlips=$rowFlips)")
        }
    }

    @Test
    fun `Basic and Tactical do not hijack open combat or active bomb breakout to push side movable boxes`() {
        // 1) 开阔交战期：通敌路径畅通，侧边有可推箱遮挡一颗道具，不得抢夺战斗走位去推箱
        val openGrid = Array(5 * 7) { InitialCellTile(TileKind.WALL) }.apply {
            for (c in 1..5) this[2 * 7 + c] = InitialCellTile.EMPTY
            this[1 * 7 + 2] = InitialCellTile(TileKind.MOVABLE_BOX, 1)
            this[0 * 7 + 2] = InitialCellTile.EMPTY
            this[1 * 7 + 3] = InitialCellTile.EMPTY
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(width = 7, height = 5)
            sim.reset(
                initialTiles = openGrid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 2).first, spawnPosY = px(2, 2).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(2, 5).first, spawnPosY = px(2, 5).second),
                ),
            )
            sim.board.addGroundItem(itemSeq = 99, row = 0, col = 2, itemType = 1, nowMs = 0L)
            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            repeat(30) {
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertEquals(0, metrics.boxesPushed[0], "$name 开阔交战期不应放弃通敌走位去推侧边道具箱")
        }

        // 2) 正常开荒放泡期（Patrit14 Spawn 0）：已放下开局泡炸 (0,7) 时，不得误判锁闭去推 (1,4)->(2,4)
        val patrit14 = MapCatalog.byName.getValue("Patrit14")
        val sp0 = patrit14.spawns[0]
        val sp1 = patrit14.spawns[1]
        val sim = BattleSimulation(width = patrit14.width, height = patrit14.height)
        sim.reset(
            initialTiles = patrit14.copyInitialTileGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = sp0.toBomberPixel().first, spawnPosY = sp0.toBomberPixel().second),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = sp1.toBomberPixel().first, spawnPosY = sp1.toBomberPixel().second),
            ),
        )
        val brain = TacticalBotBrain().also { it.reset() }
        val metrics = SimMetricsSink()
        repeat(80) { // 前 2.4 秒：开局放泡等待引爆期
            sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
            sim.step(30L, metrics)
        }
        assertEquals(0, metrics.boxesPushed[0], "Patrit14 Spawn 0 正常放泡开荒期不应误判锁闭去推侧箱")
        assertTrue(metrics.bombsPlaced[0] >= 1, "Patrit14 Spawn 0 应正常放泡破箱开路")
    }
}
