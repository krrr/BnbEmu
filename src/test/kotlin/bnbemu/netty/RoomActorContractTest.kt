package bnbemu.netty

import bnbemu.domain.PlayerProfile
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.packet.battle.SetBombState
import bnbemu.server.Room
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.channel.local.LocalIoHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 每房间单线程 Actor 契约回归测试：
 * - 跨线程直接变更 Room / BattleSession 必须被 [Room.assertInEventLoop] 拒绝；
 * - 通过 [Room.post] 投递到所属 EventLoop 后串行执行正常通过；
 * - 绑定 [EmbeddedChannel.eventLoop] 时虚拟时钟与 [bnbemu.server.BattleSession.nowMs] 精确联动（零 Thread.sleep）；
 * - [CreateSessionReq] 自动把新房间绑定到发起连接的 `EventLoop`。
 */
class RoomActorContractTest {

    @AfterEach
    fun tearDown() {
        val current = Room.current
        if (current != null) {
            if (current.executor.inEventLoop()) {
                Room.leave()
            } else {
                current.executor.submit { Room.leave() }.syncUninterruptibly()
            }
        }
    }

    @Test
    fun `assertInEventLoop rejects cross-thread mutations while room post executes safely on actor loop`() {
        val group = MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory())
        try {
            val loop = group.next()
            val room = Room(executor = loop)

            // JUnit 主线程不属于 loop：直接调用必须立刻抛出 IllegalStateException
            assertThrows(IllegalStateException::class.java) { room.startGame() }
            assertThrows(IllegalStateException::class.java) { room.backToRoom(force = true) }
            assertThrows(IllegalStateException::class.java) { room.destroy() }

            // 通过 room.post 投递到专属 EventLoop：开局、局内操作与销毁全程合法且位于同一条线程
            val battleRef = AtomicReference<bnbemu.server.BattleSession?>()
            val actorThread = AtomicReference<Thread?>()
            val startedLatch = CountDownLatch(1)
            room.post {
                actorThread.set(Thread.currentThread())
                val battle = room.startGame()
                battle.addBomb(slotId = 0, gridX = 2, gridY = 2, bombId = 7, broadcastInitialState = false)
                battleRef.set(battle)
                startedLatch.countDown()
            }
            assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
            val battle = requireNotNull(battleRef.get())

            // 跨线程直接调 BattleSession 写入口同样被拦截
            assertThrows(IllegalStateException::class.java) { battle.onBomberDie(0) }
            assertThrows(IllegalStateException::class.java) { battle.onHumanUdpMove(0, 80, 119, 22) }
            assertThrows(IllegalStateException::class.java) { battle.updateSlotGrid(0, 2, 2) }
            assertThrows(IllegalStateException::class.java) { battle.onHumanTrappedReport(0) }
            assertThrows(IllegalStateException::class.java) { battle.onHumanRescuedReport(0) }
            assertThrows(IllegalStateException::class.java) { battle.onHumanSelfNeedle(0) }
            assertThrows(IllegalStateException::class.java) { battle.onIntroFinished() }
            assertThrows(IllegalStateException::class.java) { battle.onBoxDestroyed(1, 1) }
            assertThrows(IllegalStateException::class.java) { battle.eatGroundItem(0, 1, 1, 0, 1) }
            assertThrows(IllegalStateException::class.java) { battle.consumeObstacle(0, 1, 1) }
            assertThrows(IllegalStateException::class.java) { battle.placeBotBomb(1, 1, 1) }
            assertThrows(IllegalStateException::class.java) { battle.trapBotSlot(1, 80, 119) }
            assertThrows(IllegalStateException::class.java) { battle.rescueBotSlot(1, 0, 80, 119) }
            assertThrows(IllegalStateException::class.java) { battle.destroy() }

            // 再次 post 仍在同一条 Actor 线程内串行执行并安全销毁
            val destroyedLatch = CountDownLatch(1)
            val destroyThread = AtomicReference<Thread?>()
            room.post {
                destroyThread.set(Thread.currentThread())
                room.destroy()
                destroyedLatch.countDown()
            }
            assertTrue(destroyedLatch.await(2, TimeUnit.SECONDS))
            assertSame(actorThread.get(), destroyThread.get(), "同一房间的全部 Actor 任务必须串行运行在同一线程")
            assertTrue(battle.isDestroyed)
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly()
        }
    }

    @Test
    fun `embedded event loop virtual clock drives bomb fuse detonation deterministically`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val room = Room.enter(Room(executor = ch.eventLoop()))
            val user = PlayerService.registerProfile(PlayerProfile(9801, "actor_clock", "actor_clock"))
            room.slots[0].assignHuman(user.userId, cs)
            room.battleConfig.sim = room.battleConfig.sim.copy(bombFuseMs = 2800L)

            val battle = room.startGame()
            ch.outboundMessages().clear()

            val id = battle.addBomb(slotId = 0, gridX = 3, gridY = 4, bombId = 12, broadcastInitialState = false)
            assertEquals(12, id)

            // 推进 2700ms：尚未到 2800ms 引信，水泡保持活跃且未发 op 138
            ch.advanceTimeBy(2700L, TimeUnit.MILLISECONDS)
            ch.runScheduledPendingTasks()
            assertEquals(1, battle.activeBombCount)
            assertTrue(ch.outboundMessages().isEmpty())

            // 再推进 150ms（累计 2850ms）：虚拟时钟与定时 tick 同步到达，确定性引爆并下发 op 138 state=0
            ch.advanceTimeBy(150L, TimeUnit.MILLISECONDS)
            ch.runScheduledPendingTasks()
            assertEquals(0, battle.activeBombCount)
            assertNull(battle.getBomb(12))

            @Suppress("UNCHECKED_CAST")
            val sent = ch.outboundMessages().toList() as List<PKT>
            assertEquals(1, sent.size)
            assertEquals(138, OpcodeManager.getSendOp(sent.single()::class.java))
            val expectedBuf = Unpooled.buffer().also { SetBombState(12, state = 0).encode(SendPacketBase(it)) }
            val actualBuf = Unpooled.buffer().also { sent.single().encode(SendPacketBase(it)) }
            try {
                assertEquals(expectedBuf, actualBuf)
            } finally {
                expectedBuf.release()
                actualBuf.release()
            }
        } finally {
            Room.leave()
            ch.finish()
        }
    }

    @Test
    fun `CreateSessionReq binds new room executor to client channel event loop`() {
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val user = PlayerService.registerProfile(PlayerProfile(9802, "actor_bind", "actor_bind"))
            cs.playerId = user.userId

            val reqBuf = Unpooled.buffer().also { buf ->
                SendPacketBase(buf).apply {
                    EncodeCipherStr("ActorRoom")
                    EncodeCipherStr("")
                    Encode1(0)
                    Encode1(1)
                    Encode1(0)
                    Encode1(15)
                    Encode4(66)
                }
            }
            with(CreateSessionReq) { reqBuf.handle(cs) }

            val room = requireNotNull(Room.current)
            assertSame(ch.eventLoop(), room.executor, "CreateSessionReq 必须将房间绑定到客户端连接的 EventLoop")
        } finally {
            Room.leave()
            ch.finish()
        }
    }
}
