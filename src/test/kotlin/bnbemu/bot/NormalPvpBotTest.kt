package bnbemu.bot

import bnbemu.data.MapCatalog
import bnbemu.domain.PlayerProfile
import bnbemu.handler.battle.BombHitReq
import bnbemu.handler.battle.BomberActionAckReq
import bnbemu.handler.battle.DestroyBoxReq
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.handler.room.RemovePlayerReq
import bnbemu.handler.room.OpenCloseSlotReq
import bnbemu.handler.room.StartGameReq
import bnbemu.netty.BattleUdpBridge
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.DecodeCipherStr
import bnbemu.netty.OpcodeManager
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.netty.handlerArray
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.repository.InMemoryPlayerRepository
import bnbemu.server.BattleActor
import bnbemu.server.ChatDebugCommands
import bnbemu.server.FLAG_CHIEF
import bnbemu.server.FLAG_CLOSED
import bnbemu.server.FLAG_READY
import bnbemu.server.Room
import bnbemu.server.RoomMode
import bnbemu.server.SlotMatchState
import bnbemu.server.SlotOccupant
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotBattleRunner
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.color
import bnbemu.server.sim.SimConfig
import bnbemu.server.state
import bnbemu.service.PlayerService
import bnbemu.utils.RoomConfig
import bnbemu.utils.ServerConfig
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class NormalPvpBotTest {

    companion object {
        @BeforeAll
        @JvmStatic
        fun initOpcodes() {
            OpcodeManager.init()
        }
    }

    private lateinit var ch: EmbeddedChannel
    private lateinit var cs: ClientSocket
    private lateinit var human: PlayerProfile

    @BeforeEach
    fun setUp() {
        PlayerService.repository = InMemoryPlayerRepository()
        Room.leave()
        // 本用例集手工管理槽位：关掉「建房自动补位机器人」，避免与 Config.yaml 的实际配置耦合。
        ServerConfig.overrideRoom(RoomConfig(autoBotCount = 0))
        cs = ClientSocket()
        ch = EmbeddedChannel(cs)
        human = PlayerService.registerProfile(
            PlayerProfile(userId = 87215, username = "pvp_host", charName = "Host", bomber = 0, level = 5)
        )
        cs.playerId = human.userId
    }

    @AfterEach
    fun tearDown() {
        Room.leave()
        PlayerService.repository = InMemoryPlayerRepository()
        ServerConfig.resetToDefaults()
        if (ch.isOpen) ch.finishAndReleaseAll()
    }

    private fun encodeReq(block: SendPacketBase.() -> Unit): ByteBuf =
        Unpooled.buffer().also { SendPacketBase(it).block() }

    private fun drainPackets(): List<Pair<Int, ByteBuf>> {
        val out = mutableListOf<Pair<Int, ByteBuf>>()
        while (true) {
            val pkt = ch.readOutbound<PKT>() ?: break
            val op = OpcodeManager.getSendOp(pkt::class.java)
            val buf = Unpooled.buffer()
            pkt.encode(SendPacketBase(buf))
            out += op to buf
        }
        return out
    }

    private fun createNormalPvpRoom(name: String = "PvP Bot Room"): Room {
        val req = encodeReq {
            EncodeCipherStr(name)
            EncodeCipherStr("")
            Encode1(1) // mode = 1 (normal room)
            Encode1(1) // local player count
            Encode1(0) // bomber
            Encode1(SESSION_TYPE_NORMAL)
            Encode4(0) // ruleId
        }
        with(CreateSessionReq) { req.handle(cs) }
        val room = Room.current!!
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        room.battleConfig.resultReturnDelayMs = -1
        return room
    }

    private fun sendStartGame(mapId: Int = 176, themeId: Int = 29) {
        val req = encodeReq {
            Encode4(mapId)
            Encode2(themeId)
            Encode1(0)
            Encode4(mapId)
            Encode1(0)
            Encode4(0)
        }
        with(StartGameReq) { req.handle(cs) }
    }

    @Test
    fun `normal PvP room initializes empty open slots without client AI and emits no op103`() {
        val room = createNormalPvpRoom("Arena 1")
        val packets = drainPackets()

        assertEquals(RoomMode.NORMAL_PVP, room.mode)
        assertTrue(room.slots[0].occupant is SlotOccupant.Human)
        assertEquals(FLAG_CHIEF, room.slots[0].state.toInt())
        for (i in 1..7) {
            assertEquals(SlotOccupant.Empty, room.slots[i].occupant)
            assertEquals(0, room.slots[i].state.toInt())
        }
        assertTrue(packets.any { it.first == 83 })
        assertTrue(packets.any { it.first == 100 })
        assertFalse(packets.any { it.first == 103 }, "Normal PvP room must never emit PracticeSetSlotAI")
    }

    @Test
    fun `addServerBot, OpenCloseSlotReq kick and chat !bot commands synchronize room packets`() {
        val room = createNormalPvpRoom("Bot Lobby")
        drainPackets()

        // 添加 1 名服务端 Bot：自动选对抗色、自动准备、发 op 106/100/104(3B)/105/102（不发 op 103）
        val botSlot = room.addServerBot()
        assertEquals(1, botSlot)
        val botOcc = room.slots[1].botOccupant
        assertNotNull(botOcc)
        assertEquals(FLAG_READY, room.slots[1].state.toInt())
        assertTrue(room.slots[1].color.toInt() != room.slots[0].color.toInt())

        val addPkts = drainPackets()
        assertEquals(listOf(106, 100, 104, 105, 102), addPkts.map { it.first })
        assertEquals(3, addPkts[2].second.readableBytes(), "Normal PvP SelectColor uses 3B extended format")

        // 房主点 op 89 关闭已有 Bot 的槽位：发 op 101 RemovePlayer + op 106 解锁
        val kickReq = encodeReq { Encode1((1 shl 4) or 1) }
        with(OpenCloseSlotReq) { kickReq.handle(cs) }
        assertEquals(SlotOccupant.Empty, room.slots[1].occupant)
        val kickPkts = drainPackets()
        assertEquals(listOf(101, 106), kickPkts.map { it.first })
        assertEquals(1, kickPkts[0].second.Decode1)
        assertEquals(botOcc!!.profile.userId, kickPkts[0].second.Decode4)
        assertEquals(1, kickPkts[0].second.Decode1) // banned = true

        // 点空槽关闭/开放：纯开关槽位，绝不填 ClientAi
        val closeEmpty = encodeReq { Encode1((2 shl 4) or 1) }
        with(OpenCloseSlotReq) { closeEmpty.handle(cs) }
        assertEquals(SlotOccupant.Empty, room.slots[2].occupant)
        assertEquals(FLAG_CLOSED, room.slots[2].state.toInt())
        assertEquals(listOf(106), drainPackets().map { it.first })

        // !bot add 调试命令集成
        assertTrue(ChatDebugCommands.dispatch(cs, "!bot add 2"))
        val bot1 = room.slots[1].botOccupant
        val bot3 = room.slots[3].botOccupant
        assertNotNull(bot1)
        assertNotNull(bot3) // 槽 2 封闭，自动跳过填到槽 3
        drainPackets()

        // !bot kick 命令已移除，不会踢掉 Bot
        assertTrue(ChatDebugCommands.dispatch(cs, "!bot kick 3"))
        assertNotNull(room.slots[3].botOccupant, "!bot kick 已由客户端 op 90 踢人替代")
        drainPackets()

        // 客户端直接发 C→S op 90 HostAskBanPlayerReq（使用实测抓包字节 96 C7 E8 37 5A = userId 900002, bySuperChief=0）
        val op90Handler = handlerArray[90]
        assertNotNull(op90Handler, "op 90 应注册到 HostAskBanPlayerReq")
        val rawKickBot2 = Unpooled.wrappedBuffer(
            byteArrayOf(0x96.toByte(), 0xC7.toByte(), 0xE8.toByte(), 0x37.toByte(), 0x5A.toByte())
        )
        with(op90Handler!!) { rawKickBot2.handle(cs) }
        assertEquals(SlotOccupant.Empty, room.slots[1].occupant)
        val op90Pkts1 = drainPackets()
        assertEquals(listOf(101), op90Pkts1.map { it.first })
        assertEquals(1, op90Pkts1[0].second.Decode1)
        assertEquals(bot1!!.profile.userId, op90Pkts1[0].second.Decode4)
        assertEquals(0, op90Pkts1[0].second.Decode1) // bySuperChief = 0

        // 超级房主踢人 (bySuperChief = 1) -> S→C op 101 banned = 1
        val kickBot4 = encodeReq {
            Encode4(bot3!!.profile.userId)
            Encode1(1)
        }
        with(RemovePlayerReq) { kickBot4.handle(cs) }
        assertEquals(SlotOccupant.Empty, room.slots[3].occupant)
        val op90Pkts2 = drainPackets()
        assertEquals(listOf(101), op90Pkts2.map { it.first })
        assertEquals(3, op90Pkts2[0].second.Decode1)
        assertEquals(bot3!!.profile.userId, op90Pkts2[0].second.Decode4)
        assertEquals(1, op90Pkts2[0].second.Decode1)
    }

    @Test
    fun `normal PvP StartGameReq validates readiness and teams, then emits multi-slot SetPlayer and UDP endpoints`() {
        val room = createNormalPvpRoom("Start Check")
        drainPackets()

        // 1) 只有 1 人 -> 拒绝 (code=3)
        sendStartGame()
        var out = drainPackets()
        assertEquals(listOf(111), out.map { it.first })
        assertEquals(Room.START_ERR_NEED_MORE_PLAYERS, out[0].second.Decode1)
        assertNull(room.battle)

        // 2) 加入 Bot 但取消准备 -> 拒绝 (code=2)
        val botSlot = room.addServerBot()!!
        room.setSlotReady(botSlot, ready = false)
        drainPackets()
        sendStartGame()
        out = drainPackets()
        assertEquals(listOf(111), out.map { it.first })
        assertEquals(Room.START_ERR_NOT_ALL_READY, out[0].second.Decode1)

        // 3) 准备了但同队同色 -> 拒绝 (code=4)
        room.setSlotReady(botSlot, ready = true)
        room.setSlotColor(botSlot, colorIdx = 0)
        drainPackets()
        sendStartGame()
        out = drainPackets()
        assertEquals(listOf(111), out.map { it.first })
        assertEquals(Room.START_ERR_NEED_OPPONENT_TEAM, out[0].second.Decode1)

        // 4) 切对抗色 -> 成功开局：[111(0), 112, 100(slot0), 100(slot1), 136(带 UDP 端口), 175(飞机空投配置), 137(slot0), 137(slot1)]
        room.setSlotColor(botSlot, colorIdx = 3)
        drainPackets()
        sendStartGame(mapId = 176, themeId = 29)
        out = drainPackets()
        assertEquals(listOf(111, 112, 100, 100, 136, 175, 137, 137), out.map { it.first })
        assertEquals(0, out[0].second.Decode1)
        assertEquals(0, out[6].second.Decode1)
        assertEquals(1, out[7].second.Decode1)

        // 核对 op 112: gameOptions = 0 (普通房), slotCount = 2, 队伍按颜色 0 / 3
        val buf112 = out[1].second
        buf112.Decode4 // seed
        buf112.Decode2 // theme
        buf112.DecodeCipherStr // mapName
        buf112.Decode4 // mapId
        assertEquals(SESSION_TYPE_NORMAL, buf112.Decode1)
        buf112.Decode1 // flag
        assertEquals(2, buf112.Decode1)
        assertEquals(0, buf112.Decode1); buf112.Decode1; buf112.Decode1; assertEquals(0, buf112.Decode1)
        buf112.Decode1; buf112.Decode4; buf112.Decode4; buf112.Decode4
        assertEquals(1, buf112.Decode1); buf112.Decode1; buf112.Decode1; assertEquals(3, buf112.Decode1)

        // 核对 op 136: localEndpoint 保持 NONE（规避 CA.exe sub_553AA0 对 localIp 做 htonl），
        // Bot 槽分配独立端口 portForSlot(1) = 3841，timeout = 10
        val buf136 = out[4].second
        buf136.Decode4; buf136.Decode4; buf136.Decode4; buf136.Decode4; buf136.Decode1
        val localIp = buf136.Decode4
        val localPort = buf136.Decode2
        assertEquals(0, localIp)
        assertEquals(0, localPort)
        assertEquals(10, buf136.Decode1) // timeout
        // slot 0 occupied (endpoints = 0)
        assertEquals(1, buf136.Decode1)
        repeat(3) { buf136.Decode4; buf136.Decode2 }
        // slot 1 occupied (ServerBot endpoints = 127.0.0.1:3841)
        assertEquals(1, buf136.Decode1)
        val peerIp = buf136.Decode4
        val peerPort = buf136.Decode2
        assertEquals(0x7F000001, peerIp)
        assertEquals(BattleUdpBridge.portForSlot(1), peerPort)
    }

    @Test
    fun `pluggable BotBrain drives movement, bomb placement, flame trap, rescue and enemy kill`() {
        var nextIntent = BotBattleIntent(move = BotMoveDirection.RIGHT, placeBomb = true)
        var lastSeenHumanPos: Pair<Int, Int>? = null
        BotBrainRegistry.register("test_scripted") {
            object : BotBrain {
                override val id = "test_scripted"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent {
                    if (obs.slotHasSeat(0)) {
                        lastSeenHumanPos = obs.slotPosX(0) to obs.slotPosY(0)
                    }
                    return nextIntent
                }
            }
        }

        val room = createNormalPvpRoom("Runner Test")
        val botSlot = room.addServerBot(color = 3, brainId = "test_scripted")!!
        drainPackets()

        val battle = room.startGame(loadedMapId = 176)
        battle.stopSimulation() // 改为测试内手动精确推 tick，避免时序抖动

        // 选一个本图真实可通行的空格（且右侧一格也通畅）作为测试起点
        val mapTpl = MapCatalog.of(176)!!
        val startCell = mapTpl.spawns.firstOrNull { c ->
            !mapTpl.isInitiallyBlocked(c.row, c.col) && !mapTpl.isInitiallyBlocked(c.row, c.col + 1)
        } ?: (0 until mapTpl.height).asSequence().flatMap { r ->
            (0 until mapTpl.width - 1).asSequence().map { c -> bnbemu.data.MapCell(r, c) }
        }.first { c -> !mapTpl.isInitiallyBlocked(c.row, c.col) && !mapTpl.isInitiallyBlocked(c.row, c.col + 1) }
        val startPx = startCell.toBomberPixel()

        val sentMoves = mutableListOf<Triple<Int, Int, Int>>()
        val sentActions = mutableListOf<Int>()
        val runner = BotBattleRunner(
            battle = battle,
            mapId = 176,
            spawnPixels = mapOf(botSlot to startPx),
            sendProbe = {},
            sendMove = { slot, _, x, y, action, _ ->
                sentMoves += Triple(slot, x, y)
                sentActions += action
            },
        )
        battle.botRunner = runner
        val t0 = 10_000L
        runner.init(t0)
        battle.onIntroFinished()

        // 1) 真人 UDP 移动被正确同步并传递进 BattleObservationView，且 Bot 发出合法步行动作 22 (RIGHT)
        battle.onHumanUdpMove(slotId = 0, posX = 100, posY = 120, action = 22)
        runner.tick(nowMs = t0 + 30L, dtMs = 30L)
        assertEquals(100 to 120, lastSeenHumanPos)
        assertEquals(1, sentMoves.size)
        assertTrue(sentMoves.single().second > startPx.first, "Bot 应向右移动")
        assertEquals(BotMoveDirection.RIGHT.moveAction, sentActions.single())
        assertTrue(sentActions.single() in 20..23, "步行动作必须属于 CA.exe 非骑乘范围 20..23")

        // 2) Bot 意图放泡已广播 S→C op 139 且登记活跃炸弹
        val bombPkts = drainPackets()
        assertTrue(bombPkts.any { it.first == 139 }, "Bot 放泡必须广播 S→C op 139 SetBomberEvent")
        assertEquals(1, battle.activeBombCountForSlot(botSlot))

        // 3) 水柱命中 Bot 所在格 -> 进入受困态并广播 op 146 state=2
        nextIntent = BotBattleIntent(move = BotMoveDirection.NONE, placeBomb = false)
        val botState = battle.slotState(botSlot)!!
        battle.sim.explodeAt(centerRow = botState.gridX, centerCol = botState.gridY, power = 2, nowMs = t0 + 60L)
        runner.tick(nowMs = t0 + 90L, dtMs = 30L)
        assertTrue(botState.isTrapped)
        val trapPkts = drainPackets()
        assertTrue(trapPkts.any { it.first == 146 })

        // 4) 敌方真人靠近受困 Bot -> 840ms (28 帧) 碰触保护锁内不提前击杀，满锁后触发击杀 (op 159 + op 146 state=5) 并结算人类红队胜
        battle.onHumanUdpMove(slotId = 0, posX = botState.posX + 5, posY = botState.posY, action = 22)
        runner.tick(nowMs = t0 + 120L, dtMs = 30L)
        assertEquals(SlotMatchState.ALIVE, botState.matchState, "进泡 30ms 仍在 840ms 碰触保护锁内")
        assertTrue(botState.isTrapped)
        for (i in 1..26) {
            runner.tick(nowMs = t0 + 120L + i * 30L, dtMs = 30L)
        }
        assertEquals(SlotMatchState.ALIVE, botState.matchState, "进泡 810ms (27 帧) 仍在 840ms 碰触保护锁内")
        runner.tick(nowMs = t0 + 120L + 27 * 30L, dtMs = 30L)
        assertEquals(SlotMatchState.DEAD, botState.matchState)
        assertTrue(battle.gameOverSent)

        // 执行 0ms 结算任务（同一 EmbeddedEventLoop 内确定性触发，无需 Thread.sleep）
        repeat(3) {
            ch.runScheduledPendingTasks()
            ch.runPendingTasks()
        }
        val settledOps = drainPackets()
        assertTrue(settledOps.any { it.first == 159 })
        assertTrue(settledOps.any { it.first == 169 })
        val op150 = settledOps.first { it.first == 150 }.second
        assertEquals(0, op150.Decode1) // gameType = 0
        assertEquals(0, op150.Decode1) // winnerTeam = 0 (真人红队胜)
        // 跳过剩余 9B Header 与 slot 0 (Human, 64B)，校验 slot 1 (ServerBot) 经验与金币保持不变
        op150.skipBytes(9 + 64)
        assertEquals(1, op150.Decode1) // slotType = 1
        op150.skipBytes(30)
        assertEquals(0, op150.Decode2, "ServerBot 战前 EXP 应保持不变")
        assertEquals(0, op150.Decode2, "ServerBot 战后 EXP 不得增长")
        op150.skipBytes(14)
        assertEquals(0, op150.Decode4, "ServerBot 金币增量应为 0")

        // 确认真人存档赢 +1，Bot 虚拟档案绝不落盘进 PlayerRepository
        assertEquals(1, PlayerService.findByUserId(human.userId)?.win)
        val botUserId = (botState.actor as BattleActor.ServerBot).userId
        assertNull(PlayerService.findByUserId(botUserId), "服务端 Bot 不得写入真实玩家仓储")
    }

    @Test
    fun `teammate ServerBot keeps match alive after human dies and backToRoom auto-readies bots`() {
        val room = createNormalPvpRoom("2v1 Team")
        val allyBot = room.addServerBot(color = 0)!!   // 与房主同色红队 (0)
        val enemyBot = room.addServerBot(color = 3)!!  // 敌方蓝队 (3)
        drainPackets()

        val battle = room.startGame(loadedMapId = 176)
        battle.stopSimulation()

        // 房主阵亡，但同队 allyBot 仍存活 -> 对局必须继续
        battle.onBomberDie(0)
        assertFalse(battle.gameOverSent, "同队 Bot 仍存活时不得提前结束对局")

        // 敌方 enemyBot 阵亡 -> 红队 (team 0) 胜
        battle.onBomberDie(enemyBot)
        assertTrue(battle.gameOverSent)

        // 回房后 Bot 仍在槽位且自动恢复准备态
        room.slots[allyBot].state = 0
        room.backToRoom(sendRoomChain = true, force = true)
        assertNotNull(room.slots[allyBot].botOccupant)
        assertNotNull(room.slots[enemyBot].botOccupant)
        assertEquals(FLAG_READY, room.slots[allyBot].state.toInt())
        assertEquals(FLAG_READY, room.slots[enemyBot].state.toInt())
        assertNull(room.battle)
    }

    @Test
    fun `map template parses real spawns and blocked grid, and StartGameReq aligns bot to exact bin spawn`() {
        for (name in listOf("Village10", "Factory04", "Cemetery04")) {
            val tpl = MapCatalog.byName[name]
            assertNotNull(tpl, "应存在地图模板 $name")
            assertEquals(tpl!!.header.maxPlayer, tpl.spawns.size, "$name 出生点数量应等于 maxPlayer")
            assertTrue(tpl.initialTiles.any { !it.walkable }, "$name 应解析出初始不可通行格网")
            for (spawn in tpl.spawns) {
                assertTrue(tpl.containsCell(spawn.col, spawn.row), "$name 出生点 $spawn 越界")
                assertFalse(tpl.isInitiallyBlocked(spawn.row, spawn.col), "$name 出生点 $spawn 不得被方块占据")
            }
        }

        // 在 Village10 上通过 StartGameReq 开局，验证 Bot 初始坐标与 op 112 分配的 spawnPos 严格一致
        BotBrainRegistry.register("test_idle") {
            object : BotBrain {
                override val id = "test_idle"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent = BotBattleIntent()
            }
        }
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName["Village10"]!!
        val room = createNormalPvpRoom("Village10 Spawn Check")
        room.mapId = villageRef.mapId
        room.themeId = villageRef.themeId
        val botSlot = room.addServerBot(color = 3, brainId = "test_idle")!!
        drainPackets()

        sendStartGame(mapId = villageRef.mapId, themeId = villageRef.themeId)
        val out = drainPackets()
        val buf112 = out.first { it.first == 112 }.second
        buf112.Decode4 // seed
        buf112.Decode2 // theme
        buf112.DecodeCipherStr // mapName
        buf112.Decode4 // mapId
        buf112.Decode1 // gameOptions
        buf112.Decode1 // flag
        val slotCount = buf112.Decode1
        val assignedSpawns = mutableMapOf<Int, Int>()
        repeat(slotCount) {
            val sIdx = buf112.Decode1
            val sPos = buf112.Decode1
            buf112.Decode1; buf112.Decode1; buf112.Decode1
            buf112.Decode4; buf112.Decode4; buf112.Decode4
            assignedSpawns[sIdx] = sPos
        }

        val expectedCell = villageTpl.spawnCell(assignedSpawns[botSlot]!!)!!
        val expectedPx = expectedCell.toBomberPixel()
        val botState = room.battle!!.slotState(botSlot)!!
        assertEquals(expectedPx.first, botState.posX, "Bot 初始 posX 应等于 40*col")
        assertEquals(expectedPx.second, botState.posY, "Bot 初始 posY 应等于 40*row+39")
        assertEquals(expectedCell.row, botState.gridX)
        assertEquals(expectedCell.col, botState.gridY)
    }

    @Test
    fun `bot collision blocks walking and bombing on walls until DestroyBoxReq clears the cell`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName["Village10"]!!

        // 找一对紧邻的 (空格, 右侧障碍格)
        val openCell = (0 until villageTpl.height).asSequence().flatMap { r ->
            (0 until villageTpl.width - 1).asSequence().map { c -> bnbemu.data.MapCell(r, c) }
        }.first { c ->
            !villageTpl.isInitiallyBlocked(c.row, c.col) && villageTpl.isInitiallyBlocked(c.row, c.col + 1)
        }
        val wallRow = openCell.row
        val wallCol = openCell.col + 1

        BotBrainRegistry.register("test_push_right") {
            object : BotBrain {
                override val id = "test_push_right"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent =
                    BotBattleIntent(move = BotMoveDirection.RIGHT, placeBomb = false)
            }
        }

        val room = createNormalPvpRoom("Wall Test")
        val botSlot = room.addServerBot(color = 3, brainId = "test_push_right")!!
        drainPackets()

        val battle = room.startGame(
            loadedMapId = villageRef.mapId,
            spawnPixels = mapOf(botSlot to openCell.toBomberPixel()),
        )
        battle.stopSimulation()

        val sentActions = mutableListOf<Int>()
        val runner = BotBattleRunner(
            battle = battle,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(botSlot to openCell.toBomberPixel()),
            sendProbe = {},
            sendMove = { _, _, _, _, action, _ -> sentActions += action },
        )
        battle.botRunner = runner
        val t0 = 5_000L
        runner.init(t0)
        battle.onIntroFinished()

        // 1) 右侧是障碍格：Bot 推进 10 帧仍被挡在原格，不得穿透，且保持顶墙行走动画 moveAction (22)
        repeat(10) { i ->
            runner.tick(nowMs = t0 + (i + 1) * 30L, dtMs = 30L)
        }
        val state = battle.slotState(botSlot)!!
        assertEquals(openCell.toBomberPixel().first, state.posX, "遇墙不得穿格")
        assertEquals(BotMoveDirection.RIGHT.moveAction, sentActions.last())

        // 2) 禁止直接在障碍格放泡
        assertEquals(-1, battle.placeBotBomb(botSlot, gridRow = wallRow, gridCol = wallCol))

        // 3) 收到客户端 C→S op 126 DestroyBoxReq (nextBoxState = 0xFFFF) 炸毁该方块后，可正常通行与放泡
        val destroyReq = encodeReq {
            Encode1(wallRow)
            Encode1(wallCol)
            Encode1(0)
            Encode2(0xFFFF)
        }
        with(DestroyBoxReq) { destroyReq.handle(cs) }
        assertTrue(battle.sim.board.isWalkable(wallRow, wallCol), "op 126 消块后应清除障碍标志")

        runner.tick(nowMs = t0 + 360L, dtMs = 30L)
        assertTrue(state.posX > openCell.toBomberPixel().first, "障碍清除后 Bot 应能向右穿行")
        assertEquals(BotMoveDirection.RIGHT.moveAction, sentActions.last())
        assertTrue(battle.placeBotBomb(botSlot, gridRow = wallRow, gridCol = wallCol) >= 0)
    }

    @Test
    fun `bot stays locked during intro until op172 BomberActionAckReq unlocks it`() {
        val observedElapsed = mutableListOf<Long>()
        BotBrainRegistry.register("test_intro_guard") {
            object : BotBrain {
                override val id = "test_intro_guard"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent {
                    observedElapsed += obs.elapsedMs
                    return BotBattleIntent(move = BotMoveDirection.RIGHT, placeBomb = true)
                }
            }
        }

        val mapTpl = MapCatalog.of(176)!!
        val openCell = (0 until mapTpl.height).asSequence().flatMap { r ->
            (0 until mapTpl.width - 1).asSequence().map { c -> bnbemu.data.MapCell(r, c) }
        }.first { c ->
            !mapTpl.isInitiallyBlocked(c.row, c.col) && !mapTpl.isInitiallyBlocked(c.row, c.col + 1)
        }
        val startPx = openCell.toBomberPixel()

        val room = createNormalPvpRoom("Intro Lock Test")
        val botSlot = room.addServerBot(color = 3, brainId = "test_intro_guard")!!
        drainPackets()

        val battle = room.startGame(loadedMapId = 176, spawnPixels = mapOf(botSlot to startPx))
        battle.stopSimulation()

        val sentProbes = mutableListOf<Int>()
        val sentMoves = mutableListOf<Triple<Int, Int, Int>>()
        val runner = BotBattleRunner(
            battle = battle,
            mapId = 176,
            spawnPixels = mapOf(botSlot to startPx),
            sendProbe = { sentProbes += it },
            sendMove = { slot, _, x, y, _, _ -> sentMoves += Triple(slot, x, y) },
        )
        battle.botRunner = runner
        val t0 = 20_000L
        runner.init(t0)

        // 1) 出场动画期：维持 UDP Probe 保活，但绝不发 UDP Move、不调决策、不放泡
        assertFalse(runner.isIntroUnlocked)
        runner.tick(nowMs = t0 + 30L, dtMs = 30L)
        runner.tick(nowMs = t0 + 900L, dtMs = 30L)
        assertTrue(sentProbes.isNotEmpty(), "锁定期间仍应维持 UDP Probe 保活")
        assertTrue(sentMoves.isEmpty(), "未解锁前不得发送 UDP Move，避免覆盖客户端 action=24 抢跑")
        assertTrue(observedElapsed.isEmpty(), "未解锁前不得触发 AI 决策")
        assertEquals(0, battle.activeBombCountForSlot(botSlot), "未解锁前不得放泡")
        assertEquals(startPx.first, battle.slotState(botSlot)!!.posX)

        // 2) 收到真人 UDP 包只更新坐标，不干扰开局门控（避免乱序/残留 UDP 误解锁）
        battle.onHumanUdpMove(slotId = 0, posX = 80, posY = 119, action = 24)
        battle.onHumanUdpMove(slotId = 0, posX = 84, posY = 119, action = BotMoveDirection.DOWN.idleAction)
        assertFalse(runner.isIntroUnlocked, "未收到 C→S op 172 前不得由 UDP Move 提前解锁 Bot")
        runner.tick(nowMs = t0 + 1_200L, dtMs = 30L)
        assertTrue(sentMoves.isEmpty())
        assertEquals(84, battle.slotState(0)!!.posX)

        // 3) 客户端播完 action=24 上报 C→S op 172 (BomberActionAckReq)：精确解锁且幂等
        val ackReq1 = Unpooled.buffer()
        with(BomberActionAckReq) { ackReq1.handle(cs) }
        assertTrue(runner.isIntroUnlocked, "收到 C→S op 172 后应立即解锁 Bot")
        val ackReq2 = Unpooled.buffer()
        with(BomberActionAckReq) { ackReq2.handle(cs) }
        assertTrue(runner.isIntroUnlocked)

        // 4) 解锁后首帧 tick：elapsedMs 从 0 起算，Bot 开始正常移动与放泡
        runner.tick(nowMs = t0 + 1_230L, dtMs = 30L)
        assertEquals(listOf(0L), observedElapsed, "解锁后首帧 elapsedMs 应从 0 起算")
        assertEquals(1, sentMoves.size)
        assertTrue(sentMoves.single().second > startPx.first)
        assertEquals(1, battle.activeBombCountForSlot(botSlot))
    }

    @Test
    fun `bot intro lock unlocks automatically on fallback timeout`() {
        val mapTpl = MapCatalog.of(176)!!
        val openCell = (0 until mapTpl.height).asSequence().flatMap { r ->
            (0 until mapTpl.width - 1).asSequence().map { c -> bnbemu.data.MapCell(r, c) }
        }.first { c ->
            !mapTpl.isInitiallyBlocked(c.row, c.col) && !mapTpl.isInitiallyBlocked(c.row, c.col + 1)
        }
        val startPx = openCell.toBomberPixel()

        BotBrainRegistry.register("test_right_only") {
            object : BotBrain {
                override val id = "test_right_only"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent =
                    BotBattleIntent(move = BotMoveDirection.RIGHT, placeBomb = false)
            }
        }

        val room = createNormalPvpRoom("Intro Fallback Test")
        val botSlot = room.addServerBot(color = 3, brainId = "test_right_only")!!
        drainPackets()
        val battle = room.startGame(loadedMapId = 176, spawnPixels = mapOf(botSlot to startPx))
        battle.stopSimulation()

        val sentMoves = mutableListOf<Int>()
        val runner = BotBattleRunner(
            battle = battle,
            mapId = 176,
            spawnPixels = mapOf(botSlot to startPx),
            sendProbe = {},
            sendMove = { _, _, x, _, _, _ -> sentMoves += x },
            introFallbackTimeoutMs = 2_000L,
        )
        battle.botRunner = runner
        val t0 = 30_000L
        runner.init(t0)

        runner.tick(nowMs = t0 + 1_999L, dtMs = 30L)
        assertFalse(runner.isIntroUnlocked)
        assertTrue(sentMoves.isEmpty())

        runner.tick(nowMs = t0 + 2_000L, dtMs = 30L)
        assertTrue(runner.isIntroUnlocked, "达到兜底超时后应自动解锁")
        assertEquals(1, sentMoves.size)
        assertTrue(sentMoves.single() > startPx.first)
    }

    @Test
    fun `DummyBotBrain finishes full cell without half-cell ping-pong oscillation`() {
        val brain = bnbemu.server.bot.DummyBotBrain(stepPeriodMs = 1_200L, bombIntervalMs = 0L)
        val rows = 13
        val cols = 15
        // 构造一个最右侧只有 (2, 13) <-> (2, 14) 两格通畅的死胡同（复现 bot1.pcapng 的边界场景）
        val sim = bnbemu.server.sim.BattleSimulation(width = cols, height = rows)
        val wallTile = bnbemu.data.InitialCellTile(kind = bnbemu.data.TileKind.WALL)
        val initialTiles = Array(rows * cols) { wallTile }.apply {
            this[2 * cols + 13] = bnbemu.data.InitialCellTile.EMPTY
            this[2 * cols + 14] = bnbemu.data.InitialCellTile.EMPTY
        }
        sim.reset(
            initialTiles = initialTiles,
            slotSpecs = listOf(
                bnbemu.server.sim.SimSlotSpec(
                    slotId = 1,
                    teamId = 1,
                    spawnPosX = 13 * 40,
                    spawnPosY = 2 * 40 + 39,
                ),
            ),
            startNowMs = 10_000L,
        )

        var posX = 13 * 40 // 520, 对齐 (2, 13)
        val dirs = mutableListOf<BotMoveDirection>()
        var elapsed = 0L

        // 以 33ms 步长模拟 1 秒：从 520 走到 560 之前（跨过 540 半格线时）绝不可提前掉头
        repeat(30) {
            val gridCol = SimConfig.pixelToGridCol(posX, cols)
            sim.syncClock(10_000L + elapsed)
            sim.setElapsedMs(elapsed)
            sim.slots[1].posX = posX
            sim.slots[1].gridCol = gridCol
            val intent = brain.decideBattle(sim.observationView(1))
            dirs += intent.move
            posX = (posX + intent.move.dx * 4).coerceIn(520, 560)
            elapsed += 33L
        }

        // 前 10 步从 520->560 必须一路保持 RIGHT，不得在 x=540 (gridCol=14) 处立刻折返 LEFT
        assertTrue(dirs.take(10).all { it == BotMoveDirection.RIGHT }, "跨半格线时必须走完一整格: $dirs")
        // 到达 560 后转向 LEFT 并一路走完一整格回 520
        val leftStart = dirs.indexOf(BotMoveDirection.LEFT)
        assertTrue(leftStart in 10..12, "到达目标格中心 560 后再折返: leftStart=$leftStart, dirs=$dirs")
        assertTrue(dirs.drop(leftStart).take(10).all { it == BotMoveDirection.LEFT }, "折返后也必须走完一整格: $dirs")
    }

    @Test
    fun `BotDriver keeps input moveAction when corner-nudging`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")
        // 找一处上方两格为 [空格, 墙]、下方两格为 [空格, 空格] 的拐角：bot 从上方偏 10px 向右挤，触发向下对齐
        val corner = (0 until villageTpl.height - 1).asSequence().flatMap { r ->
            (0 until villageTpl.width - 1).asSequence().map { c -> bnbemu.data.MapCell(r, c) }
        }.first { c ->
            villageTpl.initialTileAt(c.row, c.col).walkable &&
                !villageTpl.initialTileAt(c.row, c.col + 1).walkable &&
                villageTpl.initialTileAt(c.row + 1, c.col).walkable &&
                villageTpl.initialTileAt(c.row + 1, c.col + 1).walkable
        }

        BotBrainRegistry.register("test_nudge_right") {
            object : BotBrain {
                override val id = "test_nudge_right"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent =
                    BotBattleIntent(move = BotMoveDirection.RIGHT)
            }
        }

        val room = createNormalPvpRoom("Nudge Axis Test")
        val botSlot = room.addServerBot(color = 3, brainId = "test_nudge_right")!!
        drainPackets()
        // 起点设在 (corner.col*40, corner.row*40 + 39 + 10)，跨在 corner.row 与 corner.row+1 之间
        val startPx = (corner.col * 40) to (corner.row * 40 + 39 + 10)
        val battle = room.startGame(loadedMapId = villageRef.mapId, spawnPixels = mapOf(botSlot to startPx))
        battle.stopSimulation()

        val sentActions = mutableListOf<Int>()
        val runner = BotBattleRunner(
            battle = battle,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(botSlot to startPx),
            sendProbe = {},
            sendMove = { _, _, _, _, action, _ -> sentActions += action },
        )
        battle.botRunner = runner
        val t0 = 40_000L
        runner.init(t0)
        battle.onIntroFinished()

        runner.tick(nowMs = t0 + 33L, dtMs = 33L)
        val state = battle.slotState(botSlot)!!
        assertTrue(state.posY > startPx.second, "拐角偏心向右挤应触发向下滑移 (posY=${state.posY}, startY=${startPx.second})")
        assertEquals(BotMoveDirection.RIGHT.moveAction, sentActions.single(), "向下贴边滑移时 UDP action 应保持按键朝向 RIGHT(22)")
    }

    @Test
    fun `trapped ServerBot stays alive past 5s for bubble whitening and dies at 7s timeout`() {
        val room = createNormalPvpRoom("Trapped Timeout Test")
        val botSlot = room.addServerBot(color = 3)!!
        drainPackets()

        val battle = room.startGame(loadedMapId = 176)
        battle.stopSimulation()

        val runner = BotBattleRunner(
            battle = battle,
            mapId = 176,
            spawnPixels = emptyMap(),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battle.botRunner = runner
        val t0 = 10_000L
        runner.init(t0)
        battle.onIntroFinished()

        val botState = battle.slotState(botSlot)!!
        battle.sim.explodeAt(centerRow = botState.gridX, centerCol = botState.gridY, power = 2, nowMs = t0 + 30L)
        runner.tick(nowMs = t0 + 60L, dtMs = 30L)
        assertTrue(botState.isTrapped)
        assertEquals(t0 + 60L + BotBattleRunner.TRAPPED_TIMEOUT_MS, botState.trappedUntilMs)
        drainPackets()

        // 5s..6.9s 期间仍在泡泡中（对应客户端 m_goBubble.counter 151..200 逐渐变白阶段），不得提前处死
        runner.tick(nowMs = t0 + 60L + 5_000L, dtMs = 30L)
        assertTrue(botState.isAlive, "5s 时客户端刚进入泡泡变白阶段，服务端不得提前处死")
        assertTrue(botState.isTrapped)

        runner.tick(nowMs = t0 + 60L + BotBattleRunner.TRAPPED_TIMEOUT_MS - 1L, dtMs = 30L)
        assertTrue(botState.isAlive, "7s 超时前 1ms 仍应存活")

        // 到达 7000ms 超时 -> 服务端广播 op 159 + op 146 state=5 处死 Bot
        runner.tick(nowMs = t0 + 60L + BotBattleRunner.TRAPPED_TIMEOUT_MS, dtMs = 30L)
        assertEquals(SlotMatchState.DEAD, botState.matchState)
        assertFalse(botState.isTrapped)
        val ops = drainPackets().map { it.first }
        assertTrue(159 in ops && 146 in ops, "受困超时后必须广播 BomberDie(159) 与 BomberDeathList(146): $ops")
    }

    @Test
    fun `mixed human and ServerBot session chains all bombs in two phases without layer2 penetration`() {
        val room = createNormalPvpRoom("Full Two-Phase Chain Arena")
        val botSlot = room.addServerBot(color = 3)!!
        drainPackets()

        val camp01Id = MapCatalog.refByName("Camp01")!!.mapId
        val battle = room.startGame(loadedMapId = camp01Id)
        battle.botRunner = null // 固定棋盘上的测试水泡，避免 Bot 自主乱跑/放泡干扰
        drainPackets()

        fun decodeDetonatedBombIds(): List<Int> =
            drainPackets()
                .filter { it.first == 138 }
                .flatMap { (_, body) ->
                    val count = body.Decode1
                    val ids = ArrayList<Int>(count)
                    repeat(count) {
                        val id = body.Decode2
                        val state = body.Decode1
                        if (state == 0) {
                            body.Decode4
                            ids += id
                        }
                    }
                    ids
                }

        // 在 Camp01 上找一块非钉子且全可通行的 2x2 空地（避免地图箱/墙/钉子干扰）
        var baseR = -1
        var baseC = -1
        for (r in 1 until battle.boardHeight - 2) {
            for (c in 1 until battle.boardWidth - 2) {
                val b = battle.sim.board
                val ok = b.isWalkable(r, c) && !b.isPinTileAt(r, c) &&
                    b.isWalkable(r, c + 1) && !b.isPinTileAt(r, c + 1) &&
                    b.isWalkable(r + 1, c) && !b.isPinTileAt(r + 1, c) &&
                    b.isWalkable(r + 1, c + 1) && !b.isPinTileAt(r + 1, c + 1)
                if (ok) {
                    baseR = r
                    baseC = c
                    break
                }
            }
            if (baseR >= 0) break
        }
        assertTrue(baseR >= 0, "Camp01 应存在至少一处非钉子 2x2 连续可通行空地")

        // 1) onTick 到期路径：Bot 泡 201 到期引爆 -> 同帧连锁 Bot 泡 202 与相邻真人泡 101，全部广播 op 138 state=0
        val t0 = battle.sim.nowMs
        battle.sim.registerBomb(
            bombId = 201,
            ownerSlotId = botSlot,
            row = baseR,
            col = baseC,
            power = 1,
            expireAtOverrideMs = t0 + 100L,
        )
        battle.sim.registerBomb(
            bombId = 202,
            ownerSlotId = botSlot,
            row = baseR,
            col = baseC + 1,
            power = 1,
            expireAtOverrideMs = t0 + 2_800L,
        )
        battle.sim.registerBomb(
            bombId = 101,
            ownerSlotId = 0,
            row = baseR + 1,
            col = baseC,
            power = 1,
            expireAtOverrideMs = t0 + 2_800L,
        )

        // 推进定时模拟循环到 201 到期
        ch.advanceTimeBy(120L, TimeUnit.MILLISECONDS)
        ch.runPendingTasks()

        val tickDetonated = decodeDetonatedBombIds()
        assertTrue(201 in tickDetonated, "到期 Bot 泡 201 必须广播 op 138 state=0: $tickDetonated")
        assertTrue(202 in tickDetonated, "被连锁的 Bot 泡 202 必须同帧广播 op 138 state=0: $tickDetonated")
        assertTrue(101 in tickDetonated, "被连锁的真人泡 101 必须同帧连锁并广播 op 138 state=0: $tickDetonated")
        assertNull(battle.getBomb(201))
        assertNull(battle.getBomb(202))
        assertNull(battle.getBomb(101))

        // 2) C→S op 108 路径：真人泡 101 (baseR+1, baseC) 被 op 108 引爆 ->
        //    同时连锁相邻已激活 Bot 泡 203 (baseR+1, baseC+1) 与相邻真人泡 102 (baseR, baseC)
        battle.sim.registerBomb(
            bombId = 101,
            ownerSlotId = 0,
            row = baseR + 1,
            col = baseC,
            power = 1,
            expireAtOverrideMs = battle.sim.nowMs + 2_800L,
        )
        battle.sim.registerBomb(
            bombId = 203,
            ownerSlotId = botSlot,
            row = baseR + 1,
            col = baseC + 1,
            power = 1,
            isSpecial = true,
            expireAtOverrideMs = battle.sim.nowMs + 2_800L,
        )
        battle.sim.registerBomb(
            bombId = 102,
            ownerSlotId = 0,
            row = baseR,
            col = baseC,
            power = 1,
            expireAtOverrideMs = battle.sim.nowMs + 2_800L,
        )
        drainPackets()

        val op108 = encodeReq {
            Encode2(101)
            Encode1(baseR + 1)
            Encode1(baseC)
            Encode2(0)
        }
        with(BombHitReq) { op108.handle(cs) }

        val op108Detonated = decodeDetonatedBombIds()
        assertEquals(listOf(101, 102, 203), op108Detonated, "op 108 引爆 101 时必须立即连锁广播真人泡 102 与 Bot 泡 203")
        assertNull(battle.getBomb(101))
        assertNull(battle.getBomb(203))
        assertNull(battle.getBomb(102))

        // 3) 线上防幽灵消块回归：找同一行内连续 2 格空地 + 2 格可破坏箱（空, 空, 箱1, 箱2）
        var rowClear = -1
        var c0 = -1
        for (r in 0 until battle.boardHeight) {
            for (c in 0 until battle.boardWidth - 3) {
                val b = battle.sim.board
                if (b.isWalkable(r, c) && !b.isPinTileAt(r, c) &&
                    b.isWalkable(r, c + 1) && !b.isPinTileAt(r, c + 1) &&
                    b.isDestructible(r, c + 2) && b.tileHpAt(r, c + 2) == 1 &&
                    b.isDestructible(r, c + 3)
                ) {
                    rowClear = r
                    c0 = c
                    break
                }
            }
            if (rowClear >= 0) break
        }
        assertTrue(rowClear >= 0, "Camp01 应存在连续 2 格非钉子空地紧邻 2 格可破坏箱子的行段")

        val t1 = battle.sim.nowMs
        // Bot 泡 204 在 c0 即将到期，紧邻的真人泡 103 在 c0+1 还有 2.5s 引信，两泡 power=5 均覆盖箱1(c0+2)与箱2(c0+3)
        battle.sim.registerBomb(bombId = 204, ownerSlotId = botSlot, row = rowClear, col = c0, power = 5, expireAtOverrideMs = t1 + 60L)
        battle.sim.registerBomb(bombId = 103, ownerSlotId = 0, row = rowClear, col = c0 + 1, power = 5, expireAtOverrideMs = t1 + 2_500L)
        drainPackets()

        ch.advanceTimeBy(90L, TimeUnit.MILLISECONDS)
        ch.runPendingTasks()

        assertNull(battle.getBomb(204))
        assertNull(battle.getBomb(103), "真人泡 103 必须同帧随 Bot 泡 204 一起引爆，不再滞留至 2.5s 后穿透二层箱")
        assertEquals(bnbemu.data.TileKind.BREAKING_BOX, battle.sim.board.tileKindAt(rowClear, c0 + 2), "第一层箱 (rowClear, c0+2) 应被炸毁并进入破坏动画")
        assertTrue(battle.sim.board.isDestructible(rowClear, c0 + 3), "两阶段连锁下第二层箱 (rowClear, c0+3) 必须保持完好")

        // 客户端稍后补发 op 126 消除第一层箱，并推进到原 103 到期时刻，第二层箱依然完好且第一层箱已解锁通行
        val op126 = encodeReq {
            Encode1(rowClear)
            Encode1(c0 + 2)
            Encode1(0)
            Encode2(0xFFFF)
        }
        with(DestroyBoxReq) { op126.handle(cs) }
        ch.advanceTimeBy(2_600L, TimeUnit.MILLISECONDS)
        ch.runPendingTasks()
        assertTrue(battle.sim.board.isWalkable(rowClear, c0 + 2), "破箱动画结束后第一层箱应解锁通行")
        assertTrue(battle.sim.board.isDestructible(rowClear, c0 + 3), "原真人泡到期时刻后第二层箱仍不得被幽灵引爆破坏")
    }
}
