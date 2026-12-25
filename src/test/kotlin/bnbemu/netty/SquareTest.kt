package bnbemu.netty

import bnbemu.codec.decodeName
import bnbemu.codec.ssdEncode
import bnbemu.domain.PlayerProfile
import bnbemu.handler.PingReq
import bnbemu.handler.ChatMsgReq
import bnbemu.handler.OnConnEstablished
import bnbemu.handler.StageStateSyncReq
import bnbemu.handler.shop.EnterShopReq
import bnbemu.handler.SquareActionReq
import bnbemu.handler.SquareConnectReq
import bnbemu.handler.SquareEmotionReq
import bnbemu.handler.SquareEnterReq
import bnbemu.handler.SquareExitToChannelReq
import bnbemu.handler.SquareLeaveReq
import bnbemu.handler.SquareMoveReq
import bnbemu.handler.SquareReadyReq
import bnbemu.handler.SquareReturnToLobbyReq
import bnbemu.handler.SquareStageInitReq
import bnbemu.handler.user.ChangeEquipReq
import bnbemu.packet.CHANNEL_GRADE_SQUARE
import bnbemu.packet.ClientStage
import bnbemu.packet.EN_CHANNELS
import bnbemu.packet.SquareChangeEquip
import bnbemu.packet.SquareConnectRes
import bnbemu.packet.SquareEmotion
import bnbemu.packet.SquareMapInit
import bnbemu.packet.SquareMoveSync
import bnbemu.packet.SquarePlayerEnter
import bnbemu.packet.SquarePlayerLeave
import bnbemu.packet.SquarePlayerState
import bnbemu.packet.SquarePlayersInit
import bnbemu.server.Channel
import bnbemu.server.DEFAULT_SQUARE_MAP
import bnbemu.server.DEFAULT_SQUARE_THEME
import bnbemu.server.SquarePlayer
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * 广场大地图 (`CSquareStage`, stage=20) 协议与运行时回归测试。
 */
class SquareTest {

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

    private fun drainPackets(ch: EmbeddedChannel): List<PKT> {
        val out = mutableListOf<PKT>()
        while (true) {
            val msg = ch.readOutbound<PKT>() ?: break
            out.add(msg)
        }
        return out
    }

    private fun sendOps(pkts: List<PKT>): List<Int?> =
        pkts.map { OpcodeManager.getSendOp(it::class.java) }

    private fun newClient(userId: Int, name: String): Pair<ClientSocket, EmbeddedChannel> {
        val profile = PlayerService.registerProfile(
            PlayerProfile(userId = userId, username = "acc_$userId", charName = name)
        )
        val socket = ClientSocket()
        val channel = EmbeddedChannel(socket)
        socket.playerId = profile.userId
        return socket to channel
    }

    @Test
    fun testSquareOpcodeBindings() {
        assertEquals("SquareEnterReq", OpcodeManager.recvOps[364])
        assertEquals("SquareReadyReq", OpcodeManager.recvOps[365])
        assertEquals("SquareStageInitReq", OpcodeManager.recvOps[366])
        assertEquals("SquareMoveReq", OpcodeManager.recvOps[370])
        assertEquals("SquareActionReq", OpcodeManager.recvOps[371])
        assertEquals("SquareEmotionReq", OpcodeManager.recvOps[372])
        assertEquals("SquareConnectReq", OpcodeManager.recvOps[386])
        assertEquals("SquareLeaveReq", OpcodeManager.recvOps[389])
        assertEquals("SquareExitToChannelReq", OpcodeManager.recvOps[14])

        assertSame(SquareEnterReq, handlerArray[364])
        assertSame(SquareReadyReq, handlerArray[365])
        assertSame(SquareStageInitReq, handlerArray[366])
        assertSame(SquareMoveReq, handlerArray[370])
        assertSame(SquareActionReq, handlerArray[371])
        assertSame(SquareEmotionReq, handlerArray[372])
        assertSame(SquareConnectReq, handlerArray[386])
        assertSame(SquareLeaveReq, handlerArray[389])
        assertSame(SquareExitToChannelReq, handlerArray[14])

        val dummyProfile = PlayerProfile(9100, "acc", "sq")
        val dummySq = SquarePlayer(slot = 0, userId = 9100, client = null, posX = 960, posY = 680)

        assertEquals(352, OpcodeManager.getSendOp(SquareMapInit()::class.java))
        assertEquals(353, OpcodeManager.getSendOp(SquarePlayersInit(listOf(dummySq))::class.java))
        assertEquals(355, OpcodeManager.getSendOp(SquarePlayerEnter(dummySq)::class.java))
        assertEquals(356, OpcodeManager.getSendOp(SquarePlayerLeave(0)::class.java))
        assertEquals(357, OpcodeManager.getSendOp(SquareMoveSync(emptyList())::class.java))
        assertEquals(358, OpcodeManager.getSendOp(SquarePlayerState(0, 1, 2)::class.java))
        assertEquals(359, OpcodeManager.getSendOp(SquareEmotion(0, 3)::class.java))
        assertEquals(360, OpcodeManager.getSendOp(SquareChangeEquip(0, dummyProfile)::class.java))
        assertEquals(395, OpcodeManager.getSendOp(SquareConnectRes()::class.java))
    }

    @Test
    fun testOnConnEstablishedRoutesSquareChannelsToStage20() {
        val raw = "5B A5 6D F0 AE 35 F3 96 CA 4F BA 96 CA 53 95 00 00 00 00 71 B1 85 89 5A 5B 84 E9 60 B7 84 E9 60 B7 5B"
            .split(" ")
            .map { it.toInt(16).toByte() }
            .toByteArray()

        for (channelId in listOf(Channel.CHANNEL_ID_TOWN, Channel.CHANNEL_ID_SQUARE_COMPAT)) {
            Channel.reset()
            Channel.enterByChannelId(channelId)
            assertTrue(Channel.current.isSquare, "频道 0x${channelId.toString(16)} 应标记为广场频道")

            val socket = ClientSocket()
            val ch = EmbeddedChannel(socket)
            with(OnConnEstablished) {
                Unpooled.wrappedBuffer(raw).handle(socket)
            }

            assertEquals(ClientStage.Square.value, socket.stage)
            val pkts = drainPackets(ch)
            assertEquals(7, pkts.size)
            val changeStagePkt = pkts.firstOrNull { OpcodeManager.getSendOp(it::class.java) == 97 }
            assertNotNull(changeStagePkt, "广场频道进服应包含 ChangeStage (op 97)")
            val stageBuf = Unpooled.wrappedBuffer(encode(changeStagePkt!!))
            assertEquals(ClientStage.Square.value, stageBuf.Decode2, "广场频道应下发 ChangeStage(20)")
        }

        // 普通频道仍应路由至大厅 stage=11
        Channel.reset()
        Channel.enterByChannelId(0x0A)
        val normalSocket = ClientSocket()
        val normalCh = EmbeddedChannel(normalSocket)
        with(OnConnEstablished) {
            Unpooled.wrappedBuffer(raw).handle(normalSocket)
        }
        assertEquals(ClientStage.Lobby.value, normalSocket.stage)
        val normalChangeStage = drainPackets(normalCh).first { OpcodeManager.getSendOp(it::class.java) == 97 }
        val normalStageBuf = Unpooled.wrappedBuffer(encode(normalChangeStage))
        assertEquals(ClientStage.Lobby.value, normalStageBuf.Decode2)
    }

    @Test
    fun testSquareStageInitAndReadySequence() {
        Channel.enterByChannelId(Channel.CHANNEL_ID_TOWN)
        val (socket, ch) = newClient(9201, "Alice")

        with(SquareEnterReq) { Unpooled.EMPTY_BUFFER.handle(socket) }
        assertEquals(ClientStage.Square.value, socket.stage)

        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(socket) }
        val initPkts = drainPackets(ch)
        assertEquals(
            listOf(60, 4, 227, 212, 210, 352, 353),
            sendOps(initPkts),
            "op 366 回包序列必须严格先发 op 352 再发 op 353",
        )

        // 校验 S→C op 352 (SquareMapInit): EncodeCipherStr(mapName) + EncodeCipherStr(themeName) + Encode4(serverTimeMs)
        val mapBuf = Unpooled.wrappedBuffer(encode(initPkts[5]))
        assertEquals(DEFAULT_SQUARE_MAP, mapBuf.DecodeCipherStr)
        assertEquals(DEFAULT_SQUARE_THEME, mapBuf.DecodeCipherStr)
        mapBuf.Decode4 // serverTimeMs
        assertEquals(0, mapBuf.readableBytes(), "SquareMapInit 应被完整消费")

        // 校验 S→C op 353 (SquarePlayersInit): Encode2(count) + slot + sub_640D09
        val playersBuf = Unpooled.wrappedBuffer(encode(initPkts[6]))
        assertEquals(1, playersBuf.Decode2, "玩家数量应为 1")
        assertEquals(0, playersBuf.Decode2, "首名玩家槽位应为 0")
        assertEquals(9201, playersBuf.Decode4, "userId 必须匹配本机玩家以绑定视角")

        // CUser::Decode
        val nameLen = playersBuf.Decode2
        val nameBytes = ByteArray(nameLen).also { playersBuf.readBytes(it) }
        assertEquals("Alice", decodeName(nameBytes))
        playersBuf.Decode1 // v4
        playersBuf.Decode1 // v5
        playersBuf.Decode4 // v6
        playersBuf.Decode1 // v22
        playersBuf.Decode4 // v7
        playersBuf.Decode2 // level
        playersBuf.Decode4 // v9
        playersBuf.Decode4 // namePlateStyle
        playersBuf.Decode4 // guildId
        playersBuf.Decode4 // v11
        playersBuf.Decode1 // v12
        playersBuf.Decode4 // v15
        playersBuf.Decode2 // v16
        playersBuf.Decode2 // v17
        playersBuf.Decode2 // v18
        playersBuf.Decode2 // return

        // 广场外观、坐标与状态
        playersBuf.Decode1 // bomber
        assertEquals(0, playersBuf.Decode1) // colorId
        assertEquals(960, playersBuf.Decode2, "Square01 默认出生点 col=24 -> posX=960")
        assertEquals(680, playersBuf.Decode2, "Square01 默认出生点 row=17 -> posY=680")
        assertEquals(0, playersBuf.Decode1) // status
        assertEquals(0, playersBuf.Decode2) // extraId (==0 无 extraParam)

        // CSlotAccessoryPacket
        assertEquals(0, playersBuf.Decode2) // acc_u16
        val decoCount = playersBuf.Decode1
        repeat(decoCount) {
            playersBuf.Decode1
            playersBuf.Decode2
        }
        val effectCount = playersBuf.Decode1
        repeat(effectCount) {
            playersBuf.Decode4
            playersBuf.Decode4
            playersBuf.Decode4
        }
        playersBuf.Decode1 // motionBlurType
        playersBuf.Decode1 // motionBlurPlus
        playersBuf.Decode4 // bombSkin
        val avatarCount = playersBuf.Decode1
        repeat(avatarCount) {
            playersBuf.Decode4
            playersBuf.Decode4
            playersBuf.Decode4
        }
        assertEquals(0, playersBuf.readableBytes(), "SquarePlayersInit 单玩家体应被逐字节精确消费")

        // 校验 C→S op 365 (SquareReadyReq)
        with(SquareReadyReq) { Unpooled.EMPTY_BUFFER.handle(socket) }
        val readyPkts = drainPackets(ch)
        assertEquals(
            listOf(413, 198, 200, 20, 261, 423, 413, 72),
            sendOps(readyPkts),
            "op 365 应补推背包、MyPage、动态属性、商城版本、公告与在线列表",
        )
    }

    @Test
    fun testMultiClientEnterMoveActionEmotionEquipAndLeave() {
        Channel.enterByChannelId(Channel.CHANNEL_ID_TOWN)
        val (s1, ch1) = newClient(9301, "P1")
        val (s2, ch2) = newClient(9302, "P2")

        // P1 进入广场
        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(s1) }
        drainPackets(ch1)

        // P2 进入广场 → P1 收到 op 355 (SquarePlayerEnter)
        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(s2) }
        val p2InitPkts = drainPackets(ch2)
        val p2PlayersBuf = Unpooled.wrappedBuffer(encode(p2InitPkts[6]))
        assertEquals(2, p2PlayersBuf.Decode2, "P2 收到的 op 353 应包含 2 名玩家")

        val p1OnEnter = drainPackets(ch1)
        assertEquals(listOf(355), sendOps(p1OnEnter), "P2 入场应向 P1 广播 op 355")
        val enterBuf = Unpooled.wrappedBuffer(encode(p1OnEnter[0]))
        assertEquals(1, enterBuf.Decode2, "P2 槽位应为 1")
        assertEquals(9302, enterBuf.Decode4, "P2 userId 应为 9302")

        // P1 移动 (op 370) → P2 收到 op 357 (SquareMoveSync)
        val movePlain = ByteArray(8).apply {
            // slot=0, dir=3, x=1040, y=720 (LE16 × 4)
            this[0] = 0; this[1] = 0
            this[2] = 3; this[3] = 0
            this[4] = (1040 and 0xFF).toByte(); this[5] = ((1040 ushr 8) and 0xFF).toByte()
            this[6] = (720 and 0xFF).toByte(); this[7] = ((720 ushr 8) and 0xFF).toByte()
        }
        val moveWire = ssdEncode(movePlain)
        with(SquareMoveReq) { Unpooled.wrappedBuffer(moveWire).handle(s1) }

        val p1State = Channel.current.square.findBySlot(0)
        assertNotNull(p1State)
        assertEquals(3, p1State!!.dir)
        assertEquals(1040, p1State.posX)
        assertEquals(720, p1State.posY)

        val p2OnMove = drainPackets(ch2)
        assertEquals(listOf(357), sendOps(p2OnMove), "P1 移动应向 P2 广播 op 357")
        val moveOutBuf = Unpooled.wrappedBuffer(encode(p2OnMove[0]))
        assertEquals(1, moveOutBuf.Decode2)
        val w0 = moveOutBuf.Decode4
        val w1 = moveOutBuf.Decode4
        assertEquals(0, w0 and 0xFFFF)
        assertEquals(3, (w0 ushr 16) and 0xFFFF)
        assertEquals(1040, w1 and 0xFFFF)
        assertEquals(720, (w1 ushr 16) and 0xFFFF)
        assertEquals(0, moveOutBuf.readableBytes())

        // P1 动作 (op 371) → P2 收到 op 358 (SquarePlayerState)
        val actionBuf = Unpooled.buffer().apply {
            SendPacketBase(this).apply {
                Encode2(0)
                Encode1(2)
                Encode2(15)
            }
        }
        with(SquareActionReq) { actionBuf.handle(s1) }
        val p2OnAction = drainPackets(ch2)
        assertEquals(listOf(358), sendOps(p2OnAction))
        val actionOut = Unpooled.wrappedBuffer(encode(p2OnAction[0]))
        assertEquals(0, actionOut.Decode2)
        assertEquals(2, actionOut.Decode1)
        assertEquals(15, actionOut.Decode2)
        assertEquals(0, actionOut.Decode1) // hasSubState = 0
        assertEquals(0, actionOut.readableBytes())

        // P1 表情 (op 372) → P2 收到 op 359 (SquareEmotion)
        val emoBuf = Unpooled.buffer().apply {
            SendPacketBase(this).apply {
                Encode2(0)
                Encode1(7)
            }
        }
        with(SquareEmotionReq) { emoBuf.handle(s1) }
        val p2OnEmo = drainPackets(ch2)
        assertEquals(listOf(359), sendOps(p2OnEmo))
        val emoOut = Unpooled.wrappedBuffer(encode(p2OnEmo[0]))
        assertEquals(0, emoOut.Decode2)
        assertEquals(7, emoOut.Decode1)
        assertEquals(0, emoOut.readableBytes())

        // P1 换装 (op 273: 装备 Bomb 655 到槽位 0xF0) → P2 收到 op 360 (SquareChangeEquip)
        val equipBuf = Unpooled.buffer().apply {
            SendPacketBase(this).apply {
                Encode1(5) // action
                Encode1(0) // playerSlot
                Encode2(1) // count
                Encode1(0xF0)
                Encode4(930000655)
            }
        }
        with(ChangeEquipReq) { equipBuf.handle(s1) }
        val p2OnEquip = drainPackets(ch2)
        assertEquals(listOf(360), sendOps(p2OnEquip), "广场内换装应向其他玩家广播 op 360")
        val equipOut = Unpooled.wrappedBuffer(encode(p2OnEquip[0]))
        assertEquals(0, equipOut.Decode2, "换装槽位应为 0")

        // P1 主动离开 (op 389) → P2 收到 op 356 (SquarePlayerLeave)
        val leaveBuf = Unpooled.buffer().apply { SendPacketBase(this).Encode1(0) }
        with(SquareLeaveReq) { leaveBuf.handle(s1) }
        assertNull(Channel.current.square.findBySlot(0))
        val p2OnLeave = drainPackets(ch2)
        assertEquals(listOf(356), sendOps(p2OnLeave))
        assertEquals(0, Unpooled.wrappedBuffer(encode(p2OnLeave[0])).Decode2)

        // P2 从广场底部出口返回选区 (op 14) → 收到频道列表 10/13/14/11 并移除槽位
        with(SquareExitToChannelReq) { Unpooled.EMPTY_BUFFER.handle(s2) }
        assertNull(Channel.current.square.findBySlot(1))
        assertEquals(listOf(10, 13, 14, 11), sendOps(drainPackets(ch2)))
    }

    @Test
    fun testDisconnectRemovesSquarePlayerAndBroadcastsLeave() {
        Channel.enterByChannelId(Channel.CHANNEL_ID_TOWN)
        val (s1, ch1) = newClient(9401, "D1")
        val (s2, ch2) = newClient(9402, "D2")

        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(s1) }
        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(s2) }
        drainPackets(ch1)
        drainPackets(ch2)

        // 关闭 s1 连接触发 channelInactive
        ch1.close()
        assertNull(Channel.current.square.findBySlot(0), "断线后应自动清理广场槽位")
        val p2Pkts = drainPackets(ch2)
        assertEquals(listOf(356), sendOps(p2Pkts), "断线应向其他广场玩家广播 op 356")
        assertEquals(0, Unpooled.wrappedBuffer(encode(p2Pkts[0])).Decode2)
    }

    @Test
    fun testShopExitReturnsToSquareStage() {
        Channel.enterByChannelId(Channel.CHANNEL_ID_TOWN)
        val (socket, ch) = newClient(9501, "Shopper")
        socket.stage = ClientStage.Square.value

        // 从广场进商城 (op 315, 携带 1B tab=0)
        val enterShopBuf = Unpooled.buffer().apply { SendPacketBase(this).Encode1(0) }
        with(EnterShopReq) { enterShopBuf.handle(socket) }
        drainPackets(ch)
        assertEquals(ClientStage.Square.value, socket.shopReturnStage)
        assertEquals(ClientStage.Shop.value, socket.stage)

        // 退出商城 (op 97) → 应返回 ChangeStage(20)
        val exitBuf = Unpooled.buffer().apply { SendPacketBase(this).Encode1(0) }
        with(StageStateSyncReq) { exitBuf.handle(socket) }
        val pkts = drainPackets(ch)
        val changeStagePkt = pkts.firstOrNull { OpcodeManager.getSendOp(it::class.java) == 97 }
        assertNotNull(changeStagePkt, "退出商城应回发 ChangeStage (op 97)")
        val exitStageBuf = Unpooled.wrappedBuffer(encode(changeStagePkt!!))
        assertEquals(ClientStage.Square.value, exitStageBuf.Decode2)
        assertEquals(ClientStage.Square.value, socket.stage)
    }

    @Test
    fun testLobbyTownButtonOp386RedirectsToSquareViaOp395() {
        // 先处于普通频道大厅 (0x0A)
        Channel.enterByChannelId(0x0A)
        val (lobbySocket, lobbyCh) = newClient(9601, "TownVisitor")
        lobbySocket.stage = ClientStage.Lobby.value

        // 点击 Town 按钮发送空包 C→S op 386
        with(SquareConnectReq) { Unpooled.EMPTY_BUFFER.handle(lobbySocket) }

        assertTrue(Channel.current.isSquare, "op 386 后活跃频道应切至广场频道")
        assertEquals(Channel.CHANNEL_ID_TOWN, Channel.current.channelId)

        val resPkts = drainPackets(lobbyCh)
        assertEquals(listOf(395), sendOps(resPkts), "op 386 应回发 S→C op 395")
        val resBuf = Unpooled.wrappedBuffer(encode(resPkts[0]))
        assertEquals(1, resBuf.Decode1, "result=1 允许进入广场")
        assertEquals(Channel.CHANNEL_ID_TOWN, resBuf.Decode1, "channelId 应为 Town(0x78)")
        assertEquals(0, resBuf.Decode4, "channelIndex 应为 0")
        assertEquals(0x7F000001, resBuf.Decode4, "IP 应为 127.0.0.1 (0x7F000001)")
        assertEquals(3838, resBuf.Decode2, "端口应为 3838")
        assertEquals(0, resBuf.readableBytes(), "SquareConnectRes 应被逐字节完整消费")

        // 旧大厅连接断开 + 新连接发 OnConnEstablished -> 自动路由至 ChangeStage(20)
        lobbyCh.close()
        val rawOnConn = "5B A5 6D F0 AE 35 F3 96 CA 4F BA 96 CA 53 95 00 00 00 00 71 B1 85 89 5A 5B 84 E9 60 B7 84 E9 60 B7 5B"
            .split(" ")
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val newSocket = ClientSocket()
        val newCh = EmbeddedChannel(newSocket)
        with(OnConnEstablished) { Unpooled.wrappedBuffer(rawOnConn).handle(newSocket) }

        assertEquals(ClientStage.Square.value, newSocket.stage)
        val changeStage = drainPackets(newCh).first { OpcodeManager.getSendOp(it::class.java) == 97 }
        assertEquals(ClientStage.Square.value, Unpooled.wrappedBuffer(encode(changeStage)).Decode2)

        // 失败分支（如 result=5 SquareErrServerNotActive）仅编码 1 字节
        val errBuf = Unpooled.wrappedBuffer(encode(SquareConnectRes(result = 5)))
        assertEquals(5, errBuf.Decode1)
        assertEquals(0, errBuf.readableBytes())
    }

    @Test
    fun testHeartbeatOp15RepliesWithPingPongOp19InsteadOfChannelsStateOp13() {
        // 实测广场周期性 C→S op 15 载荷: clientTime=0x011C6984 + 双 0x12233322
        val raw = "97 D6 3A 11 84 E9 60 B7 84 E9 60 B7"
            .split(" ")
            .map { it.toInt(16).toByte() }
            .toByteArray()

        val (socket, ch) = newClient(9701, "HeartbeatTester")
        socket.stage = ClientStage.Square.value

        val clockBefore = bnbemu.packet.battle.serverClockMs()
        with(PingReq) { Unpooled.wrappedBuffer(raw).handle(socket) }
        val clockAfter = bnbemu.packet.battle.serverClockMs()
        val pkts = drainPackets(ch)
        assertEquals(listOf(19), sendOps(pkts), "op 15 心跳应回 S→C op 19 PingPong，不能回 op 13 触发广场弹窗")
        val pongBuf = Unpooled.wrappedBuffer(encode(pkts[0]))
        assertEquals(0x011C6984, pongBuf.Decode4, "PingPong 必须原样回显客户端时间戳")
        val serverTimeMs = pongBuf.Decode4
        val elapsedFromBefore = serverTimeMs - clockBefore
        val remainingToAfter = clockAfter - serverTimeMs
        assertTrue(
            elapsedFromBefore >= 0 && remainingToAfter >= 0,
            "PingPong.serverTimeMs 必须与 GameStart.clockBaseMs 共用 serverClockMs() 单调时钟基准 " +
                "(before=$clockBefore, serverTimeMs=$serverTimeMs, after=$clockAfter)",
        )
        assertEquals(0, pongBuf.readableBytes())
    }

    @Test
    fun testSquareChatOnlyBroadcastsWithinSquareAndNotToLingeringLobbySocket() {
        Channel.enterByChannelId(Channel.CHANNEL_ID_TOWN)
        val (lobbySocket, lobbyCh) = newClient(9801, "OldLobby")
        lobbySocket.stage = ClientStage.Lobby.value

        val (sq1, sqCh1) = newClient(9802, "SqAlice")
        val (sq2, sqCh2) = newClient(9803, "SqBob")
        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(sq1) }
        with(SquareStageInitReq) { Unpooled.EMPTY_BUFFER.handle(sq2) }
        drainPackets(sqCh1)
        drainPackets(sqCh2)

        val chatBuf = Unpooled.buffer().apply {
            SendPacketBase(this).apply {
                Encode1(0) // chatType = all
                Encode1(1)
                EncodeCipherStr("hello square")
            }
        }
        with(ChatMsgReq) { chatBuf.handle(sq1) }

        assertEquals(listOf(21), sendOps(drainPackets(sqCh1)), "广场发送者应只收到 1 条 op 21")
        assertEquals(listOf(21), sendOps(drainPackets(sqCh2)), "广场其他玩家应收到 1 条 op 21")
        assertTrue(drainPackets(lobbyCh).isEmpty(), "广场聊天不应广播给仍未断开的旧大厅连接")
    }

    @Test
    fun testSquareReturnToLobbyOp387AndSquareChannelGrade() {
        // 1. Town / SquareCompat 必须配置 channelGrade = 120，使广场顶部导航栏显示 BtLobby (6004)
        val town = EN_CHANNELS.first { it.name == "Town" }
        val compat = EN_CHANNELS.first { it.name == "SquareCompat" }
        assertEquals(CHANNEL_GRADE_SQUARE, town.channelGrade)
        assertEquals(CHANNEL_GRADE_SQUARE, compat.channelGrade)
        assertEquals("SquareReturnToLobbyReq", OpcodeManager.getRecvOpName(387))

        // 2. 先从普通频道 Ranked (0x0A, index 1) 进广场，再在旧大厅连接上收 op 387 (96 CA 53 95 = guildId 0)
        Channel.enterByChannelId(0x0A, 1)
        assertEquals("Ranked", Channel.current.name)
        val (lobbySocket, lobbyCh) = newClient(9901, "Returner")
        with(SquareConnectReq) { Unpooled.EMPTY_BUFFER.handle(lobbySocket) }
        drainPackets(lobbyCh)
        assertTrue(Channel.current.isSquare)

        val raw = byteArrayOf(0x96.toByte(), 0xCA.toByte(), 0x53, 0x95.toByte())
        with(SquareReturnToLobbyReq) { Unpooled.wrappedBuffer(raw).handle(lobbySocket) }

        assertEquals(ClientStage.Lobby.value, lobbySocket.stage)
        assertTrue(!Channel.current.isSquare, "op 387 返回大厅后活跃频道应恢复为进入广场前的普通频道")
        assertEquals("Ranked", Channel.current.name)
        assertEquals(listOf(87), sendOps(drainPackets(lobbyCh)), "返回大厅应刷新 RoomList (op 87)")
    }
}
