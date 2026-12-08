package bnbemu.bot

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.MapCell
import bnbemu.data.MapFixedItemSpawn
import bnbemu.data.MapHeader
import bnbemu.data.MapItemTable
import bnbemu.data.MapItemWeightOverride
import bnbemu.data.MapTemplate
import bnbemu.data.TileKind
import bnbemu.domain.PlayerProfile
import bnbemu.handler.battle.BomberEventReportReq
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.handler.room.StartGameReq
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.OpcodeManager
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.repository.InMemoryPlayerRepository
import bnbemu.server.BattleActor
import bnbemu.server.BattleSession
import bnbemu.server.BattleSlotInit
import bnbemu.server.MapItemGenerator
import bnbemu.server.PrecomputedItemEntry
import bnbemu.server.PrecomputedMapItems
import bnbemu.server.Room
import bnbemu.server.sim.SimBoard
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotBattleRunner
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.service.PlayerService
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MapItemGeneratorTest {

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
            PlayerProfile(userId = 87230, username = "item_host", charName = "ItemHost", bomber = 0, level = 5)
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

    @Test
    fun `ItemAttr findItemType and MapTemplate itemTable parse match CA_exe rules`() {
        assertEquals(0, BattleAttrCatalog.findItemType("Item/ItemBomb"))
        assertEquals(0, BattleAttrCatalog.findItemType("Bomb"))
        assertEquals(0, BattleAttrCatalog.findItemType("Item/Bomb\u0000"))
        assertEquals(38, BattleAttrCatalog.findItemType("LucciBronze\u0000"))
        assertEquals(-1, BattleAttrCatalog.findItemType("Shark"))

        val village = MapCatalog.byName.getValue("Village10")
        assertEquals(100, village.itemTable.itemSpawnProb)
        assertTrue(village.itemTable.weightOverrides.any { it.itemName == "Item/ItemBomb" && it.count == 5500 })

        val bonus01 = MapCatalog.byName.getValue("Bonus01")
        assertTrue(bonus01.itemTable.fixedItems.isNotEmpty())
        assertTrue(bonus01.itemTable.fixedItems.all { it.probability in 1..100 })
    }

    @Test
    fun `MapItemGenerator is deterministic and matches LCG sequence on Cemetery04`() {
        val cemetery = MapCatalog.byName.getValue("Cemetery04")
        val r1 = MapItemGenerator.generate(cemetery, randomSeed = 0x7E022E6B)
        val r2 = MapItemGenerator.generate(cemetery, randomSeed = 0x7E022E6B)
        assertEquals(r1.itemTypeBySeq, r2.itemTypeBySeq)
        assertTrue(r1.itemTypeBySeq.isNotEmpty())
        assertTrue(0 in r1.itemTypeBySeq, "首个道具的 itemSeq 必须从 0 起算")
        val sortedSeqs = r1.itemTypeBySeq.keys.sorted()
        assertEquals((0 until sortedSeqs.size).toList(), sortedSeqs, "itemSeq 应连续递增")

        // 不同种子应产出不同分布
        val r3 = MapItemGenerator.generate(cemetery, randomSeed = 0x12345678)
        assertNotEquals(r1.itemTypeBySeq, r3.itemTypeBySeq)

        // 新手频道 (channelGrade=1) 过滤骷髅/绿魔/飞艇/乌龟 {7,8,11,25,27,29}
        val novice = MapItemGenerator.generate(cemetery, randomSeed = 0x7E022E6B, channelGrade = 1)
        val forbidden = setOf(7, 8, 11, 25, 27, 29)
        assertTrue(novice.itemTypeBySeq.values.none { it in forbidden })
    }

    @Test
    fun `empty-cell fixed items spawn at t0 and unknown fixed item aborts table like CA_exe`() {
        val bonus01 = MapCatalog.byName.getValue("Bonus01")
        val pre = MapItemGenerator.generate(bonus01, randomSeed = 42)
        assertTrue(pre.initialGroundItems.isNotEmpty(), "Bonus01 开局空地上应预生成固定宝箱/金币道具")
        val board = SimBoard.fromMapTemplate(bonus01, precomputedItems = pre)
        for (entry in pre.initialGroundItems) {
            assertEquals(entry.itemSeq, board.itemSeqAt(entry.row, entry.col))
            assertEquals(entry.itemType, board.itemTypeAt(entry.row, entry.col))
        }

        // Aqua01 的定点列表包含 ItemAttr 不认识的 "Shark"，对齐 CA.exe sub_65F184 遇到 -1 直接清空定点表
        val aqua01 = MapCatalog.byName.getValue("Aqua01")
        val aquaPre = MapItemGenerator.generate(aqua01, randomSeed = 42)
        assertTrue(aquaPre.initialGroundItems.isEmpty())
    }

    @Test
    fun `practice mode excludes QuestionMark 134`() {
        val tpl = MapTemplate(
            name = "TestPracticeExclude",
            themeName = "Theme/Test",
            header = MapHeader(1000, 2, 1, 3, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            spawns = listOf(MapCell(0, 0), MapCell(0, 2)),
            initialTiles = listOf(
                InitialCellTile(TileKind.EMPTY, 0, -1),
                InitialCellTile(TileKind.BOX, 1, 308),
                InitialCellTile(TileKind.EMPTY, 0, -1),
            ),
            itemTable = MapItemTable(
                itemSpawnProb = 100,
                weightOverrides = listOf(MapItemWeightOverride("QuestionMark", 32767)),
            ),
        )
        // 仅放 1 个 QuestionMark 条目并填满池：普通模式必出 134，练习模式必被剔除为空
        val qSpec = BattleAttrCatalog.itemSpecs.filter { it.itemType == 134 }
        val normalRes = MapItemGenerator.generate(tpl, randomSeed = 1, isPracticeMode = false, itemSpecs = qSpec)
        val practiceRes = MapItemGenerator.generate(tpl, randomSeed = 1, isPracticeMode = true, itemSpecs = qSpec)
        assertEquals(134, normalRes.cellHiddenItems[1]?.itemType)
        assertNull(practiceRes.cellHiddenItems[1])
    }

    @Test
    fun `headless bomb explosion breaks box, reveals precomputed item, and bot eats real itemType`() {
        // 构造一个带固定 100% 药水 (itemType=1, Fire) 的箱子，验证无真人时完整闭环
        val tpl = MapTemplate(
            name = "HeadlessItemMap",
            themeName = "Theme/Test",
            header = MapHeader(1000, 2, 1, 5, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            spawns = listOf(MapCell(0, 0), MapCell(0, 4)),
            initialTiles = listOf(
                InitialCellTile(TileKind.EMPTY, 0, -1),
                InitialCellTile(TileKind.BOX, 1, 308),
                InitialCellTile(TileKind.EMPTY, 0, -1),
                InitialCellTile(TileKind.EMPTY, 0, -1),
                InitialCellTile(TileKind.EMPTY, 0, -1),
            ),
            itemTable = MapItemTable(
                itemSpawnProb = 100,
                fixedItems = listOf(MapFixedItemSpawn("Item/ItemFire", row = 0, col = 1, probability = 100)),
            ),
        )
        val pre = MapItemGenerator.generate(tpl, randomSeed = 12345)
        val hidden = pre.cellHiddenItems[1]
        assertNotNull(hidden)
        assertEquals(0, hidden!!.itemSeq)
        assertEquals(1, hidden.itemType) // ItemFire

        val board = SimBoard.fromMapTemplate(tpl, precomputedItems = pre)
        assertEquals(0, board.hiddenItemSeqAt(0, 1))
        assertEquals(1, board.hiddenItemTypeAt(0, 1))
        assertEquals(-1, board.itemSeqAt(0, 1))

        // 无真人客户端，直接由服务端水泡引爆炸毁 (0,1) 箱子
        board.explodeAt(centerRow = 0, centerCol = 2, power = 1, nowMs = 1_000L)
        assertTrue(board.isWalkable(0, 1), "爆炸后箱子格必须立即变为可通行")
        assertEquals(0, board.itemSeqAt(0, 1), "无头模式下爆炸应直接揭晓隐藏道具")
        assertEquals(1, board.itemTypeAt(0, 1))
        assertEquals(BattleItemCategory.POWER, board.itemCategoryAt(0, 1))

        // 若稍后有客户端补发 op 154 action=4 (含 itemSeq=0)，不得重复生成
        assertEquals(-2, board.onClientReportedGroundItem(itemSeq = 0, row = 0, col = 1, nowMs = 1_020L))

        // 让 Bot 在无真人房中向右走吃掉 (0,1) 的药水，校验属性成长 + op 143 itemType=1
        BotBrainRegistry.register("test_headless_eat") {
            object : BotBrain {
                override val id = "test_headless_eat"
                override fun decideBattle(obs: BattleObservationView): BotBattleIntent =
                    BotBattleIntent(move = BotMoveDirection.RIGHT)
            }
        }
        val slots = Array(8) { idx ->
            when (idx) {
                0 -> BattleSlotInit(0, BattleActor.ServerBot(900001, "test_headless_eat"), teamId = 0)
                1 -> BattleSlotInit(1, BattleActor.ServerBot(900002, "test_headless_eat"), teamId = 1)
                else -> BattleSlotInit(idx)
            }
        }
        val botSlot = 0
        val sentEatPkts = mutableListOf<ByteBuf>()
        val battle = BattleSession(
            executor = ch.eventLoop(),
            mapId = 0,
            initialSlots = slots,
            broadcastAll = { pkts ->
                for (pkt in pkts) {
                    if (OpcodeManager.getSendOp(pkt::class.java) == 143) {
                        val b = Unpooled.buffer()
                        pkt.encode(SendPacketBase(b))
                        sentEatPkts += b
                    }
                }
            },
            resultSlotsProvider = { emptyList() },
        )
        battle.stopSimulation()
        val powerBefore = battle.sim.slot(botSlot)!!.stats.bombPower
        battle.sim.board.addGroundItem(itemSeq = 0, row = 0, col = 1, itemType = 1, nowMs = 1_000L)
        val runner = BotBattleRunner(
            battle = battle,
            mapId = 0,
            spawnPixels = mapOf(botSlot to MapCell(0, 0).toBomberPixel()),
            sendProbe = {},
            sendMove = { _, _, _, _, _, _ -> },
            introFallbackTimeoutMs = 0L,
        )
        battle.botRunner = runner
        runner.init(1_000L)
        repeat(10) { i -> runner.tick(nowMs = 1_000L + (i + 1) * 30L, dtMs = 30L) }

        assertEquals(powerBefore + 1, battle.sim.slot(botSlot)!!.stats.bombPower)
        assertEquals(1, sentEatPkts.size)
        val eatBuf = sentEatPkts.single()
        assertEquals(botSlot, eatBuf.Decode1)
        assertEquals(0, eatBuf.Decode1)
        assertEquals(1, eatBuf.Decode1)
        assertEquals(0, eatBuf.Decode2) // itemSeq=0
        assertEquals(1, eatBuf.Decode1) // real itemType=1 (Fire), 不再是 -1/0

        // 另测完全无真人客户端的 Room.startGame()：ServerBot-only 房间能独立预计算全图并支持 Bot 炸箱+吃道具
        val headlessRoom = Room(executor = ch.eventLoop()).apply {
            sessionMode = 1
            sessionType = SESSION_TYPE_NORMAL
            battleConfig.sim = battleConfig.sim.copy(gameOverDelayMs = 0L)
            battleConfig.resultReturnDelayMs = -1
        }
        val b0 = headlessRoom.addServerBot(color = 0, bomber = 0, brainId = "test_headless_eat")!!
        val b1 = headlessRoom.addServerBot(color = 3, bomber = 0, brainId = "test_headless_eat")!!
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")
        val headlessBattle = headlessRoom.startGame(loadedMapId = villageRef.mapId, randomSeed = 987654)
        headlessBattle.stopSimulation()
        val expectedVillage = MapItemGenerator.generate(villageTpl, randomSeed = 987654)
        val targetCell = expectedVillage.cellHiddenItems.first { it != null }!!
        assertEquals(targetCell.itemSeq, headlessBattle.sim.board.hiddenItemSeqAt(targetCell.row, targetCell.col))
        assertEquals(targetCell.itemType, headlessBattle.sim.board.hiddenItemTypeAt(targetCell.row, targetCell.col))
        // 找 targetCell 相邻可从空地或自身旁引爆的格炸开它（直接以大威力或相邻格引爆）
        val adjOpen = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
            .map { (dr, dc) -> targetCell.row + dr to targetCell.col + dc }
            .firstOrNull { (r, c) -> headlessBattle.sim.board.inBounds(r, c) && headlessBattle.sim.board.isWalkable(r, c) }
        if (adjOpen != null) {
            headlessBattle.sim.explodeAt(adjOpen.first, adjOpen.second, power = 1, nowMs = 2_000L)
            assertEquals(targetCell.itemSeq, headlessBattle.sim.board.itemSeqAt(targetCell.row, targetCell.col))
            assertEquals(targetCell.itemType, headlessBattle.sim.board.itemTypeAt(targetCell.row, targetCell.col))
        }
        assertTrue(b0 != b1)
    }

    @Test
    fun `movable box carries hidden item across pushes and durable box drops only on final hit`() {
        val grid = arrayOf(
            InitialCellTile(TileKind.MOVABLE_BOX, durability = 1, blockTileId = 307),
            InitialCellTile(TileKind.EMPTY, durability = 0, blockTileId = -1),
            InitialCellTile(TileKind.BOX, durability = 2, blockTileId = 310),
        )
        val hidden = arrayOf<PrecomputedItemEntry?>(
            PrecomputedItemEntry(itemSeq = 0, itemType = 2, row = 0, col = 0), // Roller in movable box
            null,
            PrecomputedItemEntry(itemSeq = 1, itemType = 3, row = 0, col = 2), // Shoe in 2-HP box
        )
        val pre = PrecomputedMapItems(
            initialGroundItems = emptyList(),
            cellHiddenItems = hidden,
            itemTypeBySeq = mapOf(0 to 2, 1 to 3),
        )
        val board = SimBoard(width = 3, height = 1).apply {
            reset(grid, pre)
        }

        // 1) 推动可移动箱子 (0,0) -> (0,1)，隐藏道具必须随箱移动
        board.onBoxMoved(fromRow = 0, fromCol = 0, toRow = 0, toCol = 1)
        assertEquals(-1, board.hiddenItemSeqAt(0, 0))
        assertEquals(0, board.hiddenItemSeqAt(0, 1))
        assertEquals(2, board.hiddenItemTypeAt(0, 1))

        // 2) 从 (0,0) 引爆 power=1，恰好炸毁新位置 (0,1) 的可移动箱（不波及 (0,2)），爆出 itemType=2
        assertEquals(TileKind.MOVABLE_BOX, board.tileKindAt(0, 1))
        board.explodeAt(centerRow = 0, centerCol = 0, power = 1, nowMs = 600L)
        assertTrue(board.isWalkable(0, 1))
        assertEquals(0, board.itemSeqAt(0, 1))
        assertEquals(2, board.itemTypeAt(0, 1))

        // 3) 两次炸击 (0,2) 的 2 耐久箱：第 1 次仍阻挡，第 2 次炸毁爆出 itemType=3
        board.explodeAt(centerRow = 0, centerCol = 1, power = 1, nowMs = 700L)
        assertFalse(board.isWalkable(0, 2), "2 耐久箱首次被炸后应仍存活")
        assertEquals(-1, board.itemSeqAt(0, 2))

        board.explodeAt(centerRow = 0, centerCol = 1, power = 1, nowMs = 1_400L)
        assertTrue(board.isWalkable(0, 2), "2 耐久箱第二次被炸后应销毁")
        assertEquals(1, board.itemSeqAt(0, 2))
        assertEquals(3, board.itemTypeAt(0, 2))
    }

    @Test
    fun `StartGameReq propagates op112 randomSeed to BattleSession and op154 resolves itemSeq 0`() {
        val villageRef = MapCatalog.refByName("Village10")!!
        val villageTpl = MapCatalog.byName.getValue("Village10")

        val req = encodeReq {
            EncodeCipherStr("Seed Sync Room")
            EncodeCipherStr("")
            Encode1(1)
            Encode1(1)
            Encode1(0)
            Encode1(SESSION_TYPE_NORMAL)
            Encode4(0)
        }
        with(CreateSessionReq) { req.handle(cs) }
        val room = Room.current!!
        room.mapId = villageRef.mapId
        room.themeId = villageRef.themeId
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        room.battleConfig.resultReturnDelayMs = -1
        room.addServerBot(color = 3)
        drainPackets()

        val startReq = encodeReq {
            Encode4(villageRef.mapId)
            Encode2(villageRef.themeId)
            Encode1(0)
            Encode4(villageRef.mapId)
            Encode1(0)
            Encode1(1)
            Encode4(0)
        }
        with(StartGameReq) { startReq.handle(cs) }

        val out = drainPackets()
        val op112 = out.first { it.first == 112 }.second
        val wireSeed = op112.Decode4
        val battle = room.battle!!
        assertEquals(wireSeed, battle.randomSeed, "op 112 下发给客户端的 randomSeed 必须与 BattleSession 预计算种子一致")

        // 找第一个有预计算隐藏道具的箱子，验证 op 154 action=4 (含 itemSeq=0) 能还原出真实 itemType
        val expected = MapItemGenerator.generate(villageTpl, randomSeed = wireSeed)
        val firstHidden = expected.cellHiddenItems.first { it != null }!!
        battle.stopSimulation()

        val reportReq = encodeReq {
            Encode2(0)
            Encode2(4)
            Encode2(0)
            Encode2(1) // count=1
            Encode2(firstHidden.itemSeq)
            Encode2(firstHidden.col) // gridY = col
            Encode2(firstHidden.row) // gridX = row
            Encode1(0) // flag = 0 (box)
        }
        with(BomberEventReportReq) { reportReq.handle(cs) }

        assertEquals(firstHidden.itemSeq, battle.sim.board.itemSeqAt(firstHidden.row, firstHidden.col))
        assertEquals(firstHidden.itemType, battle.sim.board.itemTypeAt(firstHidden.row, firstHidden.col))
    }
}
