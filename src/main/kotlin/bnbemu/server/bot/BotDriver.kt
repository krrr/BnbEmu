package bnbemu.server.bot

import bnbemu.data.ActiveItemKind
import bnbemu.packet.battle.EatItemResult
import bnbemu.packet.battle.EatObstacleResult
import bnbemu.server.BattleActor
import bnbemu.server.BattleSession
import bnbemu.server.SlotMatchState
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.SimConfig
import bnbemu.utils.debugMode
import kotlin.math.abs
import org.tinylog.kotlin.Logger

/**
 * 在线服务端 PvP Bot 的轻量级网络协议适配壳（薄 Adapter）：
 * - 所有物理移动、40×40 碰撞与拐角滑动、水柱受困、救援/补刀、道具拾取与放泡规则已统一收口至纯仿真内核 [bnbemu.server.sim.BattleSimulation]；
 * - 本类仅保留在线客户端特有的协议职责：
 *   1. 开局出场动画锁（等待客户端 C→S op 172 或兜底超时，避免抢跑覆盖 action=24）；
 *   2. UDP Peer 周期保活探测（[sendProbe]）与 `udpSeq` 递增发送（[sendMove]）；
 *   3. 将 [BattleEventSink] 事件翻译为 [BattleSession] 的 TCP 协议广播与 UDP 帧。
 *
 * 高速无头模拟（进化评测 / RL）请直接使用 [bnbemu.server.sim.BattleSimulation] / [bnbemu.utils.headless.HeadlessMatchRunner] /
 * [bnbemu.utils.headless.BattleGymEnv]，完全脱离本类与 Netty。
 */
class BotBattleRunner(
    private val battle: BattleSession,
    private val mapId: Int,
    private val spawnPixels: Map<Int, Pair<Int, Int>>,
    private val sendProbe: (slotId: Int) -> Unit,
    private val sendMove: (slotId: Int, userId: Int, posX: Int, posY: Int, action: Int, seq: Int) -> Unit,
    private val brainFactory: (String) -> BotBrain = BotBrainRegistry::create,
    private val introFallbackTimeoutMs: Long = DEFAULT_INTRO_FALLBACK_TIMEOUT_MS,
) {
    private data class OnlineBotBinding(
        val slotId: Int,
        val userId: Int,
        val brain: BotBrain,
        var udpSeq: Int = 1,
        var lastProbeAtMs: Long = 0L,
        var lastGridRow: Int = Int.MIN_VALUE,
        var lastGridCol: Int = Int.MIN_VALUE,
        var lastAuditPosX: Int = Int.MIN_VALUE,
        var lastAuditPosY: Int = Int.MIN_VALUE,
    )

    private val bots = linkedMapOf<Int, OnlineBotBinding>()
    private var startedAtMs: Long = 0L
    private var activeStartedAtMs: Long = -1L

    var isIntroUnlocked: Boolean = false
        private set

    val hasBots: Boolean get() = bots.isNotEmpty()

    private val onlineEventSink = object : BattleEventSink {
        override fun onActorMoved(slotId: Int, posX: Int, posY: Int, action: Int) {
            val bot = bots[slotId] ?: return
            val seq = bot.udpSeq
            bot.udpSeq = (bot.udpSeq + 1) and 0xFF
            sendMove(slotId, bot.userId, posX, posY, action, seq)
            if (debugMode) {
                auditBotMove(bot, posX, posY, action, seq)
            }
        }

        override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
            battle.broadcastBotBombPlaced(slotId, bombId, row, col, power)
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
            battle.broadcastBotBombLaunched(
                slotId = slotId,
                bombId = bombId,
                originRow = originRow,
                originCol = originCol,
                landingRow = landingRow,
                landingCol = landingCol,
                launchDirIndex = launchDirIndex,
                power = power,
            )
        }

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
            battle.broadcastBotBombKicked(
                slotId = slotId,
                bombId = bombId,
                fromRow = fromRow,
                fromCol = fromCol,
                toRow = toRow,
                toCol = toCol,
                dirIndex = dirIndex,
            )
        }

        override fun onBoxPushed(slotId: Int, boxSeq: Int, fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {
            battle.broadcastBotBoxPushed(slotId, boxSeq, fromRow, fromCol, toRow, toCol)
        }

        override fun onItemPicked(slotId: Int, row: Int, col: Int, itemSeq: Int, itemType: Int) {
            val wireType = itemType.coerceIn(0, 255)
            battle.broadcast(EatItemResult(slotId, row, col, itemSeq, wireType))
            if (debugMode) {
                Logger.debug(
                    "[BattleAudit][op143] +${battle.elapsedAuditMs()}ms Bot拾取道具: " +
                        "slot=$slotId grid=($row,$col) seq=$itemSeq type=$wireType"
                )
            }
        }

        override fun onObstacleConsumed(slotId: Int, row: Int, col: Int) {
            battle.broadcast(EatObstacleResult(slotId, row, col))
            if (debugMode) {
                Logger.debug(
                    "[BattleAudit][op144] +${battle.elapsedAuditMs()}ms Bot触发障碍: " +
                        "slot=$slotId grid=($row,$col)"
                )
            }
        }

        override fun onActorTrapped(slotId: Int, posX: Int, posY: Int, attackerSlotId: Int) {
            battle.trapBomber(slotId, posX, posY)
        }

        override fun onActorDismounted(slotId: Int, posX: Int, posY: Int) {
            battle.dismountBomber(slotId, posX, posY)
        }

        override fun onActorRescued(slotId: Int, saverSlotId: Int, posX: Int, posY: Int) {
            battle.onSimActorRescued(slotId, saverSlot = saverSlotId, x = posX, y = posY)
        }

        override fun onActorUsedNeedle(slotId: Int, posX: Int, posY: Int) {
            battle.freeBomber(slotId)
        }

        override fun onActorSpringJumped(
            slotId: Int,
            fromX: Int,
            fromY: Int,
            dstRow: Int,
            dstCol: Int,
            jumpCount: Int,
            dirIndex: Int,
        ) {
            bots[slotId]?.let { bot ->
                bot.lastAuditPosX = Int.MIN_VALUE
                bot.lastAuditPosY = Int.MIN_VALUE
            }
            battle.springJumpBomber(slotId, fromX, fromY, dstRow, dstCol, jumpCount, dirIndex)
        }

        override fun onActorShieldActivated(slotId: Int, durationMs: Long) {
            battle.activateShield(slotId)
        }

        override fun onActorShieldBroken(slotId: Int, remainingMs: Long) {
            battle.breakShield(slotId)
        }

        override fun onActorThrewDart(
            slotId: Int,
            startX: Int,
            startY: Int,
            dirIndex: Int,
            rangePx: Int,
            targetBombId: Int,
            delayMs: Int,
        ) {
            battle.broadcastBotDartThrown(slotId, startX, startY, dirIndex, rangePx)
        }

        override fun onActorDied(slotId: Int, killerSlotId: Int) {
            // sim.killActor 已完成存活校验与状态置死，直接走协议广播与胜负结算，避免回调重入命中存活守卫
            battle.onSimActorDied(slotId, killerSlotId)
        }
    }

    fun init(nowMs: Long) {
        startedAtMs = nowMs
        activeStartedAtMs = -1L
        isIntroUnlocked = false
        bots.clear()
        val rows = battle.boardHeight
        val cols = battle.boardWidth
        val sim = battle.sim
        sim.syncClock(nowMs, resetElapsed = true)

        // 若调用方通过 spawnPixels 显式覆盖出生坐标（如真实开局或单测自定义点位），直接写入 sim 唯一槽位存储
        battle.slotStates.forEach { state ->
            val spawn = spawnPixels[state.slotId] ?: return@forEach
            if (state.hasSeat) {
                sim.slot(state.slotId)?.let { simSlot ->
                    simSlot.posX = spawn.first
                    simSlot.posY = spawn.second
                    simSlot.gridRow = SimConfig.pixelToGridRow(spawn.second, rows)
                    simSlot.gridCol = SimConfig.pixelToGridCol(spawn.first, cols)
                }
            }
        }

        battle.slotStates.forEach { state ->
            val actor = state.actor as? BattleActor.ServerBot ?: return@forEach
            val brain = brainFactory(actor.brainId).also { it.reset() }
            sim.slot(state.slotId)?.let { simSlot ->
                if (state.slotId !in spawnPixels && simSlot.posX == 0 && simSlot.posY == 0) {
                    val (startX, startY) = SimConfig.defaultSpawnPixel(state.slotId)
                    simSlot.posX = startX
                    simSlot.posY = startY
                    simSlot.gridRow = SimConfig.pixelToGridRow(startY, rows)
                    simSlot.gridCol = SimConfig.pixelToGridCol(startX, cols)
                }
                simSlot.lastMoveDir = BotMoveDirection.DOWN
                simSlot.moveRemainderSubPx = 0L
            }

            bots[state.slotId] = OnlineBotBinding(
                slotId = state.slotId,
                userId = actor.userId,
                brain = brain,
            )
        }
        if (bots.isNotEmpty()) {
            Logger.info(
                "[BotRunner] 已挂载 ${bots.size} 个服务端 Bot (board=${cols}x${rows}): " +
                    bots.values.map {
                        val s = battle.slotState(it.slotId)
                        "slot=${it.slotId}(brain=${it.brain.id},pos=(${s?.posX},${s?.posY}),cell=(${s?.gridX},${s?.gridY}))"
                    }
            )
        }
    }

    /**
     * 解除开局出场动画 (CA.exe action=24) 锁定，允许服务端 Bot 开始决策、发 UDP Move 与放泡。
     * 幂等：多次触发（例如客户端同帧为多名角色连续上报 op 172）仅首次生效。
     */
    fun unlockIntro(reason: String): Boolean {
        if (isIntroUnlocked) return false
        isIntroUnlocked = true
        Logger.info("[BotRunner] 解锁 Bot 开局行动 (reason=$reason)")
        return true
    }

    /** 收到真人 UDP 探测包时，为全部活跃 Bot 回发 Peer 保活包，立即建立双向通道。 */
    fun respondProbes(nowMs: Long) {
        bots.values.forEach { bot ->
            bot.lastProbeAtMs = nowMs
            sendProbe(bot.slotId)
        }
    }

    /**
     * Revival 模式下某服务端 Bot 复活时调用：重置大脑内部目标状态、清除旧坐标审计基线，
     * 并立即补发一帧位于新出生点的 UDP Move 包，使客户端画面同步到位。
     */
    fun onSlotRevived(slotId: Int, nowMs: Long) {
        val bot = bots[slotId] ?: return
        bot.brain.reset()
        bot.lastAuditPosX = Int.MIN_VALUE
        bot.lastAuditPosY = Int.MIN_VALUE
        bot.lastGridRow = Int.MIN_VALUE
        bot.lastGridCol = Int.MIN_VALUE
        val simSlot = battle.sim.slot(slotId) ?: return
        val seq = bot.udpSeq
        bot.udpSeq = (bot.udpSeq + 1) and 0xFF
        bot.lastProbeAtMs = nowMs
        sendMove(slotId, bot.userId, simSlot.posX, simSlot.posY, simSlot.action, seq)
    }

    /** 每帧（默认 33ms）推进在线 Bot：维护 UDP 保活并委托 [BattleSession.sim] 执行零分配物理与交互。 */
    fun tick(nowMs: Long, dtMs: Long) {
        if (bots.isEmpty()) return

        if (!isIntroUnlocked) {
            // 开局出场动画期 (CA.exe action=24)：仅维持 UDP Probe 保活，
            // 绝不发 UDP Move / 不放泡，避免 sub_4618B1 覆盖客户端 action=24 导致 Bot 抢跑。
            for (bot in bots.values) {
                val state = battle.slotState(bot.slotId) ?: continue
                if (state.matchState != SlotMatchState.ALIVE) continue
                if (nowMs - bot.lastProbeAtMs >= UDP_KEEPALIVE_INTERVAL_MS) {
                    bot.lastProbeAtMs = nowMs
                    sendProbe(bot.slotId)
                }
            }
            if (introFallbackTimeoutMs >= 0L && nowMs - startedAtMs >= introFallbackTimeoutMs) {
                unlockIntro("fallback_timeout_${introFallbackTimeoutMs}ms")
            } else {
                return
            }
        }

        if (activeStartedAtMs < 0L) {
            activeStartedAtMs = nowMs
        }
        val elapsedMs = (nowMs - activeStartedAtMs).coerceAtLeast(0L)
        val clampedDt = dtMs.coerceIn(1L, 200L)
        val sim = battle.sim

        sim.syncClock(nowMs)
        sim.setElapsedMs(elapsedMs)

        // 1) 受困态救援 / 补刀 / 超时死亡 + 水柱命中判定（统一走 BattleSimulation）
        sim.stepTrappedAndFlamePhase(onlineEventSink)
        if (battle.isDestroyed || battle.gameOverSent) return

        // 2) 为全部存活未受困 Bot 执行决策与单步物理/交互
        for (bot in bots.values) {
            if (battle.isDestroyed || battle.gameOverSent) break
            val state = battle.slotState(bot.slotId) ?: continue
            if (state.matchState != SlotMatchState.ALIVE) continue

            if (nowMs - bot.lastProbeAtMs >= UDP_KEEPALIVE_INTERVAL_MS) {
                bot.lastProbeAtMs = nowMs
                sendProbe(bot.slotId)
            }

            if (sim.isRideAnimLocked(bot.slotId) || sim.isReleaseAnimLocked(bot.slotId) || sim.isSpringJumping(bot.slotId)) continue
            if (state.isTrapped && sim.slot(bot.slotId)?.stats?.activeItemKind != ActiveItemKind.NEEDLE) continue

            val view = sim.observationView(bot.slotId)
            val intent = runCatching { bot.brain.decideBattle(view) }.getOrElse { e ->
                Logger.warn("[BotRunner] slot=${bot.slotId} brain='${bot.brain.id}' 决策异常: ${e.message}")
                BotBattleIntent()
            }

            sim.setIntent(bot.slotId, intent)
            sim.stepSingleActorIntent(bot.slotId, clampedDt, onlineEventSink)
        }
    }

    private fun auditBotMove(bot: OnlineBotBinding, posX: Int, posY: Int, action: Int, seq: Int) {
        val row = SimConfig.pixelToGridRow(posY, battle.boardHeight)
        val col = SimConfig.pixelToGridCol(posX, battle.boardWidth)
        if (bot.lastAuditPosX != Int.MIN_VALUE) {
            val jumpDist = abs(posX - bot.lastAuditPosX) + abs(posY - bot.lastAuditPosY)
            if (jumpDist >= SimConfig.CELL_PX) {
                Logger.warn(
                    "[BattleAudit][BotAnomaly] +${battle.elapsedAuditMs()}ms slot=${bot.slotId} " +
                        "单步坐标跳变: (${bot.lastAuditPosX},${bot.lastAuditPosY})->($posX,$posY) " +
                        "jump=${jumpDist}px action=$action udpSeq=$seq"
                )
            }
        }
        if (row != bot.lastGridRow || col != bot.lastGridCol) {
            if (battle.wasBoxDestroyedAt(row, col)) {
                Logger.debug(
                    "[BattleAudit][BotMove] +${battle.elapsedAuditMs()}ms slot=${bot.slotId} " +
                        "进入已毁方块格: (${bot.lastGridRow},${bot.lastGridCol})->($row,$col) " +
                        "pos=($posX,$posY) action=$action udpSeq=$seq"
                )
            }
            val sim = battle.sim
            val canPassBox = sim.slot(bot.slotId)?.stats?.canPassBox ?: false
            val cellOk = sim.board.isWalkable(row, col) || (canPassBox && sim.board.isBoxOrBreaking(row, col))
            if (!cellOk) {
                Logger.warn(
                    "[BattleAudit][BotAnomaly] +${battle.elapsedAuditMs()}ms slot=${bot.slotId} " +
                        "踏入不可通行格: ($row,$col) pos=($posX,$posY) canPassBox=$canPassBox action=$action"
                )
            }
        }
        bot.lastGridRow = row
        bot.lastGridCol = col
        bot.lastAuditPosX = posX
        bot.lastAuditPosY = posY
    }

    fun destroy() {
        isIntroUnlocked = false
        activeStartedAtMs = -1L
        bots.clear()
    }

    companion object {
        /** 开局锁定兜底超时（毫秒）：正常对局由客户端 C→S op 172 (BomberActionAckReq) 精确解锁。 */
        const val DEFAULT_INTRO_FALLBACK_TIMEOUT_MS = 5_000L
        /** 被困超时自动阵亡时长（毫秒），与 [SimConfig.DEFAULT_TRAPPED_TIMEOUT_MS] 同源。 */
        const val TRAPPED_TIMEOUT_MS = SimConfig.DEFAULT_TRAPPED_TIMEOUT_MS

        private const val UDP_KEEPALIVE_INTERVAL_MS = 800L
    }
}
