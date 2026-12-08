package bnbemu.netty

import bnbemu.handler.battle.BombKickThrowReq
import bnbemu.handler.battle.BomberActionReq
import bnbemu.handler.battle.BomberEventReportReq
import bnbemu.handler.battle.DrillReq
import bnbemu.handler.battle.BombHitReq
import bnbemu.handler.battle.PushMovableBoxReq
import bnbemu.handler.battle.SetBomberEventReq
import bnbemu.domain.PlayerProfile
import bnbemu.server.BattleConfig
import bnbemu.server.BattleSession
import bnbemu.server.Room
import bnbemu.server.SlotMatchState
import bnbemu.server.sim.SimChainDetonationMode
import bnbemu.server.sim.SimConfig
import bnbemu.service.PlayerService
import bnbemu.utils.ServerConfig
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * BattleSession 生命周期与资源清理测试：
 *   - 进入战斗（Room.startGame）时创建
 *   - 回到房间（Room.backToRoom）或 Room.reset() 时销毁并置 null
 *   - 非战斗阶段收到的局内封包安全消费并忽略
 *   - 销毁后已排程的异步定时任务不再漏发包
 */
class BattleSessionLifecycleTest {

    private lateinit var ch: EmbeddedChannel
    private lateinit var cs: ClientSocket
    private lateinit var room: Room

    @BeforeEach
    fun setUp() {
        cs = ClientSocket()
        ch = EmbeddedChannel(cs)
        room = Room.enter(Room(executor = ch.eventLoop()))
        room.battleConfig.reenterRoomAfterBack = false
        val tester = PlayerService.registerProfile(PlayerProfile(userId = 1, username = "tester", charName = "tester"))
        room.slots[0].assignHuman(tester.userId, cs)
        room.slots[1].assignClientAi()
    }

    @AfterEach
    fun tearDown() {
        Room.leave()
        ch.finish()
    }

    @Test
    fun `handlers safely ignore packets when not in battle`() {
        assertNull(room.battle)
        ch.outboundMessages().clear()

        // 1. op 106 放泡
        val bombBuf = Unpooled.wrappedBuffer("A5 69 5A 96 CA 53 BD 50 5B 5A 5B".toBA())
        with(SetBomberEventReq) { bombBuf.handle(cs) }
        assertEquals(0, bombBuf.readableBytes())

        // 2. op 107 踢泡
        val kickBuf = Unpooled.wrappedBuffer("3A A5 7D 58 59 58 5E A6 81".toBA())
        with(BombKickThrowReq) { kickBuf.handle(cs) }
        assertEquals(0, kickBuf.readableBytes())

        // 3. op 108 命中
        val hitBuf = Unpooled.wrappedBuffer("A7 75 5C 5F A5 09".toBA())
        with(BombHitReq) { hitBuf.handle(cs) }
        assertEquals(0, hitBuf.readableBytes())

        // 4. op 109 推箱
        val pushBuf = Unpooled.wrappedBuffer("A5 68 5B 59 5B 5E 5A".toBA())
        with(PushMovableBoxReq) { pushBuf.handle(cs) }
        assertEquals(0, pushBuf.readableBytes())

        // 5. op 124 电钻
        val drillBuf = Unpooled.wrappedBuffer("5F 5F 5B".toBA())
        with(DrillReq) { drillBuf.handle(cs) }
        assertEquals(0, drillBuf.readableBytes())

        // 6. op 112 action=0x60 结算
        val winBuf = Unpooled.wrappedBuffer("3A A5 39 A7 6E".toBA())
        with(BomberActionReq) { winBuf.handle(cs) }
        assertEquals(0, winBuf.readableBytes())

        // 7. op 154 action=5 死亡
        val dieBuf = Unpooled.wrappedBuffer("A5 69 A5 6C".toBA())
        with(BomberEventReportReq) { dieBuf.handle(cs) }
        assertEquals(0, dieBuf.readableBytes())

        assertTrue(ch.outboundMessages().isEmpty(), "非战斗期不得下发任何局内包")
    }

    @Test
    fun `battle is created on startGame and destroyed on backToRoom`() {
        assertNull(room.battle)

        val battle = room.startGame()
        assertNotNull(room.battle)
        assertEquals(BattleSession.Phase.RUNNING, battle.phase)
        assertFalse(battle.isDestroyed)

        assertTrue(room.backToRoom())
        assertNull(room.battle, "回到房间后 room.battle 必须置空")
        assertTrue(battle.isDestroyed, "回到房间后 BattleSession 必须被销毁")
        assertEquals(BattleSession.Phase.DESTROYED, battle.phase)
    }

    @Test
    fun `starting new game destroys previous battle and isolates state`() {
        val first = room.startGame()
        first.onMovableBoxPush(boxSeq = 1, gridX = 1, gridY = 2, targetX = 1, targetY = 3, slotId = 0)
        assertNotNull(first.movableBoxState(1))

        val second = room.startGame()
        assertNotSame(first, second)
        assertTrue(first.isDestroyed, "开新局时旧战斗必须被销毁")
        assertFalse(second.isDestroyed)
        assertNull(second.movableBoxState(1), "新战斗不得继承上一局的推箱状态")
    }

    @Test
    fun `destroyed battle cancels pending scheduled tasks without leaking packets`() {
        room.battleConfig.sim = room.battleConfig.sim.copy(launchedBombActivationDelayMs = 80L)
        val battle = room.startGame()
        battle.addBomb(slotId = 0, gridX = 3, gridY = 3, isSpecial = true, bombId = 40, broadcastInitialState = false)
        battle.addBomb(slotId = 0, gridX = 5, gridY = 5, isSpecial = false, bombId = 41, broadcastInitialState = false)
        battle.scheduleLaunchedBombActivation(40)
        battle.onBombHit(targetObjectId = 41, gridX = 5, gridY = 5, delayMs = 80, broadcast = true)
        assertTrue(battle.launchedBombActivationPending(40))

        ch.outboundMessages().clear()
        room.backToRoom()
        ch.outboundMessages().clear()

        ch.advanceTimeBy(160L, TimeUnit.MILLISECONDS)
        ch.runScheduledPendingTasks()
        ch.runPendingTasks()
        assertTrue(ch.outboundMessages().isEmpty(), "销毁战斗后延时任务不得再向客户端发包")
    }

    @Test
    fun `slotStates directly delegate to sim slots as single source of truth`() {
        room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)
        val battle = room.startGame()
        val view0 = battle.slotState(0)!!
        val sim0 = battle.sim.slots[0]
        val view1 = battle.slotState(1)!!
        val sim1 = battle.sim.slots[1]

        // 1) 在线层写入无需 sync 即实时反映到 sim.slots
        battle.onHumanUdpMove(slotId = 0, posX = 120, posY = 199, action = 22)
        assertEquals(120, sim0.posX)
        assertEquals(199, sim0.posY)
        assertEquals(22, sim0.action)
        assertEquals(sim0.gridRow, view0.gridX)
        assertEquals(sim0.gridCol, view0.gridY)

        battle.updateSlotGrid(slotId = 0, gridX = 5, gridY = 6)
        assertEquals(5, sim0.gridRow)
        assertEquals(6, sim0.gridCol)

        battle.onHumanTrappedReport(slotId = 0, nowMs = 2_000L)
        assertTrue(sim0.isTrapped)
        assertEquals(2_000L + battle.sim.config.trappedTimeoutMs, sim0.trappedUntilMs)

        battle.onHumanRescuedReport(slotId = 0)
        assertFalse(sim0.isTrapped)
        assertEquals(0L, sim0.trappedUntilMs)

        // 2) sim.slots 写入实时反映到 BattleSlotState，且死亡回调不会重入误吞广播与结算
        assertTrue(battle.sim.trapActor(slotId = 1, x = 80, y = 119))
        assertTrue(view1.isTrapped)
        assertTrue(battle.sim.rescueActor(slotId = 1, saverSlotId = 0, x = 80, y = 119))
        assertFalse(view1.isTrapped)

        ch.outboundMessages().clear()
        assertTrue(battle.sim.killActor(slotId = 1, killerSlotId = 0, sink = object : bnbemu.server.sim.BattleEventSink {
            override fun onActorDied(slotId: Int, killerSlotId: Int) {
                battle.onSimActorDied(slotId)
            }
        }))
        assertFalse(sim1.isAlive)
        assertEquals(SlotMatchState.DEAD, view1.matchState)
        assertTrue(battle.gameOverSent, "sim.killActor 回调 onSimActorDied 必须正常广播并触发胜负结算")
        val sentOps = ch.outboundMessages().map { OpcodeManager.getSendOp(it::class.java) }
        assertTrue(159 in sentOps && 146 in sentOps, "必须发出 BomberDie(159) 与 BomberDeathList(146)")
    }

    @Test
    fun `BattleConfig composes SimConfig as single source of truth with snapshot isolation`() {
        val base = BattleConfig()
        assertEquals(1_000L, base.sim.gameOverDelayMs)
        assertEquals(SimChainDetonationMode.SERVER_OWNED_ONLY, base.sim.chainDetonationMode)
        assertFalse(base.sim.enableAutoOutcome)
        assertEquals(SimConfig.DEFAULT_MATCH_TIMEOUT_MS, base.sim.matchTimeoutMs)

        val copied = base.copy()
        copied.sim = copied.sim.copy(
            bombFuseMs = 2_400L,
            launchedBombActivationDelayMs = 350L,
            matchTimeoutMs = 45_000L,
            gameOverDelayMs = 0L,
            enableDeathItemDrop = false,
            deathDropPercent = 100,
            flameWindowMs = 700L,
        )

        // 写入仅替换当前副本的 sim，不影响原配置
        assertEquals(2_800L, base.sim.bombFuseMs)
        assertEquals(500L, base.sim.launchedBombActivationDelayMs)
        assertEquals(180_000L, base.sim.matchTimeoutMs)
        assertEquals(1_000L, base.sim.gameOverDelayMs)
        assertTrue(base.sim.enableDeathItemDrop)
        assertEquals(570L, base.sim.flameWindowMs)

        assertEquals(2_400L, copied.sim.bombFuseMs)
        assertEquals(350L, copied.sim.launchedBombActivationDelayMs)
        assertEquals(45_000L, copied.sim.matchTimeoutMs)
        assertEquals(0L, copied.sim.gameOverDelayMs)
        assertFalse(copied.sim.enableDeathItemDrop)
        assertEquals(100, copied.sim.deathDropPercent)
        assertEquals(700L, copied.sim.flameWindowMs)

        // 房间与 BattleSession 直接沿用 sim 组合字段
        room.battleConfig.sim = room.battleConfig.sim.copy(
            bombFuseMs = 2_200L,
            launchedBombActivationDelayMs = 420L,
            flameWindowMs = 666L,
            gameOverDelayMs = 0L,
            deathDropPercent = 90,
        )
        val battle = room.startGame()
        assertEquals(2_200L, battle.sim.config.bombFuseMs)
        assertEquals(420L, battle.sim.config.launchedBombActivationDelayMs)
        assertEquals(666L, battle.sim.config.flameWindowMs)
        assertEquals(0L, battle.sim.config.gameOverDelayMs)
        assertEquals(90, battle.sim.config.deathDropPercent)
        assertEquals(SimChainDetonationMode.SERVER_OWNED_ONLY, battle.sim.config.chainDetonationMode)
        assertFalse(battle.sim.config.enableAutoOutcome)

        // ServerConfig YAML 解析写入 battle.sim 并保留在线默认策略
        try {
            val loaded = ServerConfig.loadFromYaml(
                """
                battle:
                  bombFuseMs: 3100
                  launchedBombActivationDelayMs: 620
                  matchTimeoutMs: 90000
                  gameOverDelayMs: 250
                  enableDeathItemDrop: false
                  deathDropPercent: 45
                """.trimIndent()
            )
            assertEquals(3_100L, loaded.battle.sim.bombFuseMs)
            assertEquals(620L, loaded.battle.sim.launchedBombActivationDelayMs)
            assertEquals(90_000L, loaded.battle.sim.matchTimeoutMs)
            assertEquals(250L, loaded.battle.sim.gameOverDelayMs)
            assertFalse(loaded.battle.sim.enableDeathItemDrop)
            assertEquals(45, loaded.battle.sim.deathDropPercent)
            assertEquals(SimChainDetonationMode.SERVER_OWNED_ONLY, loaded.battle.sim.chainDetonationMode)
            assertFalse(loaded.battle.sim.enableAutoOutcome)
        } finally {
            ServerConfig.resetToDefaults()
        }
    }
}
