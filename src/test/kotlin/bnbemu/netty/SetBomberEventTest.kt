package bnbemu.netty

import bnbemu.data.MapCatalog
import bnbemu.handler.battle.SetBomberEventReq
import bnbemu.packet.battle.SetBomberEvent
import bnbemu.packet.battle.SetBombState
import bnbemu.packet.battle.BOMB_FLAG_LAUNCHED
import bnbemu.domain.PlayerProfile
import bnbemu.server.BattleSession
import bnbemu.server.Room
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimBomb
import bnbemu.server.sim.SimConfig
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * C→S op 106 / S→C op 139 的变长协议回归测试。
 *
 * 用户日志实测样本 (2026-11-14 坦克发射水泡, 16B body):
 *   A5 69 5A 96 CA 53 BD 50 5B 5A 7D 50 56 58 A2 B9
 *   → sessionId=0 slotId=0 bombToken=40 origin=(10,1) reserved=0 bombFlags=0x27
 *     landing=(10,12) launchDirection=2 flightRange=2000
 * bombFlags 的 0x20 位要求 S→C op 139 补写 3B 落点扩展; 漏写会让客户端 sub_54A3EA
 * 把 bombId 的字节当成落点坐标, 水泡被画到屏幕外。
 *
 * 后续实测发现发射泡「停在障碍前但永不爆炸」: 客户端 sub_4598AB 把泡置成
 * +192=0 未激活 / +292=1 飞行中, 只有本地撞图钉时会自行激活再引爆 (CA.exe.c:79375);
 * 服务端 state=0 路径 (sub_534B18) 没有激活补偿。故发射泡需要延时补 S→C op 138
 * state=1 落地激活 (等发射动画播完), 但不延长 expireAt, 且被提前引爆时跳过。
 */
class SetBomberEventTest {

    private val tankBombBody = "A5 69 5A 96 CA 53 BD 50 5B 5A 7D 50 56 58 A2 B9".toBA()
    private val plainBombBody = "A5 69 5A 96 CA 53 BD 50 5B 5A 5B".toBA()
    private val launchedFlagWithoutExtension = "A5 69 5A 96 CA 53 BD 50 5B 5A 7D".toBA()

    // 23:24 实测样本: token=60 origin=(1,10) landing=(8,10) dir=3 range=2000
    private val tankBombBodyToken60 = "A5 69 5A 96 CA 53 A9 5B 50 5A 7D 52 50 59 A2 B9".toBA()

    // 解耦后首颗放泡由服务端分配 bombId = SimConfig.SERVER_BOMB_ID_FIRST (1000 = 0x03E8, Encode2 = A6 81)
    private val firstServerBombId = SimConfig.SERVER_BOMB_ID_FIRST

    private fun encode(pkt: PKT): ByteArray {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        return ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
    }

    private fun awaitBomb(battle: BattleSession, bombId: Int): SimBomb =
        battle.getBomb(bombId) ?: error("BattleSession.addBomb 注册未生效: bombId=$bombId")

    /**
     * 端到端: C→S op 106 → BattleSession.broadcast → EmbeddedChannel 收到 S→C op 139。
     * 发射泡的落地激活是延时排程, 这里把延时调大避免后台任务干扰,
     * 由 [beforePackets] 显式调用 battle.activateLaunchedBomb 模拟「延时到点」。
     */
    private fun runBombRequest(
        body: ByteArray,
        expectedBombId: Int = firstServerBombId,
        beforePackets: (BattleSession) -> Unit = {},
        assertions: (BattleSession, List<ByteArray>) -> Unit
    ) {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val room = Room.enter(Room(executor = ch.eventLoop()))
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
            room.slots[0].assignHuman(tester.userId, cs)
            room.battleConfig.sim = room.battleConfig.sim.copy(launchedBombActivationDelayMs = 60_000L)
            val battle = room.startGame()
            ch.outboundMessages().clear()

            val buf = Unpooled.wrappedBuffer(body)
            with(SetBomberEventReq) { buf.handle(cs) }
            assertEquals(0, buf.readableBytes(), "C→S body 必须被完整消费, 不能残留影响下一包")

            awaitBomb(battle, expectedBombId)
            beforePackets(battle)

            val sent = ch.outboundMessages().toList()
            assertions(battle, sent.map { encode(it as PKT) })
        } finally {
            Room.leave()
            ch.finish()
        }
    }

    @Test
    fun testOpcodeBinding() {
        assertEquals("SetBomberEventReq", OpcodeManager.recvOps[106])
        assertNotNull(handlerArray[106], "Handler 106 must be registered")
        assertSame(SetBomberEventReq, handlerArray[106])
        assertEquals(139, OpcodeManager.getSendOp(SetBomberEvent(0, 0, 0)::class.java))
        assertEquals(138, OpcodeManager.getSendOp(SetBombState(60, 1)::class.java))
    }

    @Test
    fun testTankBombReplyIncludesLandingExtensionAndActivation() {
        runBombRequest(tankBombBody, beforePackets = { battle ->
            assertTrue(battle.launchedBombActivationPending(firstServerBombId), "发射泡必须排程延时激活, 不能立即发")
            assertTrue(battle.activateLaunchedBomb(firstServerBombId), "延时到点应下发 state=1")
            assertFalse(battle.launchedBombActivationPending(firstServerBombId), "激活只能执行一次")
        }) { battle, replies ->
            val sent = replies[0]
            assertEquals(27, sent.size, "bombFlags & 0x20 时 op139 必须从 24B 变 27B")
            val expectedReply = encode(
                SetBomberEvent(
                    slotId = 0,
                    originGridX = 10,
                    originGridY = 1,
                    bombToken = 40,
                    bombId = firstServerBombId,
                    contextSlot = 0,
                    bombFlags = 0x27,
                    landingGridX = 10,
                    landingGridY = 12,
                    launchDirection = 2,
                )
            )
            assertEquals(
                expectedReply.toHexString(), sent.toHexString(),
                "落点 (10,12) 与方向 2 必须紧跟 bombFlags, 且原样回显 bombToken=40、解耦分配 bombId=$firstServerBombId"
            )
            assertEquals(
                encode(SetBombState(firstServerBombId, state = 1)).toHexString(),
                replies[1].toHexString(),
                "发射泡落地激活必须是 op138 state=1"
            )

            // 角色槽位仍是炮口, 服务端水泡表则登记落点
            assertEquals(10, battle.slotState(0)!!.gridX)
            assertEquals(1, battle.slotState(0)!!.gridY)
            val bomb = awaitBomb(battle, firstServerBombId)
            assertEquals(10, bomb.gridRow, "服务端水泡必须注册在落点 X")
            assertEquals(12, bomb.gridCol, "服务端水泡必须注册在落点 Y, 不是炮口 (10,1)")
            assertTrue(bomb.isSpecial, "0x20 才是 isSpecial 判据, 旧的 flag0 != 0 判错了")
        }
    }

    @Test
    fun testLatestTankSampleActivatesBomb() {
        runBombRequest(tankBombBodyToken60, beforePackets = { battle ->
            assertTrue(battle.activateLaunchedBomb(firstServerBombId))
        }) { battle, replies ->
            val expectedReply = encode(
                SetBomberEvent(
                    slotId = 0,
                    originGridX = 1,
                    originGridY = 10,
                    bombToken = 60,
                    bombId = firstServerBombId,
                    contextSlot = 0,
                    bombFlags = 0x27,
                    landingGridX = 8,
                    landingGridY = 10,
                    launchDirection = 3,
                )
            )
            assertEquals(expectedReply.toHexString(), replies[0].toHexString())
            assertEquals(encode(SetBombState(firstServerBombId, state = 1)).toHexString(), replies[1].toHexString())

            assertEquals(1, battle.slotState(0)!!.gridX, "角色槽位记炮口 (1,10)")
            assertEquals(10, battle.slotState(0)!!.gridY)
            val bomb = awaitBomb(battle, firstServerBombId)
            assertEquals(8, bomb.gridRow, "服务端水泡登记落点 (8,10)")
            assertEquals(10, bomb.gridCol)
            assertTrue(bomb.isSpecial)
        }
    }

    @Test
    fun testEarlyDetonationSkipsActivation() {
        // 射到钉子/飞镖提前引爆 (onObjectHit 立刻从活跃水泡池移除) → 延时到点不得再发激活包
        runBombRequest(tankBombBody, beforePackets = { battle ->
            assertTrue(
                battle.onBombHit(targetObjectId = 999, gridX = 10, gridY = 12, delayMs = 0, broadcast = false),
                "按落点应能命中这颗泡"
            )
            assertFalse(battle.activateLaunchedBomb(firstServerBombId), "泡已被移除, 激活必须跳过")
        }) { _, replies ->
            assertEquals(1, replies.size, "提前引爆后不得再下发给死泡的 state=1 激活包")
        }
    }

    @Test
    fun testPlainBombReplyStays24BytesAndNeedsNoActivation() {
        runBombRequest(plainBombBody, beforePackets = { battle ->
            assertFalse(battle.launchedBombActivationPending(firstServerBombId), "普通泡不排程落地激活")
            assertFalse(battle.activateLaunchedBomb(firstServerBombId), "没有排程记录时激活应幂等跳过")
        }) { battle, replies ->
            assertEquals(1, replies.size, "普通泡只回 op139 一包")
            assertEquals(24, replies[0].size, "普通放泡不得多写扩展字节")
            val expectedReply = encode(
                SetBomberEvent(
                    slotId = 0,
                    originGridX = 10,
                    originGridY = 1,
                    bombToken = 40,
                    bombId = firstServerBombId,
                    contextSlot = 0,
                    bombFlags = 0x01,
                )
            )
            assertEquals(expectedReply.toHexString(), replies[0].toHexString(), "11B 定长路径必须保持原样")
            assertFalse(awaitBomb(battle, firstServerBombId).isSpecial, "普通水泡不是发射型, 不需要 state=1 激活")
            assertEquals(10, awaitBomb(battle, firstServerBombId).gridRow)
            assertEquals(1, awaitBomb(battle, firstServerBombId).gridCol)
        }
    }

    @Test
    fun testLaunchedFlagWithoutExtensionFallsBackToOrigin() {
        // 标志置位但扩展字节缺失 (跨包截断): 不得越界读取断线, 仍需补 3B 保持客户端读序对齐
        runBombRequest(launchedFlagWithoutExtension, beforePackets = { battle ->
            assertTrue(battle.activateLaunchedBomb(firstServerBombId))
        }) { _, replies ->
            assertEquals(27, replies[0].size, "只要 bombFlags 带 0x20, 回显就必须带 3B 扩展")
            val expectedReply = encode(
                SetBomberEvent(
                    slotId = 0,
                    originGridX = 10,
                    originGridY = 1,
                    bombToken = 40,
                    bombId = firstServerBombId,
                    contextSlot = 0,
                    bombFlags = 0x27,
                    landingGridX = 10,
                    landingGridY = 1,
                    launchDirection = 0,
                )
            )
            assertEquals(expectedReply.toHexString(), replies[0].toHexString(), "缺数据时落点退回发射点")
            assertEquals(encode(SetBombState(firstServerBombId, state = 1)).toHexString(), replies[1].toHexString(), "标志置位就必须激活")
        }
    }

    @Test
    fun testTruncatedBodyIsSkippedWithoutBroadcast() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val room = Room.enter(Room(executor = ch.eventLoop()))
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
            room.slots[0].assignHuman(tester.userId, cs)
            ch.outboundMessages().clear()

            val buf = Unpooled.wrappedBuffer("A5 69 5A 96 CA".toBA())
            with(SetBomberEventReq) { buf.handle(cs) }

            assertEquals(0, buf.readableBytes(), "残包必须被跳过, 不能抛异常断线")
            assertEquals(0, ch.outboundMessages().size, "残包不得回包")
        } finally {
            Room.leave()
            ch.finish()
        }
    }

    @Test
    fun testLaunchedBombTruncatesToIntermediatePinTileWhileEchoingOriginalLanding() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val room = Room.enter(Room(executor = ch.eventLoop()))
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
            room.slots[0].assignHuman(tester.userId, cs)
            room.mapId = MapCatalog.refByName("Camp01")!!.mapId
            room.battleConfig.sim = room.battleConfig.sim.copy(launchedBombActivationDelayMs = 600L)
            val battle = room.startGame()
            assertTrue(battle.sim.board.isPinTileAt(3, 4), "Camp01 (3,4) 应为 PinGround01")
            ch.outboundMessages().clear()

            // C→S op 106 发射泡：origin=(3,1) -> landing=(3,7) dir=2，途中 (3,4) 有钉子
            val bodyBuf = Unpooled.buffer()
            with(SendPacketBase(bodyBuf)) {
                Encode2(0)                 // contextSlot
                Encode1(0)                 // slotId
                Encode4(40)                // bombToken
                Encode1(3)                 // originGridX (row)
                Encode1(1)                 // originGridY (col)
                Encode1(0)                 // isSquareExplosion
                Encode1(1 or BOMB_FLAG_LAUNCHED)
                Encode1(3)                 // landingGridX
                Encode1(7)                 // landingGridY
                Encode1(2)                 // launchDirection
                Encode2(2000)              // flightRange
            }
            val rawBody = ByteArray(bodyBuf.readableBytes()).also { bodyBuf.readBytes(it) }
            with(SetBomberEventReq) { Unpooled.wrappedBuffer(rawBody).handle(cs) }

            val bombId = firstServerBombId
            val sent = ch.outboundMessages().toList()
            assertEquals(1, sent.size)
            assertEquals(
                encode(
                    SetBomberEvent(
                        slotId = 0,
                        originGridX = 3,
                        originGridY = 1,
                        bombToken = 40,
                        bombId = bombId,
                        contextSlot = 0,
                        bombFlags = 1 or BOMB_FLAG_LAUNCHED,
                        landingGridX = 3,
                        landingGridY = 7,
                        launchDirection = 2,
                    )
                ).toHexString(),
                encode(sent[0] as PKT).toHexString(),
                "S→C op 139 必须原样回显客户端计算的终点 (3,7)"
            )

            // 服务端仿真层水泡必须截断在 (3,4) 钉子格并设为落地即爆
            val bomb = awaitBomb(battle, bombId)
            assertEquals(3, bomb.gridRow)
            assertEquals(4, bomb.gridCol, "服务端落点必须截断至途中首个钉子格 (3,4)")
            assertTrue(bomb.isMoving)
            assertEquals(0L, bomb.landingFuseMs)
            assertFalse(battle.launchedBombActivationPending(bombId), "命中钉子的发射泡由 advanceBombs 兜底引爆，不再另排程")

            // 推进真实客户端飞行耗时 (180ms) + 兜底宽限 (200ms) = 380ms 后落地即爆
            val expectedTravelMs = BattleSimulation.estimateClientLaunchedBombPinHitMs(3, 1, 3, 7, 3, 4) +
                BattleSession.LAUNCHED_BOMB_PIN_FALLBACK_MARGIN_MS
            assertEquals(380L, expectedTravelMs)
            val baseNow = battle.sim.nowMs
            battle.sim.advanceBombsAt(baseNow + expectedTravelMs - 1L)
            assertNotNull(battle.getBomb(bombId), "到达客户端钉子判定宽限前不得提前引爆")
            battle.sim.advanceBombsAt(baseNow + expectedTravelMs)
            assertTrue(battle.getBomb(bombId) == null, "兜底到期后必须立即引爆")
            assertTrue(battle.sim.board.isCellOnFlame(3, 4, baseNow + expectedTravelMs), "火焰必须以钉子格 (3,4) 为中心展开")
        } finally {
            Room.leave()
            ch.finish()
        }
    }

    @Test
    fun testUpwardClosePinShotWaitsForClientPinHitAndNeverSendsState1() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val room = Room.enter(Room(executor = ch.eventLoop()))
        try {
            val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
            room.slots[0].assignHuman(tester.userId, cs)
            room.mapId = MapCatalog.refByName("Camp01")!!.mapId
            val battle = room.startGame()
            assertTrue(battle.sim.board.isPinTileAt(9, 4), "Camp01 (9,4) 应为 PinGround01")
            ch.outboundMessages().clear()

            // 从 (10,4) 紧挨钉子下方向上发射到墙前 (1,4)，途中 (9,4) 为钉子（旧比例公式仅 500*1/9=55ms，早于客户端 90ms+RTT）
            val bodyBuf = Unpooled.buffer()
            with(SendPacketBase(bodyBuf)) {
                Encode2(0)                 // contextSlot
                Encode1(0)                 // slotId
                Encode4(41)                // bombToken
                Encode1(10)                // originGridX (row)
                Encode1(4)                 // originGridY (col)
                Encode1(0)                 // isSquareExplosion
                Encode1(1 or BOMB_FLAG_LAUNCHED)
                Encode1(1)                 // landingGridX
                Encode1(4)                 // landingGridY
                Encode1(1)                 // launchDirection (UP)
                Encode2(2000)              // flightRange
            }
            val rawBody = ByteArray(bodyBuf.readableBytes()).also { bodyBuf.readBytes(it) }
            with(SetBomberEventReq) { Unpooled.wrappedBuffer(rawBody).handle(cs) }

            val bombId = firstServerBombId
            ch.outboundMessages().clear()

            // 客户端至少需要 2~3 tick（60~90ms）才能上移跨入 (9,4)；前 150ms 内服务端不得抢跑发包
            ch.advanceTimeBy(150L, TimeUnit.MILLISECONDS)
            ch.runPendingTasks()
            assertNotNull(battle.getBomb(bombId), "150ms 内应保留水泡等待客户端上移命中钉子后发 op 108")
            assertTrue(ch.outboundMessages().isEmpty(), "客户端未报 op 108 前不得抢跑广播 state=1/state=0")

            // 就算未收到客户端 op 108 走服务端兜底引爆，也绝不能发 SetBombState(state=1) 把泡瞬移回 (1,4) 墙前
            ch.advanceTimeBy(200L, TimeUnit.MILLISECONDS)
            ch.runPendingTasks()
            assertTrue(battle.getBomb(bombId) == null, "宽限期后兜底必须引爆")
            val statePackets = ch.outboundMessages().toList().map { encode(it as PKT) }
            assertEquals(
                listOf(encode(SetBombState(bombId, state = 0)).toHexString()),
                statePackets.map { it.toHexString() },
                "命中钉子格的兜底引爆绝不能下发 state=1，只应下发 state=0"
            )
        } finally {
            Room.leave()
            ch.finish()
        }
    }
}
