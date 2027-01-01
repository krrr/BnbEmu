package bnbemu.netty

import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import bnbemu.domain.PlayerProfile
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.packet.room.PracticeSetPlayer
import bnbemu.packet.battle.GameStartMapInfo
import bnbemu.packet.battle.GameStartSlotConfig
import bnbemu.server.Room
import bnbemu.server.bomber
import bnbemu.service.PlayerService

class PracticeSetPlayerTest {

    @Test
    fun testPracticeSetPlayerDynamicBomber() {
        // 1. 验证皮蛋 (bomber = 0)
        val pkt0 = PracticeSetPlayer(slot = 0, bomber = 0)
        val buf0 = Unpooled.buffer()
        pkt0.encode(SendPacketBase(buf0))
        assertEquals(0, buf0.Decode1, "Slot index must be 0")
        assertEquals(0, buf0.Decode1, "PracticeSetPlayer must return 0 (Dao)")

        // 2. 验证宝宝 (bomber = 5)
        val pkt5 = PracticeSetPlayer(slot = 0, bomber = 5)
        val buf5 = Unpooled.buffer()
        pkt5.encode(SendPacketBase(buf5))
        assertEquals(0, buf5.Decode1)
        assertEquals(5, buf5.Decode1, "PracticeSetPlayer must return 5 (Bazzi)")

        // 3. 验证蓝妹妹 (bomber = 10)
        val pkt10 = PracticeSetPlayer(slot = 0, bomber = 10)
        val buf10 = Unpooled.buffer()
        pkt10.encode(SendPacketBase(buf10))
        assertEquals(0, buf10.Decode1)
        assertEquals(10, buf10.Decode1, "PracticeSetPlayer must return 10 (LuxuryMarid)")

        // 4. 显式传参 override
        val pktOverride = PracticeSetPlayer(slot = 0, bomber = 6)
        val bufOverride = Unpooled.buffer()
        pktOverride.encode(SendPacketBase(bufOverride))
        assertEquals(0, bufOverride.Decode1)
        assertEquals(6, bufOverride.Decode1, "Explicit bomber parameter must be respected")

        // 5. AI 槽位 (slot 1..7) 传 5（抓包样本行为，但已无默认值）
        val pktAi = PracticeSetPlayer(slot = 1, bomber = 5)
        val bufAi = Unpooled.buffer()
        pktAi.encode(SendPacketBase(bufAi))
        assertEquals(1, bufAi.Decode1)
        assertEquals(5, bufAi.Decode1, "AI slot 传 5 时必须原样编码")
    }

    @Test
    fun testCreateSessionReqWithDao() {
        val ch = EmbeddedChannel()
        val client = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9501, "practice_t1", "ffdf", bomber = 0))
        client.playerId = user.userId
        ch.pipeline().addLast(client)

        try {
            // 构造客户端发送的 op 75，角色指定为 0 (皮蛋)
            // 载荷: E2(0) E2(0) E1(0) E1(1) E1(0) E1(15) E4(66)
            val buf = Unpooled.buffer()
            val sendPkt = SendPacketBase(buf)
            sendPkt.Encode2(0) // roomId
            sendPkt.Encode2(0) // mode
            sendPkt.Encode1(0)
            sendPkt.Encode1(1)
            sendPkt.Encode1(0) // bomber = 0 (皮蛋)
            sendPkt.Encode1(15)
            sendPkt.Encode4(66) // mapId

            with(CreateSessionReq) {
                buf.handle(client)
            }

            val room = Room.current!!
            assertEquals(0, room.slots[0].bomber.toInt(), "room.slots[0].bomber must be updated to 0 (Dao)")
            assertEquals(0, user.bomber, "User.bomber must be updated to 0 (Dao)")

            // 收集所有下发的包
            val sentPackets = mutableListOf<PKT>()
            while (true) {
                val p = ch.readOutbound<PKT>() ?: break
                sentPackets.add(p)
            }

            // 过滤出所有 op 105 (PracticeSetPlayer)
            val op105List = sentPackets.filter { OpcodeManager.getSendOp(it::class.java) == 105 }
            assertEquals(8, op105List.size, "Must send op 105 for all 8 slots")

            // 槽位 0 的 op 105
            val slot0Buf = Unpooled.buffer()
            op105List[0].encode(SendPacketBase(slot0Buf))
            assertEquals(0, slot0Buf.Decode1, "Slot 0 index")
            assertEquals(0, slot0Buf.Decode1, "Slot 0 bomber must be 0 (Dao) matching MyPage selection!")

            // 槽位 1 的 op 105 (AI)
            val slot1Buf = Unpooled.buffer()
            op105List[1].encode(SendPacketBase(slot1Buf))
            assertEquals(1, slot1Buf.Decode1, "Slot 1 index")
            assertEquals(5, slot1Buf.Decode1, "AI bomber must remain 5")
        } finally {
            Room.leave()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testCipherStrRoundTripForRoomName() {
        // CSendPacket::EncodeStr 的 3 度混淆: 4B BE^0x96CA5395 → LE, 余 2B ^0xA569, 余 1B ^0x5A
        val buf = Unpooled.buffer()
        SendPacketBase(buf).EncodeCipherStr("Come quick~")
        assertEquals("Come quick~", buf.DecodeCipherStr)
        assertEquals(0, buf.readableBytes(), "长度前缀与 11B 内容都必须被消费")
    }

    @Test
    fun testCreateNormalSessionReqParsesCipherRoomName() {
        // 2026-11-08 普通房实包 body (日志 16:55:38, 不含 2B opcode):
        // A5 62 [11B 加密房名] A5 69 5B 5B 5A 5A 96 CA 53 95
        val body = byteArrayOf(
            0xA5.toByte(), 0x62,
            0xF3.toByte(), 0xA7.toByte(), 0x3C, 0xD6.toByte(), 0xFF.toByte(), 0xBF.toByte(),
            0x22, 0xB5.toByte(), 0xCE.toByte(), 0x0A, 0x24,
            0xA5.toByte(), 0x69,
            0x5B, 0x5B, 0x5A, 0x5A,
            0x96.toByte(), 0xCA.toByte(), 0x53, 0x95.toByte(),
        )
        val ch = EmbeddedChannel()
        val client = ClientSocket()
        val profile = PlayerService.registerProfile(PlayerProfile(9502, "practice_t2", "ffdf", bomber = 0))
        client.playerId = profile.userId
        ch.pipeline().addLast(client)

        try {
            val buf = Unpooled.wrappedBuffer(body)
            with(CreateSessionReq) { buf.handle(client) }

            val room = Room.current!!
            assertEquals("Come quick~", room.name, "房名必须用 DecodeCipherStr 解出")
            assertEquals("", room.password, "密码为空串")
            assertEquals(1, room.sessionMode, "a4 = 1 → Manner 模式")
            assertEquals(0, room.sessionType, "a5 = 0 → 普通房, 合法值")
            assertEquals(0, room.ruleId, "规则 id = 0, 合法值")
            assertEquals(listOf(0), room.localBombers, "玩家数 1 → 只读 1 个 bomber id")
            assertEquals(0, buf.readableBytes(), "整段 23B 必须被完整消费, 不能错位")
            while (ch.readOutbound<PKT>() != null) { /* 排空响应, 避免泄漏 */ }
        } finally {
            Room.leave()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testGameStartMapInfoRetainsDaoBomberZero() {
        val configs = listOf(GameStartSlotConfig(slotIdx = 0, spawnPos = 2, bomber = 0, team = 0)) +
            (1..7).map { i -> GameStartSlotConfig(slotIdx = i, spawnPos = i, bomber = 5, team = 8) }

        val pkt = GameStartMapInfo(slotConfigs = configs)
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))

        buf.Decode4 // seed
        buf.Decode2 // theme
        buf.DecodeCipherStr // mapName
        buf.Decode4 // mapId
        buf.Decode1 // gameOptions
        buf.Decode1 // flag
        buf.Decode1 // slotCount

        val idx0 = buf.Decode1
        val spawn0 = buf.Decode1
        val bomber0 = buf.Decode1
        assertEquals(0, idx0)
        assertEquals(0, bomber0, "GameStartMapInfo must retain bomber 0 (Dao) and not clobber it to 5")
    }
}
