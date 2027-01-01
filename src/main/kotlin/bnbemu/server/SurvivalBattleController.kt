package bnbemu.server

import bnbemu.data.MapCatalog
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.packet.battle.SurvivalReviveSchedule
import bnbemu.packet.battle.SurvivalScoreSync
import bnbemu.server.sim.SimConfig
import kotlin.math.abs
import kotlin.random.Random
import org.tinylog.kotlin.Logger

/**
 * Revival / Survival 模式（`sessionType = 10`, 客户端 `CSurvivalComponent` 0x005734E2）局内控制器。
 *
 * 与普通淘汰制 PvP 的核心差异：
 * 1. **阵亡不触发终局**：记录死者死亡数、清零其连杀，给有效击杀者累加击杀/连杀，
 *    广播 `S→C op 154 (SurvivalScoreSync)` 刷新右侧 HUD 杀敌数、领先队皇冠与头顶连杀动画；
 * 2. **4.5 秒延迟复活**：为死者挑选安全出生点并广播 `S→C op 161 (SurvivalReviveSchedule)`，
 *    客户端 `CReviveContext::sub_5692C2` 倒计时 4500ms 后调用 `CGOSurvivalBomber::sub_5741F4(spawnPosIdx)`
 *    复活并赋予 80 帧无敌闪烁，本机玩家同时上发 `C→S op 144 (SurvivalReviveReq)` 通知服务端；
 *    服务端 Bot 由 `tick()` 满 4500ms 自动复活并同步新坐标，真人未发 op 144 时则在宽限后兜底复活；
 * 3. **限时 2 分钟、按阵营击杀数判胜**：对齐客户端 `sub_57305C`（120000ms）与
 *    `sub_573A3B` / `sub_57342B`（阵营总击杀降序、总死亡升序，平手判平局）；
 * 4. **结算扩展字段**：配合 `GameResult(survivalMode = true)`（`CA.exe sub_5416AB`）在每个 Human 槽位
 *    63B 后写入 `E1(deaths) + E1(maxCombo)`，并在 `+72` 写入 `kills`。
 */
class SurvivalBattleController(
    private val battle: BattleSession,
    private val mapId: Int,
    private val reviveDelayMs: Long = DEFAULT_REVIVE_DELAY_MS,
    private val humanFallbackGraceMs: Long = DEFAULT_HUMAN_FALLBACK_GRACE_MS,
    private val reviveInvulnMs: Long = DEFAULT_REVIVE_INVULN_MS,
    private val rng: Random = Random.Default,
) {
    data class SlotStats(
        var kills: Int = 0,
        var deaths: Int = 0,
        var currentCombo: Int = 0,
        var maxCombo: Int = 0,
    )

    data class PendingRevive(
        val slotId: Int,
        val spawnPosIdx: Int,
        val spawnPosX: Int,
        val spawnPosY: Int,
        val deathElapsedMs: Int,
        val reviveAtMs: Long,
        val isHuman: Boolean,
    )

    private val stats = Array(MAX_SESSION_SLOTS) { SlotStats() }
    private val pendingRevives = LinkedHashMap<Int, PendingRevive>()

    fun statsOf(slotId: Int): SlotStats? = stats.getOrNull(slotId)

    fun pendingReviveOf(slotId: Int): PendingRevive? = pendingRevives[slotId]

    /**
     * 处理 Revival 模式下某槽位阵亡：更新计分、广播 op 154 与 op 161，并登记延迟复活。
     */
    fun onActorDied(victimSlot: Int, killerSlot: Int, nowMs: Long) {
        if (victimSlot !in stats.indices) return
        val victimState = battle.slotState(victimSlot) ?: return
        if (!victimState.hasSeat) return

        val victimStat = stats[victimSlot]
        victimStat.deaths += 1
        victimStat.currentCombo = 0

        val killerState = battle.slotState(killerSlot)
        val validKill = killerSlot in stats.indices &&
            killerSlot != victimSlot &&
            killerState != null &&
            killerState.hasSeat &&
            killerState.teamId != victimState.teamId

        val wireKillerSlot: Int
        val wireKillerKills: Int
        val wireKillerCombo: Int
        if (validKill) {
            val killerStat = stats[killerSlot]
            killerStat.kills += 1
            killerStat.currentCombo += 1
            if (killerStat.currentCombo > killerStat.maxCombo) {
                killerStat.maxCombo = killerStat.currentCombo
            }
            wireKillerSlot = killerSlot
            wireKillerKills = killerStat.kills
            // 客户端 sub_573D23 在 v14 >= 1 时绘制头顶 COMBO 图标与数字；单杀传 0，2 连杀及以上传连杀数
            wireKillerCombo = if (killerStat.currentCombo >= 2) killerStat.currentCombo else 0
        } else {
            wireKillerSlot = NO_KILLER_SLOT
            wireKillerKills = 0
            wireKillerCombo = 0
        }

        val spawnPosIdx = pickReviveSpawnPos(victimSlot, victimState.teamId, nowMs)
        val (spawnX, spawnY) = resolveSpawnPixel(spawnPosIdx, victimSlot)
        // ⚠️ 客户端 CReviveContext::sub_568F94 以 deathTimeMs != 0 判定处于待复活态，绝不可传 0
        val deathElapsedMs = battle.elapsedAuditMs(nowMs).coerceAtLeast(1L).toInt()
        val isHuman = victimState.actor is BattleActor.Human

        pendingRevives[victimSlot] = PendingRevive(
            slotId = victimSlot,
            spawnPosIdx = spawnPosIdx,
            spawnPosX = spawnX,
            spawnPosY = spawnY,
            deathElapsedMs = deathElapsedMs,
            reviveAtMs = nowMs + reviveDelayMs,
            isHuman = isHuman,
        )

        battle.broadcast(
            SurvivalScoreSync(
                victimSlot = victimSlot,
                killerSlot = wireKillerSlot,
                victimDeaths = victimStat.deaths,
                killerKills = wireKillerKills,
                killerCombo = wireKillerCombo,
            ),
            SurvivalReviveSchedule(
                slotId = victimSlot,
                spawnPosIdx = spawnPosIdx,
                deathTimeMs = deathElapsedMs,
            ),
        )

        Logger.info(
            "[Survival] 阵亡计分与复活排程: victim=$victimSlot(deaths=${victimStat.deaths}) " +
                "killer=${if (validKill) "$killerSlot(kills=$wireKillerKills,combo=${stats[killerSlot].currentCombo})" else "none"} " +
                "spawnPos=$spawnPosIdx@($spawnX,$spawnY) deathElapsedMs=$deathElapsedMs"
        )
    }

    /**
     * 响应客户端 `C→S op 144 (SurvivalReviveReq)`：本机玩家倒计时归零后立即同步复活。
     */
    fun onClientReviveAck(slotId: Int, nowMs: Long): Boolean {
        val pending = pendingRevives.remove(slotId) ?: return false
        return completeRevive(pending, nowMs, source = "client_op144")
    }

    /**
     * 每帧推进待复活槽位：Bot 满 4500ms 立即复活，真人若未上发 op 144 则在宽限后兜底复活。
     */
    fun tick(nowMs: Long) {
        if (pendingRevives.isEmpty()) return
        val due = mutableListOf<PendingRevive>()
        for (pending in pendingRevives.values) {
            val triggerAt = if (pending.isHuman) pending.reviveAtMs + humanFallbackGraceMs else pending.reviveAtMs
            if (nowMs >= triggerAt) {
                due += pending
            }
        }
        for (pending in due) {
            pendingRevives.remove(pending.slotId)
            completeRevive(pending, nowMs, source = if (pending.isHuman) "human_fallback" else "bot_timer")
        }
    }

    private fun completeRevive(pending: PendingRevive, nowMs: Long, source: String): Boolean {
        battle.sim.syncClock(nowMs)
        val ok = battle.sim.reviveActor(
            slotId = pending.slotId,
            spawnPosX = pending.spawnPosX,
            spawnPosY = pending.spawnPosY,
            invulnMs = reviveInvulnMs,
            resetStats = true,
        )
        if (!ok) return false
        battle.botRunner?.onSlotRevived(pending.slotId, nowMs)
        Logger.info(
            "[Survival] 槽位复活完成: slot=${pending.slotId} spawnPos=${pending.spawnPosIdx} " +
                "pos=(${pending.spawnPosX},${pending.spawnPosY}) invuln=${reviveInvulnMs}ms source=$source"
        )
        return true
    }

    /**
     * 倒计时归零时按客户端 `CSurvivalComponent::sub_573A3B` / `sub_57342B` 同款规则判胜：
     * 按阵营汇总 `(sum(kills) 降序, sum(deaths) 升序)`，前两名分出高低则第 1 名阵营胜，否则平局。
     */
    fun resolveTimeoutOutcome(): BattleSession.MatchOutcome {
        data class TeamScore(val teamId: Int, val kills: Int, val deaths: Int)

        val seated = battle.slotStates.filter { it.hasSeat }
        if (seated.isEmpty()) return BattleSession.MatchOutcome.Draw

        val teamScores = seated
            .groupBy { it.teamId }
            .map { (teamId, members) ->
                var kills = 0
                var deaths = 0
                for (m in members) {
                    val st = stats[m.slotId]
                    kills += st.kills
                    deaths += st.deaths
                }
                TeamScore(teamId = teamId, kills = kills, deaths = deaths)
            }
            .sortedWith(compareByDescending<TeamScore> { it.kills }.thenBy { it.deaths })

        if (teamScores.size < 2) {
            return BattleSession.MatchOutcome.Draw
        }
        val first = teamScores[0]
        val second = teamScores[1]
        return if (first.kills != second.kills || first.deaths != second.deaths) {
            BattleSession.MatchOutcome.TeamWin(first.teamId)
        } else {
            BattleSession.MatchOutcome.Draw
        }
    }

    fun clear() {
        pendingRevives.clear()
    }

    private fun pickReviveSpawnPos(victimSlot: Int, victimTeam: Int, nowMs: Long): Int {
        val spawnCount = MapCatalog.spawnCount(mapId).coerceIn(1, MAX_SESSION_SLOTS)
        val template = MapCatalog.of(mapId) ?: return victimSlot % spawnCount
        val candidates = (0 until spawnCount).toList()

        // 优先过滤掉当前格有炸弹或火焰的出生点
        val safeCandidates = candidates.filter { idx ->
            val (px, py) = template.spawnPixel(idx) ?: return@filter true
            val row = SimConfig.pixelToGridRow(py, battle.boardHeight)
            val col = SimConfig.pixelToGridCol(px, battle.boardWidth)
            !battle.sim.hasActiveBombAt(row, col) && !battle.sim.board.isCellOnFlame(row, col, nowMs)
        }.ifEmpty { candidates }

        val aliveEnemies = battle.slotStates.filter { s ->
            s.hasSeat && s.isAlive && s.slotId != victimSlot && s.teamId != victimTeam
        }
        if (aliveEnemies.isEmpty()) {
            return safeCandidates[rng.nextInt(safeCandidates.size)]
        }

        // 从安全出生点中挑距离最近存活敌人最远的点（同分随机），降低出生即被贴脸炸的概率
        var bestDist = -1
        val best = mutableListOf<Int>()
        for (idx in safeCandidates) {
            val (px, py) = template.spawnPixel(idx) ?: continue
            val row = SimConfig.pixelToGridRow(py, battle.boardHeight)
            val col = SimConfig.pixelToGridCol(px, battle.boardWidth)
            val minEnemyDist = aliveEnemies.minOf { enemy ->
                abs(enemy.gridX - row) + abs(enemy.gridY - col)
            }
            when {
                minEnemyDist > bestDist -> {
                    bestDist = minEnemyDist
                    best.clear()
                    best += idx
                }
                minEnemyDist == bestDist -> best += idx
            }
        }
        return if (best.isNotEmpty()) best[rng.nextInt(best.size)] else safeCandidates[rng.nextInt(safeCandidates.size)]
    }

    private fun resolveSpawnPixel(spawnPosIdx: Int, fallbackSlot: Int): Pair<Int, Int> {
        val template = MapCatalog.of(mapId)
        val fromMap = template?.spawnPixel(spawnPosIdx)
        if (fromMap != null) return fromMap
        return SimConfig.defaultSpawnPixel(spawnPosIdx.coerceIn(0, MAX_SESSION_SLOTS - 1).takeIf { it >= 0 } ?: fallbackSlot)
    }

    companion object {
        /** Revival 模式对局时长（ms）：对齐 CA.exe `CSurvivalComponent::sub_57305C` 的 `120000`。 */
        const val MATCH_DURATION_MS = 120_000L
        const val MATCH_DURATION_SEC = 120

        /** 阵亡到复活的倒计时（ms）：对齐 CA.exe `CReviveContext::sub_568F0B` 的 `4500`。 */
        const val DEFAULT_REVIVE_DELAY_MS = 4_500L

        /** 复活后闪烁无敌时长（ms）：对齐 CA.exe `CGOSurvivalBomber::sub_5741F4` 的 `80` 帧 × 30ms。 */
        const val DEFAULT_REVIVE_INVULN_MS = 2_400L

        /** 真人未及时上发 `C→S op 144` 时的服务端兜底宽限（ms）。 */
        const val DEFAULT_HUMAN_FALLBACK_GRACE_MS = 500L

        /** `S→C op 154` 无有效击杀者占位值（自爆 / 超时 / 友伤）。 */
        const val NO_KILLER_SLOT = 0xFF
    }
}
