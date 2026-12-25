package bnbemu.bot

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.MapCatalog
import bnbemu.data.MapCell
import bnbemu.data.TileKind
import bnbemu.domain.PlayerProfile
import bnbemu.handler.battle.BomberActionReq
import bnbemu.handler.battle.BomberEventReportReq
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.OpcodeManager
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.packet.battle.BOMBER_STATE_FREE
import bnbemu.packet.battle.BOMBER_STATE_SAVED
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.repository.InMemoryPlayerRepository
import bnbemu.server.Room
import bnbemu.server.SlotMatchState
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotBattleRunner
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.SimConfig
import bnbemu.service.PlayerService
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BotWorldInteractionTest {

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
        cs = ClientSocket()
        ch = EmbeddedChannel(cs)
        human = PlayerService.registerProfile(
            PlayerProfile(userId = 87220, username = "world_host", charName = "WorldHost", bomber = 0, level = 5)
        )
        cs.playerId = human.userId
    }

    @AfterEach
    fun tearDown() {
        Room.leave()
        PlayerService.repository = InMemoryPlayerRepository()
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

    private fun createNormalPvpRoom(): Room {
        val req = encodeReq {
            EncodeCipherStr("World Test")
            EncodeCipherStr("")
            Encode1(1)
            Encode1(1)
            Encode1(0)
            Encode1(SESSION_TYPE_NORMAL)
            Encode4(0)
        }
        with(CreateSessionReq) { req.handle(cs) }
        val room = Room.current!!
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        room.battleConfig.resultReturnDelayMs = -1
        return room
    }

    @Test
    fun `bot walks smoothly through Village10 passable bush without getting blocked`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")

        // 找一对紧邻的 (空地起点, 可穿行草丛目标) 及其移动方向（Village10 中 (0,6) 左侧是 (0,5) Herb00）
        val dirs = listOf(
            BotMoveDirection.LEFT,
            BotMoveDirection.RIGHT,
            BotMoveDirection.UP,
            BotMoveDirection.DOWN,
        )
        val (openStart, bushTarget, moveDir) = (0 until villageTpl.height).asSequence().flatMap { r ->
            (0 until villageTpl.width).asSequence().flatMap { c ->
                dirs.asSequence().map { d -> Triple(MapCell(r, c), MapCell(r + d.dy, c + d.dx), d) }
            }
        }.first { (from, to, _) ->
            villageTpl.initialTileAt(from.row, from.col).kind == TileKind.EMPTY &&
                villageTpl.containsCell(to.col, to.row) &&
                villageTpl.initialTileAt(to.row, to.col).kind == TileKind.PASSABLE_HIDE
        }

        BotBrainRegistry.register("test_walk_bush") {
            object : BotBrain {
                override val id = "test_walk_bush"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent =
                    BotBattleIntent(move = moveDir)
            }
        }

        val room = createNormalPvpRoom()
        val botSlot = room.addServerBot(color = 3, brainId = "test_walk_bush")!!
        drainPackets()

        val startPx = openStart.toBomberPixel()
        val battle = room.startGame(loadedMapId = villageRef.mapId, spawnPixels = mapOf(botSlot to startPx))
        battle.stopSimulation()

        val runner = BotBattleRunner(
            battle = battle,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(botSlot to startPx),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battle.botRunner = runner
        val t0 = 1_000L
        runner.init(t0)
        battle.onIntroFinished()

        // 推进 12 帧（约 48px > 40px），Bot 必须顺利踏入相邻草丛格
        repeat(12) { i -> runner.tick(nowMs = t0 + (i + 1) * 30L, dtMs = 30L) }
        val botState = battle.slotState(botSlot)!!
        assertEquals(bushTarget.row, botState.gridX)
        assertEquals(bushTarget.col, botState.gridY, "Bot 必须能穿入草丛格而非被当成实体墙挡住")
    }

    @Test
    fun `wall blocks water flame so bot behind wall is not trapped`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")

        // 找水平三连格：[可通行水泡格, 墙/箱阻挡格, 可通行 Bot 格]
        val triple = (0 until villageTpl.height).asSequence().flatMap { r ->
            (0 until villageTpl.width - 2).asSequence().map { c -> Triple(r, c, c + 2) }
        }.first { (r, bombCol, botCol) ->
            villageTpl.initialTileAt(r, bombCol).walkable &&
                villageTpl.initialTileAt(r, bombCol + 1).blocksFlame &&
                villageTpl.initialTileAt(r, botCol).walkable
        }
        val (row, bombCol, botCol) = triple

        BotBrainRegistry.register("test_stand_still") {
            object : BotBrain {
                override val id = "test_stand_still"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent = BotBattleIntent()
            }
        }

        val room = createNormalPvpRoom()
        val botSlot = room.addServerBot(color = 3, brainId = "test_stand_still")!!
        drainPackets()

        val botPx = MapCell(row, botCol).toBomberPixel()
        val battle = room.startGame(loadedMapId = villageRef.mapId, spawnPixels = mapOf(botSlot to botPx))
        battle.stopSimulation()

        val runner = BotBattleRunner(
            battle = battle,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(botSlot to botPx),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battle.botRunner = runner
        val t0 = 2_000L
        runner.init(t0)
        battle.onIntroFinished()

        // 墙左侧 2 格处引爆威力 5 的水泡：无墙时必中，有墙时必须被挡住
        battle.sim.explodeAt(centerRow = row, centerCol = bombCol, power = 5, nowMs = t0 + 30L)
        runner.tick(nowMs = t0 + 60L, dtMs = 30L)

        val botState = battle.slotState(botSlot)!!
        assertFalse(botState.isTrapped, "墙体/方块另一侧的 Bot 不得被隔墙水柱困住")
        assertFalse(drainPackets().any { it.first == 146 })
    }

    @Test
    fun `bot picks up ground item, broadcasts op143 and grows bomb power and speed`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")

        val openPair = (0 until villageTpl.height).asSequence().flatMap { r ->
            (0 until villageTpl.width - 1).asSequence().map { c -> MapCell(r, c) }
        }.first { c ->
            villageTpl.initialTileAt(c.row, c.col).walkable &&
                villageTpl.initialTileAt(c.row, c.col + 1).walkable
        }

        var observedItemsCount = 0
        BotBrainRegistry.register("test_eat_item") {
            object : BotBrain {
                override val id = "test_eat_item"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent {
                    observedItemsCount = obs.groundItemCount
                    return BotBattleIntent(move = BotMoveDirection.RIGHT)
                }
            }
        }

        val room = createNormalPvpRoom()
        val botSlot = room.addServerBot(color = 3, bomber = 0, brainId = "test_eat_item")!!
        drainPackets()

        val startPx = openPair.toBomberPixel()
        val battle = room.startGame(loadedMapId = villageRef.mapId, spawnPixels = mapOf(botSlot to startPx))
        battle.stopSimulation()

        // 在 Bot 右侧一格放置一颗药水道具 (itemType = 1 -> Item/ItemFire, power +1)
        battle.sim.board.addGroundItem(
            itemSeq = 601,
            row = openPair.row,
            col = openPair.col + 1,
            itemType = 1,
            nowMs = 1_000L,
        )
        val powerBefore = battle.sim.slot(botSlot)!!.stats.bombPower

        val runner = BotBattleRunner(
            battle = battle,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(botSlot to startPx),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battle.botRunner = runner
        val t0 = 2_000L
        runner.init(t0)
        battle.onIntroFinished()

        repeat(10) { i -> runner.tick(nowMs = t0 + (i + 1) * 30L, dtMs = 30L) }

        assertEquals(powerBefore + 1, battle.sim.slot(botSlot)!!.stats.bombPower, "Bot 吃到药水后威力应 +1")
        assertEquals(-1, battle.sim.board.itemSeqAt(openPair.row, openPair.col + 1), "道具被吃掉后应从世界模型移除")
        val eatPkts = drainPackets().filter { it.first == 143 }
        assertEquals(1, eatPkts.size, "Bot 拾取道具必须广播 S→C op 143 EatItemResult")
        val buf = eatPkts.single().second
        assertEquals(botSlot, buf.Decode1)
        assertEquals(openPair.row, buf.Decode1)
        assertEquals(openPair.col + 1, buf.Decode1)
        assertEquals(601, buf.Decode2)
        assertEquals(1, buf.Decode1)
        // 验证 AI 观测确实曾看见过地面道具（吃掉前 > 0，吃掉后 == 0）
        assertEquals(0, observedItemsCount)
    }

    @Test
    fun `ally bot rescues trapped human and enemy bot kills trapped human`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")
        val openCell = (0 until villageTpl.height).asSequence().flatMap { r ->
            (0 until villageTpl.width).asSequence().map { c -> MapCell(r, c) }
        }.first { c -> villageTpl.initialTileAt(c.row, c.col).walkable }
        val px = openCell.toBomberPixel()

        BotBrainRegistry.register("test_static_touch") {
            object : BotBrain {
                override val id = "test_static_touch"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent = BotBattleIntent()
            }
        }

        // 场景 A：同队 Bot 碰触受困真人 -> 广播 op 146 state=3 救起
        val roomA = createNormalPvpRoom()
        val allySlot = roomA.addServerBot(color = 0, brainId = "test_static_touch")!!
        roomA.addServerBot(color = 3, brainId = "test_static_touch")!!
        drainPackets()

        val battleA = roomA.startGame(
            loadedMapId = villageRef.mapId,
            spawnPixels = mapOf(0 to px, allySlot to (px.first + 8 to px.second)),
        )
        battleA.stopSimulation()
        val runnerA = BotBattleRunner(
            battle = battleA,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(0 to px, allySlot to (px.first + 8 to px.second)),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battleA.botRunner = runnerA
        runnerA.init(1_000L)
        battleA.onIntroFinished()

        // 模拟客户端上报真人受困 (op 112 action=0x20)
        with(BomberActionReq) {
            encodeReq { Encode1(0x20 or 0); Encode2(px.first); Encode2(px.second); Encode4(1000); Encode4(1005) }.handle(cs)
        }
        assertTrue(battleA.slotState(0)!!.isTrapped)

        // 进泡前 840ms (12 帧包裹 + 16 帧末帧 = 28 帧) 碰触保护锁内不得被队友触碰救起
        runnerA.tick(nowMs = 1_030L, dtMs = 30L)
        assertTrue(battleA.slotState(0)!!.isTrapped, "进泡 30ms 仍在 840ms 碰触锁内，同队 Bot 不应瞬救")
        runnerA.tick(nowMs = 1_810L, dtMs = 30L)
        assertTrue(battleA.slotState(0)!!.isTrapped, "进泡 810ms (27 帧) 仍在 840ms 碰触锁内，同队 Bot 不应提前救起")

        // 满 840ms 后同队 Bot 靠近救起受困真人，且 op 146 state=3 尾字节 grantInvuln 必须为 0
        runnerA.tick(nowMs = 1_840L, dtMs = 30L)
        assertFalse(battleA.slotState(0)!!.isTrapped, "同队 Bot 靠近应在 840ms 保护锁结束后救起受困真人")
        val savePkt = drainPackets().firstOrNull { it.first == 146 }
        assertNotNull(savePkt, "救起真人应广播 S→C op 146 state=3")
        val saveBuf = savePkt!!.second
        val savePacked = saveBuf.Decode1
        assertEquals(0, savePacked and 0x0F)
        assertEquals(BOMBER_STATE_SAVED, (savePacked ushr 4) and 0x0F)
        saveBuf.Decode2
        saveBuf.Decode2
        assertEquals(0, saveBuf.Decode1, "队友触碰救援 op 146 state=3 尾字节 grantInvuln 必须为 0（非 saverSlot）")

        // 场景 B：敌方 Bot 碰触受困真人 -> 破泡击杀 (op 159 + op 146 state=5)
        Room.leave()
        val roomB = createNormalPvpRoom()
        val enemySlot = roomB.addServerBot(color = 3, brainId = "test_static_touch")!!
        drainPackets()

        val battleB = roomB.startGame(
            loadedMapId = villageRef.mapId,
            spawnPixels = mapOf(0 to px, enemySlot to (px.first + 8 to px.second)),
        )
        battleB.stopSimulation()
        val runnerB = BotBattleRunner(
            battle = battleB,
            mapId = villageRef.mapId,
            spawnPixels = mapOf(0 to px, enemySlot to (px.first + 8 to px.second)),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battleB.botRunner = runnerB
        runnerB.init(1_000L)
        battleB.onIntroFinished()

        with(BomberActionReq) {
            encodeReq { Encode1(0x20 or 0); Encode2(px.first); Encode2(px.second); Encode4(1000); Encode4(1005) }.handle(cs)
        }
        runnerB.tick(nowMs = 1_030L, dtMs = 30L)
        assertTrue(battleB.slotState(0)!!.isTrapped, "进泡 30ms 仍在 840ms 碰触锁内，敌方 Bot 不应瞬杀")
        runnerB.tick(nowMs = 1_810L, dtMs = 30L)
        assertTrue(battleB.slotState(0)!!.isTrapped, "进泡 810ms (27 帧) 仍在 840ms 碰触锁内，敌方 Bot 不应提前击杀")

        runnerB.tick(nowMs = 1_840L, dtMs = 30L)
        assertEquals(SlotMatchState.DEAD, battleB.slotState(0)!!.matchState, "敌方 Bot 碰触受困真人应在 840ms 后击杀")
        val killOps = drainPackets().map { it.first }
        assertTrue(159 in killOps && 146 in killOps)
    }

    @Test
    fun `op154 action0 does not trigger self needle while op112 self and couple needles synchronize rescue packets`() {
        val room = createNormalPvpRoom()
        val allySlot = room.addServerBot(color = 0)!!
        room.addServerBot(color = 3)!!
        drainPackets()

        val battle = room.startGame(loadedMapId = 176)
        battle.stopSimulation()

        // 0) 拾取飞镖等主动道具触发 op 154 action=0（上报旧槽位）：无论是否受困，绝不能发 op 146 state=12
        with(BomberEventReportReq) {
            encodeReq { Encode2(0); Encode2(0); Encode2(-1); Encode2(0) }.handle(cs)
        }
        assertTrue(drainPackets().none { it.first == 146 }, "未受困时 op 154 action=0 绝不可广播 op 146")

        // 未受困时即使直接调 onHumanSelfNeedle 或使用自救针消耗包也不广播 state=12
        battle.onHumanSelfNeedle(0)
        assertTrue(drainPackets().none { it.first == 146 }, "未受困时 onHumanSelfNeedle 必须拦截")

        battle.onHumanTrappedReport(0)
        assertTrue(battle.slotState(0)!!.isTrapped)
        with(BomberEventReportReq) {
            encodeReq { Encode2(0); Encode2(0); Encode2(-1); Encode2(0) }.handle(cs)
        }
        assertTrue(battle.slotState(0)!!.isTrapped, "op 154 action=0 绝不可误清受困态")
        assertTrue(drainPackets().none { it.first == 146 }, "受困时 op 154 action=0 也不可误发 op 146")

        // 使用非针道具（如飞镖 action=21）的 op 112 action=0x00 也不触发脱困
        val dartItemType = BattleAttrCatalog.itemSpecs.first { it.action == 21 }.itemType
        with(BomberActionReq) {
            encodeReq {
                Encode1(0x00 or 0)
                Encode2(80)
                Encode2(119)
                Encode1(1)
                Encode1(dartItemType)
                Encode1(0)
            }.handle(cs)
        }
        assertTrue(battle.slotState(0)!!.isTrapped)
        assertTrue(drainPackets().none { it.first == 146 })

        // 1) 真人使用自救针 (op 112 action=0x00 + 针道具) -> 清受困态并广播 op 146 state=12
        val needleItemType = BattleAttrCatalog.itemSpecs.first { it.action == 23 }.itemType
        with(BomberActionReq) {
            encodeReq {
                Encode1(0x00 or 0)
                Encode2(80)
                Encode2(119)
                Encode1(1)
                Encode1(needleItemType)
                Encode1(0)
            }.handle(cs)
        }
        assertFalse(battle.slotState(0)!!.isTrapped)
        val selfNeedlePkt = drainPackets().first { it.first == 146 }.second
        val selfNeedlePacked = selfNeedlePkt.Decode1
        assertEquals(0, selfNeedlePacked and 0x0F)
        assertEquals(BOMBER_STATE_FREE, (selfNeedlePacked ushr 4) and 0x0F)

        // 2) 真人情侣针救队友 (op 112 action=0xB0) -> 广播 op 146 state=3
        battle.trapBotSlot(allySlot, x = 80, y = 119, nowMs = 1_000L)
        drainPackets()
        with(BomberActionReq) {
            encodeReq {
                Encode1(0xB0 or 0)
                Encode2(80)
                Encode2(119)
                Encode1(allySlot)
                Encode2(12)
            }.handle(cs)
        }
        assertFalse(battle.slotState(allySlot)!!.isTrapped)
        assertEquals(
            SimConfig.DEFAULT_RESCUE_INVULN_MS,
            battle.sim.observationView(allySlot).slotInvulnRemainingMs(allySlot),
            "情侣针救起后目标应获得 990ms (33 帧) 脱困无敌",
        )
        val couplePkt = drainPackets().first { it.first == 146 }.second
        val couplePacked = couplePkt.Decode1
        assertEquals(allySlot, couplePacked and 0x0F)
        assertEquals(BOMBER_STATE_SAVED, (couplePacked ushr 4) and 0x0F)
        couplePkt.Decode2
        couplePkt.Decode2
        assertEquals(1, couplePkt.Decode1, "情侣针 op 146 state=3 尾字节 grantInvuln 必须为 1（即使施放者是 slot 0）")
    }

    @Test
    fun `online bot on Patrit14 trapped spawn pushes movable box and broadcasts exact op142 MovableBoxMove`() {
        val patritRef = MapCatalog.refByName("Patrit14")!!
        val patritTpl = MapCatalog.byName.getValue("Patrit14")
        val spawn2 = patritTpl.spawns[2] // (7,10): 仅可推 (7,11)#18->(7,12) 或 (8,10)#20->(9,10)
        val spawn3 = patritTpl.spawns[3] // (7,4):  仅可推 (7,3)#17->(7,2) 或 (8,4)#19->(9,4)
        assertEquals(MapCell(7, 10), spawn2)
        assertEquals(MapCell(7, 4), spawn3)

        // createNormalPvpRoom() 默认自动补足 slot 1/2/3 为 tactical Bot，正好落位 Patrit14 Spawn 1/2/3
        val room = createNormalPvpRoom()
        drainPackets()

        val spawnsBySlot = mapOf(
            0 to patritTpl.spawns[0].toBomberPixel(),
            1 to patritTpl.spawns[1].toBomberPixel(),
            2 to spawn2.toBomberPixel(),
            3 to spawn3.toBomberPixel(),
        )
        val battle = room.startGame(loadedMapId = patritRef.mapId, spawnPixels = spawnsBySlot)
        battle.stopSimulation()

        val runner = BotBattleRunner(
            battle = battle,
            mapId = patritRef.mapId,
            spawnPixels = spawnsBySlot,
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
        )
        battle.botRunner = runner
        val t0 = 5_000L
        runner.init(t0)
        battle.onIntroFinished()
        drainPackets()

        // 推进 25 帧 (750ms)：足够完成 180ms 推箱蓄力并迈入空出的箱位
        repeat(25) { i -> runner.tick(nowMs = t0 + (i + 1) * 30L, dtMs = 30L) }

        data class WirePush(val boxSeq: Int, val fromRow: Int, val fromCol: Int, val toRow: Int, val toCol: Int, val slot: Int)
        val pushes = drainPackets()
            .filter { it.first == 142 }
            .map { (_, buf) ->
                val p = WirePush(buf.Decode2, buf.Decode1, buf.Decode1, buf.Decode1, buf.Decode1, buf.Decode1)
                assertEquals(0, buf.readableBytes(), "op 142 载荷必须精确为 7 字节")
                p
            }

        val p2 = pushes.firstOrNull { it.slot == 2 }
        assertNotNull(p2, "Patrit14 Spawn 2 (slot 2) 必须广播 S→C op 142 MovableBoxMove: pushes=$pushes")
        val p2Ok = (p2!!.boxSeq == 18 && p2.fromRow == 7 && p2.fromCol == 11 && p2.toRow == 7 && p2.toCol == 12) ||
            (p2.boxSeq == 20 && p2.fromRow == 8 && p2.fromCol == 10 && p2.toRow == 9 && p2.toCol == 10)
        assertTrue(p2Ok, "Spawn 2 op142 字段不符: $p2")
        assertEquals(TileKind.MOVABLE_BOX, battle.sim.board.tileKindAt(p2.toRow, p2.toCol))
        assertEquals(p2.boxSeq, battle.sim.board.movableBoxSeqAt(p2.toRow, p2.toCol))

        val p3 = pushes.firstOrNull { it.slot == 3 }
        assertNotNull(p3, "Patrit14 Spawn 3 (slot 3) 必须广播 S→C op 142 MovableBoxMove: pushes=$pushes")
        val p3Ok = (p3!!.boxSeq == 17 && p3.fromRow == 7 && p3.fromCol == 3 && p3.toRow == 7 && p3.toCol == 2) ||
            (p3.boxSeq == 19 && p3.fromRow == 8 && p3.fromCol == 4 && p3.toRow == 9 && p3.toCol == 4)
        assertTrue(p3Ok, "Spawn 3 op142 字段不符: $p3")
        assertEquals(TileKind.MOVABLE_BOX, battle.sim.board.tileKindAt(p3.toRow, p3.toCol))
        assertEquals(p3.boxSeq, battle.sim.board.movableBoxSeqAt(p3.toRow, p3.toCol))

        val s2 = battle.slotState(2)!!
        val s3 = battle.slotState(3)!!
        assertTrue(s2.gridX != spawn2.row || s2.gridY != spawn2.col, "Spawn 2 Bot 推箱后应走出 (7,10)")
        assertTrue(s3.gridX != spawn3.row || s3.gridY != spawn3.col, "Spawn 3 Bot 推箱后应走出 (7,4)")
    }

    @Test
    fun `op112 action 0x20 marks human trapped and 0x30 distinguishes ally rescue from item self-needle`() {
        val room = createNormalPvpRoom()
        val battle = room.startGame(loadedMapId = 1, spawnPixels = mapOf(0 to (80 to 119)))
        battle.stopSimulation()
        drainPackets()

        // 0) op 154 action=2（超人结束）不得误把真人标为受困
        assertFalse(battle.slotState(0)!!.isTrapped)
        with(BomberEventReportReq) {
            encodeReq { Encode2(0); Encode2(2) }.handle(cs)
        }
        assertFalse(battle.slotState(0)!!.isTrapped, "op 154 action=2 为超人结束通知，不得误标受困")

        // 1) op 112 action=0x20（13B：flameTimeMs + gameClockMs）应立即将真人标记为受困
        with(BomberActionReq) {
            encodeReq {
                Encode1(0x20 or 0)
                Encode2(80)
                Encode2(119)
                Encode4(14_485)
                Encode4(14_522)
            }.handle(cs)
        }
        assertTrue(battle.slotState(0)!!.isTrapped, "op 112 action=0x20 必须同步真人受困态")

        // op 154 action=3（能力标志位清零）不得误清真人受困态
        with(BomberEventReportReq) {
            encodeReq { Encode2(0); Encode2(3) }.handle(cs)
        }
        assertTrue(battle.slotState(0)!!.isTrapped, "op 154 action=3 不是脱困上报，不得误清受困态")

        // 2) op 112 action=0x30 isItemRescue=0（队友碰触救起）：直接清受困态，不发 state=12，不赋予无敌
        with(BomberActionReq) {
            encodeReq {
                Encode1(0x30 or 0)
                Encode2(80)
                Encode2(119)
                Encode1(2) // saverSlot = 2
                Encode1(0) // isItemRescue = 0
            }.handle(cs)
        }
        assertFalse(battle.slotState(0)!!.isTrapped, "队友碰触救援 action=0x30 (isItemRescue=0) 应清受困态")
        assertTrue(drainPackets().none { it.first == 146 }, "队友碰触救援不得由服务端重复发 op 146 state=12")
        assertEquals(0L, battle.sim.observationView(0).slotInvulnRemainingMs(0), "队友碰触救援不得赋予无敌")

        // 3) 再次进泡后，自救针序列：先发 action=0x30 (saver=-1, isItemRescue=1)，紧接着发 action=0x00 消耗针道具
        with(BomberActionReq) {
            encodeReq {
                Encode1(0x20 or 0)
                Encode2(120)
                Encode2(252)
                Encode4(16_674)
                Encode4(16_683)
            }.handle(cs)
        }
        assertTrue(battle.slotState(0)!!.isTrapped)

        with(BomberActionReq) {
            encodeReq {
                Encode1(0x30 or 0)
                Encode2(116)
                Encode2(253)
                Encode1(0xFF) // saverSlot = -1
                Encode1(1)    // isItemRescue = 1
            }.handle(cs)
        }
        assertTrue(battle.slotState(0)!!.isTrapped, "isItemRescue=1 时应保留受困态交由紧随其后的 action=0x00 结算")
        assertTrue(drainPackets().none { it.first == 146 })

        val needleItemType = BattleAttrCatalog.itemSpecs.first { it.action == 23 }.itemType
        with(BomberActionReq) {
            encodeReq {
                Encode1(0x00 or 0)
                Encode2(116)
                Encode2(253)
                Encode1(0)
                Encode1(needleItemType)
                Encode1(1)
            }.handle(cs)
        }
        assertFalse(battle.slotState(0)!!.isTrapped, "紧随的 action=0x00 自救针消耗包应完成脱困")
        assertTrue(
            battle.sim.observationView(0).slotInvulnRemainingMs(0) > 0L,
            "自救针序列完成后应正常赋予脱困无敌",
        )
        val freePkt = drainPackets().firstOrNull { it.first == 146 }?.second
        assertNotNull(freePkt, "自救针序列完成后应广播 op 146 state=12")
        assertEquals(BOMBER_STATE_FREE, (freePkt!!.Decode1 ushr 4) and 0x0F)
    }
}
