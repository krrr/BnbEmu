package bnbemu.netty

import bnbemu.domain.PlayerProfile
import bnbemu.handler.battle.BomberActionReq
import bnbemu.handler.battle.SurvivalReviveReq
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.handler.room.SelectColorReq
import bnbemu.handler.room.StartGameReq
import bnbemu.packet.ClientStage
import bnbemu.packet.battle.GameResult
import bnbemu.packet.battle.GameResultSlotSnapshot
import bnbemu.packet.battle.SurvivalReviveSchedule
import bnbemu.packet.battle.SurvivalScoreSync
import bnbemu.packet.battle.WINNER_TEAM_DRAW
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.packet.lobby.SESSION_TYPE_PRACTICE
import bnbemu.packet.lobby.SESSION_TYPE_REVIVAL
import bnbemu.server.BattleSession
import bnbemu.server.Room
import bnbemu.server.RoomMode
import bnbemu.server.SlotMatchState
import bnbemu.server.SlotOccupant
import bnbemu.server.SurvivalBattleController
import bnbemu.server.bomber
import bnbemu.server.color
import bnbemu.service.PlayerService
import bnbemu.service.player
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class SurvivalRevivalModeTest {

    private lateinit var roomCh: EmbeddedChannel

    @BeforeEach
    fun setUp() {
        roomCh = EmbeddedChannel()
        Room.enter(Room(executor = roomCh.eventLoop()))
    }

    @AfterEach
    fun tearDown() {
        Room.current?.battle?.destroy()
        Room.leave()
        roomCh.finish()
    }

    private fun newClient(userId: Int = 9701, bomber: Int = 1): Pair<EmbeddedChannel, ClientSocket> {
        val ch = EmbeddedChannel()
        val client = ClientSocket()
        ch.pipeline().addLast(client)
        val user = PlayerService.registerProfile(
            PlayerProfile(userId = userId, username = "revival_$userId", charName = "reviver", bomber = bomber)
        )
        client.playerId = user.userId
        return ch to client
    }

    private fun drainOutbound(ch: EmbeddedChannel): List<Pair<Int, ByteBuf>> {
        val result = mutableListOf<Pair<Int, ByteBuf>>()
        while (true) {
            val pkt = ch.readOutbound<PKT>() ?: break
            val buf = Unpooled.buffer()
            pkt.encode(SendPacketBase(buf))
            val op = OpcodeManager.getSendOp(pkt::class.java)
            result += op to buf
        }
        return result
    }

    private fun encodePacket(block: SendPacketBase.() -> Unit): ByteBuf {
        val buf = Unpooled.buffer()
        SendPacketBase(buf).block()
        return buf
    }

    private fun hexToBytes(hex: String): ByteArray =
        hex.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `test opcodes and RoomMode mapping for SESSION_TYPE_REVIVAL`() {
        assertEquals(10, SESSION_TYPE_REVIVAL)
        assertEquals(154, OpcodeManager.getSendOp(SurvivalScoreSync(1, 0, 1, 1, 0)::class.java))
        assertEquals(161, OpcodeManager.getSendOp(SurvivalReviveSchedule(1, 2, 1000)::class.java))
        assertEquals("SurvivalReviveReq", OpcodeManager.recvOps[144])
        assertEquals(SurvivalReviveReq, handlerArray[144])

        assertEquals(RoomMode.REVIVAL, RoomMode.fromSession(SESSION_TYPE_REVIVAL))
        assertEquals(RoomMode.NORMAL_PVP, RoomMode.fromSession(SESSION_TYPE_NORMAL))
        assertEquals(RoomMode.PRACTICE, RoomMode.fromSession(SESSION_TYPE_PRACTICE))
        // 未知非练习房型不再静默掉回练习模式
        assertEquals(RoomMode.NORMAL_PVP, RoomMode.fromSession(11))
        // Free 规则 (sessionMode=0) 创建普通房 / 复活房同样按 sessionType 判定，不误判为练习房
        assertEquals(RoomMode.NORMAL_PVP, Room().apply { sessionMode = 0; sessionType = SESSION_TYPE_NORMAL }.mode)
        assertEquals(RoomMode.REVIVAL, Room().apply { sessionMode = 0; sessionType = SESSION_TYPE_REVIVAL }.mode)
    }

    @Test
    fun `test real capture CreateSessionReq hex creates REVIVAL PvP room`() {
        val (ch, client) = newClient(userId = 9702, bomber = 1)

        // 真实 EN 客户端建 Revival 房抓包 payload (29B):
        // name="Everyone welcome!", pwd="", mode=1, players=1, bombers=[1], sessionType=10, ruleId=0
        val rawHex = "A5 78 E4 AF 25 D0 F3 A4 3C EC FA AF 24 B5 F3 A7 3C F6 7B A5 69 5B 5B 5B 50 96 CA 53 95"
        val req = Unpooled.wrappedBuffer(hexToBytes(rawHex))
        with(CreateSessionReq) { req.handle(client) }
        assertEquals(0, req.readableBytes(), "CreateSessionReq 应完整消费 29B")

        val created = Room.current!!
        assertEquals(RoomMode.REVIVAL, created.mode)
        assertTrue(created.isRevivalMode)
        assertTrue(created.isPvpRoom)
        assertEquals(SESSION_TYPE_REVIVAL, created.sessionType)
        assertEquals(1, created.sessionMode)
        assertEquals("Everyone welcome!", created.name)
        assertEquals("", created.password)
        assertEquals(listOf(1), created.localBombers)
        assertEquals(ClientStage.Room.value, client.stage)

        // 房间布局走 PvP（无客户端本地 AI），不发 op 103
        assertTrue(created.slots[0].occupant is SlotOccupant.Human)
        assertTrue(created.slots.none { it.occupant is SlotOccupant.ClientAi })

        val packets = drainOutbound(ch)
        val ops = packets.map { it.first }
        assertFalse(103 in ops, "Revival PvP 房绝不发送练习/激战用 op 103")

        val op83 = packets.first { it.first == 83 }.second
        assertEquals(0, op83.Decode1) // result=OK
        assertEquals(0, op83.Decode1) // flag
        assertEquals(created.sessionId, op83.Decode2)
        assertEquals(SESSION_TYPE_REVIVAL, op83.Decode1) // sessionType=10 原样回显
        assertEquals(0, op83.Decode1)

        // Revival 房选色应回 3B 扩展版 op 104（CPrepareStage 舞台）
        val colorReq = encodePacket { Encode1((0 shl 4) or 3) }
        with(SelectColorReq) { colorReq.handle(client) }
        val colorPkts = drainOutbound(ch)
        assertEquals(listOf(104), colorPkts.map { it.first })
        assertEquals(3, colorPkts[0].second.readableBytes())
        assertEquals(3, created.slots[0].color.toInt())
    }

    @Test
    fun `test Revival StartGame sends gameOptions 10 and timerASec 120 and mounts SurvivalBattleController`() {
        val (ch, client) = newClient(userId = 9703, bomber = 1)
        val createReq = encodePacket {
            EncodeCipherStr("Revival Arena")
            EncodeCipherStr("")
            Encode1(1)
            Encode1(1)
            Encode1(1)
            Encode1(SESSION_TYPE_REVIVAL)
            Encode4(0)
        }
        with(CreateSessionReq) { createReq.handle(client) }
        drainOutbound(ch)

        val created = Room.current!!
        created.slots[0].color = 0
        // 确保有对手队伍（若默认配置未自动补 Bot 则手动加一个敌对服务端 Bot）
        if (created.slots.none { it.occupant is SlotOccupant.ServerBot }) {
            assertNotNull(created.addServerBot(color = 1, broadcast = false))
        }
        drainOutbound(ch)

        val startReq = encodePacket {
            Encode4(created.mapId)
            Encode2(created.themeId)
            Encode1(0)
            Encode4(created.mapId)
            Encode1(0)
            Encode4(0)
        }
        with(StartGameReq) { startReq.handle(client) }

        val packets = drainOutbound(ch)
        val op112 = packets.first { it.first == 112 }.second
        op112.Decode4 // randomSeed
        op112.Decode2 // themeId
        op112.DecodeCipherStr // mapName
        op112.Decode4 // mapId
        assertEquals(SESSION_TYPE_REVIVAL, op112.Decode1, "op 112 gameOptions 必须为 10")

        val op136 = packets.first { it.first == 136 }.second
        op136.Decode4 // clockBaseMs
        op136.Decode4 // sessionKey
        assertEquals(SurvivalBattleController.MATCH_DURATION_SEC, op136.Decode4, "op 136 timerASec 必须为 120 秒")

        val battle = created.battle
        assertNotNull(battle)
        assertNotNull(battle!!.survival)
        assertEquals(SurvivalBattleController.MATCH_DURATION_MS, battle.config.sim.matchTimeoutMs)
        assertFalse(battle.config.sim.enableAutoOutcome)
    }

    @Test
    fun `test Revival death syncs score and schedules revive without ending match, then revives on op144 and timeout wins by kills`() {
        val (ch, client) = newClient(userId = 9704, bomber = 1)
        val room = Room.current!!
        room.sessionMode = 1
        room.sessionType = SESSION_TYPE_REVIVAL
        room.battleConfig.resultReturnDelayMs = -1L
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        room.setupNormalPvpSlots(client.player, client, listOf(1))
        room.slots[0].color = 0
        // 清理可能自动补入的 Bot，精确构造 1v1 (slot 0 team=0 vs slot 1 team=1)
        for (idx in 1 until 8) {
            room.removeServerBot(idx, broadcast = false)
        }
        val botSlot = room.addServerBot(slotIdx = 1, color = 1, broadcast = false)!!
        assertEquals(1, botSlot)
        drainOutbound(ch)

        val battle = room.startGame(loadedMapId = 1, spawnPixels = mapOf(0 to (40 to 79), 1 to (520 to 479)))
        val survival = battle.survival!!
        battle.sim.setElapsedMs(10_000L)

        // 1) slot 0 击杀 slot 1 (第 1 杀): 不结束对局，广播 op 154 (combo=0) + op 161 (deathTimeMs>=1)
        battle.onBomberDie(slotId = 1, killerSlotId = 0)
        assertFalse(battle.gameOverSent, "Revival 模式击杀后不应触发终局结算")
        assertEquals(SlotMatchState.DEAD, battle.slotState(1)?.matchState)

        val afterKill1 = drainOutbound(ch)
        val op154a = afterKill1.first { it.first == 154 }.second
        assertEquals(1, op154a.Decode1) // victimSlot
        assertEquals(0, op154a.Decode1) // killerSlot
        assertEquals(1, op154a.Decode1) // victimDeaths
        assertEquals(1, op154a.Decode1) // killerKills
        assertEquals(0, op154a.Decode1) // killerCombo (单杀不弹 combo)

        val op161a = afterKill1.first { it.first == 161 }.second
        assertEquals(1, op161a.Decode1) // slotId
        val spawnIdx1 = op161a.Decode1
        val deathTime1 = op161a.Decode4
        assertTrue(spawnIdx1 in 0..7)
        assertTrue(deathTime1 >= 1, "deathTimeMs 绝不可为 0")

        // 即使收到滞后的 onLastTeamStanding 也不结算
        battle.onLastTeamStanding(0)
        assertFalse(battle.gameOverSent)

        // 2) 满 4500ms 后由控制器 tick 自动复活服务端 Bot (slot 1)
        val pendingBot = survival.pendingReviveOf(1)!!
        survival.tick(pendingBot.reviveAtMs - 1L)
        assertEquals(SlotMatchState.DEAD, battle.slotState(1)?.matchState)
        survival.tick(pendingBot.reviveAtMs)
        assertEquals(SlotMatchState.ALIVE, battle.slotState(1)?.matchState)
        assertNull(survival.pendingReviveOf(1))
        assertTrue(battle.sim.slot(1)!!.isRescueInvulnActive(pendingBot.reviveAtMs), "复活后应带 80 帧闪烁无敌")

        // 3) slot 0 再次击杀 slot 1 (2 连杀): op 154 应带 killerKills=2, killerCombo=2
        battle.onBomberDie(slotId = 1, killerSlotId = 0)
        val afterKill2 = drainOutbound(ch)
        val op154b = afterKill2.first { it.first == 154 }.second
        assertEquals(1, op154b.Decode1)
        assertEquals(0, op154b.Decode1)
        assertEquals(2, op154b.Decode1) // victimDeaths=2
        assertEquals(2, op154b.Decode1) // killerKills=2
        assertEquals(2, op154b.Decode1) // killerCombo=2

        // 4) slot 0 自己自爆 (killer=-1): op 154 killerSlot=0xFF，且清零连杀；再由客户端 op 144 立即复活
        battle.onBomberDie(slotId = 0, killerSlotId = -1)
        val afterSuicide = drainOutbound(ch)
        val op154c = afterSuicide.first { it.first == 154 }.second
        assertEquals(0, op154c.Decode1) // victimSlot=0
        assertEquals(0xFF, op154c.Decode1) // NO_KILLER_SLOT
        assertEquals(1, op154c.Decode1) // victimDeaths=1
        assertEquals(0, op154c.Decode1)
        assertEquals(0, op154c.Decode1)
        assertEquals(0, survival.statsOf(0)!!.currentCombo)
        assertEquals(2, survival.statsOf(0)!!.maxCombo)
        assertEquals(SlotMatchState.DEAD, battle.slotState(0)?.matchState)

        val reviveReq = encodePacket { Encode1(0) }
        with(SurvivalReviveReq) { reviveReq.handle(client) }
        assertEquals(SlotMatchState.ALIVE, battle.slotState(0)?.matchState)
        assertNull(survival.pendingReviveOf(0))

        // 5) 对局超时：team 0 (2 kills, 1 death) vs team 1 (0 kills, 2 deaths) → team 0 胜，并校验 op 150 扩展字段
        battle.onMatchTimeout()
        roomCh.runPendingTasks()
        val endPkts = drainOutbound(ch)
        assertTrue(endPkts.any { it.first == 169 })
        val op150 = endPkts.first { it.first == 150 }.second

        // 按 CA.exe sub_53E09C + sub_5416AB 逐字段解析，确认 0 错位、0 剩余字节
        assertEquals(0, op150.Decode1) // gameType
        assertEquals(0, op150.Decode1) // winnerTeam = 0
        op150.Decode1; op150.Decode1; op150.Decode1 // unk3..5
        op150.Decode4 // delayMs
        op150.Decode1; op150.Decode1 // unk7..8

        val parsedKills = IntArray(8)
        val parsedDeaths = IntArray(8)
        val parsedMaxCombo = IntArray(8)
        for (slotIdx in 0 until 8) {
            val slotType = op150.Decode1
            if (slotType == 1) {
                op150.Decode4 // score/unk
                op150.Decode1 // frame
                parsedKills[slotIdx] = op150.Decode1 // +72
                op150.Decode1 // +76 saves
                op150.Decode1 // +80
                op150.Decode4; op150.Decode1 // +84, +88
                op150.Decode4; op150.Decode1 // +92, +96
                op150.Decode4; op150.Decode1 // +100, +104
                op150.Decode4; op150.Decode1; op150.Decode1; op150.Decode1 // +108..+120
                op150.Decode2; op150.Decode2 // +124, +128
                op150.Decode2; op150.Decode2 // +132, +136
                op150.Decode1 // +140
                op150.Decode1; op150.Decode1; op150.Decode1 // +240..+242
                op150.Decode4 // +144
                op150.Decode2 // +148
                op150.Decode4 // +152
                op150.Decode2 // +160
                op150.Decode4; op150.Decode4 // +164, +168
                op150.Decode1 // +172
                // CA.exe sub_5416AB 紧跟在每个 Human 槽 63B 后的 2B 扩展
                parsedDeaths[slotIdx] = op150.Decode1   // +208
                parsedMaxCombo[slotIdx] = op150.Decode1 // +212
            } else if (slotType == 2) {
                op150.Decode1; op150.Decode1; op150.Decode1; op150.Decode2
            }
        }
        // Trailer: 2 个 Human 槽 (slot 0 + ServerBot slot 1) × 2B = 4B
        repeat(2) {
            op150.Decode1
            op150.Decode1
        }
        assertEquals(0, op150.readableBytes(), "op 150 Revival 结算包应严格对齐 sub_5416AB 无多余字节")
        assertEquals(2, parsedKills[0])
        assertEquals(1, parsedDeaths[0])
        assertEquals(2, parsedMaxCombo[0])
        assertEquals(0, parsedKills[1])
        assertEquals(2, parsedDeaths[1])
        assertEquals(0, parsedMaxCombo[1])
    }

    @Test
    fun `test Revival tie-breaker uses fewer deaths and equal stats yield draw`() {
        val (ch, client) = newClient(userId = 9705, bomber = 1)
        val room = Room.current!!
        room.sessionMode = 1
        room.sessionType = SESSION_TYPE_REVIVAL
        room.setupNormalPvpSlots(client.player, client, listOf(1))
        room.slots[0].color = 0
        for (idx in 1 until 8) room.removeServerBot(idx, broadcast = false)
        room.addServerBot(slotIdx = 1, color = 1, broadcast = false)
        drainOutbound(ch)

        val battle = room.startGame(loadedMapId = 1)
        val survival = battle.survival!!

        // 0:0 平局
        assertEquals(BattleSession.MatchOutcome.Draw, survival.resolveTimeoutOutcome())

        // 双方各 1 杀、各 1 死 → 平局
        battle.onBomberDie(slotId = 1, killerSlotId = 0)
        battle.onBomberDie(slotId = 0, killerSlotId = 1)
        assertEquals(BattleSession.MatchOutcome.Draw, survival.resolveTimeoutOutcome())

        // 复活 slot 0 后让 slot 0 再自爆一次：均 1 杀，但 team 1 死亡少 (1 < 2) → team 1 胜
        survival.onClientReviveAck(0, System.currentTimeMillis())
        battle.onBomberDie(slotId = 0, killerSlotId = -1)
        assertEquals(BattleSession.MatchOutcome.TeamWin(1), survival.resolveTimeoutOutcome())
    }

    @Test
    fun `test GameResult survivalMode false remains byte-identical without extra 2B per human slot`() {
        val slots = listOf(
            GameResultSlotSnapshot.Human(kills = 3, deaths = 1, maxCombo = 2, teamId = 0),
            GameResultSlotSnapshot.Empty,
            GameResultSlotSnapshot.Empty,
            GameResultSlotSnapshot.Empty,
            GameResultSlotSnapshot.Empty,
            GameResultSlotSnapshot.Empty,
            GameResultSlotSnapshot.Empty,
            GameResultSlotSnapshot.Empty,
        )
        val normalBuf = Unpooled.buffer().also { GameResult(winnerTeam = WINNER_TEAM_DRAW, slots = slots, survivalMode = false).encode(SendPacketBase(it)) }
        val survivalBuf = Unpooled.buffer().also { GameResult(winnerTeam = WINNER_TEAM_DRAW, slots = slots, survivalMode = true).encode(SendPacketBase(it)) }
        assertEquals(normalBuf.readableBytes() + 2, survivalBuf.readableBytes(), "每个 Human 槽在 survivalMode 下应恰好增加 2 字节")
    }

    @Test
    fun `test normal PvP tracks kills and saves in shared scoreboard and writes them to GameResult`() {
        val (ch, client) = newClient(userId = 9706, bomber = 1)
        val room = Room.current!!
        room.sessionMode = 1
        room.sessionType = SESSION_TYPE_NORMAL
        room.battleConfig.resultReturnDelayMs = -1L
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        room.setupNormalPvpSlots(client.player, client, listOf(1))
        room.slots[0].color = 0
        for (idx in 1 until 8) room.removeServerBot(idx, broadcast = false)
        // 2v2 + 1 队友: slot 0(Human, team=0) + slot 1(Bot, team=0) + slot 4(Bot, team=0) vs slot 2/3(Bot, team=1)
        assertEquals(1, room.addServerBot(slotIdx = 1, color = 0, broadcast = false))
        assertEquals(2, room.addServerBot(slotIdx = 2, color = 1, broadcast = false))
        assertEquals(3, room.addServerBot(slotIdx = 3, color = 1, broadcast = false))
        assertEquals(4, room.addServerBot(slotIdx = 4, color = 0, broadcast = false))
        drainOutbound(ch)

        val battle = room.startGame(loadedMapId = 1)
        assertNull(battle.survival, "普通 PvP 不挂载 SurvivalBattleController，但共享 battle.scoreboard")

        // 1) slot 0 被困后由同队 slot 1 经 op 112 action=0x30 救起 -> slot 1 saves = 1
        battle.onHumanTrappedReport(0)
        val rescueReq = encodePacket {
            Encode1(0x30 or 0) // action=0x30, slot=0
            Encode2(40)
            Encode2(79)
            Encode1(1)         // saverSlot=1 (队友)
            Encode1(0)         // isItemRescue=false
        }
        with(BomberActionReq) { rescueReq.handle(client) }
        assertEquals(1, battle.scoreboard.statsOf(1)?.saves)
        // 对齐真端 SetSaverIndex 8×8 矩阵：同局同一对 (saver=1, rescued=0) 再次救起不再重复计分
        battle.onHumanTrappedReport(0)
        val repeatSamePairReq = encodePacket {
            Encode1(0x30 or 0)
            Encode2(40)
            Encode2(79)
            Encode1(1)
            Encode1(0)
        }
        with(BomberActionReq) { repeatSamePairReq.handle(client) }
        assertEquals(1, battle.scoreboard.statsOf(1)?.saves)

        // 2) slot 0 分别救起不同队友 slot 1 和 slot 4 -> slot 0 saves 累加为 2
        assertTrue(battle.trapBotSlot(slotId = 1, x = 80, y = 79))
        assertTrue(battle.rescueBotSlot(slotId = 1, saverSlot = 0, x = 80, y = 79))
        assertEquals(1, battle.scoreboard.statsOf(0)?.saves)
        assertTrue(battle.trapBotSlot(slotId = 4, x = 160, y = 79))
        assertTrue(battle.rescueBotSlot(slotId = 4, saverSlot = 0, x = 160, y = 79))
        assertEquals(2, battle.scoreboard.statsOf(0)?.saves)

        // 3) slot 2 被 slot 0 炸困但计时耗尽自然爆泡死亡 -> 对齐真端，不给放泡者记击杀 (killerSlotId = -1)
        val t0 = battle.sim.nowMs
        assertTrue(battle.sim.trapActor(slotId = 2, x = 120, y = 119, attackerSlotId = 0, sink = null))
        var timeoutKiller = -99
        battle.sim.syncClock(t0 + battle.sim.config.trappedTimeoutMs + 1L)
        battle.sim.stepTrappedAndFlamePhase(object : bnbemu.server.sim.BattleEventSink {
            override fun onActorDied(slotId: Int, killerSlotId: Int) {
                timeoutKiller = killerSlotId
                battle.onSimActorDied(slotId, killerSlotId)
            }
        })
        assertEquals(-1, timeoutKiller, "受困超时自然死亡必须传 killerSlotId=-1")
        assertEquals(0, battle.scoreboard.statsOf(0)?.kills, "受困超时自然死亡不给放泡者增加击杀数")

        // 4) slot 3 被 slot 1 显式踩爆击杀 -> 敌队全灭结算，op 150 标准布局 (无 +2B 扩展) 写出全部 kills & saves
        battle.onBomberDie(slotId = 3, killerSlotId = 1)
        roomCh.runPendingTasks()
        val endPkts = drainOutbound(ch)
        val op150 = endPkts.first { it.first == 150 }.second

        assertEquals(0, op150.Decode1) // gameType
        assertEquals(0, op150.Decode1) // winnerTeam = 0
        op150.Decode1; op150.Decode1; op150.Decode1
        op150.Decode4
        op150.Decode1; op150.Decode1

        val parsedKills = IntArray(8)
        val parsedSaves = IntArray(8)
        for (slotIdx in 0 until 8) {
            val slotType = op150.Decode1
            if (slotType == 1) {
                op150.Decode4 // score/unk
                op150.Decode1 // frame
                parsedKills[slotIdx] = op150.Decode1 // +72 KILLS
                parsedSaves[slotIdx] = op150.Decode1 // +76 SAVES
                op150.Decode1 // +80
                op150.Decode4; op150.Decode1
                op150.Decode4; op150.Decode1
                op150.Decode4; op150.Decode1
                op150.Decode4; op150.Decode1; op150.Decode1; op150.Decode1
                op150.Decode2; op150.Decode2
                op150.Decode2; op150.Decode2
                op150.Decode1
                op150.Decode1; op150.Decode1; op150.Decode1
                op150.Decode4
                op150.Decode2
                op150.Decode4
                op150.Decode2
                op150.Decode4; op150.Decode4
                op150.Decode1
            } else if (slotType == 2) {
                op150.Decode1
                parsedKills[slotIdx] = op150.Decode1
                parsedSaves[slotIdx] = op150.Decode1
                op150.Decode2
            }
        }
        repeat(5) {
            op150.Decode1
            op150.Decode1
        }
        assertEquals(0, op150.readableBytes())
        assertEquals(0, parsedKills[0])
        assertEquals(2, parsedSaves[0])
        assertEquals(1, parsedKills[1])
        assertEquals(1, parsedSaves[1])
        assertEquals(0, parsedKills[2])
        assertEquals(0, parsedKills[3])
    }
}
