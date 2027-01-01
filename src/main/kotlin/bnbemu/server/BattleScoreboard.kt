package bnbemu.server

import bnbemu.domain.MAX_SESSION_SLOTS

/**
 * 全模式通用的单局战绩计分板（普通 PvP、练习房、激战、怪物、Revival 复用同一份真相源）。
 *
 * 维护 0..7 每个参战槽位的：
 * - [SlotStats.kills]：有效击杀敌方次数（结算 op 150 `+72 KILLS`、Revival op 154）
 * - [SlotStats.saves]：有效救起受困队友次数（结算 op 150 `+76 SAVES`）
 * - [SlotStats.deaths]：阵亡次数（Revival op 154 / op 150 `+208`）
 * - [SlotStats.currentCombo] / [SlotStats.maxCombo]：连杀数与最高连杀（Revival op 154 / op 150 `+212`）
 */
class BattleScoreboard {
    data class SlotStats(
        var kills: Int = 0,
        var saves: Int = 0,
        var deaths: Int = 0,
        var currentCombo: Int = 0,
        var maxCombo: Int = 0,
    )

    data class KillRecord(
        val victimSlot: Int,
        /** 有效敌方击杀者槽位（`0..7`）；自爆、超时无归属或友伤为 `-1`。 */
        val effectiveKillerSlot: Int,
        val victimDeaths: Int,
        val killerKills: Int,
        /** 有效击杀者本次击杀后的当前连杀数（无效击杀为 `0`）。 */
        val killerCombo: Int,
    )

    private val stats = Array(MAX_SESSION_SLOTS) { SlotStats() }
    /**
     * 按 `(saverSlot, rescuedSlot)` 记录本局是否已计过一次救人，同一对队友每局最多记 1 次 `saves`，
     * 同时天然防止仿真救起与客户端 `op 112 0x30` 重复计数。
     */
    private val saveMatrix = BooleanArray(MAX_SESSION_SLOTS * MAX_SESSION_SLOTS)

    fun statsOf(slotId: Int): SlotStats? = stats.getOrNull(slotId)

    fun reset() {
        for (s in stats) {
            s.kills = 0
            s.saves = 0
            s.deaths = 0
            s.currentCombo = 0
            s.maxCombo = 0
        }
        saveMatrix.fill(false)
    }

    /**
     * 记录一次阵亡事件：累加死者死亡数并清零连杀；若 [killerSlot] 为有效的异队参战者，
     * 累加其击杀数与连杀数并更新最高连杀。
     */
    fun recordDeath(
        victimSlot: Int,
        killerSlot: Int,
        slots: Array<BattleSlotState>,
    ): KillRecord {
        if (victimSlot !in stats.indices) {
            return KillRecord(victimSlot, effectiveKillerSlot = -1, victimDeaths = 0, killerKills = 0, killerCombo = 0)
        }
        val victimState = slots.getOrNull(victimSlot)
        val victimStat = stats[victimSlot]
        victimStat.deaths += 1
        victimStat.currentCombo = 0

        val killerState = slots.getOrNull(killerSlot)
        val validKill = killerSlot in stats.indices &&
            killerSlot != victimSlot &&
            victimState != null &&
            victimState.hasSeat &&
            killerState != null &&
            killerState.hasSeat &&
            killerState.teamId != victimState.teamId

        if (!validKill) {
            return KillRecord(
                victimSlot = victimSlot,
                effectiveKillerSlot = -1,
                victimDeaths = victimStat.deaths,
                killerKills = 0,
                killerCombo = 0,
            )
        }

        val killerStat = stats[killerSlot]
        killerStat.kills += 1
        killerStat.currentCombo += 1
        if (killerStat.currentCombo > killerStat.maxCombo) {
            killerStat.maxCombo = killerStat.currentCombo
        }
        return KillRecord(
            victimSlot = victimSlot,
            effectiveKillerSlot = killerSlot,
            victimDeaths = victimStat.deaths,
            killerKills = killerStat.kills,
            killerCombo = killerStat.currentCombo,
        )
    }

    /**
     * 记录一次队友救援事件（对齐真端 `CDynInfoCalculator::SetSaverIndex` 0x40B1EC）：
     * 仅当 [saverSlot] 与 [rescuedSlot] 均为参战槽、非同一槽、同队，且本局该 `(saver, rescued)` 对
     * 尚未标记时，置位 `saveMatrix[rescuedSlot + saverSlot * 8]` 并累加 `stats[saverSlot].saves`。
     */
    fun recordSave(
        rescuedSlot: Int,
        saverSlot: Int,
        slots: Array<BattleSlotState>,
    ): Boolean {
        if (rescuedSlot !in stats.indices || saverSlot !in stats.indices) return false
        if (saverSlot == rescuedSlot) return false
        val rescuedState = slots.getOrNull(rescuedSlot) ?: return false
        val saverState = slots.getOrNull(saverSlot) ?: return false
        if (!rescuedState.hasSeat || !saverState.hasSeat) return false
        if (rescuedState.teamId != saverState.teamId) return false

        val matrixIdx = rescuedSlot + saverSlot * MAX_SESSION_SLOTS
        if (saveMatrix[matrixIdx]) return false
        saveMatrix[matrixIdx] = true
        stats[saverSlot].saves += 1
        return true
    }

    /**
     * 复活模式用：按阵营汇总 `(sum(kills) 降序, sum(deaths) 升序)` 判定胜负（对齐 CA.exe `sub_573A3B` / `sub_57342B`）。
     * 前两名分出高低则第 1 名阵营胜，否则平局。
     */
    fun resolveOutcomeByKills(slots: Array<BattleSlotState>): BattleSession.MatchOutcome {
        data class TeamScore(val teamId: Int, val kills: Int, val deaths: Int)

        val seated = slots.filter { it.hasSeat }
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
}
