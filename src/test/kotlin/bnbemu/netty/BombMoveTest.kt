package bnbemu.netty

import bnbemu.data.MapCatalog
import bnbemu.handler.battle.BombKickThrowReq
import bnbemu.packet.battle.BombKickThrow
import bnbemu.packet.battle.SetBombState
import bnbemu.server.BattleSession
import bnbemu.domain.PlayerProfile
import bnbemu.server.Room
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class BombMoveTest {

    private lateinit var roomCh: EmbeddedChannel
    private lateinit var room: Room
    private lateinit var battle: BattleSession

    @BeforeEach
    fun setUp() {
        roomCh = EmbeddedChannel()
        room = Room.enter(Room(executor = roomCh.eventLoop()))
        battle = room.startGame()
    }

    @AfterEach
    fun tearDown() {
        Room.leave()
        roomCh.finish()
    }

    @Test
    fun testOpcodeBinding() {
        // op 107 不再是 TW 表误名的 ChangeTitleReq, 是「水泡移动(抛掷/踢出)请求」
        assertEquals("BombKickThrowReq", OpcodeManager.recvOps[107])
        assertNotNull(handlerArray[107], "Handler 107 must be registered")
        assertSame(BombKickThrowReq, handlerArray[107])
    }

    @Test
    fun testDecodeRealKickBody() {
        battle.addBomb(slotId = 0, gridX = 2, gridY = 3, bombId = 20, broadcastInitialState = false)
        // 用户日志实测样本 (2026-11-09 踢水泡):
        //   kind=6 (踢出/滑行, 方向=kind-4=2 → gridY+1) slot=0 bombId=20 (2,3)→(2,4) ms=1000
        val raw = byteArrayOf(
            0x3A.toByte(), 0xA5.toByte(), 0x7D.toByte(),
            0x58.toByte(), 0x59.toByte(), 0x58.toByte(), 0x5E.toByte(),
            0xA6.toByte(), 0x81.toByte()
        )
        val buf = Unpooled.wrappedBuffer(raw)

        with(BombKickThrowReq) {
            buf.handle(ClientSocket())
        }

        assertEquals(0, buf.readableBytes(), "9B body must be fully consumed")
        val state = battle.bombMoveState(20)
        assertNotNull(state)
        state!!
        assertEquals(6, state.kind)
        assertEquals(20, state.bombId)
        assertEquals(2, state.fromX)
        assertEquals(3, state.fromY)
        assertEquals(2, state.toX)
        assertEquals(4, state.toY)
    }

    @Test
    fun testDecodeTouchPushBody() {
        battle.addBomb(slotId = 0, gridX = 7, gridY = 9, bombId = 250, broadcastInitialState = false)
        // rev_op107.py 实测样本 B: kind=0 (触碰推行) bombId=250 (7,9)→(7,11) ms=1790
        val raw = byteArrayOf(
            0x5A.toByte(), 0xA5.toByte(), 0x93.toByte(),
            0x5D.toByte(), 0x53.toByte(), 0x5D.toByte(), 0x51.toByte(),
            0xA3.toByte(), 0x97.toByte()
        )
        val buf = Unpooled.wrappedBuffer(raw)
        with(BombKickThrowReq) {
            buf.handle(ClientSocket())
        }
        assertEquals(0, buf.readableBytes())
        val state = battle.bombMoveState(250)
        assertNotNull(state)
        state!!
        assertEquals(0, state.kind)
        assertEquals(7, state.fromX)
        assertEquals(9, state.fromY)
        assertEquals(7, state.toX)
        assertEquals(11, state.toY)
    }

    @Test
    fun testShortBodyDoesNotThrow() {
        val buf = Unpooled.wrappedBuffer(
            byteArrayOf(0x3A.toByte(), 0xA5.toByte(), 0x7D.toByte())
        )
        with(BombKickThrowReq) {
            buf.handle(ClientSocket())
        }
        assertEquals(0, buf.readableBytes(), "残包必须被跳过, 不能抛异常断线")
    }

    // ---- S→C op 141 BombIgnite : 水泡位移的唯一驱动 ----

    @Test
    fun testEchoBroadcastOpcodeBinding() {
        val op = OpcodeManager.getSendOp(
            BombKickThrow(slotId = 0, bombId = 20, x = 2, y = 4, oldX = 2, oldY = 3, action = 6)::class.java
        )
        assertEquals(
            141, op,
            "CA.exe 0x55A4D8 分发器 141 → 0x54BD14 → 0x4598AB (水泡唯一滑行实现), " +
                "action=kind: 4..7 滑行(方向=action-4) / 0..3 抛掷落地"
        )
    }

    @Test
    fun testEchoEncodingIsOp107BodyMinusMs() {
        // 回显载荷必须与 C→S op 107 实测 body 去掉末尾 E2(ms) 的前 7 字节逐字节一致
        val buf = Unpooled.buffer()
        BombKickThrow(slotId = 0, bombId = 20, x = 2, y = 4, oldX = 2, oldY = 3, action = 6)
            .encode(SendPacketBase(buf))

        val actual = ByteArray(buf.readableBytes())
        buf.readBytes(actual)

        val expected = byteArrayOf(
            0x3A.toByte(),             // E1((kind=6<<4)|slot=0)  = op107 字节 0 原样
            0xA5.toByte(), 0x7D.toByte(), // E2(20) bombId          = 字节 1-2 原样
            0x58.toByte(),             // E1(2) oldX (=fromX)      = 字节 3 原样 (客户端与 bomb+0x9C 校验)
            0x59.toByte(),             // E1(3) oldY (=fromY)      = 字节 4 原样
            0x58.toByte(),             // E1(2) x     (=toX)       = 字节 5 原样 (sub_4598AB 写 bomb+0x9C)
            0x5E.toByte()              // E1(4) y     (=toY)       = 字节 6 原样 (写 bomb+0xA8)
        )
        assertEquals(
            expected.toHexString(), actual.toHexString(),
            "op141 回显 = op107 实测 9B 去掉末尾 E2(1000) 的前 7 字节原样"
        )
    }

    @Test
    fun testMoveIsBroadcastToConnectedClients() {
        // 端到端: C→S op 107 → BattleSession.onBombMove → BC → 客户端 ctx 真的收到 S→C op 141
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
            room.slots[0].assignHuman(tester.userId, cs)
            val activeBattle = room.startGame()
            activeBattle.addBomb(slotId = 0, gridX = 2, gridY = 3, bombId = 20, broadcastInitialState = false)
            ch.outboundMessages().clear()

            assertTrue(activeBattle.onBombMove(0, 6, 20, 2, 3, 2, 4, 1000), "首次踢泡必须广播")

            val sent = ch.outboundMessages().toList()
            assertEquals(1, sent.size, "一次踢泡动作必须恰好下发一包 S→C op 141")
            val buf = Unpooled.buffer()
            (sent[0] as PKT).encode(SendPacketBase(buf))
            val actual = ByteArray(buf.readableBytes())
            buf.readBytes(actual)
            assertEquals(
                byteArrayOf(
                    0x3A.toByte(), 0xA5.toByte(), 0x7D.toByte(), 0x58.toByte(),
                    0x59.toByte(), 0x58.toByte(), 0x5E.toByte()
                ).toHexString(),
                actual.toHexString(),
                "广播包体必须等于 op107 实测 body 前 7 字节 (3A A5 7D 58 59 58 5E)"
            )
        } finally {
            ch.finish()
        }
    }

    @Test
    fun testBombStateUpdatedOnMove() {
        val activeBattle = room.startGame()
        activeBattle.addBomb(slotId = 0, gridX = 2, gridY = 3, bombId = 20, broadcastInitialState = false)

        activeBattle.onBombMove(0, 6, 20, 2, 3, 2, 4, 1000)

        val bomb = activeBattle.getBomb(20)
        assertNotNull(bomb)
        bomb!!
        assertEquals(2, bomb.gridRow, "服务端水泡位置必须跟进到目标格")
        assertEquals(4, bomb.gridCol)
        assertTrue(bomb.isMoving, "滑行期间 isMoving=true, 到点由 BattleSimulation.advanceBombs 续时再引爆")
    }

    @Test
    fun testDuplicateMoveIsNotRebroadcast() {
        battle.addBomb(slotId = 0, gridX = 1, gridY = 1, bombId = 30, broadcastInitialState = false)
        val first = battle.onBombMove(0, 6, 30, 1, 1, 1, 2, 1000)
        val dup = battle.onBombMove(0, 6, 30, 1, 1, 1, 2, 1000)
        assertTrue(first, "首次踢泡必须广播")
        assertFalse(dup, "CGameMsgCache 帧级重发的同一动作不能重复广播")
        // 踢回同格以外的新动作照常广播
        assertTrue(battle.onBombMove(0, 6, 30, 1, 2, 1, 3, 1000))
    }

    @Test
    fun testDuplicateRebroadcastAfterWindow() {
        room.battleConfig.bombMoveDedupeWindowMs = 0
        val activeBattle = room.startGame()
        activeBattle.addBomb(slotId = 1, gridX = 5, gridY = 5, bombId = 31, broadcastInitialState = false)
        assertTrue(activeBattle.onBombMove(1, 4, 31, 5, 5, 5, 3, 1000))
        assertTrue(
            activeBattle.onBombMove(1, 4, 31, 5, 5, 5, 3, 1000),
            "窗口过后同一动作必须能再次广播 (漏包自愈)"
        )
    }

    @Test
    fun testSlideKickTruncatesAtPinTileOnCamp01() {
        room.mapId = MapCatalog.refByName("Camp01")!!.mapId
        val activeBattle = room.startGame()
        assertTrue(activeBattle.sim.board.isPinTileAt(3, 4))
        activeBattle.addBomb(slotId = 0, gridX = 3, gridY = 2, bombId = 20, broadcastInitialState = false)

        // 踢泡向右滑行 (3,2) -> (3,7)，途经 Camp01 钉子格 (3,4)
        assertTrue(activeBattle.onBombMove(0, 6, 20, 3, 2, 3, 7, 1000))

        val bomb = activeBattle.getBomb(20)
        assertNotNull(bomb)
        bomb!!
        assertEquals(3, bomb.gridRow)
        assertEquals(4, bomb.gridCol, "滑行踢泡途经钉子格时服务端必须截断至 (3,4)")
        assertTrue(bomb.isMoving)

        // 缩放耗时 1000 * 2 / 5 = 400ms，到点落地在 (3,4) 时立即引爆
        val t0 = activeBattle.sim.nowMs
        activeBattle.sim.advanceBombsAt(t0 + 399L)
        assertNotNull(activeBattle.getBomb(20))
        activeBattle.sim.advanceBombsAt(t0 + 400L)
        assertTrue(activeBattle.getBomb(20) == null, "滑到钉子格 (3,4) 后必须同帧引爆")
        assertTrue(activeBattle.sim.board.isCellOnFlame(3, 4, t0 + 400L))
    }

    private fun encodePacket(pkt: PKT): ByteArray {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    }

    @Test
    fun testLateMoveForRemovedBombIsNotBroadcast() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 2, username = "tester2", charName = "tester2"))
            room.slots[0].assignHuman(tester.userId, cs)
            val activeBattle = room.startGame()
            activeBattle.addBomb(slotId = 0, gridX = 2, gridY = 3, bombId = 40, broadcastInitialState = false)
            assertTrue(activeBattle.onBombHit(targetObjectId = 40, gridX = 2, gridY = 3, delayMs = 200))
            ch.outboundMessages().clear()

            // 水泡已被移除（例如飞镖延时引爆中），迟到的 op 107 不得再广播 op 141
            assertFalse(activeBattle.onBombMove(0, 6, 40, 2, 3, 2, 4, 1000))
            assertNull(activeBattle.bombMoveState(40))
            assertTrue(ch.outboundMessages().isEmpty(), "已移除水泡的迟到踢泡不得下发 op 141")
        } finally {
            ch.finish()
        }
    }

    @Test
    fun testMovingBombChainDetonationSendsState1BeforeState0() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 3, username = "tester3", charName = "tester3"))
            room.slots[0].assignHuman(tester.userId, cs)
            val activeBattle = room.startGame()
            // 在 (2,3) 放主泡 id=50，在 (2,2) 放被踢泡 id=51 并踢到 (2,4)（在 id=50 同一十字火焰线上）
            activeBattle.addBomb(slotId = 0, gridX = 2, gridY = 3, bombId = 50, broadcastInitialState = false)
            activeBattle.addBomb(slotId = 0, gridX = 2, gridY = 2, bombId = 51, broadcastInitialState = false)
            assertTrue(activeBattle.onBombMove(0, 6, 51, 2, 2, 2, 4, 1000))
            ch.outboundMessages().clear()

            // id=50 引爆，连锁波及仍在滑行期 (isMoving=true) 的 id=51
            assertTrue(activeBattle.onBombHit(targetObjectId = 50, gridX = 2, gridY = 3, delayMs = 0))

            assertNull(activeBattle.getBomb(50))
            assertNull(activeBattle.getBomb(51))
            val sentHex = ch.outboundMessages().toList().map { encodePacket(it as PKT).toHexString() }
            val idxState1 = sentHex.indexOf(encodePacket(SetBombState(51, state = 1)).toHexString())
            val idxState0 = sentHex.indexOf(encodePacket(SetBombState(51, state = 0)).toHexString())
            assertTrue(idxState1 >= 0, "滑行中被连锁引爆必须补发 state=1 激活: $sentHex")
            assertTrue(idxState0 > idxState1, "state=1 必须先于 state=0 下发: $sentHex")
        } finally {
            ch.finish()
        }
    }

    @Test
    fun testMovingBombDelayedDartDetonationSendsState1BeforeState0() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 4, username = "tester4", charName = "tester4"))
            room.slots[0].assignHuman(tester.userId, cs)
            val activeBattle = room.startGame()
            activeBattle.addBomb(slotId = 0, gridX = 2, gridY = 2, bombId = 60, broadcastInitialState = false)
            assertTrue(activeBattle.onBombMove(0, 6, 60, 2, 2, 2, 5, 1000))
            ch.outboundMessages().clear()

            assertTrue(activeBattle.onBombHit(targetObjectId = 60, gridX = 2, gridY = 4, delayMs = 100))
            assertTrue(ch.outboundMessages().isEmpty(), "延时未到前不得提前广播")

            roomCh.advanceTimeBy(120L, TimeUnit.MILLISECONDS)
            roomCh.runPendingTasks()

            val sentHex = ch.outboundMessages().toList().map { encodePacket(it as PKT).toHexString() }
            assertEquals(
                listOf(
                    encodePacket(SetBombState(60, state = 1)).toHexString(),
                    encodePacket(SetBombState(60, state = 0)).toHexString(),
                ),
                sentHex,
                "滑行泡被延时 op 108 引爆时必须先发 state=1 再发 state=0"
            )
        } finally {
            ch.finish()
        }
    }
}
