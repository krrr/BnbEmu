package bnbemu.utils.headless

import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.MapTemplate
import bnbemu.server.MapItemGenerator
import bnbemu.server.PrecomputedMapItems
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimMetricsSink
import bnbemu.server.sim.SimSlotSpec
import bnbemu.server.sim.SlotMatchMetrics
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max

/** 无头仿真中单个参战槽位的配置。 */
data class HeadlessSlotConfig(
    val slotId: Int,
    val teamId: Int,
    val brainFactory: () -> BotBrain = { BotBrainRegistry.create() },
    val bomberId: Int = 0,
    val spawnPosX: Int = -1,
    val spawnPosY: Int = -1,
)

/** 单局无头仿真规格（完全脱离 Netty / Room / OpcodeManager）。 */
data class HeadlessMatchSpec(
    val template: MapTemplate?,
    val mapId: Int = 0,
    val slots: List<HeadlessSlotConfig>,
    val seed: Int = 0,
    val config: SimConfig = SimConfig(),
    val tickStepMs: Long = SimConfig.DEFAULT_TICK_MS,
    /** 每隔多少仿真帧调用一次 Brain 决策（1 = 每 33ms 决策；3 ≈ 每 100ms 决策，可进一步提速）。 */
    val decisionIntervalTicks: Int = 1,
    val maxTicks: Int = 6_000,
    val channelGrade: Int = 0,
    val isPracticeMode: Boolean = false,
) {
    companion object {
        fun forMapName(
            mapName: String,
            slots: List<HeadlessSlotConfig>,
            seed: Int = 0,
            config: SimConfig = SimConfig(),
            tickStepMs: Long = SimConfig.DEFAULT_TICK_MS,
            decisionIntervalTicks: Int = 1,
            maxTicks: Int = 6_000,
        ): HeadlessMatchSpec {
            val ref = MapCatalog.refByName(mapName)
            val tpl = MapCatalog.byName[mapName]
                ?: throw IllegalArgumentException("Unknown map template '$mapName'")
            return HeadlessMatchSpec(
                template = tpl,
                mapId = ref?.mapId ?: 0,
                slots = slots,
                seed = seed,
                config = config,
                tickStepMs = tickStepMs,
                decisionIntervalTicks = decisionIntervalTicks,
                maxTicks = maxTicks,
            )
        }
    }
}

/** 单局无头仿真结果（含终局胜负与逐槽进化适应度统计）。 */
data class HeadlessMatchResult(
    val seed: Int,
    val mapId: Int,
    val outcome: SimMatchOutcome,
    val ticks: Int,
    val elapsedMs: Long,
    val slotMetrics: Map<Int, SlotMatchMetrics>,
)

/** 批量并行无头评测汇总。 */
data class BatchEvalSummary(
    val totalMatches: Int,
    val teamWins: Map<Int, Int>,
    val draws: Int,
    val totalTicks: Long,
    val wallTimeMs: Long,
    val results: List<HeadlessMatchResult>,
) {
    val matchesPerSec: Double
        get() = if (wallTimeMs <= 0L) totalMatches.toDouble() else totalMatches * 1000.0 / wallTimeMs

    val ticksPerSec: Double
        get() = if (wallTimeMs <= 0L) totalTicks.toDouble() else totalTicks * 1000.0 / wallTimeMs
}

/**
 * 高速无头对局运行器（专为 Bot 进化评测、参数调优与锦标赛设计）：
 * - 纯同步紧循环，零 Netty / 零锁 / 零日志 I/O；
 * - 复用每线程独立的 [BattleSimulation] 与 [SimMetricsSink]，极大降低 GC；
 * - 支持多核并行批量跑数千局，结果严格按输入顺序确定性返回。
 */
object HeadlessMatchRunner {

    fun runMatch(
        spec: HeadlessMatchSpec,
        collectMetrics: Boolean = true,
        reusableSim: BattleSimulation? = null,
        reusableMetrics: SimMetricsSink? = null,
    ): HeadlessMatchResult {
        val tpl = spec.template
        val width = tpl?.width ?: SimConfig.DEFAULT_BOARD_COLS
        val height = tpl?.height ?: SimConfig.DEFAULT_BOARD_ROWS

        val sim = if (reusableSim != null && reusableSim.width == width && reusableSim.height == height) {
            reusableSim
        } else {
            BattleSimulation(width = width, height = height, mapId = spec.mapId, config = spec.config)
        }

        val tiles = tpl?.copyInitialTileGrid() ?: Array(width * height) { InitialCellTile.EMPTY }
        val precomputed = tpl?.let {
            MapItemGenerator.generate(
                template = it,
                randomSeed = spec.seed,
                channelGrade = spec.channelGrade,
                isPracticeMode = spec.isPracticeMode,
                activePlayerCount = spec.slots.size.coerceAtLeast(1),
            )
        } ?: PrecomputedMapItems.EMPTY

        val slotSpecs = ArrayList<SimSlotSpec>(spec.slots.size)
        val brainSlots = IntArray(spec.slots.size)
        val brains = arrayOfNulls<BotBrain>(spec.slots.size)

        for (i in spec.slots.indices) {
            val sc = spec.slots[i]
            val (px, py) = if (sc.spawnPosX >= 0 && sc.spawnPosY >= 0) {
                sc.spawnPosX to sc.spawnPosY
            } else {
                tpl?.spawnCell(i)?.toBomberPixel() ?: SimConfig.defaultSpawnPixel(sc.slotId)
            }
            slotSpecs += SimSlotSpec(
                slotId = sc.slotId,
                teamId = sc.teamId,
                bomberId = sc.bomberId,
                isSimulated = true,
                spawnPosX = px,
                spawnPosY = py,
            )
            brainSlots[i] = sc.slotId
            brains[i] = sc.brainFactory().also { it.reset() }
        }

        sim.reset(
            initialTiles = tiles,
            precomputedItems = precomputed,
            slotSpecs = slotSpecs,
            mapId = spec.mapId,
            config = spec.config,
            startNowMs = 0L,
        )

        val metrics = if (collectMetrics) (reusableMetrics ?: SimMetricsSink()).also { it.reset() } else null
        val decisionInterval = spec.decisionIntervalTicks.coerceAtLeast(1)
        val dtMs = spec.tickStepMs.coerceIn(1L, 200L)
        val maxTicks = spec.maxTicks.coerceAtLeast(1)

        var ticks = 0
        while (!sim.isFinished && ticks < maxTicks) {
            if (ticks % decisionInterval == 0) {
                for (i in brainSlots.indices) {
                    val slotId = brainSlots[i]
                    val slot = sim.slots[slotId]
                    if (!slot.isAlive || slot.isTrapped) continue
                    val view = sim.observationView(slotId)
                    val intent = brains[i]!!.decideBattle(view)
                    sim.setIntent(slotId, intent)
                }
            }
            metrics?.currentElapsedMs = sim.elapsedMs + dtMs
            sim.step(dtMs, metrics)
            ticks++
        }

        val finalOutcome = sim.outcome ?: sim.pendingOutcome ?: SimMatchOutcome.Draw
        val metricsMap = if (metrics != null) {
            val map = LinkedHashMap<Int, SlotMatchMetrics>(spec.slots.size)
            for (sc in spec.slots) {
                map[sc.slotId] = metrics.snapshotSlot(sim.slots[sc.slotId], sim.elapsedMs)
            }
            map
        } else {
            emptyMap()
        }

        return HeadlessMatchResult(
            seed = spec.seed,
            mapId = spec.mapId,
            outcome = finalOutcome,
            ticks = ticks,
            elapsedMs = sim.elapsedMs,
            slotMetrics = metricsMap,
        )
    }

    /**
     * 多核并行运行批量无头对局（每线程独享复用 [BattleSimulation] 与 [SimMetricsSink]，零锁竞争）。
     */
    fun runBatch(
        specs: List<HeadlessMatchSpec>,
        parallelism: Int = Runtime.getRuntime().availableProcessors(),
        collectMetrics: Boolean = true,
    ): BatchEvalSummary {
        if (specs.isEmpty()) {
            return BatchEvalSummary(
                totalMatches = 0,
                teamWins = emptyMap(),
                draws = 0,
                totalTicks = 0L,
                wallTimeMs = 0L,
                results = emptyList(),
            )
        }

        val startNs = System.nanoTime()
        val threads = parallelism.coerceIn(1, specs.size)
        val resultsArray = arrayOfNulls<HeadlessMatchResult>(specs.size)

        if (threads == 1) {
            var localSim: BattleSimulation? = null
            val localMetrics = if (collectMetrics) SimMetricsSink() else null
            for (i in specs.indices) {
                val spec = specs[i]
                val w = spec.template?.width ?: SimConfig.DEFAULT_BOARD_COLS
                val h = spec.template?.height ?: SimConfig.DEFAULT_BOARD_ROWS
                if (localSim == null || localSim.width != w || localSim.height != h) {
                    localSim = BattleSimulation(width = w, height = h, mapId = spec.mapId, config = spec.config)
                }
                resultsArray[i] = runMatch(spec, collectMetrics, localSim, localMetrics)
            }
        } else {
            val pool = Executors.newFixedThreadPool(threads) { r ->
                Thread(r, "bnb-headless-eval").apply { isDaemon = true }
            }
            try {
                val chunkSize = max(1, (specs.size + threads - 1) / threads)
                val tasks = ArrayList<Callable<Unit>>(threads)
                var start = 0
                while (start < specs.size) {
                    val from = start
                    val to = (start + chunkSize).coerceAtMost(specs.size)
                    start = to
                    tasks += Callable {
                        var localSim: BattleSimulation? = null
                        val localMetrics = if (collectMetrics) SimMetricsSink() else null
                        for (i in from until to) {
                            val spec = specs[i]
                            val w = spec.template?.width ?: SimConfig.DEFAULT_BOARD_COLS
                            val h = spec.template?.height ?: SimConfig.DEFAULT_BOARD_ROWS
                            if (localSim == null || localSim.width != w || localSim.height != h) {
                                localSim = BattleSimulation(width = w, height = h, mapId = spec.mapId, config = spec.config)
                            }
                            resultsArray[i] = runMatch(spec, collectMetrics, localSim, localMetrics)
                        }
                    }
                }
                pool.invokeAll(tasks).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }

        val wallTimeMs = (System.nanoTime() - startNs) / 1_000_000L
        val results = resultsArray.map { it!! }
        val teamWins = LinkedHashMap<Int, Int>()
        var draws = 0
        var totalTicks = 0L
        for (r in results) {
            totalTicks += r.ticks
            when (val o = r.outcome) {
                is SimMatchOutcome.TeamWin -> teamWins[o.teamId] = (teamWins[o.teamId] ?: 0) + 1
                SimMatchOutcome.Draw -> draws++
            }
        }

        return BatchEvalSummary(
            totalMatches = results.size,
            teamWins = teamWins,
            draws = draws,
            totalTicks = totalTicks,
            wallTimeMs = wallTimeMs,
            results = results,
        )
    }
}
