package bnbemu.netty

import bnbemu.data.AirplaneItemTable
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.MapCatalog
import bnbemu.domain.PlayerProfile
import bnbemu.handler.battle.decodeAirplaneDropRequest
import bnbemu.handler.battle.AirplaneDropTarget
import bnbemu.packet.battle.AirplaneItemWeight
import bnbemu.packet.battle.DropItemWithArc
import bnbemu.packet.battle.DynamicItemTable
import bnbemu.handler.room.StartGameReq
import bnbemu.server.BattleSession
import bnbemu.server.Room
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * 局内飞机空投（`S→C op 175 DynamicItemTable` + `C→S op 132 AirplaneDropReq` +
 * `S→C op 172 MapEventSync`）的回归测试。
 *
 * 逆向依据见三个包文件头部的注释（CA.exe 0x0054D0A6 / 0x0054FFC6 / 0x00559FA1 + 0x004725DA）。
 * 关键结论：客户端的飞机完全由 op 175 下发的「首次投弹时刻 + 间隔」驱动，挑好落点后只发
 * op 132、**本地不生成任何道具**；落物写在服务端整房广播的 **op 172 条目标里**
 * （`itemType + 动态序号 + row + col`），由客户端 `CGOItemBird` 飞过该列时自己抛下，
 * **不需要再逐件发 op 173**。
 */
class AirplaneDropTest {

    /** 固定的 op136 clockBaseMs，用来验证 op172 的 timeMs 落在同一时间域（而非对局已进行毫秒）。 */
    private val testClockBaseMs = 1_234_567

    private lateinit var channel: EmbeddedChannel
    private lateinit var client: ClientSocket
    private lateinit var room: Room
    private lateinit var battle: BattleSession

    @BeforeEach
    fun setUp() {
        channel = EmbeddedChannel()
        client = ClientSocket()
        channel.pipeline().addLast(client)

        room = Room.enter(Room(executor = channel.eventLoop()))
        val user = PlayerService.registerProfile(PlayerProfile(9401, "airplane_tester", "plane"))
        client.playerId = user.userId
        room.slots[0].assignHuman(user.userId, client)
        room.applyMapPlayerLimit(room.mapId, broadcast = false)
        battle = room.startGame(gameClockBaseMs = testClockBaseMs)
    }

    @AfterEach
    fun tearDown() {
        Room.leave()
        channel.finishAndReleaseAll()
    }

    private fun e1(v: Int) = byteArrayOf((v xor 0x5A).toByte())
    private fun e2(v: Int) = byteArrayOf(
        (((v shr 8) and 0xFF) xor 0xA5).toByte(),
        ((v and 0xFF) xor 0x69).toByte(),
    )

    private fun e4(v: Int) = byteArrayOf(
        ((v ushr 24) xor 0x96).toByte(),
        (((v ushr 16) and 0xFF) xor 0xCA).toByte(),
        (((v ushr 8) and 0xFF) xor 0x53).toByte(),
        ((v and 0xFF) xor 0x95).toByte(),
    )

    /** 棋盘上真正能落地的空格（墙体/箱子/已有道具/地面障碍都不行，对齐客户端 sub_56133D）。 */
    private fun freeCells(count: Int): List<Pair<Int, Int>> {
        val board = battle.sim.board
        val out = mutableListOf<Pair<Int, Int>>()
        for (row in 0 until battle.boardHeight) {
            for (col in 0 until battle.boardWidth) {
                if (board.isWalkable(row, col) && board.itemSeqAt(row, col) < 0 && board.obstacleTypeAt(row, col) < 0) {
                    out += row to col
                }
            }
        }
        check(out.size >= count) { "地图可用空格不足: ${out.size} < $count" }
        return out.take(count)
    }

    private fun body(pkt: PKT): ByteArray {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    }

    private fun ByteArray.d1(off: Int) = (this[off].toInt() and 0xFF) xor 0x5A
    private fun ByteArray.d2(off: Int) =
        (((this[off].toInt() and 0xFF) shl 8) or (this[off + 1].toInt() and 0xFF)) xor 0xA569

    private fun ByteArray.d4(off: Int): Int {
        val raw = ((this[off].toInt() and 0xFF) shl 24) or ((this[off + 1].toInt() and 0xFF) shl 16) or
            ((this[off + 2].toInt() and 0xFF) shl 8) or (this[off + 3].toInt() and 0xFF)
        return raw xor 0x96CA5395.toInt()
    }

    // ------------------------------------------------------------------
    // opcode 绑定
    // ------------------------------------------------------------------

    @Test
    fun testOpcodeBinding() {
        assertEquals(
            175,
            OpcodeManager.getSendOp(
                DynamicItemTable(firstDropMs = 1, intervalMs = 2, missionPercent = 0, entries = emptyList())::class.java
            ),
            "飞机道具池/时间轴必须是 S→C op 175 (旧的 TW 版 375 客户端没有分支)",
        )
        assertEquals(
            173,
            OpcodeManager.getSendOp(
                DropItemWithArc(itemType = 0, itemSeq = 600, sourceX = 0, sourceY = 0, row = 0, col = 0)::class.java
            ),
            "op 173 映射保留为协议参考实现; 空投落物已改走 op 172 条目",
        )
        assertEquals(
            "AirplaneDropReq", OpcodeManager.recvOps[132],
            "飞机空投上报是 C→S op 132; EN 的 156 已归怪物模式 NPC 事件",
        )
    }

    // ------------------------------------------------------------------
    // S→C op 175
    // ------------------------------------------------------------------

    @Test
    fun dynamicItemTableLayout() {
        val entries = listOf(
            AirplaneItemWeight(itemType = 11, weight = 50),
            AirplaneItemWeight(itemType = 3, weight = 40),
            AirplaneItemWeight(itemType = 20, weight = 5),
            AirplaneItemWeight(itemType = 5, weight = 5),
        )
        val got = body(DynamicItemTable(60000, 22000, 0, entries))

        assertEquals(4 + 4 + 1 + 1 + entries.size * 2, got.size, "E4 + E4 + E1 + E1 + n×2B")
        assertEquals(60000, got.d4(0), "第 1 栏 = 首次投弹时刻 (地图头 +44)")
        assertEquals(22000, got.d4(4), "第 2 栏 = 投弹间隔 (地图头 +48)")
        assertEquals(0, got.d1(8), "第 3 栏 = 任务图道具百分比")
        assertEquals(entries.size, got.d1(9), "第 4 栏 = 条目数")
        entries.forEachIndexed { i, entry ->
            assertEquals(entry.itemType, got.d1(10 + i * 2), "条目 $i itemType")
            assertEquals(entry.weight, got.d1(11 + i * 2), "条目 $i weight")
        }
    }

    @Test
    fun dynamicItemTableUsesMapHeaderTimeAxis() {
        // 600 张图是 60000/22000(毫秒), 客户端见值 >=1000 不再 ×1000
        val common = (0 until 2000)
            .mapNotNull { MapCatalog.of(it) }
            .firstOrNull { it.header.airplaneFirstDrop >= 1000 && it.header.airplaneInterval >= 1000 }
        assertNotNull(common, "至少有一张图的飞机时间轴是毫秒量级")
        assertTrue(
            common!!.header.airplaneFirstDrop in 1..600_000,
            "地图头 +44 必须能解析出首次投弹时刻 (${common.name}: ${common.header.airplaneFirstDrop})",
        )
    }

    @Test
    fun startGameRequestEmitsOp175WithMapTimeAxis() {
        val ref = MapCatalog.refByName("Aqua01")!!
        assertTrue(ref.let { MapCatalog.of(it.mapId)!!.header.airplaneFirstDrop >= 1000 }, "Aqua01 必须是带飞机时间轴的图")
        val req = Unpooled.buffer()
        SendPacketBase(req).apply {
            Encode4(ref.mapId)
            Encode2(ref.themeId)
            Encode1(0)
            Encode4(ref.mapId)
            Encode1(0)
            Encode4(0)
        }
        with(StartGameReq) { req.handle(client) }
        req.release()

        val pkts = channel.outboundMessages().toList().filterIsInstance<PKT>()
        val table = pkts.firstOrNull { OpcodeManager.getSendOp(it::class.java) == 175 }
        assertNotNull(table, "开局链必须补发 S→C op 175, 否则客户端 sub_551626 永不投弹")
        val got = body(table!!)
        val header = MapCatalog.of(ref.mapId)!!.header
        assertEquals(header.airplaneFirstDrop, got.d4(0), "第 1 栏 = 地图头 +44")
        assertEquals(header.airplaneInterval, got.d4(4), "第 2 栏 = 地图头 +48")
        assertEquals(header.missionType, got.d1(8), "第 3 栏 = 地图头 +52")
        assertEquals(AirplaneItemTable.airplaneDrops.size, got.d1(9), "第 4 栏 = 条目数")

        // op136 clockBaseMs 必须与 BattleSession 保存的那份完全相同：op172 会按 `timeMs - base`
        // 反算飞机启动时刻，两边各取一次时钟会让飞机永远不出现。
        val gameStart = pkts.firstOrNull { OpcodeManager.getSendOp(it::class.java) == 136 }
        assertNotNull(gameStart, "开局链必须有 op136 GameStart")
        assertEquals(room.battle?.gameClockBaseMs, body(gameStart!!).d4(0),
            "op136 clockBaseMs 必须与 BattleSession 共享")
    }

    @Test
    fun iteminfoTableResolvesToItemAttrIndices() {
        // data/airdrop_items.json 列表一: 4 条, 权重合计 100 (客户端按权重展开成 100 槽池子)
        val airplane = AirplaneItemTable.airplaneDrops
        assertEquals(4, airplane.size, "列表一 4 条")
        assertEquals(100, airplane.sumOf { it.weight }, "权重必须加满 100 槽")
        airplane.forEach {
            assertNotNull(BattleAttrCatalog.itemSpec(it.itemType), "itemType ${it.itemType} 必须是合法 ItemAttr 下标")
            assertTrue(it.weight > 0)
        }
        assertEquals(8, AirplaneItemTable.missionDrops.size, "列表二 8 条 (本项目不下发, 仅留档)")
        // 名字→ItemAttr 下标要能对上真表: Item/ItemBomb=0 / Item/ItemFire=1 / Item/ItemRoller=2 / Item/ItemMaxPower=5
        assertEquals(listOf(0 to 50, 1 to 40, 2 to 5, 5 to 5), airplane.map { it.itemType to it.weight })
    }

    @Test
    fun iteminfoParseIsSchemaCheckedAndDropsUnknownNames() {
        val json = """
            {
              "schema": "bnbemu/airdrop_items@1",
              "airplane": [
                { "name": "Item/ItemBomb", "weight": 60 },
                { "name": "NoSuchItem", "weight": 40 }
              ],
              "mission": [
                { "name": "Item/ItemFire", "weight": 100 }
              ]
            }
        """.trimIndent()
        val parsed = AirplaneItemTable.parse(json)
        assertEquals(1, parsed[0].size, "解析不到的名字要丢弃 (真端下发 -1, 客户端 sub_6789E1 也会跳过)")
        assertEquals(0 to 60, parsed[0][0].itemType to parsed[0][0].weight)
        assertEquals(1, parsed[1].size)
    }

    @Test
    fun iteminfoParseFailsFastOnBadData() {
        fun doc(schema: String = "bnbemu/airdrop_items@1", airplane: String = """[{ "name": "Item/ItemBomb", "weight": 100 }]""") =
            """{ "schema": "$schema", "airplane": $airplane, "mission": [] }"""

        // schema 不符
        assertFails { AirplaneItemTable.parse(doc(schema = "bnbemu/airdrop_items@0")) }
        // 缺数组
        assertFails { AirplaneItemTable.parse("""{ "schema": "bnbemu/airdrop_items@1", "airplane": [] }""") }
        // 缺字段
        assertFails { AirplaneItemTable.parse(doc(airplane = """[{ "name": "Item/ItemBomb" }]""")) }
        // 权重越界 (E1 上限 255)
        assertFails { AirplaneItemTable.parse(doc(airplane = """[{ "name": "Item/ItemBomb", "weight": 256 }]""")) }
    }

    private inline fun assertFails(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            return
        }
        fail<Unit>("非法数据必须抛异常 (fail-fast)")
    }

    // ------------------------------------------------------------------
    // S→C op 173 (协议参考实现, 空投链路已不再使用)
    // ------------------------------------------------------------------

    @Test
    fun dropItemWithArcLayout() {
        // 真端飞机落点的起点像素: 40*col+20 / 40*row-119 (CGOItemBird::Tick 0x004725DA)
        val sx = 7 * 40 + 20
        val sy = 4 * 40 - 119
        val got = body(DropItemWithArc(itemType = 12, itemSeq = 623, sourceX = sx, sourceY = sy, row = 4, col = 7))

        assertEquals(1 + 2 + 4 + 4 + 1 + 1, got.size, "E1+E2+E4+E4+E1+E1 = 13B")
        assertEquals(12, got.d1(0), "第 1 栏 itemType")
        assertEquals(623, got.d2(1), "第 2 栏 itemSeq (动态段 600..999)")
        assertEquals(sx, got.d4(3), "第 3 栏 起点像素 X")
        assertEquals(sy, got.d4(7), "第 4 栏 起点像素 Y")
        assertEquals(4, got.d1(11), "第 5 栏 row")
        assertEquals(7, got.d1(12), "第 6 栏 col")
        // -1/-1 在 CGOItem_Init 里表示「原地生成」, 飞机必须给真实像素才有抛物线
        assertTrue(sx != -1 && sy != -1, "起点不得为 -1 (会退化成无动画原地摆放)")
    }

    // ------------------------------------------------------------------
    // C→S op 132 解码
    // ------------------------------------------------------------------

    @Test
    fun decodeRealShapeRequest() {
        val raw = e2(0) + e2(29) + e1(2) + e1(12) + e1(3) + e1(5) + e1(20) + e1(10) + e1(2)
        val req = Unpooled.wrappedBuffer(raw).decodeAirplaneDropRequest()
        assertNotNull(req, "sessionA/themeId/count + 3B 条目 必须能解出")
        req!!
        assertEquals(0, req.sessionA, "第 1 栏 = CGameContext 槽号 (普通对局 0)")
        assertEquals(29, req.themeId, "第 2 栏 = 会话 +0x1F4 (与 op 172 themeId 同源)")
        assertEquals(
            listOf(AirplaneDropTarget(12, 3, 5), AirplaneDropTarget(20, 10, 2)),
            req.targets,
            "条目线序是 itemType → row → col",
        )
    }

    @Test
    fun decodeRejectsMalformed() {
        val cases = listOf(
            e2(0) + e2(29),                                 // 缺 count (4B)
            e2(0) + e2(29) + e1(0),                         // count=0
            e2(0) + e2(29) + e1(4) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1),
            e2(0) + e2(29) + e1(1) + e1(1) + e1(1),          // count=1 但只有 2B 条目
            e2(0) + e2(29) + e1(1) + e1(1) + e1(1) + e1(1) + e1(1), // count=1 但多出 1B
        )
        cases.forEach { body ->
            assertNull(
                Unpooled.wrappedBuffer(body).decodeAirplaneDropRequest(),
                "非法包不该被接受: ${body.joinToString(" ") { "%02X".format(it) }}"
            )
        }
    }

    // ------------------------------------------------------------------
    // BattleSession 投递
    // ------------------------------------------------------------------

    @Test
    fun onAirplaneDropDeliversItemsInOp172Entries() {
        while (channel.readOutbound<PKT>() != null) { /* 丢掉开局链残留 */ }

        val cells = freeCells(2)
        val targets = listOf(
            AirplaneDropTarget(itemType = 11, row = cells[0].first, col = cells[0].second),
            AirplaneDropTarget(itemType = 20, row = cells[1].first, col = cells[1].second),
        )
        val dropped = battle.onAirplaneDrop(client, sessionA = 0, themeId = 29, targets = targets)
        assertEquals(2, dropped, "两件都要投下去")

        targets.forEach { t ->
            val seq = battle.sim.board.itemSeqAt(t.row, t.col)
            assertTrue(seq in 600..999, "(${t.row},${t.col}) 必须拿到动态段 itemSeq, 实际 $seq")
            assertEquals(t.itemType, battle.sim.board.itemTypeAt(t.row, t.col), "地面道具类型")
        }

        val outbound = generateSequence { channel.readOutbound<PKT>() }.toList()
        assertEquals(0, outbound.count { OpcodeManager.getSendOp(it::class.java) == 173 }, "不再逐件发 op 173")
        val events = outbound.filter { OpcodeManager.getSendOp(it::class.java) == 172 }
        assertEquals(1, events.size, "一次空投只发一包 op 172")

        val b = body(events.single())
        assertEquals(2, b.d1(9), "第 5 栏 count = 落地件数")
        assertEquals(10 + 2 * 5, b.size, "10B 头 + 每件 5B 条目")
        // 条目按 dropRow 升序 (第一条的 row 决定起飞高度 40*row-40)
        val expected = targets.sortedBy { it.row }
        expected.forEachIndexed { i, t ->
            val off = 10 + i * 5
            assertEquals(t.itemType, b.d1(off), "条目 $i itemType")
            assertEquals(battle.sim.board.itemSeqAt(t.row, t.col), b.d2(off + 1), "条目 $i itemSeq 必须与地面道具表一致")
            assertEquals(t.row, b.d1(off + 3), "条目 $i dropRow = 真实落点行")
            assertEquals(t.col, b.d1(off + 4), "条目 $i dropCol = 真实落点列")
        }
    }

    @Test
    fun onAirplaneDropActivatesAirplaneEventWithRequestSessions() {
        while (channel.readOutbound<PKT>() != null) { /* drain */ }

        val (row, col) = freeCells(1)[0]
        battle.onAirplaneDrop(
            client,
            sessionA = 0,
            themeId = 29,
            targets = listOf(AirplaneDropTarget(itemType = 11, row = row, col = col)),
        )

        val outbound = generateSequence { channel.readOutbound<PKT>() }.toList()
        val event = outbound.firstOrNull { OpcodeManager.getSendOp(it::class.java) == 172 }
        assertNotNull(event, "必须发 S→C op 172 激活 CGOItemBird, 否则飞机永远不出现")

        val got = body(event!!)
        assertEquals(0, got.d2(0), "第 1 栏 = 对局 context 槽号 (与 op132 同源 getter sub_532BC3)")
        assertEquals(29, got.d2(2), "第 2 栏 = 会话 +0x1F4 (与 op132 同源 getter sub_687C57)")
        assertEquals(1, got.d1(4), "第 3 栏 eventId 必须等于 CGOItemBird 的 +0x104 (ctor 写死 1)")
        // 客户 0x00533DCC 会算 `timeMs - CGameClock+5(op136 clockBaseMs)` 作为飞机起飞时刻；
        // 只发「对局已进行毫秒」会减出巨大无符号数，0x00472604 jb 永远不让它起飞。
        val eventDelayMs = got.d4(5) - testClockBaseMs
        assertTrue(eventDelayMs in 0..10_000,
            "第 4 栏必须与 op136 clockBaseMs 同域 (实际 ${got.d4(5)}, base=$testClockBaseMs)")
        assertEquals(1, got.d1(9), "第 5 栏 count = 1")
        // 条目 = E1(itemType) E2(itemSeq) E1(dropRow) E1(dropCol)，头部 10B + 条目 5B
        assertEquals(15, got.size, "count=1 时包体 = 10B 头 + 5B 条目")
        assertEquals(11, got.d1(10), "itemType 原样透传")
        val seq = got.d2(11)
        assertTrue(seq in 600..999, "itemSeq 必须是动态段 600..999, 实际 $seq")
        assertEquals(row, got.d1(13), "dropRow = 落点行 (同时是起飞高度 40*row-40)")
        assertEquals(col, got.d1(14), "dropCol = 落点列 (飞机越过该列时抛下)")
    }

    @Test
    fun onAirplaneDropBroadcastsToWholeRoom() {
        while (channel.readOutbound<PKT>() != null) { /* drain */ }

        // 房内第二个连接 (不发请求, 只收) —— 空投必须整房可见
        val watcherChannel = EmbeddedChannel()
        val watcher = ClientSocket()
        watcherChannel.pipeline().addLast(watcher)
        try {
            room.slots[1].assignHuman(9402, watcher)

            val (row, col) = freeCells(1)[0]
            battle.onAirplaneDrop(
                client, sessionA = 0, themeId = 29,
                targets = listOf(AirplaneDropTarget(itemType = 11, row = row, col = col)),
            )

            val seen = generateSequence { watcherChannel.readOutbound<PKT>() }.toList()
            assertEquals(1, seen.count { OpcodeManager.getSendOp(it::class.java) == 172 }, "旁观连接也必须收到 op 172")
        } finally {
            watcherChannel.finishAndReleaseAll()
        }
    }

    @Test
    fun dynamicItemSeqSkipsSequencesStillOnBoard() {
        val cells = freeCells(3)
        // 600/601 还躺在棋盘上 -> 新分配必须跳过, 不能把场上道具"搬走"
        assertTrue(battle.sim.board.addGroundItem(600, cells[0].first, cells[0].second, 11, 0L))
        assertTrue(battle.sim.board.addGroundItem(601, cells[1].first, cells[1].second, 11, 0L))
        battle.resetDynamicItemSeq()

        assertEquals(602, battle.allocateDynamicItemSeq(), "必须跳过仍占用的 600/601")

        // 把 601 吃掉后它就该重新可用 (环形扫到才会拿, 这里直接把游标拨回去验证)
        assertTrue(battle.sim.board.removeGroundItemBySeq(601) >= 0, "601 必须能被移除")
        assertEquals(603, battle.allocateDynamicItemSeq(), "游标已前进, 下一件是 603")
    }

    @Test
    fun onAirplaneDropSkipsBadTargets() {
        while (channel.readOutbound<PKT>() != null) { /* drain */ }

        val dropped = battle.onAirplaneDrop(
            client, sessionA = 0, themeId = 29,
            targets = listOf(
                // 越界格
                AirplaneDropTarget(itemType = 11, row = 30, col = 30),
                // 非法道具下标
                AirplaneDropTarget(itemType = 200, row = 4, col = 4),
            ),
        )
        assertEquals(0, dropped, "越界格与非法道具都必须被丢弃")
        assertEquals(0, generateSequence { channel.readOutbound<PKT>() }.count(), "丢弃时一个包都不发")
    }

    @Test
    fun onAirplaneDropSkipsCellAlreadyHoldItem() {
        while (channel.readOutbound<PKT>() != null) { /* drain */ }

        val cells = freeCells(2)
        val (occupiedRow, occupiedCol) = cells[0]
        val (freeRow, freeCol) = cells[1]
        battle.sim.board.addGroundItem(itemSeq = 601, row = occupiedRow, col = occupiedCol, itemType = 11, nowMs = 0L)
        val dropped = battle.onAirplaneDrop(
            client, sessionA = 0, themeId = 29,
            targets = listOf(
                AirplaneDropTarget(itemType = 20, row = occupiedRow, col = occupiedCol),
                AirplaneDropTarget(itemType = 20, row = freeRow, col = freeCol),
            ),
        )
        assertEquals(1, dropped, "已有道具的格子对齐客户端 sub_56133D, 这一件不发")
        assertEquals(601, battle.sim.board.itemSeqAt(occupiedRow, occupiedCol), "原道具不得被覆盖")
    }

    @Test
    fun onlyHostClientMayDrop() {
        while (channel.readOutbound<PKT>() != null) { /* drain */ }

        // 房内第二个真人连接 (坐在非房主位) —— 双人局里两名玩家的客户端都会本地跑飞机时间轴,
        // 都受理就会一次飞机双倍空投, 所以只认房主。
        val otherChannel = EmbeddedChannel()
        val otherClient = ClientSocket()
        otherChannel.pipeline().addLast(otherClient)
        try {
            room.slots[1].assignHuman(9403, otherClient)
            val cells = freeCells(2)

            val rejected = battle.onAirplaneDrop(
                otherClient, sessionA = 0, themeId = 29,
                targets = listOf(AirplaneDropTarget(itemType = 11, row = cells[0].first, col = cells[0].second)),
            )
            assertEquals(0, rejected, "非房主连接的空投请求必须被忽略")
            assertEquals(0, generateSequence { otherChannel.readOutbound<PKT>() }.count(), "被忽略时谁都不该收到包")
            assertTrue(battle.sim.board.itemSeqAt(cells[0].first, cells[0].second) < 0, "被忽略时不得登记地面道具")

            val accepted = battle.onAirplaneDrop(
                client, sessionA = 0, themeId = 29,
                targets = listOf(AirplaneDropTarget(itemType = 11, row = cells[1].first, col = cells[1].second)),
            )
            assertEquals(1, accepted, "房主的空投照常受理")
            assertEquals(
                1, generateSequence { otherChannel.readOutbound<PKT>() }.count { OpcodeManager.getSendOp(it::class.java) == 172 },
                "房主投下的空投仍要整房广播给非房主",
            )
        } finally {
            otherChannel.finishAndReleaseAll()
        }
    }

    @Test
    fun foreignClientCannotDrop() {
        val stranger = ClientSocket()
        val other = EmbeddedChannel()
        other.pipeline().addLast(stranger)
        try {
            val (row, col) = freeCells(1)[0]
            val dropped = battle.onAirplaneDrop(
                stranger, sessionA = 0, themeId = 29,
                targets = listOf(AirplaneDropTarget(itemType = 11, row = row, col = col)),
            )
            assertEquals(0, dropped, "不在本局的连接不得投放道具")
        } finally {
            other.finishAndReleaseAll()
        }
    }
}
