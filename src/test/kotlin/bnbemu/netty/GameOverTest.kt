package bnbemu.netty

import bnbemu.CaptureFixtures
import bnbemu.handler.battle.BomberActionReq
import bnbemu.handler.battle.BomberEventReportReq
import bnbemu.packet.battle.BOMBER_STATE_DEATH_DROP
import bnbemu.packet.battle.BOMBER_STATE_DEATH_LIST
import bnbemu.packet.battle.ReviveBomber
import bnbemu.packet.battle.GameResult
import bnbemu.packet.battle.GameResultSlotSnapshot
import bnbemu.packet.battle.InitGameResult
import bnbemu.packet.battle.WINNER_TEAM_DRAW
import bnbemu.domain.PlayerProfile
import bnbemu.server.Room
import bnbemu.server.SlotMatchState
import bnbemu.service.PlayerService
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * 对局结束判定回归测试
 *
 * 触发结算的两条路径：
 *   1. 真实路径 —— C→S op 112 action=0x60（客户端自己判定"只剩一支队伍"，每帧重发）
 *   2. 兼容路径 —— C→S op 154 action=5（只对真人玩家成立：bomber+0x4D0 = m_selfidx 闸门）
 *
 * 结算包：S→C op 169 InitGameResult → op 150 GameResult。
 * 会打出 "XXX has been resurrected!"），只留给"复活币"道具用（BattleSession.reviveBomber）。
 */
class GameOverTest {

    private lateinit var ch: EmbeddedChannel
    private lateinit var cs: ClientSocket
    private lateinit var room: Room

    @BeforeEach
    fun setUp() {
        cs = ClientSocket()
        ch = EmbeddedChannel(cs)
        room = Room.enter(Room(executor = ch.eventLoop()))
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        room.battleConfig.resultReturnDelayMs = -1 // 避免前序用例调度的 BackToRoom 污染后续用例 (回房单测见 BackToRoomTest)

        // 练习房布局: slot 0 = 玩家, slot 1..7 = AI (见 CreateSessionReq)
        val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
        room.slots[0].assignHuman(tester.userId, cs)
        for (i in 1..7) {
            room.slots[i].assignClientAi(1) // 难度档回到抓包默认
        }
    }

    @AfterEach
    fun tearDown() {
        Room.leave()
        ch.finish()
    }

    // ---- 工具 ----

    /** 推进 EmbeddedEventLoop 虚拟时钟并执行所有到期定时任务与普通任务。 */
    private fun advanceMs(ms: Long = 0L) {
        if (ms > 0L) {
            ch.advanceTimeBy(ms, TimeUnit.MILLISECONDS)
        }
        repeat(3) {
            ch.runScheduledPendingTasks()
            ch.runPendingTasks()
        }
    }

    /** 确定性推进 EmbeddedEventLoop，直到结算包 op 150 发出或推进完 [maxAdvanceMs]。 */
    private fun collectSent(maxAdvanceMs: Long = 200L): List<PKT> {
        advanceMs(0L)
        if (drain().any { opcodeOf(it) == 150 }) return drain()
        if (maxAdvanceMs > 0L) {
            advanceMs(maxAdvanceMs)
        }
        return drain()
    }

    private fun drain(): List<PKT> {
        @Suppress("UNCHECKED_CAST")
        return ch.outboundMessages().toList() as List<PKT>
    }

    private fun encode(pkt: PKT): ByteBuf {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        return buf
    }

    // opcode 不写在包体里, 由 Codec 在写线时按包类名从 yaml 查出并前置 (见 OpcodeManager)
    private fun opcodeOf(pkt: PKT): Int = OpcodeManager.getSendOp(pkt::class.java)

    private fun bodyOf(pkt: PKT): ByteArray {
        val buf = encode(pkt)
        val body = ByteArray(buf.readableBytes())
        buf.readBytes(body)
        return body
    }

    // 3 度帧的字段都带混淆: Encode1 ^0x5A / Encode2 ^0xA569 / Encode4 ^0x96CA5395
    private fun dec1(b: Byte): Int = (b.toInt() and 0xFF) xor 0x5A

    /** 结算三连里的 op 150 的 winnerTeam 字段 */
    private fun winnerTeamOf(sent: List<PKT>): Int = dec1(bodyOf(sent.first { opcodeOf(it) == 150 })[1])

    // ---- 包编码 ----

    @Test
    fun testPacketClassesAreBoundToOpcodes() {
        assertEquals(169, OpcodeManager.getSendOp(InitGameResult(0, 0, 0)::class.java), "InitGameResult 必须是 op 169")
        assertEquals(150, OpcodeManager.getSendOp(GameResult(0, slots = CaptureFixtures.OP150_PRACTICE_SLOTS)::class.java), "GameResult 必须是 op 150")
        assertEquals(160, OpcodeManager.getSendOp(ReviveBomber(0)::class.java), "ReviveBomber 必须是 op 160")
    }

    // ---- 兼容路径: C→S op 154 action=5 ----

    @Test
    fun testKillAllEnemiesEndsMatchWithPlayerWin() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        // 逐个击杀 AI 1..7
        for (slot in 1..7) {
            battle.onBomberDie(slot)
            if (slot < 7) {
                assertFalse(
                    drain().any { opcodeOf(it) == 150 },
                    "还有 AI 存活时不得结算 (slot=$slot 阵亡后)"
                )
            }
        }

        val sent = collectSent()
        val ops = sent.map(::opcodeOf)
        assertTrue(ops.contains(169), "AI 全灭必须下发 op 169 InitGameResult, ops=$ops")
        assertTrue(ops.contains(150), "AI 全灭必须下发 op 150 GameResult, ops=$ops")
        assertEquals(0, winnerTeamOf(sent), "玩家胜利时 winnerTeam 必须为 0")
    }

    @Test
    fun testPlayerDeathStillEndsMatchWithAiWin() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(0)
        val sent = collectSent()
        val ops = sent.map(::opcodeOf)

        assertTrue(ops.contains(159), "必须先广播 op 159 BomberDie, ops=$ops")
        assertTrue(ops.contains(169) && ops.contains(150), "结算包缺失, ops=$ops")
        assertEquals(1, winnerTeamOf(sent), "AI 胜利时 winnerTeam 必须为 1")
    }

    @Test
    fun testMatchContinuesWhileBothSidesHaveSurvivors() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(1)
        battle.onBomberDie(2)
        advanceMs(120L)

        val ops = drain().map(::opcodeOf)
        assertTrue(ops.contains(159), "阵亡必须广播 op 159, ops=$ops")
        assertFalse(ops.contains(150), "双方都还有人时不得结算, ops=$ops")
        assertFalse(battle.gameOverSent)
    }

    @Test
    fun testDuplicateDeathReportIsIgnored() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(3)
        battle.onBomberDie(3) // 客户端 OnTick 重发 / 残流
        battle.onBomberDie(3)

        val ops = drain().map(::opcodeOf)
        assertEquals(1, ops.count { it == 159 }, "同一槽位重复阵亡上报只能广播一次, ops=$ops")
    }

    @Test
    fun testResultIsSentOnlyOnce() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(0)
        collectSent()
        val first = drain().count { opcodeOf(it) == 150 }
        assertEquals(1, first, "结算只能下发一次")

        // 迟到的其他阵亡上报不得再触发第二套结算
        battle.onBomberDie(4)
        advanceMs(120L)
        assertEquals(1, drain().count { opcodeOf(it) == 150 }, "结算后不得重复下发 op 150")
    }

    @Test
    fun testAliveStateIsResetOnNextMatch() {
        val battle1 = room.startGame()
        for (slot in 1..7) battle1.onBomberDie(slot)
        collectSent()
        assertTrue(battle1.gameOverSent, "第一局应当已结算")

        // 第二局: 创建全新的 BattleSession, 所有参战槽位重新复活, 计数与结算标志都要复位
        val battle2 = room.startGame()
        assertFalse(battle2.gameOverSent, "新一局必须清空结算标志")
        assertTrue(battle2.slotState(1)!!.isAlive && battle2.slotState(7)!!.isAlive, "新一局所有 AI 必须复活")
        assertTrue(battle2.slotState(0)!!.isAlive, "新一局玩家必须复活")

        ch.outboundMessages().clear()
        battle2.onBomberDie(1)
        advanceMs(120L)
        val ops = drain().map(::opcodeOf)
        assertTrue(ops.contains(159), "新一局首次阵亡上报不能被当成重复上报吞掉, ops=$ops")
        assertFalse(ops.contains(150))
    }

    @Test
    fun testUnknownSlotIsDropped() {
        val battle = room.startGame()
        ch.outboundMessages().clear()
        battle.onBomberDie(8)
        battle.onBomberDie(-1)
        assertTrue(drain().isEmpty(), "越界槽位不得广播也不得触发结算")
        assertFalse(battle.gameOverSent)
    }

    @Test
    fun testEmptySlotIsAlwaysOutOfMatch() {
        // slot 5 没座位
        room.slots[5].clear()
        val battle = room.startGame()
        assertEquals(SlotMatchState.OUT_OF_MATCH, battle.slotState(5)!!.matchState)
        assertEquals(SlotMatchState.ALIVE, battle.slotState(6)!!.matchState, "AI 槽必须是 ALIVE")
        assertFalse(battle.slotState(5)!!.isAlive)
        ch.outboundMessages().clear()

        // 空槽的错位/迟到阵亡上报必须被丢弃：不能给没有 bomber 的槽位广播 op 159
        battle.onBomberDie(5)
        assertTrue(drain().isEmpty(), "空槽阵亡上报不得广播 op 159")
        assertEquals(SlotMatchState.OUT_OF_MATCH, battle.slotState(5)!!.matchState, "空槽状态不得被上报改写")
        assertFalse(battle.gameOverSent)
    }

    @Test
    fun testDeathOnlyTransitionsFromAlive() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(2)
        assertEquals(SlotMatchState.DEAD, battle.slotState(2)!!.matchState)
        battle.onBomberDie(2)
        assertEquals(SlotMatchState.DEAD, battle.slotState(2)!!.matchState, "DEAD 是终态, 重复上报不得改变状态")
        assertEquals(1, drain().count { opcodeOf(it) == 159 }, "只有一次 ALIVE→DEAD 才广播")
    }

    @Test
    fun testPureHumanRoomDoesNotEndOnFirstDeath() {
        // 将来若开纯人类 PvP 房 (无 AI), 死一个人不能被误判成"AI 全灭"而立刻结算
        for (i in 1..7) room.slots[i].clear()
        val tester2 = PlayerService.registerProfile(PlayerProfile(userId = 2, username = "tester2", charName = "tester2"))
        room.slots[1].assignHuman(tester2.userId, cs)
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(0)
        advanceMs(120L)
        val ops = drain().map(::opcodeOf)
        assertTrue(ops.contains(159), "阵亡仍要广播 op 159, ops=$ops")
        assertFalse(ops.contains(150), "对手还活着时不得结算, ops=$ops")
        assertFalse(battle.gameOverSent)
    }

    // ---- 真实路径: C→S op 112 action=0x60 ----

    @Test
    fun testHandlerBindsOp112() {
        assertEquals("BomberActionReq", OpcodeManager.recvOps[112])
        assertSame(BomberActionReq, handlerArray[112])
    }

    /**
     * 实战日志原样样本: `3A A5 39 A7 6E`
     *   E1(0x3A ^ 0x5A = 0x60) → action 0x60 / slot 0
     *   E2(0xA539 ^ 0xA569 = 0x0050) → x = 80
     *   E2(0xA76E ^ 0xA569 = 0x0207) → y = 519
     */
    @Test
    fun testCapturedAction60BodyEndsMatchWithPlayerWin() {
        room.startGame()
        ch.outboundMessages().clear()

        val raw = byteArrayOf(0x3A, 0xA5.toByte(), 0x39, 0xA7.toByte(), 0x6E)
        val buf = Unpooled.wrappedBuffer(raw)
        with(BomberActionReq) {
            buf.handle(cs)
        }
        assertEquals(0, buf.readableBytes(), "5B body 必须被完整消费")

        val sent = collectSent()
        val ops = sent.map(::opcodeOf)
        assertTrue(ops.contains(169) && ops.contains(150), "结算包缺失, ops=$ops")
        assertEquals(0, winnerTeamOf(sent), "存活方是玩家槽 → winnerTeam = 0")
    }

    @Test
    fun testAction60DoesNotReplayDeathAnimation() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onLastTeamStanding(0)
        advanceMs(120L)

        val ops = drain().map(::opcodeOf)
        assertFalse(ops.contains(159), "AI 的死亡动画客户端本地已经播过, 不得再广播 op 159, ops=$ops")
        assertEquals(SlotMatchState.DEAD, battle.slotState(1)!!.matchState, "落败方要补记 DEAD")
        assertTrue(battle.slotState(0)!!.isAlive, "存活方保持 ALIVE")
    }

    @Test
    fun testRepeatedAction60EndsMatchOnlyOnce() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        // 客户端每帧重发, 实测一秒能来几百条
        repeat(50) { battle.onLastTeamStanding(0) }

        val sent = collectSent()
        assertEquals(1, sent.count { opcodeOf(it) == 150 }, "action=0x60 洪水只能触发一次结算")
        repeat(5) { battle.onLastTeamStanding(0) }
        advanceMs(120L)
        assertEquals(1, drain().count { opcodeOf(it) == 150 }, "结算后不得重复下发 op 150")
    }

    @Test
    fun testAction60FromAiSlotGivesAiWin() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        // 玩家先阵亡 (op154 action=5 只对真人成立, 这条路径仍然有效),
        // 之后客户端会替存活的 AI 发 action=0x60 —— 但结算此时早就发过了, 不能重发
        battle.onBomberDie(0)
        val first = collectSent()
        assertEquals(1, first.count { opcodeOf(it) == 150 }, "玩家阵亡立刻结算")
        assertEquals(1, winnerTeamOf(first), "AI 胜, winnerTeam=1")

        ch.outboundMessages().clear()
        battle.onLastTeamStanding(3)
        advanceMs(120L)
        assertTrue(drain().isEmpty(), "已经结算过, 迟到的 action=0x60 不得再下发任何包")
    }

    @Test
    fun testAction60FromEmptySlotIsIgnored() {
        // slot 5 是空槽
        room.slots[5].clear()
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onLastTeamStanding(5)

        advanceMs(120L)
        assertTrue(drain().isEmpty(), "空槽的错位上报不得触发结算")
        assertFalse(battle.gameOverSent)
    }

    @Test
    fun testBomberDieBroadcastsDeathListToo() {        // 阵亡 = op159（状态 17/清队伍桶，实测无音效）+ op146 state5 死亡名单（摘除 + 音效 0x2A）
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(1)
        val sent = drain()
        val ops = sent.map(::opcodeOf)
        assertEquals(1, ops.count { it == 159 }, "先发 op 159, ops=$ops")
        val list = sent.firstOrNull { opcodeOf(it) == 146 }
        assertNotNull(list, "必须同时下发死亡名单, ops=$ops")
        val body = bodyOf(list!!)
        assertEquals(BOMBER_STATE_DEATH_LIST, dec1(body[0]) shr 4, "state 必须是 5")
        assertEquals(1, dec1(body[5]), "名单里 1 个槽位")
        assertEquals(1, dec1(body[6]), "槽位 1")
        assertTrue(ops.indexOf(159) < ops.indexOf(146), "159 必须在名单之前（名单摘掉 bomber 后 159 会提前返回）")
    }

    // ---- 结果页字段（2026-11-08 逆向定案，见 packet/room/GameResult.kt 注释） ----

    private fun dec2(b: ByteArray, off: Int): Int =
        (((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)) xor 0xA569

    private fun dec4(b: ByteArray, off: Int): Int {
        var v = 0
        for (i in 0 until 4) v = (v shl 8) or (b[off + i].toInt() and 0xFF)
        return v xor 0x96CA5395.toInt()
    }

    @Test
    fun testGameResultResultScreenFields() {
        // 玩家胜：真人 = WIN 帧、AI = LOSE 帧；gameType 必须 0
        val body = bodyOf(GameResult(winnerTeam = 0, delayMs = 2000, slots = CaptureFixtures.OP150_PRACTICE_SLOTS))
        assertEquals(119, body.size, "op150 包体长度必须仍是 119B")
        assertEquals(0, dec1(body[0]), "header.gameType 必须 0 —— 非 0 会多盖一个 MISSION PERFECT!! 印章")
        assertEquals(0, dec1(body[1]), "header.winnerTeam = 0 (玩家胜)")

        // Human 槽从 body[11] 开始，各字段偏移与 0x00541205 的读取顺序一致
        val human = 11
        assertEquals(1, dec1(body[human]), "slotType = 1 (Human)")
        assertEquals(0, dec1(body[human + 5]), "胜方 +68 = YOU WIN 帧(0)")
        assertEquals(0, dec2(body, human + 31), "+124 战前 EXP 进度")
        assertEquals(50, dec2(body, human + 33), "+128 战后 EXP 进度 (=EXP% 列数据源)")
        assertEquals(5, dec2(body, human + 35), "+132 房间槽位 / CUserMap 玩家等级必须保留 (>=1)")
        assertEquals(5, dec2(body, human + 37), "+136 CUserDynamicInfo 战后等级必须保留 (>=1)，写 0 会导致回房触发 InvalidLevelPlayGame")
        assertEquals(100, dec4(body, human + 49), "+152 LUCCI 列")

        // 第一个 AI 槽：输的一方必须是 LOSE 帧，写 0 会显示成 "YOU WIN!!"
        val ai = human + 64
        assertEquals(2, dec1(body[ai]), "slotType = 2 (AI)")
        assertEquals(2, dec1(body[ai + 1]), "败方 +68 = LOSE 帧(2)")
    }

    @Test
    fun testGameResultAiWinSwapsFrames() {
        // AI 胜：真人 = LOSE 帧、AI = WIN 帧
        val body = bodyOf(GameResult(winnerTeam = 1, slots = CaptureFixtures.OP150_PRACTICE_SLOTS))
        assertEquals(2, dec1(body[11 + 5]), "玩家阵亡 → 真人 +68 = LOSE 帧(2)")
        assertEquals(0, dec1(body[11 + 64 + 1]), "AI 胜 → AI 槽 +68 = WIN 帧(0)")
        assertEquals(1, dec1(body[1]), "header.winnerTeam = 1 (AI 胜)")
    }

    // ---- 结算奖励: 输的一档必须低于赢的一档 ----

    @Test
    fun testWinRewards() {
        val battle = room.startGame()
        ch.outboundMessages().clear()
        battle.onLastTeamStanding(0)

        val sent = collectSent()
        val body = bodyOf(sent.first { opcodeOf(it) == 150 })
        assertEquals(room.battleConfig.winExpAfter, dec2(body, 11 + 33), "玩家胜 → +128 EXP = winExpAfter")
        assertEquals(room.battleConfig.winLucci, dec4(body, 11 + 49), "玩家胜 → +152 LUCCI = winLucci")
        assertTrue(room.battleConfig.loseExpAfter < room.battleConfig.winExpAfter, "失败 EXP 必须低于胜利")
        assertTrue(room.battleConfig.loseLucci < room.battleConfig.winLucci, "失败 LUCCI 必须低于胜利")
    }

    @Test
    fun testLoseRewardsAreLower() {
        val battle = room.startGame()
        ch.outboundMessages().clear()
        battle.onBomberDie(0) // 玩家阵亡 → AI 胜

        val sent = collectSent()
        val body = bodyOf(sent.first { opcodeOf(it) == 150 })
        assertEquals(1, dec1(body[1]), "AI 胜")
        assertEquals(room.battleConfig.loseExpAfter, dec2(body, 11 + 33), "AI 胜 → 玩家 +128 EXP = loseExpAfter")
        assertEquals(room.battleConfig.loseLucci, dec4(body, 11 + 49), "AI 胜 → 玩家 +152 LUCCI = loseLucci")
    }

    @Test
    fun testGameResultPreservesCustomPlayerLevelAndClampsZero() {
        val human = 11
        val leveled = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester", level = 12))
        room.slots[0].assignHuman(leveled.userId, cs)
        val body12 = bodyOf(GameResult(winnerTeam = 1, slots = room.resultSlotSnapshots()))
        assertEquals(12, dec2(body12, human + 35), "+132 必须写入 PlayerProfile.level")
        assertEquals(12, dec2(body12, human + 37), "+136 必须写入 PlayerProfile.level")

        // 即使 PlayerProfile.level 异常为 0，也必须钳制到 >= 1，防止 CUserDynamicInfo 等级被写成 0 触发 sub_67CAC3(1) 踢回大厅
        val zeroSlots = listOf(GameResultSlotSnapshot.Human(level = 0)) + List(7) { GameResultSlotSnapshot.Ai(1) }
        val bodyClamped = bodyOf(GameResult(winnerTeam = 1, slots = zeroSlots))
        assertTrue(dec2(bodyClamped, human + 35) >= 1, "+132 绝不可为 0")
        assertTrue(dec2(bodyClamped, human + 37) >= 1, "+136 绝不可为 0")
    }

    // ---- 平局：同时全灭 & 超时自动结束 ----

    @Test
    fun testGameResultDrawEncodesDrawFrames() {
        for (wt in listOf(WINNER_TEAM_DRAW, -1)) {
            val body = bodyOf(GameResult(winnerTeam = wt, slots = CaptureFixtures.OP150_PRACTICE_SLOTS))
            assertEquals(WINNER_TEAM_DRAW, dec1(body[1]), "平局 header.winnerTeam 必须是 0xFF")
            assertEquals(3, dec1(body[11 + 5]), "平局真人 +68 必须是 DRAW 帧(3)")
            assertEquals(3, dec1(body[11 + 64 + 1]), "平局 AI +68 必须是 DRAW 帧(3)")
        }
    }

    @Test
    fun testSimultaneousWipeoutHumanThenAiYieldsDraw() {
        // 1v1 练习房：缓冲期内人类先死、紧接着最后一名 AI 也死 → 升级为平局
        for (i in 2..7) room.slots[i].clear()
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 80L)
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(0)
        battle.onBomberDie(1)

        val sent = collectSent()
        val ops = sent.map(::opcodeOf)
        assertTrue(ops.contains(169) && ops.contains(150), "必须下发结算包, ops=$ops")
        assertEquals(1, sent.count { opcodeOf(it) == 150 }, "只下发一次 op 150")
        val body = bodyOf(sent.first { opcodeOf(it) == 150 })
        assertEquals(WINNER_TEAM_DRAW, dec1(body[1]), "同时全灭必须判平局 (0xFF)")
        assertEquals(3, dec1(body[11 + 5]), "平局真人 +68 = DRAW(3)")
        assertEquals(3, dec1(body[11 + 64 + 1]), "平局 AI +68 = DRAW(3)")
        assertEquals(room.battleConfig.drawExpAfter, dec2(body, 11 + 33), "平局 EXP = drawExpAfter")
        assertEquals(room.battleConfig.drawLucci, dec4(body, 11 + 49), "平局 LUCCI = drawLucci")
    }

    @Test
    fun testSimultaneousWipeoutAiThenHumanYieldsDraw() {
        // 1v1 练习房：缓冲期内最后一名 AI 先死、紧接着人类也死 → 升级为平局
        for (i in 2..7) room.slots[i].clear()
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 80L)
        val battle = room.startGame()
        ch.outboundMessages().clear()

        battle.onBomberDie(1)
        battle.onBomberDie(0)

        val sent = collectSent()
        assertEquals(1, sent.count { opcodeOf(it) == 150 }, "只下发一次 op 150")
        val body = bodyOf(sent.first { opcodeOf(it) == 150 })
        assertEquals(WINNER_TEAM_DRAW, dec1(body[1]), "同时全灭必须判平局 (0xFF)")
        assertEquals(3, dec1(body[11 + 5]), "平局真人 +68 = DRAW(3)")
        assertEquals(3, dec1(body[11 + 64 + 1]), "平局 AI +68 = DRAW(3)")
    }

    @Test
    fun testMatchTimeoutEndsWithDraw() {
        assertEquals(180_000L, room.battleConfig.sim.matchTimeoutMs, "默认对局时限必须是 3 分钟 (180,000ms)")
        room.battleConfig.sim = room.battleConfig.sim.copy(matchTimeoutMs = 60L)
        val battle = room.startGame()
        ch.outboundMessages().clear()

        val sent = collectSent(maxAdvanceMs = 200L)
        val ops = sent.map(::opcodeOf)
        assertTrue(ops.contains(169), "超时必须下发 op 169 InitGameResult, ops=$ops")
        assertTrue(ops.contains(150), "超时必须下发 op 150 GameResult, ops=$ops")
        assertEquals(1, sent.count { opcodeOf(it) == 150 }, "超时只能下发一次 op 150")

        val body = bodyOf(sent.first { opcodeOf(it) == 150 })
        assertEquals(WINNER_TEAM_DRAW, dec1(body[1]), "超时必须判平局 (0xFF)")
        assertEquals(3, dec1(body[11 + 5]), "超时真人 +68 = DRAW(3)")
        assertEquals(3, dec1(body[11 + 64 + 1]), "超时 AI +68 = DRAW(3)")
        assertEquals(room.battleConfig.drawExpAfter, dec2(body, 11 + 33), "超时 EXP = drawExpAfter")
        assertEquals(room.battleConfig.drawLucci, dec4(body, 11 + 49), "超时 LUCCI = drawLucci")

        // 超时结算后迟到的死亡与只剩一队上报均不得再发包
        ch.outboundMessages().clear()
        battle.onBomberDie(0)
        battle.onLastTeamStanding(0)
        advanceMs(100L)
        assertTrue(drain().isEmpty(), "超时结算后迟到上报不得再发任何包")
    }

    // ---- 对局结算写回 PlayerProfile（战绩、金币、经验与升级） ----

    @Test
    fun testMatchSettlementUpdatesPlayerProfileOnWinLoseAndDraw() {
        val profile = PlayerService.registerProfile(PlayerProfile(userId = 1001, username = "settler", charName = "settler", level = 5, exp = 0, lucci = 1000))
        room.slots[0].assignHuman(profile.userId, cs)

        // 1. 胜利
        val battle1 = room.startGame()
        ch.outboundMessages().clear()
        battle1.onLastTeamStanding(0)
        val sent1 = collectSent()
        val body1 = bodyOf(sent1.first { opcodeOf(it) == 150 })
        assertEquals(1, profile.win)
        assertEquals(0, profile.lose)
        assertEquals(0, profile.draw)
        assertEquals(1000 + room.battleConfig.winLucci, profile.lucci)
        assertEquals(room.battleConfig.winExpAfter, profile.exp)
        assertEquals(0, dec2(body1, 11 + 31), "战前 EXP=0")
        assertEquals(room.battleConfig.winExpAfter, dec2(body1, 11 + 33), "战后 EXP=winExpAfter")
        assertEquals(1, dec1(body1[11 + 40]), "op150 +240 win 必须反映战后胜场")

        // 2. 失败
        val battle2 = room.startGame()
        ch.outboundMessages().clear()
        battle2.onBomberDie(0)
        collectSent()
        assertEquals(1, profile.win)
        assertEquals(1, profile.lose)
        assertEquals(1000 + room.battleConfig.winLucci + room.battleConfig.loseLucci, profile.lucci)
        assertEquals(room.battleConfig.winExpAfter + room.battleConfig.loseExpAfter, profile.exp)

        // 3. 平局
        room.battleConfig.sim = room.battleConfig.sim.copy(matchTimeoutMs = 40L)
        room.startGame()
        ch.outboundMessages().clear()
        collectSent()
        assertEquals(1, profile.win)
        assertEquals(1, profile.lose)
        assertEquals(1, profile.draw)
        assertEquals(
            1000 + room.battleConfig.winLucci + room.battleConfig.loseLucci + room.battleConfig.drawLucci,
            profile.lucci,
        )
    }

    @Test
    fun testMatchSettlementHandlesLevelUpExpWraparound() {
        val profile = PlayerService.registerProfile(PlayerProfile(userId = 1002, username = "leveler", charName = "leveler", level = 5, exp = 970, lucci = 500))
        room.slots[0].assignHuman(profile.userId, cs)

        val battle = room.startGame()
        ch.outboundMessages().clear()
        battle.onLastTeamStanding(0)
        val sent = collectSent()
        val body = bodyOf(sent.first { opcodeOf(it) == 150 })

        val expectedExpAfter = (970 + room.battleConfig.winExpAfter) % 1000
        assertEquals(6, profile.level, "跨 1000 经验必须升级")
        assertEquals(expectedExpAfter, profile.exp)
        assertEquals(970, dec2(body, 11 + 31), "+124 战前 EXP 进度 = 970")
        assertEquals(expectedExpAfter, dec2(body, 11 + 33), "+128 战后 EXP 进度应回卷为升级后余数")
        assertEquals(6, dec2(body, 11 + 35), "+132 房间槽位等级必须为战后等级 6")
        assertEquals(6, dec2(body, 11 + 37), "+136 CUserDynamicInfo 等级必须为战后等级 6")
    }

    @Test
    fun testBomberDieWithEatenItemsBroadcastsOp146State4AndPlacesItemsOnBoard() {
        room.battleConfig.sim = room.battleConfig.sim.copy(deathDropPercent = 100)
        val battle = room.startGame()
        // 清理测试格上的默认炸箱/阻挡，保证至少有可用空地与初始道具放置格
        battle.sim.board.onBoxDestroyed(1, 2)
        battle.sim.board.onBoxDestroyed(1, 3)
        battle.sim.board.onBoxDestroyed(2, 2)
        battle.sim.board.onBoxDestroyed(2, 3)
        assertTrue(battle.sim.board.addGroundItem(itemSeq = 10, row = 1, col = 2, itemType = 0, nowMs = 0L))
        assertTrue(battle.sim.board.addGroundItem(itemSeq = 11, row = 1, col = 3, itemType = 1, nowMs = 0L))
        // slot 0 为 Human，模拟 PvP 模式收到过 UDP 实时像素坐标后，走 op 146 state=4 爆落逻辑
        battle.onHumanUdpMove(slotId = 0, posX = 120, posY = 159, action = 0)
        assertTrue(battle.eatGroundItem(slotId = 0, row = 1, col = 2, itemSeq = 10, itemType = 0))
        assertTrue(battle.eatGroundItem(slotId = 0, row = 1, col = 3, itemSeq = 11, itemType = 1))
        ch.outboundMessages().clear()

        battle.onBomberDie(0)
        val sent = drain()
        val ops = sent.map(::opcodeOf)
        assertEquals(1, ops.count { it == 159 }, "必须先发 op 159 BomberDie, ops=$ops")
        val dropPkt = sent.firstOrNull { opcodeOf(it) == 146 }
        assertNotNull(dropPkt, "Human 有 UDP 实时坐标且吃过道具时必须下发 op 146 state=4, ops=$ops")
        assertTrue(ops.indexOf(159) < ops.indexOf(146), "op 159 必须在 op 146 state=4 之前")

        val body = bodyOf(dropPkt!!)
        val header = dec1(body[0])
        assertEquals(BOMBER_STATE_DEATH_DROP, header shr 4, "有吃过道具时 state 必须是 4")
        assertEquals(0, header and 0x0F, "槽位必须是 0")
        assertEquals(120, dec2(body, 1), "op 146 state=4 的 x 必须取自最新 UDP 像素坐标")
        assertEquals(159, dec2(body, 3), "op 146 state=4 的 y 必须取自最新 UDP 像素坐标")
        assertEquals(0xFF, dec1(body[5]), "无指定击杀者时 killerSlot 应为 0xFF")
        val count = dec1(body[6])
        assertEquals(2, count, "100% 爆率下应爆出 2 件道具")

        val droppedSeqs = mutableSetOf<Int>()
        for (i in 0 until count) {
            val base = 7 + i * 4
            val row = dec1(body[base])
            val col = dec1(body[base + 1])
            val seq = dec2(body, base + 2)
            droppedSeqs += seq
            assertEquals(seq, battle.sim.board.itemSeqAt(row, col), "协议落点 ($row,$col) 必须与服务端棋盘一致")
        }
        assertEquals(setOf(10, 11), droppedSeqs)
    }

    @Test
    fun testHumanDeathWithoutUdpPoseUsesOp146State5AndOp295DynamicItemDrop() {
        room.battleConfig.sim = room.battleConfig.sim.copy(deathDropPercent = 100)
        val battle = room.startGame()
        battle.sim.board.onBoxDestroyed(1, 2)
        battle.sim.board.onBoxDestroyed(1, 3)
        battle.sim.board.onBoxDestroyed(2, 2)
        battle.sim.board.onBoxDestroyed(2, 3)
        assertTrue(battle.sim.board.addGroundItem(itemSeq = 10, row = 1, col = 2, itemType = 0, nowMs = 0L))
        assertTrue(battle.sim.board.addGroundItem(itemSeq = 11, row = 1, col = 3, itemType = 1, nowMs = 0L))
        // 模拟本地 AI 模式：仅在放泡时上报过网格坐标，未走 UDP 实时上报像素坐标
        battle.updateSlotGrid(slotId = 0, gridX = 5, gridY = 6)
        assertTrue(battle.eatGroundItem(slotId = 0, row = 1, col = 2, itemSeq = 10, itemType = 0))
        assertTrue(battle.eatGroundItem(slotId = 0, row = 1, col = 3, itemSeq = 11, itemType = 1))
        ch.outboundMessages().clear()

        battle.onBomberDie(0)
        val sent = drain()
        val ops = sent.map(::opcodeOf)
        assertEquals(1, ops.count { it == 159 }, "必须先发 op 159 BomberDie, ops=$ops")
        val statePkt = sent.firstOrNull { opcodeOf(it) == 146 }
        assertNotNull(statePkt, "未启用 UDP 的 Human 死亡必须下发 op 146 state=5, ops=$ops")
        assertTrue(ops.indexOf(159) < ops.indexOf(146), "op 159 必须在 op 146 state=5 之前")

        val stateBody = bodyOf(statePkt!!)
        val header = dec1(stateBody[0])
        assertEquals(5, header shr 4, "未启用 UDP 的 Human 必须使用 op 146 state=5 以避免瞬移")
        assertEquals(0, header and 0x0F, "槽位必须是 0")

        val dropPkts = sent.filter { opcodeOf(it) == 295 }
        assertEquals(2, dropPkts.size, "应改用 op 295 DynamicItemDrop 下发 2 件爆落道具, ops=$ops")
        assertTrue(ops.indexOf(146) < ops.indexOf(295), "op 295 应在 op 146 之后下发")
    }

    @Test
    fun testClientAiDeathWithEatenItemsUsesOp146State5AndOp295DynamicItemDrop() {
        room.battleConfig.sim = room.battleConfig.sim.copy(deathDropPercent = 100)
        val battle = room.startGame()
        battle.sim.board.onBoxDestroyed(1, 2)
        battle.sim.board.onBoxDestroyed(1, 3)
        battle.sim.board.onBoxDestroyed(2, 2)
        battle.sim.board.onBoxDestroyed(2, 3)
        assertTrue(battle.sim.board.addGroundItem(itemSeq = 10, row = 1, col = 2, itemType = 0, nowMs = 0L))
        assertTrue(battle.sim.board.addGroundItem(itemSeq = 11, row = 1, col = 3, itemType = 1, nowMs = 0L))
        // slot 1 为 ClientAi，使用旧的 op 146 state=5 + op 295 DynamicItemDrop
        assertTrue(battle.eatGroundItem(slotId = 1, row = 1, col = 2, itemSeq = 10, itemType = 0))
        assertTrue(battle.eatGroundItem(slotId = 1, row = 1, col = 3, itemSeq = 11, itemType = 1))
        ch.outboundMessages().clear()

        battle.onBomberDie(1)
        val sent = drain()
        val ops = sent.map(::opcodeOf)
        assertEquals(1, ops.count { it == 159 }, "必须先发 op 159 BomberDie, ops=$ops")
        val statePkt = sent.firstOrNull { opcodeOf(it) == 146 }
        assertNotNull(statePkt, "ClientAi 死亡必须下发 op 146 state=5, ops=$ops")
        assertTrue(ops.indexOf(159) < ops.indexOf(146), "op 159 必须在 op 146 state=5 之前")

        val stateBody = bodyOf(statePkt!!)
        val header = dec1(stateBody[0])
        assertEquals(5, header shr 4, "ClientAi 必须使用旧的 op 146 state=5")
        assertEquals(1, header and 0x0F, "槽位必须是 1")

        val dropPkts = sent.filter { opcodeOf(it) == 295 }
        assertEquals(2, dropPkts.size, "ClientAi 爆落 2 件不同类型道具应各发一条 op 295 DynamicItemDrop, ops=$ops")
        assertTrue(ops.indexOf(146) < ops.indexOf(295), "op 295 应在 op 146 之后下发")

        val droppedBySeq = mutableMapOf<Int, Int>()
        for (pkt in dropPkts) {
            val body = bodyOf(pkt)
            val itemId = dec1(body[0])
            val sourceX = dec2(body, 1)
            val sourceY = dec2(body, 3)
            val count = dec1(body[5])
            assertEquals(1, count)
            val itemSeq = dec2(body, 6)
            val row = dec1(body[8])
            val col = dec1(body[9])
            assertEquals(col * 40 + 20, sourceX)
            assertEquals(row * 40 + 39, sourceY)
            assertEquals(itemSeq, battle.sim.board.itemSeqAt(row, col), "op 295 落点 ($row,$col) 必须与服务端棋盘一致")
            assertEquals(itemId, battle.sim.board.itemTypeAt(row, col), "op 295 itemId 必须与服务端棋盘道具类型一致")
            droppedBySeq[itemSeq] = itemId
        }
        assertEquals(mapOf(10 to 0, 11 to 1), droppedBySeq)
    }

    @Test
    fun testAllocateDynamicItemSeqInvalidatesStaleEatenRecord() {
        room.battleConfig.sim = room.battleConfig.sim.copy(deathDropPercent = 100)
        val battle = room.startGame()
        battle.sim.board.onBoxDestroyed(1, 2)
        val seq = battle.allocateDynamicItemSeq()
        assertTrue(battle.sim.board.addGroundItem(itemSeq = seq, row = 1, col = 2, itemType = 1, nowMs = 0L))
        assertTrue(battle.eatGroundItem(slotId = 1, row = 1, col = 2, itemSeq = seq, itemType = 1))
        assertEquals(1, battle.sim.slots[1].eatenItemCount)

        // 模拟整轮复用回到同一动态 seq
        var reallocated = -1
        for (i in 0 until 500) {
            val next = battle.allocateDynamicItemSeq()
            if (next == seq) {
                reallocated = next
                break
            }
        }
        assertEquals(seq, reallocated)
        assertEquals(0, battle.sim.slots[1].eatenItemCount, "动态序号再次分配后，旧槽位的已吃记录必须失效")
    }

    @Test
    fun testOp154Action5GinsengEndDoesNotKillBomber() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        // 模拟 Wild Ginseng（人参）15 秒到期：C→S op 154 (slotId=0, action=5)
        val ginsengEndBuf = Unpooled.buffer()
        SendPacketBase(ginsengEndBuf).apply {
            Encode2(0)
            Encode2(5)
        }
        with(BomberEventReportReq) { ginsengEndBuf.handle(cs) }

        assertEquals(0, ginsengEndBuf.readableBytes(), "op 154 action=5 字节应完全消费")
        assertEquals(SlotMatchState.ALIVE, battle.slotStates[0].matchState, "人参到期上报不得把玩家置死")
        assertTrue(drain().isEmpty(), "人参到期不得广播 BomberDie / BomberDeathList 或触发结算")
    }

    @Test
    fun testOp112Action40DeathReportKillsClientAiAndBroadcastsDeathSoundPackets() {
        val battle = room.startGame()
        ch.outboundMessages().clear()

        // 模拟原版客户端练习模式击杀本地 AI (slot 1)：C→S op 112 action=0x40
        // E1(0x40|slot) + E2(posX) + E2(posY) + E1(killerSlot) + E1(count) + count × [E1(row), E1(col), E2(itemSeq)]
        val deathReportBuf = Unpooled.buffer()
        SendPacketBase(deathReportBuf).apply {
            Encode1(0x40 or 1)
            Encode2(424)
            Encode2(439)
            Encode1(0)  // killerSlot = 0 (人类玩家)
            Encode1(1)  // dropCount = 1
            Encode1(7)  // dropRow
            Encode1(0)  // dropCol
            Encode2(8)  // itemSeq
        }
        with(BomberActionReq) { deathReportBuf.handle(cs) }

        assertEquals(0, deathReportBuf.readableBytes(), "op 112 action=0x40 字节应完全消费")
        assertEquals(SlotMatchState.DEAD, battle.slotStates[1].matchState, "op 112 action=0x40 必须将本地 AI 置死")
        val ops = drain().map(::opcodeOf)
        assertEquals(listOf(159, 146), ops, "击杀本地 AI 应按序广播 op 159 + op 146 以触发客户端 0x2A 死亡音效")
    }
}
