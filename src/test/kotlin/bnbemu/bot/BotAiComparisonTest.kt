package bnbemu.bot

import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.DummyBotBrain
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.server.bot.legacy.BasicBotBrain
import bnbemu.server.bot.legacy.BotPixelGoal
import bnbemu.server.bot.legacy.BotSpaceTimeGrid
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimSlotSpec
import bnbemu.utils.headless.HeadlessMatchRunner
import bnbemu.utils.headless.HeadlessMatchSpec
import bnbemu.utils.headless.HeadlessSlotConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

class BotAiComparisonTest {

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    @Test
    fun `BotBrainRegistry registers basic and tactical brains`() {
        assertTrue(BotBrainRegistry.exists("basic"))
        assertTrue(BotBrainRegistry.exists("tactical"))
        assertEquals("basic", BotBrainRegistry.create("basic").id)
        assertEquals("tactical", BotBrainRegistry.create("tactical").id)
    }

    @Test
    fun `BotSpaceTimeGrid models chain detonation, flame decay, multi-hit box and hypothetical bomb`() {
        val grid = Array(7 * 7) { InitialCellTile.EMPTY }.apply {
            this[3 * 7 + 4] = InitialCellTile(TileKind.BOX, durability = 2)
        }
        val sim = BattleSimulation(width = 7, height = 7, config = SimConfig(bombFuseMs = 2_800L, flameWindowMs = 600L))
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(0, 0).first, spawnPosY = px(0, 0).second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(6, 6).first, spawnPosY = px(6, 6).second),
            ),
            startNowMs = 1_000L,
        )
        // 泡 A @ (3,1) 500ms, 威力 2 -> 连锁 (3,3)；泡 B @ (3,3) 2400ms, 威力 2 -> 命中 (3,4) 2HP 箱子一次
        sim.registerBomb(bombId = 1, ownerSlotId = 0, row = 3, col = 1, power = 2, fuseMs = 500L)
        sim.registerBomb(bombId = 2, ownerSlotId = 0, row = 3, col = 3, power = 2, fuseMs = 2_400L)
        // 已有火焰 @ (0,5) 剩余 400ms
        sim.explodeAt(centerRow = 0, centerCol = 5, power = 1)
        sim.syncClock(1_200L)

        val st = BotSpaceTimeGrid()
        assertTrue(st.build(sim.observationView(0)))

        // (0,5) 火焰剩余 400ms -> 0..399ms 危险，500..700ms 安全
        val flameCell = st.cellIndex(0, 5)
        assertTrue(st.isUnsafeMsRange(flameCell, 0, 300))
        assertFalse(st.isUnsafeMsRange(flameCell, 500, 700))

        // 泡 B 被泡 A 连锁提前到 300ms（1000+500-1200=300）引爆，火焰窗 600ms -> [300, 900) 危险，[1000, 1500] 安全
        val boxCell = st.cellIndex(3, 4)
        assertTrue(st.isUnsafeMsRange(boxCell, 300, 800))
        assertFalse(st.isUnsafeMsRange(boxCell, 1_000, 1_500))
        // 2HP 箱只挨了 1 炸，尚未摧毁
        assertEquals(BotSpaceTimeGrid.INF_TIME, st.boxDestroyMs[boxCell])

        // 追加一颗假想泡 @ (2,4) 威力 1、引信 1000ms -> 第二次命中 (3,4) 在 1000ms 摧毁 2HP 箱！
        assertTrue(
            st.build(
                obs = sim.observationView(0),
                extraCell1 = st.cellIndex(2, 4),
                extraPower1 = 1,
                extraFuseMs1 = 1_000,
                extraOwner1 = 0,
            ),
        )
        assertEquals(1_000, st.boxDestroyMs[boxCell])
    }

    @Test
    fun `BotSpaceTimeGrid blocks barbed wire for movement but flame still crosses it`() {
        val grid = Array(7 * 7) { InitialCellTile.EMPTY }.apply {
            this[3 * 7 + 4] = InitialCellTile(TileKind.BARBED_WIRE)
        }
        val sim = BattleSimulation(width = 7, height = 7, config = SimConfig(bombFuseMs = 2_800L, flameWindowMs = 570L))
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 3).first, spawnPosY = px(3, 3).second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(0, 0).first, spawnPosY = px(0, 0).second),
            ),
            startNowMs = 1_000L,
        )
        sim.registerBomb(bombId = 1, ownerSlotId = 0, row = 3, col = 3, power = 3, fuseMs = 500L)

        val st = BotSpaceTimeGrid()
        assertTrue(st.build(sim.observationView(0)))

        val wireCell = st.cellIndex(3, 4)
        assertEquals(BotSpaceTimeGrid.TERRAIN_BARBED_WIRE, st.terrain[wireCell])
        assertFalse(st.isPassableAt(wireCell, 0, canPassBox = false, avoidObstacles = false), "铁丝网必须挡人")
        assertFalse(st.isPassableAt(wireCell, 0, canPassBox = true, avoidObstacles = false), "穿箱载具也不能过铁丝网")
        // 水柱穿过铁丝网：铁丝网格与 (3,5) 都在 500ms 引爆时被波及
        assertTrue(st.isUnsafeMsRange(wireCell, 500, 600))
        assertTrue(st.isUnsafeMsRange(st.cellIndex(3, 5), 500, 600))
        // 铁丝网格不能放泡
        assertEquals(0, st.countNewBoxesHitAt(wireCell, 3))
    }

    @Test
    fun `both Basic and Tactical escape imminent chain bombs without getting trapped`() {
        val brains: List<() -> BotBrain> = listOf({ BasicBotBrain() }, { TacticalBotBrain() })
        for (factory in brains) {
            val sim = BattleSimulation(width = 7, height = 7, config = SimConfig(bombFuseMs = 2_800L, flameWindowMs = 570L))
            sim.reset(
                initialTiles = Array(7 * 7) { InitialCellTile.EMPTY },
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 3).first, spawnPosY = px(3, 3).second),
                    SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(0, 0).first, spawnPosY = px(0, 0).second),
                ),
            )
            // 在 (3,2) 和 (2,3) 放两颗即将引爆的泡，逼迫站在 (3,3) 的 Bot 必须沿安全路线逃离
            sim.registerBomb(bombId = 1, ownerSlotId = 1, row = 3, col = 2, power = 3, fuseMs = 900L)
            sim.registerBomb(bombId = 2, ownerSlotId = 1, row = 2, col = 3, power = 3, fuseMs = 1_100L)

            val brain = factory().also { it.reset() }
            repeat(60) {
                val intent = brain.decideBattle(sim.observationView(0))
                sim.setIntent(0, intent)
                sim.step(33L)
            }
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "${brain.id} 应成功逃离危险水柱")
        }
    }

    @Test
    fun `Tactical rescues trapped ally promptly`() {
        val sim = BattleSimulation(width = 7, height = 7, config = SimConfig(trappedTimeoutMs = 5_000L))
        sim.reset(
            initialTiles = Array(7 * 7) { InitialCellTile.EMPTY },
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 1).first, spawnPosY = px(3, 1).second),
                SimSlotSpec(slotId = 1, teamId = 0, spawnPosX = px(3, 4).first, spawnPosY = px(3, 4).second),
                SimSlotSpec(slotId = 2, teamId = 1, spawnPosX = px(0, 6).first, spawnPosY = px(0, 6).second),
            ),
        )
        assertTrue(sim.trapActor(1))
        val brain = TacticalBotBrain().also { it.reset() }
        repeat(60) {
            if (!sim.slots[1].isTrapped) return@repeat
            sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
            sim.step(33L)
        }
        assertFalse(sim.slots[1].isTrapped, "TacticalBotBrain 应在安全前提下迅速营救受困队友")
    }

    @Test
    fun `Tactical avoids ground obstacles while pursuing target`() {
        val grid = Array(7 * 7) { InitialCellTile.EMPTY }.apply {
            // 造一条横走廊：第 2 行和第 4 行在 col=2,3 放墙，但在 (3,3) 放地雷，上方 (1,3) 留绕行通道
            this[2 * 7 + 3] = InitialCellTile(TileKind.WALL)
            this[4 * 7 + 3] = InitialCellTile(TileKind.WALL)
        }
        val sim = BattleSimulation(width = 7, height = 7)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 1).first, spawnPosY = px(3, 1).second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = px(3, 5).first, spawnPosY = px(3, 5).second),
            ),
        )
        sim.board.setObstacle(row = 3, col = 3, obstacleType = 1)
        val brain = TacticalBotBrain().also { it.reset() }
        repeat(45) {
            sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
            sim.step(33L)
        }
        assertEquals(1, sim.board.obstacleTypeAt(3, 3), "TacticalBotBrain 应主动绕开地面陷阱而非直接踩爆")
    }

    private fun runOscillationScan(maps: List<String>, seeds: IntRange, maxTicks: Int): Pair<Int, Int> {
        fun isOpposite(a: bnbemu.server.bot.BotMoveDirection, b: bnbemu.server.bot.BotMoveDirection): Boolean =
            (a == bnbemu.server.bot.BotMoveDirection.LEFT && b == bnbemu.server.bot.BotMoveDirection.RIGHT) ||
                (a == bnbemu.server.bot.BotMoveDirection.RIGHT && b == bnbemu.server.bot.BotMoveDirection.LEFT) ||
                (a == bnbemu.server.bot.BotMoveDirection.UP && b == bnbemu.server.bot.BotMoveDirection.DOWN) ||
                (a == bnbemu.server.bot.BotMoveDirection.DOWN && b == bnbemu.server.bot.BotMoveDirection.UP)

        var safeBoundaryEpisodes = 0
        var totalOscEpisodes = 0
        for (mapName in maps) {
            val tpl = MapCatalog.byName.getValue(mapName)
            val mapId = MapCatalog.refByName(mapName)?.mapId ?: 0
            for (seed in seeds) {
                val sim = BattleSimulation(
                    width = tpl.width,
                    height = tpl.height,
                    mapId = mapId,
                    config = SimConfig(matchTimeoutMs = 60_000L, gameOverDelayMs = 0L),
                )
                sim.resetFromMapTemplate(
                    template = tpl,
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0),
                        SimSlotSpec(slotId = 1, teamId = 1, bomberId = 0),
                    ),
                    randomSeed = seed,
                )
                val brains = arrayOf(TacticalBotBrain().also { it.reset() }, TacticalBotBrain().also { it.reset() })
                val dirs = Array(2) { ArrayList<bnbemu.server.bot.BotMoveDirection>(maxTicks) }
                val dangers = Array(2) { ArrayList<Int>(maxTicks) }
                for (tick in 0 until maxTicks) {
                    for (s in 0..1) {
                        val slot = sim.slots[s]
                        if (!slot.isAlive || slot.isTrapped) continue
                        val view = sim.observationView(s)
                        val intent = brains[s].decideBattle(view)
                        sim.setIntent(s, intent)
                        dirs[s].add(intent.move)
                        dangers[s].add(view.dangerAt(slot.gridRow, slot.gridCol))
                    }
                    sim.step(33L)
                    if (sim.isFinished) break
                }
                for (s in 0..1) {
                    val d = dirs[s]
                    var run = 0
                    var i = 1
                    while (i <= d.size) {
                        if (i < d.size && isOpposite(d[i - 1], d[i])) {
                            run++
                        } else {
                            if (run >= 4) {
                                totalOscEpisodes++
                                val slice = (i - run - 1 until i).map { dangers[s][it] }
                                if (slice.any { it < 0 }) safeBoundaryEpisodes++
                            }
                            run = 0
                        }
                        i++
                    }
                }
            }
        }
        return safeBoundaryEpisodes to totalOscEpisodes
    }

    @Test
    fun `Tactical avoids post-bomb safe-zone high-frequency direction oscillation`() {
        val (safeBoundaryEpisodes, totalOscEpisodes) = runOscillationScan(
            maps = listOf("Village10"),
            seeds = 1..2,
            maxTicks = 600,
        )
        assertEquals(0, safeBoundaryEpisodes, "TacticalBotBrain 进入安全格后不应在边界高频反向抽搐")
        assertTrue(totalOscEpisodes <= 1, "TacticalBotBrain 冒烟回归高频反向抽搐应极低: $totalOscEpisodes")
    }

    @Tag("slow")
    @Test
    fun `Tactical avoids post-bomb safe-zone oscillation across classic maps`() {
        val (safeBoundaryEpisodes, totalOscEpisodes) = runOscillationScan(
            maps = listOf("Village10", "Bula00", "Cemetery04"),
            seeds = 1..10,
            maxTicks = 900,
        )
        assertEquals(0, safeBoundaryEpisodes, "TacticalBotBrain 进入安全格后不应在边界高频反向抽搐")
        assertTrue(totalOscEpisodes <= 2, "TacticalBotBrain 高频反向抽搐总数应维持极低水平: $totalOscEpisodes")
    }

    @Test
    fun `Basic and Tactical break out of known deadlock spawns and 2HP StrongBox pockets`() {
        data class SpawnCase(val mapName: String, val row: Int, val col: Int, val enemyRow: Int, val enemyCol: Int)
        val cases = listOf(
            SpawnCase("Village10", 1, 13, 11, 1),
            SpawnCase("Village10", 11, 1, 1, 13),
            SpawnCase("Village10", 0, 0, 12, 14),
            SpawnCase("Camp04", 2, 1, 10, 13),
            SpawnCase("Cemetery01", 6, 4, 6, 10),
            SpawnCase("Bula20", 7, 13, 0, 6),
            SpawnCase("Camp13", 6, 9, 2, 2),
        )
        val brains: List<() -> BotBrain> = listOf({ BasicBotBrain() }, { TacticalBotBrain() })

        for (c in cases) {
            val tpl = MapCatalog.byName.getValue(c.mapName)
            for (factory in brains) {
                val sim = BattleSimulation(width = tpl.width, height = tpl.height, config = SimConfig(matchTimeoutMs = 30_000L))
                sim.reset(
                    initialTiles = tpl.initialTiles.toTypedArray(),
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(c.row, c.col).first, spawnPosY = px(c.row, c.col).second),
                        SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(c.enemyRow, c.enemyCol).first, spawnPosY = px(c.enemyRow, c.enemyCol).second),
                    ),
                )
                val brain = factory().also { it.reset() }
                var movedTicks = 0
                var bombsPlaced = 0
                var boxesBroken = 0
                val sink = object : bnbemu.server.sim.BattleEventSink {
                    override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
                        if (slotId == 0) bombsPlaced++
                    }
                    override fun onBoxDestroyed(row: Int, col: Int, revealedItemSeq: Int, revealedItemType: Int, ownerSlotId: Int) {
                        if (ownerSlotId == 0) boxesBroken++
                    }
                }
                repeat(450) { // ~15s
                    val intent = brain.decideBattle(sim.observationView(0))
                    if (intent.move != bnbemu.server.bot.BotMoveDirection.NONE) movedTicks++
                    sim.setIntent(0, intent)
                    sim.step(33L, sink)
                }
                assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "${brain.id} @ ${c.mapName}(${c.row},${c.col}) 不应自杀")
                assertTrue(movedTicks >= 40, "${brain.id} @ ${c.mapName}(${c.row},${c.col}) 应持续移动而非站桩 (movedTicks=$movedTicks)")
                assertTrue(bombsPlaced >= 2 && boxesBroken >= 2, "${brain.id} @ ${c.mapName}(${c.row},${c.col}) 应持续破箱开路 (bombs=$bombsPlaced, boxes=$boxesBroken)")
            }
        }

        // 2HP 多耐久箱封路验证：单泡仅扣血 1 点时也应持续放泡凿开
        for (factory in brains) {
            val grid = Array(7 * 7) { InitialCellTile(TileKind.WALL) }.apply {
                this[1 * 7 + 1] = InitialCellTile.EMPTY
                this[1 * 7 + 2] = InitialCellTile.EMPTY
                this[2 * 7 + 1] = InitialCellTile.EMPTY
                this[1 * 7 + 3] = InitialCellTile(TileKind.BOX, durability = 2)
                this[1 * 7 + 4] = InitialCellTile.EMPTY
                this[1 * 7 + 5] = InitialCellTile.EMPTY
            }
            val sim = BattleSimulation(width = 7, height = 7)
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(1, 5).first, spawnPosY = px(1, 5).second),
                ),
            )
            val brain = factory().also { it.reset() }
            repeat(300) {
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(33L)
            }
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "${brain.id} 凿开 2HP 箱不应自杀")
            assertTrue(sim.board.isWalkable(1, 3), "${brain.id} 应连续放泡凿开 2HP 封路箱")
        }
    }

    @Tag("slow")
    @Test
    fun `full standard 15x13 map spawn scan verifies deadlock elimination for Basic and Tactical`() {
        val standardMaps = MapCatalog.all.filter {
            it.width == 15 && it.height == 13 && it.monsterStage == null && it.spawns.size >= 2
        }
        data class SpawnTask(val tpl: bnbemu.data.MapTemplate, val spawnIdx: Int)
        val tasks = ArrayList<SpawnTask>(4_000)
        for (tpl in standardMaps) {
            for (si in tpl.spawns.indices) {
                val sp = tpl.spawns[si]
                val enemySp = tpl.spawns[(si + 1) % tpl.spawns.size]
                if (sp != enemySp) tasks += SpawnTask(tpl, si)
            }
        }

        // 精确检查出生点连通分量是否物理可玩（可直达敌人，或存在至少一个 1 威力炸箱且能逃出十字水柱的空地；
        // 排除纯靠推箱子出笼的 1~3 格 MOVABLE_BOX 锁闭位与全固墙无箱 Bonus 图）
        fun isPhysicallyPlayable(tpl: bnbemu.data.MapTemplate, sr: Int, sc: Int, er: Int, ec: Int): Boolean {
            val w = tpl.width
            val h = tpl.height
            val tiles = tpl.initialTiles
            val visited = BooleanArray(w * h)
            val q = IntArray(w * h)
            var head = 0
            var tail = 0
            val start = sr * w + sc
            visited[start] = true
            q[tail++] = start
            val dr = intArrayOf(0, -1, 0, 1)
            val dc = intArrayOf(-1, 0, 1, 0)
            while (head < tail) {
                val cur = q[head++]
                val r = cur / w
                val c = cur % w
                if (r == er && c == ec) return true
                for (d in 0 until 4) {
                    val nr = r + dr[d]
                    val nc = c + dc[d]
                    if (nr !in 0 until h || nc !in 0 until w) continue
                    val nIdx = nr * w + nc
                    if (!visited[nIdx] && tiles[nIdx].walkable) {
                        visited[nIdx] = true
                        q[tail++] = nIdx
                    }
                }
            }
            // 检查连通分量内是否存在任意格 u：相邻至少 1 个可炸箱，且存在某个可达格 v 不在 u 的 1 威力十字水柱内
            for (i in 0 until tail) {
                val u = q[i]
                val ur = u / w
                val uc = u % w
                var hitsBox = false
                for (d in 0 until 4) {
                    val nr = ur + dr[d]
                    val nc = uc + dc[d]
                    if (nr in 0 until h && nc in 0 until w && tiles[nr * w + nc].destructible) {
                        hitsBox = true
                        break
                    }
                }
                if (!hitsBox) continue
                for (j in 0 until tail) {
                    val v = q[j]
                    val vr = v / w
                    val vc = v % w
                    val inCross = (vr == ur && kotlin.math.abs(vc - uc) <= 1) ||
                        (vc == uc && kotlin.math.abs(vr - ur) <= 1)
                    if (!inCross) return true
                }
            }
            return false
        }

        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )

        for ((name, factory) in brains) {
            data class ScanOutcome(
                val playable: Boolean,
                val zeroMove: Boolean,
                val earlyStall: Boolean,
                val selfTrapped: Boolean,
                val label: String,
            )
            val outcomes = tasks.parallelStream().map { task ->
                val tpl = task.tpl
                val sp = tpl.spawns[task.spawnIdx]
                val enemySp = tpl.spawns[(task.spawnIdx + 1) % tpl.spawns.size]
                val playable = isPhysicallyPlayable(tpl, sp.row, sp.col, enemySp.row, enemySp.col)
                val sim = BattleSimulation(width = tpl.width, height = tpl.height, config = SimConfig(matchTimeoutMs = 30_000L))
                sim.reset(
                    initialTiles = tpl.initialTiles.toTypedArray(),
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = sp.toBomberPixel().first, spawnPosY = sp.toBomberPixel().second),
                        SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = enemySp.toBomberPixel().first, spawnPosY = enemySp.toBomberPixel().second),
                    ),
                )
                val brain = factory().also { it.reset() }
                var movedTicks = 0
                var bombs = 0
                var lastMoveTick = -1
                var trapped = false
                var trappedTick = -1
                val sink = object : bnbemu.server.sim.BattleEventSink {
                    override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
                        if (slotId == 0) bombs++
                    }
                }
                for (t in 0 until 240) {
                    val intent = brain.decideBattle(sim.observationView(0))
                    if (intent.move != bnbemu.server.bot.BotMoveDirection.NONE) {
                        movedTicks++
                        lastMoveTick = t
                    }
                    sim.setIntent(0, intent)
                    sim.step(33L, sink)
                    if (!sim.slots[0].isAlive || sim.slots[0].isTrapped) {
                        trapped = true
                        trappedTick = t
                        break
                    }
                }
                val distToEnemy = kotlin.math.abs(sim.slots[0].gridRow - enemySp.row) + kotlin.math.abs(sim.slots[0].gridCol - enemySp.col)
                val stall = movedTicks > 0 && bombs <= 1 && lastMoveTick < 120 && !trapped && distToEnemy > 2
                val lbl = when {
                    trapped -> "${tpl.name}(${sp.row},${sp.col})@t=$trappedTick"
                    movedTicks == 0 -> "${tpl.name}(${sp.row},${sp.col})"
                    stall -> "${tpl.name}(${sp.row},${sp.col})[b=$bombs,m=$movedTicks,last=$lastMoveTick]"
                    else -> ""
                }
                ScanOutcome(playable, movedTicks == 0, stall, trapped, lbl)
            }.toList()

            val total = outcomes.size
            val playableTotal = outcomes.count { it.playable }
            val zeroAll = outcomes.count { it.zeroMove }
            val zeroPlayable = outcomes.filter { it.playable && it.zeroMove }
            val stallPlayable = outcomes.filter { it.playable && it.earlyStall }
            val trappedAll = outcomes.filter { it.selfTrapped }

            println(
                "[SpawnScan $name] total=$total (playable=$playableTotal) | " +
                    "zeroMove=$zeroAll (playable=${zeroPlayable.size}) | " +
                    "earlyStall(playable)=${stallPlayable.size} | " +
                    "selfTrapped=${trappedAll.size} | " +
                    "zeroSamples=${zeroPlayable.take(10).map { it.label }} | " +
                    "stallSamples=${stallPlayable.take(10).map { it.label }} | " +
                    "trapSamples=${trappedAll.take(10).map { it.label }}"
            )
            assertEquals(0, trappedAll.size, "$name 在全量扫描中不应自杀: ${trappedAll.take(10).map { it.label }}")
            assertEquals(0, zeroPlayable.size, "$name 在所有物理可玩出生点上开局 0 移动应清零: ${zeroPlayable.take(10).map { it.label }}")
            assertEquals(0, stallPlayable.size, "$name 在所有物理可玩出生点上早期停摆应清零: ${stallPlayable.take(10).map { it.label }}")
        }
    }

    @Test
    fun `headless smoke benchmark verifies Basic and Tactical vs Dummy on Village10`() {
        val maps = listOf("Village10")
        val cfg = SimConfig(matchTimeoutMs = 45_000L, gameOverDelayMs = 0L)

        val basicVsDummy = runSymmetric1v1(
            "Basic", { BasicBotBrain() }, "Dummy", { DummyBotBrain() }, maps, pairsPerMap = 1, cfg = cfg, maxTicks = 1_200,
        )
        assertEquals(2, basicVsDummy.total)
        assertTrue(basicVsDummy.aWins >= basicVsDummy.bWins, "Basic 冒烟局不应劣于 Dummy: ${basicVsDummy.format()}")

        val tacVsDummy = runSymmetric1v1(
            "Tactical", { TacticalBotBrain() }, "Dummy", { DummyBotBrain() }, maps, pairsPerMap = 1, cfg = cfg, maxTicks = 1_200,
        )
        assertEquals(2, tacVsDummy.total)
        assertTrue(tacVsDummy.aWins >= tacVsDummy.bWins, "Tactical 冒烟局不应劣于 Dummy: ${tacVsDummy.format()}")
    }

    @Tag("slow")
    @Test
    fun `headless symmetric benchmark compares Dummy, Basic and Tactical across classic maps`() {
        val maps = listOf("Village10", "Bula00", "Cemetery04")
        val cfg = SimConfig(matchTimeoutMs = 90_000L, gameOverDelayMs = 0L)

        // 1) Basic vs Dummy (3 maps × 8 symmetric games = 24 games)
        val basicVsDummy = runSymmetric1v1("Basic", { BasicBotBrain() }, "Dummy", { DummyBotBrain() }, maps, pairsPerMap = 4, cfg = cfg)
        println(basicVsDummy.format())
        assertTrue(basicVsDummy.aWins > basicVsDummy.bWins, "Basic 应对 Dummy 取得明显优势: ${basicVsDummy.format()}")

        // 2) Tactical vs Dummy (3 maps × 8 symmetric games = 24 games)
        val tacVsDummy = runSymmetric1v1("Tactical", { TacticalBotBrain() }, "Dummy", { DummyBotBrain() }, maps, pairsPerMap = 4, cfg = cfg)
        println(tacVsDummy.format())
        assertTrue(tacVsDummy.aWins > tacVsDummy.bWins, "Tactical 应对 Dummy 取得明显优势: ${tacVsDummy.format()}")

        // 3) Tactical vs Basic 1v1 (3 maps × 20 symmetric games = 60 games)
        val tacVsBasic1v1 = runSymmetric1v1("Tactical", { TacticalBotBrain() }, "Basic", { BasicBotBrain() }, maps, pairsPerMap = 10, cfg = cfg)
        println(tacVsBasic1v1.format())

        // 4) Tactical vs Basic 2v2 (3 maps × 12 symmetric games = 36 games)
        val tacVsBasic2v2 = runSymmetric2v2("Tactical", { TacticalBotBrain() }, "Basic", { BasicBotBrain() }, maps, pairsPerMap = 6, cfg = cfg)
        println(tacVsBasic2v2.format())

        assertTrue(
            tacVsBasic1v1.aWins + tacVsBasic2v2.aWins >= tacVsBasic1v1.bWins + tacVsBasic2v2.bWins,
            "Tactical 在 1v1+2v2 综合对抗中应不弱于 Basic: 1v1=${tacVsBasic1v1.format()} | 2v2=${tacVsBasic2v2.format()}",
        )
    }

    private data class MatchupReport(
        val label: String,
        val total: Int,
        val aWins: Int,
        val bWins: Int,
        val draws: Int,
        val aKills: Int,
        val bKills: Int,
        val aBoxes: Int,
        val bBoxes: Int,
        val aItems: Int,
        val bItems: Int,
        val wallTimeMs: Long,
        val ticksPerSec: Double,
    ) {
        fun format(): String {
            val decided = (aWins + bWins).coerceAtLeast(1)
            val aRate = aWins * 100.0 / total.coerceAtLeast(1)
            val aDecidedRate = aWins * 100.0 / decided
            return "[$label] total=$total | A=$aWins B=$bWins Draw=$draws " +
                "(A win=${"%.1f".format(aRate)}%, non-draw=${"%.1f".format(aDecidedRate)}%) | " +
                "kills(A=$aKills,B=$bKills) boxes(A=$aBoxes,B=$bBoxes) items(A=$aItems,B=$bItems) | " +
                "${wallTimeMs}ms (${"%.0f".format(ticksPerSec)} ticks/s)"
        }
    }

    private fun runSymmetric1v1(
        nameA: String,
        factoryA: () -> BotBrain,
        nameB: String,
        factoryB: () -> BotBrain,
        maps: List<String>,
        pairsPerMap: Int,
        cfg: SimConfig,
        maxTicks: Int = 2_800,
    ): MatchupReport {
        val specs = ArrayList<HeadlessMatchSpec>(maps.size * pairsPerMap * 2)
        val aTeamByIdx = IntArray(maps.size * pairsPerMap * 2)
        var idx = 0
        for (mapName in maps) {
            val ref = MapCatalog.refByName(mapName)
            val tpl = MapCatalog.byName.getValue(mapName)
            for (p in 0 until pairsPerMap) {
                val seed = 1000 + p * 37
                // 正向: slot 0 = A (team 0), slot 1 = B (team 1)
                specs += HeadlessMatchSpec(
                    template = tpl,
                    mapId = ref?.mapId ?: 0,
                    slots = listOf(
                        HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = factoryA),
                        HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = factoryB),
                    ),
                    seed = seed,
                    config = cfg,
                    maxTicks = maxTicks,
                )
                aTeamByIdx[idx++] = 0
                // 反向换边: slot 0 = B (team 0), slot 1 = A (team 1)
                specs += HeadlessMatchSpec(
                    template = tpl,
                    mapId = ref?.mapId ?: 0,
                    slots = listOf(
                        HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = factoryB),
                        HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = factoryA),
                    ),
                    seed = seed,
                    config = cfg,
                    maxTicks = maxTicks,
                )
                aTeamByIdx[idx++] = 1
            }
        }
        return summarize("$nameA vs $nameB (1v1)", specs, aTeamByIdx)
    }

    private fun runSymmetric2v2(
        nameA: String,
        factoryA: () -> BotBrain,
        nameB: String,
        factoryB: () -> BotBrain,
        maps: List<String>,
        pairsPerMap: Int,
        cfg: SimConfig,
    ): MatchupReport {
        val specs = ArrayList<HeadlessMatchSpec>(maps.size * pairsPerMap * 2)
        val aTeamByIdx = IntArray(maps.size * pairsPerMap * 2)
        var idx = 0
        for (mapName in maps) {
            val ref = MapCatalog.refByName(mapName)
            val tpl = MapCatalog.byName.getValue(mapName)
            for (p in 0 until pairsPerMap) {
                val seed = 5000 + p * 41
                specs += HeadlessMatchSpec(
                    template = tpl,
                    mapId = ref?.mapId ?: 0,
                    slots = listOf(
                        HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = factoryA),
                        HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = factoryB),
                        HeadlessSlotConfig(slotId = 2, teamId = 0, brainFactory = factoryA),
                        HeadlessSlotConfig(slotId = 3, teamId = 1, brainFactory = factoryB),
                    ),
                    seed = seed,
                    config = cfg,
                    maxTicks = 2_800,
                )
                aTeamByIdx[idx++] = 0
                specs += HeadlessMatchSpec(
                    template = tpl,
                    mapId = ref?.mapId ?: 0,
                    slots = listOf(
                        HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = factoryB),
                        HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = factoryA),
                        HeadlessSlotConfig(slotId = 2, teamId = 0, brainFactory = factoryB),
                        HeadlessSlotConfig(slotId = 3, teamId = 1, brainFactory = factoryA),
                    ),
                    seed = seed,
                    config = cfg,
                    maxTicks = 2_800,
                )
                aTeamByIdx[idx++] = 1
            }
        }
        return summarize("$nameA vs $nameB (2v2)", specs, aTeamByIdx)
    }

    private fun summarize(label: String, specs: List<HeadlessMatchSpec>, aTeamByIdx: IntArray): MatchupReport {
        val batch = HeadlessMatchRunner.runBatch(specs)
        var aWins = 0
        var bWins = 0
        var draws = 0
        var aKills = 0
        var bKills = 0
        var aBoxes = 0
        var bBoxes = 0
        var aItems = 0
        var bItems = 0

        for (i in batch.results.indices) {
            val res = batch.results[i]
            val aTeam = aTeamByIdx[i]
            when (val out = res.outcome) {
                is SimMatchOutcome.TeamWin -> if (out.teamId == aTeam) aWins++ else bWins++
                SimMatchOutcome.Draw -> draws++
            }
            for (m in res.slotMetrics.values) {
                if (m.teamId == aTeam) {
                    aKills += m.kills
                    aBoxes += m.boxesDestroyed
                    aItems += m.itemsPicked
                } else {
                    bKills += m.kills
                    bBoxes += m.boxesDestroyed
                    bItems += m.itemsPicked
                }
            }
        }
        return MatchupReport(
            label = label,
            total = batch.totalMatches,
            aWins = aWins,
            bWins = bWins,
            draws = draws,
            aKills = aKills,
            bKills = bKills,
            aBoxes = aBoxes,
            bBoxes = bBoxes,
            aItems = aItems,
            bItems = bItems,
            wallTimeMs = batch.wallTimeMs,
            ticksPerSec = batch.ticksPerSec,
        )
    }

    @Test
    fun `BotPixelGoal tracks target rectangle, ticks to reach, and discrete 1D landing parity`() {
        val goal = BotPixelGoal()
        goal.setTouchTarget(targetX = 135, targetY = 159, rows = 7, cols = 7, radiusPx = 32, marginPx = 2)
        assertTrue(goal.active)
        assertEquals(105, goal.minX)
        assertEquals(165, goal.maxX)
        assertFalse(goal.contains(100, 159))
        assertTrue(goal.contains(105, 159))
        assertEquals(5, goal.distancePxTo(100, 159))
        assertEquals(1, goal.minTicksToReach(100, 159, speedLevel = 5))
        assertEquals(2, goal.minTicksToReach(100, 159, speedLevel = 4))

        assertFalse(BotPixelGoal.canLandInside1D(startPos = 0, minBound = 3, maxBound = 5, stepPx = 6))
        assertTrue(BotPixelGoal.canLandInside1D(startPos = 0, minBound = 3, maxBound = 6, stepPx = 6))
        assertTrue(BotPixelGoal.canLandInside1D(startPos = 0, minBound = 3, maxBound = 5, stepPx = 6, maxClamp = 4))
    }

    @Test
    fun `Basic and Tactical rescue ally and finish enemy across same-cell sub-pixel boundary offset`() {
        val brains: List<() -> BotBrain> = listOf({ BasicBotBrain() }, { TacticalBotBrain() })
        val offsets = listOf(
            // (actorPos, targetPos, label) — 两者同属 (3,3) 格，但单轴差 35px > TOUCH_RADIUS_PX(32)
            (100 to 159) to (135 to 159),
            (135 to 159) to (100 to 159),
            (120 to 139) to (120 to 174),
        )
        for (factory in brains) {
            for ((actorPos, targetPos) in offsets) {
                // 救队友
                val rescueSim = BattleSimulation(
                    width = 7,
                    height = 7,
                    config = SimConfig(trappedTimeoutMs = 5_000L, gameOverDelayMs = 0L),
                )
                rescueSim.reset(
                    initialTiles = Array(7 * 7) { InitialCellTile.EMPTY },
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = actorPos.first, spawnPosY = actorPos.second),
                        SimSlotSpec(slotId = 1, teamId = 0, isSimulated = false, spawnPosX = targetPos.first, spawnPosY = targetPos.second),
                        SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = px(6, 6).first, spawnPosY = px(6, 6).second),
                    ),
                )
                rescueSim.trapActor(1)
                val rescueBrain = factory().also { it.reset() }
                // 进泡默认带 840ms (28 帧) 碰触保护锁，给足 32 帧 (960ms) 验证贴近后在解锁时立刻救起
                repeat(32) {
                    if (rescueSim.slots[1].isTrapped) {
                        rescueSim.setIntent(0, rescueBrain.decideBattle(rescueSim.observationView(0)))
                        rescueSim.step(30L)
                    }
                }
                assertFalse(
                    rescueSim.slots[1].isTrapped,
                    "${rescueBrain.id} 应在同格亚格偏移 ($actorPos -> $targetPos) 下迅速救起队友",
                )

                // 补刀敌人
                val finishSim = BattleSimulation(
                    width = 7,
                    height = 7,
                    config = SimConfig(trappedTimeoutMs = 5_000L, gameOverDelayMs = 0L),
                )
                finishSim.reset(
                    initialTiles = Array(7 * 7) { InitialCellTile.EMPTY },
                    slotSpecs = listOf(
                        SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = actorPos.first, spawnPosY = actorPos.second),
                        SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = targetPos.first, spawnPosY = targetPos.second),
                    ),
                )
                finishSim.trapActor(1)
                val finishBrain = factory().also { it.reset() }
                repeat(32) {
                    if (finishSim.slots[1].isAlive) {
                        finishSim.setIntent(0, finishBrain.decideBattle(finishSim.observationView(0)))
                        finishSim.step(30L)
                    }
                }
                assertFalse(
                    finishSim.slots[1].isAlive,
                    "${finishBrain.id} 应在同格亚格偏移 ($actorPos -> $targetPos) 下迅速补刀受困敌人",
                )
            }
        }
    }

    @Test
    fun `Basic and Tactical pull feet up out of fake-safe band above imminent blast`() {
        val brains: List<() -> BotBrain> = listOf({ BasicBotBrain() }, { TacticalBotBrain() })
        for (factory in brains) {
            val sim = BattleSimulation(
                width = 7,
                height = 7,
                config = SimConfig(flameWindowMs = 500L, gameOverDelayMs = 0L),
            )
            // slot 0 在 (120, 54)：gridRow=0 安全格，但脚底 32×15 框探入 (1,3) 达 14px（448 px² >= 320）
            sim.reset(
                initialTiles = Array(7 * 7) { InitialCellTile.EMPTY }.apply {
                    // 挡住左右两格与更下方，强制只验证安全格 (0,3) 内的垂直脚底回拉
                    this[0 * 7 + 2] = InitialCellTile(TileKind.WALL)
                    this[0 * 7 + 4] = InitialCellTile(TileKind.WALL)
                    this[2 * 7 + 3] = InitialCellTile(TileKind.WALL)
                    this[1 * 7 + 4] = InitialCellTile(TileKind.WALL)
                },
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 120, spawnPosY = 54),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(6, 6).first, spawnPosY = px(6, 6).second),
                ),
            )
            // 泡放在 (1,2) 威力 1：水柱覆盖 (1,3)，不覆盖 (0,3)，确保 (0,3) 是格级安全格
            sim.registerBomb(bombId = 1, ownerSlotId = 1, row = 1, col = 2, power = 1, fuseMs = 600L)
            val brain = factory().also { it.reset() }
            repeat(30) { // 900ms，正处于下方 (1,3) 的火焰燃烧窗 [600, 1100] 内
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L)
            }
            assertTrue(sim.board.isCellOnFlame(1, 3, sim.nowMs), "检查时刻 (1,3) 应仍在燃烧")
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "${brain.id} 应将脚底拉回安全带避免被下方水柱炸中")
            assertTrue(sim.slots[0].posY <= 49, "${brain.id} 拉回后 posY 应 <= 49，实际=${sim.slots[0].posY}")
        }
    }
}
