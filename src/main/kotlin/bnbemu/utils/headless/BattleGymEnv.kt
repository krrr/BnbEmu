package bnbemu.utils.headless

import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.MapTemplate
import bnbemu.data.TileKind
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.MapItemGenerator
import bnbemu.server.PrecomputedMapItems
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.DummyBotBrain
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimMetricsSink
import bnbemu.server.sim.SimSlotSpec
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * 离散动作编解码器（`ACTION_SPACE_SIZE = 10` = 5 移动方向 × {不放泡, 放泡}）。
 */
object BattleActionSpace {
    const val ACTION_SPACE_SIZE = 10
    private val DIRS = BotMoveDirection.entries.toTypedArray()

    fun decodeMove(action: Int): BotMoveDirection {
        val a = action.coerceIn(0, ACTION_SPACE_SIZE - 1)
        return DIRS[a % 5]
    }

    fun decodePlaceBomb(action: Int): Boolean {
        val a = action.coerceIn(0, ACTION_SPACE_SIZE - 1)
        return a >= 5
    }

    fun encode(move: BotMoveDirection, placeBomb: Boolean): Int =
        move.ordinal + if (placeBomb) 5 else 0
}

/** 强化学习每步奖励塑造权重（支持稀疏终局奖励或稠密过程奖励）。 */
data class RewardWeights(
    val winReward: Float = 1.0f,
    val loseReward: Float = -1.0f,
    val drawReward: Float = 0.0f,
    val killReward: Float = 0.5f,
    val deathPenalty: Float = -0.5f,
    val trapInflictedReward: Float = 0.2f,
    val trapSufferedPenalty: Float = -0.2f,
    val rescueReward: Float = 0.15f,
    val boxDestroyedReward: Float = 0.02f,
    val itemPickedReward: Float = 0.05f,
    val stepPenalty: Float = -0.0005f,
)

/**
 * 零堆分配 RL 特征编码器：直接向调用方预分配的 `FloatArray` 写入空间网格张量与标量状态向量。
 *
 * - 空间张量布局：`CHW`（`[SPATIAL_CHANNELS, boardRows, boardCols]`）：
 *   `0=WALL, 1=BOX, 2=MOVABLE_BOX, 3=PASSABLE_HIDE, 4=BOMB, 5=DANGER_URGENCY, 6=ACTIVE_FLAME, 7=ITEM, 8=SELF, 9=ALLY, 10=ENEMY, 11=TRAPPED`
 * - 标量向量布局（长度 [SCALAR_DIM] = 12）：
 *   `[posXNorm, posYNorm, bombCapNorm, activeBombsNorm, freeBombsNorm, powerNorm, speedNorm, isAlive, isTrapped, elapsedNorm, aliveAlliesNorm, aliveEnemiesNorm]`
 */
object BattleFeatureEncoder {
    const val SPATIAL_CHANNELS = 12
    const val SCALAR_DIM = 12

    fun spatialSize(rows: Int, cols: Int): Int = SPATIAL_CHANNELS * rows * cols

    fun encodeSpatial(
        view: BattleObservationView,
        out: FloatArray,
        offset: Int = 0,
        bombFuseMs: Float = 2_800f,
    ) {
        val rows = view.boardRows
        val cols = view.boardCols
        val plane = rows * cols
        val total = SPATIAL_CHANNELS * plane
        out.fill(0f, offset, offset + total)

        val selfSlot = view.selfSlotId
        val selfTeam = view.selfTeamId
        val invFuse = 1f / bombFuseMs.coerceAtLeast(1f)

        for (r in 0 until rows) {
            val rowOff = r * cols
            for (c in 0 until cols) {
                val cell = rowOff + c
                when (view.tileKindAt(r, c)) {
                    TileKind.WALL -> out[offset + 0 * plane + cell] = 1f
                    TileKind.BOX -> out[offset + 1 * plane + cell] = 1f
                    TileKind.MOVABLE_BOX -> out[offset + 2 * plane + cell] = 1f
                    TileKind.PASSABLE_HIDE -> out[offset + 3 * plane + cell] = 1f
                    TileKind.EMPTY -> Unit
                }
                if (view.hasBombAt(r, c)) {
                    out[offset + 4 * plane + cell] = 1f
                }
                val danger = view.dangerAt(r, c)
                if (danger == 0) {
                    out[offset + 5 * plane + cell] = 1f
                    out[offset + 6 * plane + cell] = 1f
                } else if (danger > 0) {
                    out[offset + 5 * plane + cell] = (1f - danger * invFuse).coerceIn(0.05f, 1f)
                }
                if (view.hasItemAt(r, c)) {
                    out[offset + 7 * plane + cell] = 1f
                }
            }
        }

        for (s in 0 until MAX_SESSION_SLOTS) {
            if (!view.slotHasSeat(s) || !view.slotIsAlive(s)) continue
            val r = view.slotGridRow(s)
            val c = view.slotGridCol(s)
            if (!view.inBounds(r, c)) continue
            val cell = r * cols + c
            when {
                s == selfSlot -> out[offset + 8 * plane + cell] = 1f
                view.slotTeamId(s) == selfTeam -> out[offset + 9 * plane + cell] = 1f
                else -> out[offset + 10 * plane + cell] = 1f
            }
            if (view.slotIsTrapped(s)) {
                out[offset + 11 * plane + cell] = 1f
            }
        }
    }

    fun encodeScalars(
        view: BattleObservationView,
        out: FloatArray,
        offset: Int = 0,
        matchTimeoutMs: Float = 180_000f,
    ) {
        val maxX = (view.boardCols * SimConfig.CELL_PX).toFloat().coerceAtLeast(1f)
        val maxY = (view.boardRows * SimConfig.CELL_PX).toFloat().coerceAtLeast(1f)
        val selfTeam = view.selfTeamId
        var aliveAllies = 0
        var aliveEnemies = 0
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (!view.slotHasSeat(s) || !view.slotIsAlive(s)) continue
            if (view.slotTeamId(s) == selfTeam) aliveAllies++ else aliveEnemies++
        }
        val cap = view.selfBombCapacity
        val active = view.selfActiveBombs
        out[offset + 0] = view.selfPosX / maxX
        out[offset + 1] = view.selfPosY / maxY
        out[offset + 2] = cap / 10f
        out[offset + 3] = active / 10f
        out[offset + 4] = (cap - active).coerceAtLeast(0) / 10f
        out[offset + 5] = view.selfBombPower / 10f
        out[offset + 6] = view.selfSpeedPxPerSec / 240f
        out[offset + 7] = if (view.selfIsAlive) 1f else 0f
        out[offset + 8] = if (view.selfIsTrapped) 1f else 0f
        out[offset + 9] = (view.elapsedMs / matchTimeoutMs.coerceAtLeast(1f)).coerceIn(0f, 1f)
        out[offset + 10] = aliveAllies / 4f
        out[offset + 11] = aliveEnemies / 4f
    }
}

/** 单个 RL 环境步进返回值（复用内部 `rewards` 数组，高频采样低分配）。 */
data class GymStepResult(
    val done: Boolean,
    val truncated: Boolean,
    val outcome: SimMatchOutcome?,
    val ticks: Int,
    val elapsedMs: Long,
    val rewards: FloatArray,
)

/**
 * 强化学习 Gym 风格多智能体 / 单智能体无头训练环境：
 * - 支持全员外部策略自博弈（multi-agent self-play），也支持部分槽位外部控制 + 其余槽位内置 [BotBrain] 对手；
 * - 支持 `frameSkip`（动作重复帧数）与确定性 `reset(seed)`；
 * - 复用底层 [BattleSimulation] 与 [SimMetricsSink]，零 Netty、零锁、零日志。
 */
class BattleGymEnv(
    private val template: MapTemplate?,
    val mapId: Int = 0,
    val slotSpecs: List<SimSlotSpec>,
    /** 由外部 RL Agent 控制动作的槽位列表（与 `step(actions)` 下标一一对应）。 */
    val controlledSlots: IntArray,
    /** 非外部控制槽位的内置脚本大脑工厂（例如单 Agent 对抗内置进化 Bot）。 */
    private val scriptedBrainFactories: Map<Int, () -> BotBrain> = emptyMap(),
    val config: SimConfig = SimConfig(),
    val rewardWeights: RewardWeights = RewardWeights(),
    val tickStepMs: Long = SimConfig.DEFAULT_TICK_MS,
    val maxTicks: Int = 6_000,
    private val channelGrade: Int = 0,
    private val isPracticeMode: Boolean = false,
) {
    val width: Int = template?.width ?: SimConfig.DEFAULT_BOARD_COLS
    val height: Int = template?.height ?: SimConfig.DEFAULT_BOARD_ROWS
    val numAgents: Int get() = controlledSlots.size

    val sim: BattleSimulation = BattleSimulation(width = width, height = height, mapId = mapId, config = config)
    val metrics: SimMetricsSink = SimMetricsSink()

    private val resolvedSpecs: List<SimSlotSpec> = slotSpecs.mapIndexed { idx, spec ->
        if (spec.spawnPosX >= 0 && spec.spawnPosY >= 0) {
            spec
        } else {
            val (px, py) = template?.spawnCell(idx)?.toBomberPixel() ?: SimConfig.defaultSpawnPixel(spec.slotId)
            spec.copy(spawnPosX = px, spawnPosY = py)
        }
    }
    private val baseTiles: Array<InitialCellTile> =
        template?.copyInitialTileGrid() ?: Array(width * height) { InitialCellTile.EMPTY }

    private val scriptedSlots: IntArray
    private val scriptedBrains: Array<BotBrain>
    private val controlledMask = BooleanArray(MAX_SESSION_SLOTS)

    private val prevKills = IntArray(MAX_SESSION_SLOTS)
    private val prevDeaths = IntArray(MAX_SESSION_SLOTS)
    private val prevTrapsInflicted = IntArray(MAX_SESSION_SLOTS)
    private val prevTrapsSuffered = IntArray(MAX_SESSION_SLOTS)
    private val prevRescues = IntArray(MAX_SESSION_SLOTS)
    private val prevBoxes = IntArray(MAX_SESSION_SLOTS)
    private val prevItems = IntArray(MAX_SESSION_SLOTS)

    val rewardsBuf: FloatArray = FloatArray(controlledSlots.size)

    var currentSeed: Int = 0
        private set
    var episodeTicks: Int = 0
        private set
    var done: Boolean = false
        private set
    var truncated: Boolean = false
        private set

    init {
        for (s in controlledSlots) {
            if (s in controlledMask.indices) controlledMask[s] = true
        }
        val nonControlled = resolvedSpecs.filter { it.slotId in controlledMask.indices && !controlledMask[it.slotId] }
        scriptedSlots = IntArray(nonControlled.size) { nonControlled[it].slotId }
        scriptedBrains = Array(nonControlled.size) { i ->
            val sid = nonControlled[i].slotId
            val factory = scriptedBrainFactories[sid]
            factory?.invoke() ?: DummyBotBrain()
        }
    }

    fun reset(seed: Int = currentSeed + 1): GymStepResult {
        currentSeed = seed
        episodeTicks = 0
        done = false
        truncated = false
        rewardsBuf.fill(0f)

        val precomputed = template?.let { tpl ->
            MapItemGenerator.generate(
                template = tpl,
                randomSeed = seed,
                channelGrade = channelGrade,
                isPracticeMode = isPracticeMode,
                activePlayerCount = resolvedSpecs.size.coerceAtLeast(1),
            )
        } ?: PrecomputedMapItems.EMPTY

        sim.reset(
            initialTiles = baseTiles,
            precomputedItems = precomputed,
            slotSpecs = resolvedSpecs,
            mapId = mapId,
            config = config,
            startNowMs = 0L,
        )
        metrics.reset()
        for (b in scriptedBrains) b.reset()
        snapshotPrevMetrics()

        return GymStepResult(
            done = false,
            truncated = false,
            outcome = null,
            ticks = 0,
            elapsedMs = 0L,
            rewards = rewardsBuf,
        )
    }

    /**
     * 推进环境 `frameSkip` 帧（默认 1 帧 = 33ms；RL 常用 3~4 帧 ≈ 100~132ms 决策间隔）。
     *
     * @param actions 长度等于 [numAgents]，每项取值 `0 until 10`（见 [BattleActionSpace]）。
     */
    fun step(actions: IntArray, frameSkip: Int = 1): GymStepResult {
        require(actions.size >= controlledSlots.size) {
            "Expected at least ${controlledSlots.size} actions, got ${actions.size}"
        }
        rewardsBuf.fill(0f)
        if (done) {
            return GymStepResult(
                done = true,
                truncated = truncated,
                outcome = sim.outcome,
                ticks = episodeTicks,
                elapsedMs = sim.elapsedMs,
                rewards = rewardsBuf,
            )
        }

        val steps = frameSkip.coerceAtLeast(1)
        val dtMs = tickStepMs.coerceIn(1L, 200L)

        for (s in 0 until steps) {
            // 1) 注入外部 RL Agent 动作
            for (i in controlledSlots.indices) {
                val slotId = controlledSlots[i]
                val action = actions[i]
                sim.setIntent(
                    slotId = slotId,
                    move = BattleActionSpace.decodeMove(action),
                    placeBomb = BattleActionSpace.decodePlaceBomb(action),
                )
            }
            // 2) 非外部控制槽位由内置脚本大脑决策
            for (i in scriptedSlots.indices) {
                val slotId = scriptedSlots[i]
                val slot = sim.slots[slotId]
                if (slot.isAlive && !slot.isTrapped) {
                    val intent = scriptedBrains[i].decideBattle(sim.observationView(slotId))
                    sim.setIntent(slotId, intent)
                }
            }

            metrics.currentElapsedMs = sim.elapsedMs + dtMs
            sim.step(dtMs, metrics)
            episodeTicks++

            if (sim.isFinished || episodeTicks >= maxTicks) break
        }

        if (sim.isFinished) {
            done = true
            truncated = false
        } else if (episodeTicks >= maxTicks) {
            done = true
            truncated = true
        }

        val finalOutcome = if (done) (sim.outcome ?: sim.pendingOutcome ?: SimMatchOutcome.Draw) else null
        computeStepRewards(finalOutcome)
        snapshotPrevMetrics()

        return GymStepResult(
            done = done,
            truncated = truncated,
            outcome = finalOutcome,
            ticks = episodeTicks,
            elapsedMs = sim.elapsedMs,
            rewards = rewardsBuf,
        )
    }

    fun observationViewForAgent(agentIndex: Int): BattleObservationView =
        sim.observationView(controlledSlots[agentIndex])

    fun writeAgentFeatures(
        agentIndex: Int,
        spatialOut: FloatArray,
        spatialOffset: Int = 0,
        scalarOut: FloatArray,
        scalarOffset: Int = 0,
    ) {
        val view = observationViewForAgent(agentIndex)
        BattleFeatureEncoder.encodeSpatial(
            view = view,
            out = spatialOut,
            offset = spatialOffset,
            bombFuseMs = config.bombFuseMs.toFloat(),
        )
        BattleFeatureEncoder.encodeScalars(
            view = view,
            out = scalarOut,
            offset = scalarOffset,
            matchTimeoutMs = config.matchTimeoutMs.coerceAtLeast(1L).toFloat(),
        )
    }

    private fun computeStepRewards(finalOutcome: SimMatchOutcome?) {
        val w = rewardWeights
        for (i in controlledSlots.indices) {
            val s = controlledSlots[i]
            var r = w.stepPenalty
            r += (metrics.kills[s] - prevKills[s]) * w.killReward
            r += (metrics.deaths[s] - prevDeaths[s]) * w.deathPenalty
            r += (metrics.trapsInflicted[s] - prevTrapsInflicted[s]) * w.trapInflictedReward
            r += (metrics.trapsSuffered[s] - prevTrapsSuffered[s]) * w.trapSufferedPenalty
            r += (metrics.rescues[s] - prevRescues[s]) * w.rescueReward
            r += (metrics.boxesDestroyed[s] - prevBoxes[s]) * w.boxDestroyedReward
            r += (metrics.itemsPicked[s] - prevItems[s]) * w.itemPickedReward
            if (finalOutcome != null) {
                val team = sim.slots[s].teamId
                r += when (finalOutcome) {
                    SimMatchOutcome.Draw -> w.drawReward
                    is SimMatchOutcome.TeamWin -> if (finalOutcome.teamId == team) w.winReward else w.loseReward
                }
            }
            rewardsBuf[i] = r
        }
    }

    private fun snapshotPrevMetrics() {
        metrics.kills.copyInto(prevKills)
        metrics.deaths.copyInto(prevDeaths)
        metrics.trapsInflicted.copyInto(prevTrapsInflicted)
        metrics.trapsSuffered.copyInto(prevTrapsSuffered)
        metrics.rescues.copyInto(prevRescues)
        metrics.boxesDestroyed.copyInto(prevBoxes)
        metrics.itemsPicked.copyInto(prevItems)
    }

    companion object {
        fun forMapName(
            mapName: String,
            slotSpecs: List<SimSlotSpec>,
            controlledSlots: IntArray,
            scriptedBrainFactories: Map<Int, () -> BotBrain> = emptyMap(),
            config: SimConfig = SimConfig(),
            rewardWeights: RewardWeights = RewardWeights(),
            tickStepMs: Long = SimConfig.DEFAULT_TICK_MS,
            maxTicks: Int = 6_000,
        ): BattleGymEnv {
            val ref = MapCatalog.refByName(mapName)
            val tpl = MapCatalog.byName[mapName]
                ?: throw IllegalArgumentException("Unknown map template '$mapName'")
            return BattleGymEnv(
                template = tpl,
                mapId = ref?.mapId ?: 0,
                slotSpecs = slotSpecs,
                controlledSlots = controlledSlots,
                scriptedBrainFactories = scriptedBrainFactories,
                config = config,
                rewardWeights = rewardWeights,
                tickStepMs = tickStepMs,
                maxTicks = maxTicks,
            )
        }
    }
}

/**
 * 向量化多环境并行采样器（供 PPO / A2C / IMPALA 等批量推理强化学习使用）：
 * - 同时持有 `numEnvs` 个完全独立的 [BattleGymEnv]；
 * - 支持自动重置已完成回合（`autoReset = true`）与批量连续张量输出，便于一次性送入 GPU/矩阵推理。
 */
class VectorizedBattleEnv(
    val envs: List<BattleGymEnv>,
    private val parallelism: Int = 1,
) : AutoCloseable {
    val numEnvs: Int get() = envs.size
    val numAgentsPerEnv: Int get() = envs.first().numAgents
    val rows: Int get() = envs.first().height
    val cols: Int get() = envs.first().width

    private val pool = if (parallelism > 1 && envs.size > 1) {
        Executors.newFixedThreadPool(parallelism.coerceAtMost(envs.size)) { r ->
            Thread(r, "bnb-vec-env").apply { isDaemon = true }
        }
    } else {
        null
    }

    val donesBuf: BooleanArray = BooleanArray(envs.size)
    val truncatedsBuf: BooleanArray = BooleanArray(envs.size)
    val rewardsFlatBuf: FloatArray = FloatArray(envs.size * numAgentsPerEnv)

    fun resetAll(baseSeed: Int = 0) {
        for (e in envs.indices) {
            envs[e].reset(baseSeed + e)
            donesBuf[e] = false
            truncatedsBuf[e] = false
        }
        rewardsFlatBuf.fill(0f)
    }

    /**
     * 批量推进一步：
     * @param actionsBatch 长度为 `numEnvs` 的动作数组列表（每项长度 `numAgentsPerEnv`）；
     * @param autoReset 回合结束时是否自动以新种子 `reset()`，同时保留本步终局 `donesBuf` 与 `rewardsFlatBuf`。
     */
    fun stepBatch(
        actionsBatch: Array<IntArray>,
        frameSkip: Int = 1,
        autoReset: Boolean = true,
    ) {
        require(actionsBatch.size == envs.size) { "Expected ${envs.size} action arrays, got ${actionsBatch.size}" }
        val agents = numAgentsPerEnv

        fun runEnv(e: Int) {
            val env = envs[e]
            val res = env.step(actionsBatch[e], frameSkip)
            donesBuf[e] = res.done
            truncatedsBuf[e] = res.truncated
            val base = e * agents
            for (a in 0 until agents) {
                rewardsFlatBuf[base + a] = res.rewards[a]
            }
            if (autoReset && res.done) {
                env.reset(env.currentSeed + envs.size)
            }
        }

        val exec = pool
        if (exec == null) {
            for (e in envs.indices) runEnv(e)
        } else {
            val chunkSize = max(1, (envs.size + parallelism - 1) / parallelism)
            val tasks = ArrayList<Callable<Unit>>(parallelism)
            var start = 0
            while (start < envs.size) {
                val from = start
                val to = (start + chunkSize).coerceAtMost(envs.size)
                start = to
                tasks += Callable {
                    for (e in from until to) runEnv(e)
                }
            }
            exec.invokeAll(tasks).forEach { it.get() }
        }
    }

    /** 将所有环境、指定 agent 槽位的观测连续写入批量张量缓冲区 `[numEnvs, C, H, W]` 与 `[numEnvs, S]`。 */
    fun writeBatchFeatures(
        agentIndex: Int,
        spatialBatchOut: FloatArray,
        scalarBatchOut: FloatArray,
    ) {
        val spatialStride = BattleFeatureEncoder.spatialSize(rows, cols)
        val scalarStride = BattleFeatureEncoder.SCALAR_DIM
        for (e in envs.indices) {
            envs[e].writeAgentFeatures(
                agentIndex = agentIndex,
                spatialOut = spatialBatchOut,
                spatialOffset = e * spatialStride,
                scalarOut = scalarBatchOut,
                scalarOffset = e * scalarStride,
            )
        }
    }

    override fun close() {
        pool?.shutdownNow()
    }
}
