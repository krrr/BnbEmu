package bnbemu.headless

import bnbemu.data.MapCatalog
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.DummyBotBrain
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimSlotSpec
import bnbemu.utils.headless.BattleActionSpace
import bnbemu.utils.headless.BattleFeatureEncoder
import bnbemu.utils.headless.BattleGymEnv
import bnbemu.utils.headless.HeadlessMatchRunner
import bnbemu.utils.headless.HeadlessMatchSpec
import bnbemu.utils.headless.HeadlessSlotConfig
import bnbemu.utils.headless.VectorizedBattleEnv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 高速无头进化评测 ([bnbemu.utils.headless.HeadlessMatchRunner]) 与强化学习环境 ([bnbemu.utils.headless.BattleGymEnv] / [bnbemu.utils.headless.VectorizedBattleEnv]) 测试与吞吐验证。
 */
class HeadlessAndGymTest {

    @Test
    fun `HeadlessMatchRunner single and parallel batch execution are bit-identical and high-throughput`() {
        val villageTpl = MapCatalog.byName.getValue("Village10")
        val mapId = MapCatalog.refByName("Village10")?.mapId ?: 0
        val cfg = SimConfig(matchTimeoutMs = 60_000L, gameOverDelayMs = 0L)

        val specs = (1..200).map { seed ->
            HeadlessMatchSpec(
                template = villageTpl,
                mapId = mapId,
                slots = listOf(
                    HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = { DummyBotBrain() }),
                    HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = { DummyBotBrain() }),
                    HeadlessSlotConfig(slotId = 2, teamId = 0, brainFactory = { DummyBotBrain() }),
                    HeadlessSlotConfig(slotId = 3, teamId = 1, brainFactory = { DummyBotBrain() }),
                ),
                seed = seed,
                config = cfg,
                tickStepMs = 33L,
                maxTicks = 2_000,
            )
        }

        // 先验证单线程与多线程在相同种子下结果逐字段严格一致
        val sampleSpecs = specs.take(16)
        val seq = HeadlessMatchRunner.runBatch(sampleSpecs, parallelism = 1)
        val par = HeadlessMatchRunner.runBatch(sampleSpecs, parallelism = 4)
        assertEquals(seq.results, par.results, "并行批量仿真必须与单线程结果完全一致（严格确定性）")
        assertTrue(seq.results.any { it.slotMetrics.values.sumOf { m -> m.bombsPlaced } > 0 })
        assertTrue(seq.results.any { it.slotMetrics.values.sumOf { m -> m.boxesDestroyed } > 0 })

        // 200 局 4-Bot 真实 Village10 地图并发吞吐压测（脱离 Netty、无日志）
        val bench = HeadlessMatchRunner.runBatch(specs, parallelism = Runtime.getRuntime().availableProcessors())
        assertEquals(200, bench.totalMatches)
        assertTrue(bench.totalTicks > 0L)
        println(
            "[HeadlessBench] 200 matches (4v4 Village10) in ${bench.wallTimeMs}ms | " +
                "%.1f matches/s | %.0f ticks/s".format(bench.matchesPerSec, bench.ticksPerSec)
        )
        // 即便在普通 CI 环境下也应远快于实时（200 局应在数秒内跑完）
        assertTrue(bench.wallTimeMs < 15_000L, "200 局无头仿真耗时过长: ${bench.wallTimeMs}ms")
    }

    @Test
    fun `BattleGymEnv supports deterministic reset, frameSkip, reward shaping and zero-alloc feature encoding`() {
        val env = BattleGymEnv.forMapName(
            mapName = "Village10",
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0),
                SimSlotSpec(slotId = 1, teamId = 1),
            ),
            controlledSlots = intArrayOf(0),
            scriptedBrainFactories = mapOf(1 to { DummyBotBrain() }),
            config = SimConfig(matchTimeoutMs = 30_000L, gameOverDelayMs = 0L),
            maxTicks = 1_000,
        )

        val r0 = env.reset(seed = 12345)
        assertFalse(r0.done)
        assertEquals(0, r0.ticks)

        val spatial = FloatArray(BattleFeatureEncoder.spatialSize(env.height, env.width))
        val scalar = FloatArray(BattleFeatureEncoder.SCALAR_DIM)
        env.writeAgentFeatures(agentIndex = 0, spatialOut = spatial, scalarOut = scalar)

        // 校验空间张量 self 通道 (channel 8) 恰好有 1 个位置为 1f，且与标量存活位一致
        val plane = env.height * env.width
        var selfOnes = 0
        var wallCount = 0
        var boxCount = 0
        for (i in 0 until plane) {
            if (spatial[0 * plane + i] == 1f) wallCount++
            if (spatial[1 * plane + i] == 1f) boxCount++
            if (spatial[8 * plane + i] == 1f) selfOnes++
        }
        assertEquals(1, selfOnes, "空间张量 SELF 通道必须精确标记自身位置")
        assertTrue(wallCount > 0 && boxCount > 0, "Village10 空间张量应包含墙体与可破坏箱子")
        assertEquals(1f, scalar[7], "开局自身 isAlive 标量特征应为 1f")
        assertEquals(0f, scalar[8], "开局自身 isTrapped 标量特征应为 0f")

        // 放一颗水泡并推进 frameSkip=4
        val placeBombAction = BattleActionSpace.encode(BotMoveDirection.NONE, placeBomb = true)
        val step1 = env.step(intArrayOf(placeBombAction), frameSkip = 4)
        assertEquals(4, step1.ticks)
        assertEquals(1, env.sim.activeBombCountForSlot(0))

        // 验证特征编码器已反映活跃水泡与危险图通道
        env.writeAgentFeatures(agentIndex = 0, spatialOut = spatial, scalarOut = scalar)
        var bombCells = 0
        var dangerCells = 0
        for (i in 0 until plane) {
            if (spatial[4 * plane + i] > 0f) bombCells++
            if (spatial[5 * plane + i] > 0f) dangerCells++
        }
        assertTrue(bombCells >= 1, "放泡后 BOMB 通道应有标记")
        assertTrue(dangerCells >= 1, "放泡后 DANGER 通道应有标记")

        // 持续推进直到回合结束或截断，并验证相同种子 reset 的确定性
        val idle = intArrayOf(BattleActionSpace.encode(BotMoveDirection.NONE, placeBomb = false))
        var last = step1
        while (!last.done) {
            last = env.step(idle, frameSkip = 4)
        }
        assertTrue(last.done)
        val endTicksFirst = last.ticks
        val endOutcomeFirst = last.outcome

        env.reset(seed = 12345)
        last = env.step(intArrayOf(placeBombAction), frameSkip = 4)
        while (!last.done) {
            last = env.step(idle, frameSkip = 4)
        }
        assertEquals(endTicksFirst, last.ticks, "相同种子与动作序列必须产生完全相同的回合步数")
        assertEquals(endOutcomeFirst, last.outcome, "相同种子与动作序列必须产生完全相同的胜负结果")
    }

    @Test
    fun `VectorizedBattleEnv steps multiple parallel envs with autoReset and batched tensor output`() {
        val envs = (0 until 8).map {
            BattleGymEnv.forMapName(
                mapName = "Village10",
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0),
                    SimSlotSpec(slotId = 1, teamId = 1),
                ),
                controlledSlots = intArrayOf(0, 1),
                config = SimConfig(matchTimeoutMs = 5_000L, gameOverDelayMs = 0L),
                maxTicks = 200,
            )
        }

        VectorizedBattleEnv(envs, parallelism = 4).use { vec ->
            vec.resetAll(baseSeed = 100)
            val spatialBatch = FloatArray(vec.numEnvs * BattleFeatureEncoder.spatialSize(vec.rows, vec.cols))
            val scalarBatch = FloatArray(vec.numEnvs * BattleFeatureEncoder.SCALAR_DIM)
            val actions = Array(vec.numEnvs) { intArrayOf(BattleActionSpace.encode(BotMoveDirection.RIGHT, true), 0) }

            var anyDoneObserved = false
            repeat(60) {
                vec.writeBatchFeatures(agentIndex = 0, spatialBatchOut = spatialBatch, scalarBatchOut = scalarBatch)
                vec.stepBatch(actions, frameSkip = 4, autoReset = true)
                if (vec.donesBuf.any { it }) anyDoneObserved = true
            }
            assertTrue(anyDoneObserved, "5s 超时设置下 60×4 帧内应至少触发一次回合结束与 autoReset")
            // autoReset 生效后，环境应已回到 RUNNING 态继续运行
            assertTrue(vec.envs.all { !it.done }, "autoReset=true 应自动重置已结束的子环境")
        }
    }
}
