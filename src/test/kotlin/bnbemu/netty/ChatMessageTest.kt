package bnbemu.netty

import bnbemu.domain.PlayerProfile
import bnbemu.handler.JoinSessionReq
import bnbemu.handler.ChatMsgReq
import bnbemu.packet.ChatMessage
import bnbemu.packet.ClientStage
import bnbemu.packet.SYSTEM_CHAT_SENDER
import bnbemu.packet.ChatSystemNotice
import bnbemu.packet.TeamChatMessage
import bnbemu.packet.formatChatLine
import bnbemu.server.Room
import bnbemu.server.color
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ChatMessageTest {

    @AfterEach
    fun tearDown() {
        Room.leave()
    }

    private fun c2sChatBuf(chatType: Int, text: String) = Unpooled.buffer().apply {
        SendPacketBase(this).apply {
            Encode1(chatType)
            Encode1(1)
            EncodeCipherStr(text)
        }
    }

    private fun readAllOutbound(ch: EmbeddedChannel): List<PKT> {
        val list = mutableListOf<PKT>()
        while (true) {
            list += ch.readOutbound<PKT>() ?: break
        }
        return list
    }

    private fun decodeChatMessage(pkt: PKT): Pair<String, Int> {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        val line = buf.DecodeCipherStr
        val highlight = buf.Decode1
        assertEquals(0, buf.readableBytes(), "S→C op 21 不应有多余尾部字节")
        return line to highlight
    }

    private fun decodeTeamChatMessage(pkt: PKT): String {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        val line = buf.DecodeCipherStr
        assertEquals(0, buf.readableBytes(), "S→C op 23 只有字符串字段，不应有尾部字节")
        return line
    }

    private fun decodeSystemChatMessage(pkt: PKT): Triple<String, String, Int> {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        val prefix = buf.DecodeCipherStr
        val text = buf.DecodeCipherStr
        val highlight = buf.Decode1
        assertEquals(0, buf.readableBytes(), "S→C op 21 系统消息不应有多余尾部字节")
        return Triple(prefix, text, highlight)
    }

    private fun decodeChatSystemNotice(pkt: PKT): Pair<String, Int> {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        val text = buf.DecodeCipherStr
        val kind = buf.Decode1
        assertEquals(0, buf.readableBytes(), "S→C op 26 不应有多余尾部字节")
        return text to kind
    }

    @Test
    fun testOpcodeRegistrationAndWireFormat() {
        val msgPkt = ChatMessage("ffdf", "asf")
        assertEquals(21, OpcodeManager.getSendOp(msgPkt::class.java))
        assertEquals("ffdf : asf" to 0, decodeChatMessage(msgPkt))

        val sysPkt = ChatMessage(SYSTEM_CHAT_SENDER, "hello system")
        assertEquals(21, OpcodeManager.getSendOp(sysPkt::class.java))
        assertEquals(Triple("//", "hello system", 0), decodeSystemChatMessage(sysPkt))

        val noticePkt = ChatSystemNotice("plain notice")
        assertEquals(26, OpcodeManager.getSendOp(noticePkt::class.java))
        assertEquals("plain notice" to 0, decodeChatSystemNotice(noticePkt))

        val hiPkt = ChatMessage("ffdf", "notice", highlight = true)
        assertEquals("ffdf : notice" to 1, decodeChatMessage(hiPkt))

        val teamPkt = TeamChatMessage("ffdf", "go")
        assertEquals(23, OpcodeManager.getSendOp(teamPkt::class.java))
        assertEquals("ffdf : go", decodeTeamChatMessage(teamPkt))

        assertEquals("Player : hi", formatChatLine("   ", "hi"))
    }

    @Test
    fun testJoinSessionSendsOpenSourceSystemNoticeViaOp26() {
        val ch = EmbeddedChannel()
        val client = ClientSocket().apply {
            playerId = PlayerService.registerProfile(PlayerProfile(9608, "chat_sys", "SysTester")).userId
            stage = ClientStage.Lobby.value
        }
        ch.pipeline().addLast(client)

        try {
            val buf = Unpooled.buffer()
            with(JoinSessionReq) { buf.handle(client) }

            val op26Packets = readAllOutbound(ch).filter { OpcodeManager.getSendOp(it::class.java) == 26 }
            assertEquals(1, op26Packets.size, "进频道握手应下发一条 S→C op 26 系统提示")
            assertEquals(
                "This standalone version is free and open-source. If you paid for it, you were scammed." to 0,
                decodeChatSystemNotice(op26Packets.single()),
            )
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testLobbyChatBroadcastsOnlyToLobbyClients() {
        val ch1 = EmbeddedChannel()
        val ch2 = EmbeddedChannel()
        val chRoom = EmbeddedChannel()
        val chUnauth = EmbeddedChannel()

        val c1 = ClientSocket().apply {
            playerId = PlayerService.registerProfile(PlayerProfile(9601, "chat_u1", "Alice")).userId
            stage = ClientStage.Lobby.value
        }
        val c2 = ClientSocket().apply {
            playerId = PlayerService.registerProfile(PlayerProfile(9602, "chat_u2", "Bob")).userId
            stage = ClientStage.Lobby.value
        }
        val cInRoom = ClientSocket().apply {
            playerId = PlayerService.registerProfile(PlayerProfile(9603, "chat_u3", "Charlie")).userId
            stage = ClientStage.Room.value
        }
        val cUnauth = ClientSocket().apply {
            stage = ClientStage.Lobby.value
        }

        ch1.pipeline().addLast(c1)
        ch2.pipeline().addLast(c2)
        chRoom.pipeline().addLast(cInRoom)
        chUnauth.pipeline().addLast(cUnauth)

        try {
            val req = c2sChatBuf(chatType = 0, text = "asf")
            with(ChatMsgReq) { req.handle(c1) }
            assertEquals(0, req.readableBytes())

            val out1 = readAllOutbound(ch1)
            val out2 = readAllOutbound(ch2)
            assertEquals(1, out1.size)
            assertEquals(1, out2.size)
            assertEquals(21, OpcodeManager.getSendOp(out1[0]::class.java))
            assertEquals("Alice : asf" to 0, decodeChatMessage(out1[0]))
            assertEquals("Alice : asf" to 0, decodeChatMessage(out2[0]))

            assertNull(chRoom.readOutbound<PKT>(), "房间内玩家不应收到大厅公屏聊天")
            assertNull(chUnauth.readOutbound<PKT>(), "未绑定玩家的连线不应收到大厅聊天")
        } finally {
            ch1.finishAndReleaseAll()
            ch2.finishAndReleaseAll()
            chRoom.finishAndReleaseAll()
            chUnauth.finishAndReleaseAll()
        }
    }

    @Test
    fun testRoomAndBattleChatBroadcastAndTeamFiltering() {
        val ch1 = EmbeddedChannel()
        val ch2 = EmbeddedChannel()
        val ch3 = EmbeddedChannel()
        val chLobby = EmbeddedChannel()

        val p1 = PlayerService.registerProfile(PlayerProfile(9604, "chat_r1", "RedOne"))
        val p2 = PlayerService.registerProfile(PlayerProfile(9605, "chat_r2", "RedTwo"))
        val p3 = PlayerService.registerProfile(PlayerProfile(9606, "chat_r3", "BlueOne"))
        val pLobby = PlayerService.registerProfile(PlayerProfile(9607, "chat_l1", "Observer"))

        val c1 = ClientSocket().apply { playerId = p1.userId; stage = ClientStage.Game.value }
        val c2 = ClientSocket().apply { playerId = p2.userId; stage = ClientStage.Game.value }
        val c3 = ClientSocket().apply { playerId = p3.userId; stage = ClientStage.Game.value }
        val cLobby = ClientSocket().apply { playerId = pLobby.userId; stage = ClientStage.Lobby.value }

        ch1.pipeline().addLast(c1)
        ch2.pipeline().addLast(c2)
        ch3.pipeline().addLast(c3)
        chLobby.pipeline().addLast(cLobby)

        val room = Room.enter(Room(executor = ch1.eventLoop()))
        room.slots[0].apply { assignHuman(p1.userId, c1); color = 0 }
        room.slots[1].apply { assignHuman(p2.userId, c2); color = 0 }
        room.slots[2].apply { assignHuman(p3.userId, c3); color = 1 }

        try {
            // 1) 全体聊天 (op 18 chatType=0) → S→C op 21 广播给房间内所有人，不外泄到大厅
            val allReq = c2sChatBuf(chatType = 0, text = "hello battle")
            with(ChatMsgReq) { allReq.handle(c1) }

            listOf(ch1, ch2, ch3).forEach { ch ->
                val pkt = ch.readOutbound<PKT>()
                assertNotNull(pkt)
                assertEquals(21, OpcodeManager.getSendOp(pkt!!::class.java))
                assertEquals("RedOne : hello battle" to 0, decodeChatMessage(pkt))
                assertNull(ch.readOutbound<PKT>())
            }
            assertNull(chLobby.readOutbound<PKT>(), "房间/对局聊天不应广播到大厅")

            // 2) 队伍聊天 (op 18 chatType=1) → S→C op 23 仅发给同 color (0) 队友，敌队 (color=1) 收不到
            val teamReq = c2sChatBuf(chatType = 1, text = "rush mid")
            with(ChatMsgReq) { teamReq.handle(c1) }

            val t1 = ch1.readOutbound<PKT>()
            val t2 = ch2.readOutbound<PKT>()
            assertNotNull(t1)
            assertNotNull(t2)
            assertEquals(23, OpcodeManager.getSendOp(t1!!::class.java))
            assertEquals(23, OpcodeManager.getSendOp(t2!!::class.java))
            assertEquals("RedOne : rush mid", decodeTeamChatMessage(t1))
            assertEquals("RedOne : rush mid", decodeTeamChatMessage(t2))
            assertNull(ch3.readOutbound<PKT>(), "不同队伍的成员不应收到队伍聊天")

            // 3) 空白消息不广播
            val blankReq = c2sChatBuf(chatType = 0, text = "   ")
            with(ChatMsgReq) { blankReq.handle(c1) }
            assertNull(ch1.readOutbound<PKT>())
            assertNull(ch2.readOutbound<PKT>())
            assertNull(ch3.readOutbound<PKT>())
        } finally {
            ch1.finishAndReleaseAll()
            ch2.finishAndReleaseAll()
            ch3.finishAndReleaseAll()
            chLobby.finishAndReleaseAll()
        }
    }
}
