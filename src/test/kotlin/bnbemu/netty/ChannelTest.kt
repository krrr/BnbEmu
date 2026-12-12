package bnbemu.netty

import bnbemu.domain.PlayerProfile
import bnbemu.domain.UserItemEntry
import bnbemu.handler.JoinSessionReq
import bnbemu.handler.OnConnEstablished
import bnbemu.handler.ReqConnectToSvr
import bnbemu.handler.SelfUserInfoReq
import bnbemu.handler.StageInitReq
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.handler.lobby.EnterSessionReq
import bnbemu.handler.lobby.RoomDetailInfoReq
import bnbemu.packet.ClientStage
import bnbemu.packet.lobby.JoinSessionResult
import bnbemu.packet.lobby.RoomList
import bnbemu.packet.lobby.RosterEntry
import bnbemu.packet.lobby.SESSION_ENTER_CANT_JOIN
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.packet.lobby.SessionEntry
import bnbemu.packet.lobby.SessionList
import bnbemu.server.Channel
import bnbemu.server.FLAG_CHIEF
import bnbemu.server.FLAG_CLOSED
import bnbemu.server.FLAG_READY
import bnbemu.server.PresetBotRoom
import bnbemu.server.Room
import bnbemu.server.RoomMode
import bnbemu.server.SlotOccupant
import bnbemu.server.color
import bnbemu.server.state
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

/**
 * [Channel] 单机版频道模型回归测试：
 * - 在线用户列表作为 [SessionEntry] / [SessionList] / [JoinSessionResult] 的唯一事实来源；
 * - 频道房间列表与 [Room.current] 共享同一事实源并随建房/退房/断线自动同步；
 * - 切频道与无关短连接断开不会误伤活跃频道状态。
 */
class ChannelTest {

    @BeforeEach
    fun setUp() {
        Channel.reset()
    }

    @AfterEach
    fun tearDown() {
        Channel.reset()
    }

    private fun encode(pkt: PKT): ByteArray {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    }

    private fun decodeSessionList(pkt: PKT): List<SessionEntry> {
        val buf = Unpooled.wrappedBuffer(encode(pkt))
        assertEquals(0, buf.Decode2, "SessionList 头部偏移量应为 0")
        val count = buf.Decode1
        val entries = (0 until count).map {
            val name = buf.DecodeTokenStr
            buf.Decode1 // unk32
            val grade = buf.Decode1
            buf.Decode4 // unk56
            buf.Decode1 // unk68
            buf.Decode4 // unk80
            val level = buf.Decode2
            val maxCount = buf.Decode4
            val listItemBg = buf.Decode4
            buf.Decode4 // unk256
            buf.Decode4 // unk260
            buf.Decode1 // unk272
            buf.Decode4 // unk284
            buf.Decode2 // unk312
            val state2 = buf.Decode2
            buf.Decode2 // unk320
            buf.Decode2 // unk364
            SessionEntry(
                name = name,
                level = level,
                maxCount = maxCount,
                listItemBg = listItemBg,
                grade = grade,
                state2 = state2,
            )
        }
        assertEquals(0, buf.readableBytes(), "SessionList 载荷必须完整消费")
        return entries
    }

    private fun decodeRoster(pkt: PKT): List<RosterEntry> {
        val buf = Unpooled.wrappedBuffer(encode(pkt))
        val count = buf.Decode4
        val entries = (0 until count).mapIndexed { idx, _ ->
            val slot = buf.Decode1
            assertEquals(idx, slot, "RosterEntry 槽位序號須從 0 遞增")
            val accountId = buf.Decode4
            val name = buf.DecodeTokenStr
            RosterEntry(name = name, accountId = accountId)
        }
        assertEquals(0, buf.readableBytes(), "JoinSessionResult 载荷必须完整消费")
        return entries
    }

    private fun readAllOutbound(ch: EmbeddedChannel): List<PKT> =
        generateSequence { ch.readOutbound<PKT>() }.toList()

    private fun createSessionPayload(name: String = "SoloRoom", bomber: Int = 0): ByteArray {
        val buf = Unpooled.buffer()
        SendPacketBase(buf).apply {
            EncodeCipherStr(name)
            EncodeCipherStr("")
            Encode1(0) // practice
            Encode1(1)
            Encode1(bomber)
            Encode1(15)
            Encode4(66)
        }
        return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    }

    @Test
    fun `SessionList 显式条目编码与官方抓包 chan_s2c_op72_396B_0 逐字节一致`() {
        val cap = File("cap/chan_s2c_op72_396B_0.bin").takeIf { it.isFile } ?: return
        val expectedBody = cap.readBytes().drop(2).toByteArray()
        val capturedEntries = listOf(
            SessionEntry("Kuso", level = 326, listItemBg = 16),
            SessionEntry("Lotso", level = 317, listItemBg = 17),
            SessionEntry("Jacko", level = 112),
            SessionEntry("suan", level = 87),
            SessionEntry("Hello", level = 69),
            SessionEntry("Mirage", level = 15, grade = 1, state2 = 1),
            SessionEntry("Static", level = 1),
            SessionEntry("ffdf", level = 1),
        )
        val pkt = SessionList(capturedEntries)
        assertEquals(72, OpcodeManager.getSendOp(pkt::class.java))
        assertArrayEquals(expectedBody, encode(pkt))
        assertEquals(capturedEntries, decodeSessionList(pkt))
    }

    @Test
    fun `Channel 在线用户列表是 SessionEntry 与 SessionList 的唯一事实来源并实时反映档案变化`() {
        // 初始空频道：无在线用户，SessionList / JoinSessionResult 为空
        assertEquals(0, Channel.current.onlineCount)
        assertEquals(emptyList<SessionEntry>(), Channel.current.sessionEntries())
        assertEquals(emptyList<SessionEntry>(), decodeSessionList(SessionList()))
        assertEquals(emptyList<RosterEntry>(), decodeRoster(JoinSessionResult()))

        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val profile = PlayerService.registerProfile(
            PlayerProfile(
                userId = 9801,
                username = "solo_u",
                charName = "SoloHero",
                level = 12,
                inventory = listOf(UserItemEntry(itemId = 2441, equipSlot = 216)), // 名牌 skinId=1
            )
        )
        cs.playerId = profile.userId

        try {
            Channel.current.enterUser(profile, cs)
            assertEquals(1, Channel.current.onlineCount)

            val expected = listOf(SessionEntry(name = "SoloHero", level = 12, listItemBg = 1))
            assertEquals(expected, Channel.current.sessionEntries())
            assertEquals(expected, decodeSessionList(SessionList()))
            assertEquals(expected, decodeSessionList(Channel.current.sessionListPacket()))
            assertEquals(listOf(RosterEntry("SoloHero", 9801)), decodeRoster(JoinSessionResult()))

            // 模拟对局升级：无需手动同步频道缓存，SessionList 自动反映最新等级
            PlayerService.settleMatch(profile, won = true, draw = false, expGained = 1000, lucciGained = 0)
            assertEquals(13, profile.level)
            val afterLevelUp = decodeSessionList(SessionList())
            assertEquals(listOf(SessionEntry(name = "SoloHero", level = 13, listItemBg = 1)), afterLevelUp)
        } finally {
            ch.finishAndReleaseAll()
        }

        // 客户端断开后自动移出在线列表
        assertEquals(0, Channel.current.onlineCount)
        assertEquals(emptyList<SessionEntry>(), decodeSessionList(SessionList()))
    }

    @Test
    fun `OnConnEstablished 与 SelfUserInfoReq 与 JoinSessionReq 全部从 Channel current 输出用户与名册`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val rawOp7 = "5B A5 6D F0 AE 35 F3 96 CA 4F BA 96 CA 53 95 00 00 00 00 71 B1 85 89 5A 5B 84 E9 60 B7 84 E9 60 B7 5B"
            .split(" ")
            .map { it.toInt(16).toByte() }
            .toByteArray()

        try {
            // 1) op 7 进频道登记玩家
            with(OnConnEstablished) { Unpooled.wrappedBuffer(rawOp7).handle(cs) }
            val player = PlayerService.findByUserId(7215)
            assertNotNull(player)
            assertEquals(1, Channel.current.onlineCount)
            assertEquals("ffdf", Channel.current.onlineUser?.charName)
            readAllOutbound(ch)

            // 2) op 310 SelfUserInfoReq 下发的 op 72 SessionList 与 Channel.current 一致
            with(SelfUserInfoReq) { Unpooled.buffer().handle(cs) }
            val op310Out = readAllOutbound(ch)
            val op72From310 = op310Out.single { OpcodeManager.getSendOp(it::class.java) == 72 }
            assertEquals(Channel.current.sessionEntries(), decodeSessionList(op72From310))
            assertEquals(listOf("ffdf"), decodeSessionList(op72From310).map { it.name })

            // 3) op 81 JoinSessionReq 下发的 op 81 名册与 op 72 SessionList 同源
            with(JoinSessionReq) { Unpooled.buffer().handle(cs) }
            val op81Out = readAllOutbound(ch)
            val op81Roster = op81Out.single { OpcodeManager.getSendOp(it::class.java) == 81 }
            val op72From81 = op81Out.single { OpcodeManager.getSendOp(it::class.java) == 72 }
            assertEquals(listOf(RosterEntry("ffdf", 7215)), decodeRoster(op81Roster))
            assertEquals(Channel.current.sessionEntries(), decodeSessionList(op72From81))
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `无关短连线断开不得移除活跃频道玩家`() {
        val channelSocket = ClientSocket()
        val channelNetty = EmbeddedChannel(channelSocket)
        val loginSocket = ClientSocket()
        val loginNetty = EmbeddedChannel(loginSocket)

        val profile = PlayerService.registerProfile(PlayerProfile(9802, "u9802", "MainPlayer", level = 8))
        channelSocket.playerId = profile.userId
        loginSocket.playerId = profile.userId

        try {
            Channel.current.enterUser(profile, channelSocket)
            assertEquals(1, Channel.current.onlineCount)

            // 登录短连线关闭，不得影响已建立的频道在线状态
            loginNetty.finishAndReleaseAll()
            assertEquals(1, Channel.current.onlineCount)
            assertSame(channelSocket, Channel.current.onlineUser?.client)

            // 活跃频道连线关闭后才移出
            channelNetty.finishAndReleaseAll()
            assertEquals(0, Channel.current.onlineCount)
            assertNull(Channel.current.onlineUser)
        } finally {
            if (loginNetty.isOpen) loginNetty.finishAndReleaseAll()
            if (channelNetty.isOpen) channelNetty.finishAndReleaseAll()
        }
    }

    @Test
    fun `Channel 房间列表与 Room current 共享单一事实源并驱动 RoomDetailInfoReq`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val profile = PlayerService.registerProfile(PlayerProfile(9803, "u9803", "RoomOwner", level = 20))
        cs.playerId = profile.userId
        Channel.current.enterUser(profile, cs)

        try {
            assertTrue(Channel.current.rooms.isEmpty())
            assertEquals(4, Channel.current.roomEntries().size, "默认包含 4 个预置 Bot PvP 房")

            // 非预置且不存在的房号查询详情返回 valid=0 (1B 0x5A)
            val missingBuf = Unpooled.buffer().apply {
                SendPacketBase(this).apply {
                    Encode2(Room.DEFAULT_SESSION_ID)
                    Encode4(0)
                }
            }
            with(RoomDetailInfoReq) { missingBuf.handle(cs) }
            val missingReply = ch.readOutbound<PKT>()!!
            assertEquals(85, OpcodeManager.getSendOp(missingReply::class.java))
            assertArrayEquals(byteArrayOf(0x5A), encode(missingReply))

            // 建房后 Channel.current.rooms 与 Room.current 同步指向同一房间
            with(CreateSessionReq) { Unpooled.wrappedBuffer(createSessionPayload("SoloPractice")).handle(cs) }
            val room = Room.current
            assertNotNull(room)
            assertSame(room, Channel.current.activeRoom)
            assertEquals(listOf(room), Channel.current.rooms)
            val entry = Channel.current.roomEntries().single { it.roomId == room!!.sessionId }
            assertEquals("SoloPractice", entry.name)
            assertEquals(room!!.sessionId, entry.roomId)
            assertEquals(9803, entry.handle)
            assertFalse(entry.isPlaying)
            readAllOutbound(ch)

            // 查询当前活跃房间详情返回 valid=1 并含房主信息
            val hitBuf = Unpooled.buffer().apply {
                SendPacketBase(this).apply {
                    Encode2(room.sessionId)
                    Encode4(9803)
                }
            }
            with(RoomDetailInfoReq) { hitBuf.handle(cs) }
            val hitReply = ch.readOutbound<PKT>()!!
            assertEquals(85, OpcodeManager.getSendOp(hitReply::class.java))
            val hitBytes = encode(hitReply)
            assertEquals(0x5B.toByte(), hitBytes[0], "命中当前房间时 valid 必须为 1")

            // 退回大厅 (op 78 StageInitReq) 清空房间列表，但保留当前在线玩家
            with(StageInitReq) { Unpooled.buffer().handle(cs) }
            assertNull(Room.current)
            assertTrue(Channel.current.rooms.isEmpty())
            assertEquals(1, Channel.current.onlineCount)
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `ReqConnectToSvr 按频道列表切换当前活跃频道并清理旧状态`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val profile = PlayerService.registerProfile(PlayerProfile(9804, "u9804", "Switcher", level = 3))
        cs.playerId = profile.userId
        Channel.current.enterUser(profile, cs)

        try {
            // mapNo=0x0A, index=2 -> Baby-Channel
            val buf = Unpooled.buffer().apply {
                SendPacketBase(this).apply {
                    Encode1(0x0A)
                    Encode4(2)
                }
            }
            with(ReqConnectToSvr) { buf.handle(cs) }

            assertEquals("Baby-Channel", Channel.current.name)
            assertEquals(0x0A, Channel.current.channelId)
            assertEquals(0, Channel.current.onlineCount, "切换频道应清理旧频道在线状态")
            assertNull(Room.current)
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    private fun enterSessionPayload(roomId: Int, handle: Int = 1000 + roomId, bomber: Int = 0): ByteArray {
        val buf = Unpooled.buffer()
        SendPacketBase(buf).apply {
            Encode2(roomId)
            Encode4(handle)
            EncodeCipherStr("") // 无密码
            Encode1(1) // 1 个本地玩家
            Encode1(bomber)
        }
        return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    }

    @Test
    fun `频道固定包含 Bot 1v1 2v2 3v3 4v4 预置房且进入前不实际创建 Room`() {
        assertEquals("EnterSessionReq", OpcodeManager.recvOps[76])
        assertSame(EnterSessionReq, handlerArray[76])
        assertNull(Room.current, "未进入前不应提前创建 Room 实例")
        assertTrue(Channel.current.rooms.isEmpty())

        val entries = Channel.current.roomEntries()
        assertEquals(4, entries.size)
        assertEquals(listOf("Bot 1v1", "Bot 2v2", "Bot 3v3", "Bot 4v4"), entries.map { it.name })
        assertEquals(listOf(50, 51, 52, 53), entries.map { it.roomId })

        // 人数显示公式：cur = curPlusClosed - closedSlots, max = maxPlusClosed - closedSlots
        val displayedCounts = entries.map { (it.curPlusClosed - it.closedSlots) to (it.maxPlusClosed - it.closedSlots) }
        assertEquals(listOf(1 to 2, 3 to 4, 5 to 6, 7 to 8), displayedCounts)
        assertTrue(entries.all { it.sessionType == SESSION_TYPE_NORMAL && !it.isPlaying && !it.hasPassword })
    }

    @Test
    fun `通过 op 76 加入 Bot 1v1 到 4v4 按需创建房间且玩家固定 0 号位 A 队并可立即开局`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val profile = PlayerService.registerProfile(PlayerProfile(9805, "u9805", "PvpHero", level = 15, bomber = 0))
        cs.playerId = profile.userId
        Channel.current.enterUser(profile, cs)

        val expectedConfigs = listOf(
            Triple(50, "Bot 1v1", 1),
            Triple(51, "Bot 2v2", 2),
            Triple(52, "Bot 3v3", 3),
            Triple(53, "Bot 4v4", 4),
        )

        try {
            for ((roomId, expectedName, teamSize) in expectedConfigs) {
                // 进房前查看预置房详情应返回 valid=1 预览
                val detailBuf = Unpooled.buffer().apply {
                    SendPacketBase(this).apply {
                        Encode2(roomId)
                        Encode4(1000 + roomId)
                    }
                }
                with(RoomDetailInfoReq) { detailBuf.handle(cs) }
                val previewPkt = ch.readOutbound<PKT>()!!
                assertEquals(85, OpcodeManager.getSendOp(previewPkt::class.java))
                assertEquals(0x5B.toByte(), encode(previewPkt)[0], "$expectedName 进房前详情预览 valid 应为 1")

                // 发送 C→S op 76 加入预置房
                val joinReq = Unpooled.wrappedBuffer(enterSessionPayload(roomId = roomId, bomber = 2))
                with(EnterSessionReq) { joinReq.handle(cs) }
                assertEquals(0, joinReq.readableBytes(), "op 76 载荷必须完整消费")

                val room = Room.current
                assertNotNull(room, "$expectedName 加入后必须按需创建 Room")
                room!!
                assertEquals(roomId, room.sessionId)
                assertEquals(expectedName, room.name)
                assertEquals(RoomMode.NORMAL_PVP, room.mode)
                assertEquals(ClientStage.Room.value, cs.stage)

                // 槽 0 永远是真人玩家、房主、A 队
                assertSame(cs, room.slots[0].humanClient, "$expectedName 玩家必须位于 0 号位")
                assertEquals(FLAG_CHIEF, room.slots[0].state.toInt() and FLAG_CHIEF)
                assertEquals(PresetBotRoom.TEAM_A_COLOR, room.slots[0].color.toInt())

                // 槽 1 until teamSize 为 A 队队友 Bot
                for (slotIdx in 1 until teamSize) {
                    assertNotNull(room.slots[slotIdx].botOccupant, "$expectedName 槽 $slotIdx 应为 A 队 Bot")
                    assertEquals(PresetBotRoom.TEAM_A_COLOR, room.slots[slotIdx].color.toInt())
                    assertEquals(FLAG_READY, room.slots[slotIdx].state.toInt() and FLAG_READY)
                }

                // 槽 teamSize until teamSize * 2 为 B 队敌方 Bot
                for (slotIdx in teamSize until teamSize * 2) {
                    assertNotNull(room.slots[slotIdx].botOccupant, "$expectedName 槽 $slotIdx 应为 B 队 Bot")
                    assertEquals(PresetBotRoom.TEAM_B_COLOR, room.slots[slotIdx].color.toInt())
                    assertEquals(FLAG_READY, room.slots[slotIdx].state.toInt() and FLAG_READY)
                }

                // 超出人数上限的高槽位封闭
                for (slotIdx in teamSize * 2 until 8) {
                    assertEquals(SlotOccupant.Empty, room.slots[slotIdx].occupant)
                    assertEquals(FLAG_CLOSED, room.slots[slotIdx].state.toInt() and FLAG_CLOSED)
                }

                // 立即满足普通 PvP 开局校验（>=2 人、全员就绪、至少两队）
                assertNull(room.validateNormalPvpStart(), "$expectedName 进入后应可直接开局")

                // 频道房间列表仍保持 4 条且当前房人数更新为满员
                val listEntries = Channel.current.roomEntries()
                assertEquals(4, listEntries.size)
                val activeEntry = listEntries.single { it.roomId == roomId }
                assertEquals(teamSize * 2, activeEntry.curPlusClosed - activeEntry.closedSlots)

                // 校验房间推送链包含 op 87 / op 83 / op 113 / op 100
                val outboundOps = readAllOutbound(ch).map { OpcodeManager.getSendOp(it::class.java) }
                assertTrue(outboundOps.containsAll(listOf(87, 83, 113, 100, 108, 106, 423)), "ops=$outboundOps")

                // 退回大厅销毁真实 Room，预置列表继续保留
                with(StageInitReq) { Unpooled.buffer().handle(cs) }
                assertNull(Room.current)
                readAllOutbound(ch)
            }
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun `op 76 加入不存在房号时返回 CantJoinRoom 且不创建房间`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val profile = PlayerService.registerProfile(PlayerProfile(9806, "u9806", "Guest"))
        cs.playerId = profile.userId

        try {
            val req = Unpooled.wrappedBuffer(enterSessionPayload(roomId = 99))
            with(EnterSessionReq) { req.handle(cs) }
            assertNull(Room.current)

            val reply = ch.readOutbound<PKT>()!!
            assertEquals(83, OpcodeManager.getSendOp(reply::class.java))
            val body = encode(reply)
            assertEquals(SESSION_ENTER_CANT_JOIN, (body[0].toInt() and 0xFF) xor 0x5A)
        } finally {
            ch.finishAndReleaseAll()
        }
    }
}
