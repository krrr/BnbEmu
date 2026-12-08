package bnbemu.sim

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.domain.PlayerProfile
import bnbemu.handler.battle.BomberActionReq
import bnbemu.handler.lobby.CreateSessionReq
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.OpcodeManager
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.packet.battle.BOMBER_STATE_DISMOUNT
import bnbemu.packet.battle.BOMBER_STATE_TRAPPED
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.repository.InMemoryPlayerRepository
import bnbemu.server.Room
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotBattleRunner
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimSlotSpec
import bnbemu.service.PlayerService
import bnbemu.utils.RoomConfig
import bnbemu.utils.ServerConfig
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 服务端 Bot 骑乘态位置同步回归。
 *
 * 背景：骑乘（`ItemAttr action == 2` 的载具道具）是客户端本地行为 —— 收到 S→C op 143 后
 * `sub_65FE86 case 2 → CBomber::vtable+260(shipId, px, py)` 把角色挂上载具，动作段切到 `4..11`。
 * 客户端 8B UDP Move 包的落地函数 `sub_4618B1` 有一道闸门：
 * 「当前 action ∈ 4..11」与「收到 action ∈ 4..11」必须同真同假，否则**整包丢弃**（坐标都不写）。
 * 服务端若继续发步行段 `20..23` / `12..15`，角色就会定格在上载具那一刻。
 */
class BotRideActionTest {

    private fun openGrid(w: Int = 7, h: Int = 7): Array<InitialCellTile> =
        Array(w * h) { InitialCellTile.EMPTY }

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    /** 记录每个槽位发出的全部 `onActorMoved` action。 */
    private class ActionRecorder : BattleEventSink {
        val actions = Array(8) { mutableListOf<Int>() }
        override fun onActorMoved(slotId: Int, posX: Int, posY: Int, action: Int) {
            actions[slotId] += action
        }
    }

    private fun newSim(enableAutoOutcome: Boolean = true): BattleSimulation {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(gameOverDelayMs = 0L, enableAutoOutcome = enableAutoOutcome),
        )
        val (p0x, p0y) = px(3, 1)
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        return sim
    }

    // ------------------------------------------------------------------
    // 动作编码表
    // ------------------------------------------------------------------

    @Test
    fun `方向序号与步行动作编码保持既有约定`() {
        assertEquals(0, BotMoveDirection.LEFT.dirIndex)
        assertEquals(1, BotMoveDirection.UP.dirIndex)
        assertEquals(2, BotMoveDirection.RIGHT.dirIndex)
        assertEquals(3, BotMoveDirection.DOWN.dirIndex)

        assertEquals(20, BotMoveDirection.LEFT.moveActionFor(riding = false))
        assertEquals(21, BotMoveDirection.UP.moveActionFor(riding = false))
        assertEquals(22, BotMoveDirection.RIGHT.moveActionFor(riding = false))
        assertEquals(23, BotMoveDirection.DOWN.moveActionFor(riding = false))

        assertEquals(12, BotMoveDirection.LEFT.idleActionFor(riding = false))
        assertEquals(13, BotMoveDirection.UP.idleActionFor(riding = false))
        assertEquals(14, BotMoveDirection.RIGHT.idleActionFor(riding = false))
        assertEquals(15, BotMoveDirection.DOWN.idleActionFor(riding = false))

        // 历史字段必须与步行态一致（既有测试依赖）
        assertEquals(BotMoveDirection.LEFT.moveAction, BotMoveDirection.LEFT.moveActionFor(false))
        assertEquals(BotMoveDirection.DOWN.idleAction, BotMoveDirection.DOWN.idleActionFor(false))
    }

    @Test
    fun `骑乘态动作编码为 4+dir 与 8+dir`() {
        assertEquals(4, BotMoveDirection.LEFT.moveActionFor(riding = true))
        assertEquals(5, BotMoveDirection.UP.moveActionFor(riding = true))
        assertEquals(6, BotMoveDirection.RIGHT.moveActionFor(riding = true))
        assertEquals(7, BotMoveDirection.DOWN.moveActionFor(riding = true))

        assertEquals(8, BotMoveDirection.LEFT.idleActionFor(riding = true))
        assertEquals(9, BotMoveDirection.UP.idleActionFor(riding = true))
        assertEquals(10, BotMoveDirection.RIGHT.idleActionFor(riding = true))
        assertEquals(11, BotMoveDirection.DOWN.idleActionFor(riding = true))

        // 客户端 sub_4618B1 闸门判据：4..11 为骑乘段，12..15 / 20..23 为步行段
        for (a in 4..11) assertTrue(BotMoveDirection.isRideAction(a), "action=$a 应判为骑乘段")
        for (a in 12..15) assertFalse(BotMoveDirection.isRideAction(a), "action=$a 不应判为骑乘段")
        for (a in 20..23) assertFalse(BotMoveDirection.isRideAction(a), "action=$a 不应判为骑乘段")
        assertTrue(BotMoveDirection.isWalkAction(20))
        assertTrue(BotMoveDirection.isWalkAction(15))
        assertFalse(BotMoveDirection.isWalkAction(4))
    }

    // ------------------------------------------------------------------
    // 道具表对齐（防 ItemAttr 下标整体偏移）
    // ------------------------------------------------------------------

    @Test
    fun `载具道具下标 25 到 37 全部被识别为 VEHICLE`() {
        for (itemType in 25..37) {
            assertTrue(
                BattleAttrCatalog.isVehicleItem(itemType),
                "itemType=$itemType 应为载具（action==2），实际 category=" +
                    BattleAttrCatalog.itemCategory(itemType),
            )
        }
        // 抽样确认非载具道具不会被误判
        val nonVehicle = BattleAttrCatalog.itemSpecs.first { it.category == BattleItemCategory.BOMB }
        assertFalse(BattleAttrCatalog.isVehicleItem(nonVehicle.itemType))
    }

    // ------------------------------------------------------------------
    // 骑乘态生命周期
    // ------------------------------------------------------------------

    @Test
    fun `Bot 吃到载具道具后经历 450ms 上马硬直，解锁后移动包动作切到 4 到 11`() {
        val sim = newSim()
        val sink = ActionRecorder()

        // 步行态：向右走一帧 → action 22
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.stepSingleActorIntent(0, 33L, sink)
        assertEquals(22, sink.actions[0].last(), "步行态移动必须是 20+dir")
        assertFalse(sim.isRiding(0))

        // 在角色脚下放一件载具（坦克 itemType=36）
        val slot = sim.slot(0)!!
        val targetRow = slot.gridRow
        val targetCol = slot.gridCol
        sim.board.addGroundItem(itemSeq = 900, row = targetRow, col = targetCol, itemType = 36, nowMs = sim.nowMs)
        sim.stepSingleActorIntent(0, 33L, sink)

        assertTrue(sim.isRiding(0), "吃到载具后必须进入骑乘态")
        assertEquals(36, sim.vehicleItemType(0))
        assertTrue(sim.isRideAnimLocked(0), "上马后必须进入 450ms 上马动画硬直 (m_nShipRideCount=15)")
        assertEquals(targetCol * 40, slot.posX, "上马瞬间应与客户端 sub_460990 对齐到格点像素 X")
        assertEquals(targetRow * 40 + 39, slot.posY, "上马瞬间应与客户端 sub_460990 对齐到格点像素 Y")
        assertFalse(sim.observationView(0).selfCanPlaceBombNow, "上马动画硬直期间不得放泡")

        // 450ms 硬直期间：不移动、不放泡、不发 UDP Move
        sink.actions[0].clear()
        val lockedX = slot.posX
        val lockedY = slot.posY
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = true)
        repeat(10) {
            sim.syncClock(sim.nowMs + 30L)
            sim.stepSingleActorIntent(0, 30L, sink)
        }
        assertTrue(sim.isRideAnimLocked(0))
        assertEquals(lockedX, slot.posX, "上马动画期间不得移动")
        assertEquals(lockedY, slot.posY, "上马动画期间不得移动")
        assertEquals(0, sim.activeBombCount, "上马动画期间不得放泡")
        assertTrue(sink.actions[0].isEmpty(), "上马动画期间不得发送会被客户端丢弃的 UDP Move")

        // 满 450ms 后解锁：后续移动 / 待机都必须落在骑乘段 4..11
        sim.syncClock(sim.nowMs + 200L)
        assertFalse(sim.isRideAnimLocked(0))
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        repeat(3) { sim.stepSingleActorIntent(0, 33L, sink) }
        sim.setIntent(0, BotMoveDirection.NONE, placeBomb = false)
        sim.stepSingleActorIntent(0, 33L, sink)

        assertTrue(sink.actions[0].isNotEmpty())
        sink.actions[0].forEach { action ->
            assertTrue(
                BotMoveDirection.isRideAction(action),
                "骑乘态发出的 action=$action 必须落在 4..11，否则会被 sub_4618B1 整包丢弃",
            )
        }
        assertEquals(6, sink.actions[0].first(), "骑乘态向右移动应为 4+2=6")
        assertEquals(10, sink.actions[0].last(), "骑乘态向右待机应为 8+2=10")
    }

    @Test
    fun `非载具道具不进入骑乘态`() {
        val sim = newSim()
        val bombItem = BattleAttrCatalog.itemSpecs.first { it.category == BattleItemCategory.BOMB }
        sim.applyItemToSlot(0, bombItem.itemType)
        assertFalse(sim.isRiding(0))
        assertEquals(-1, sim.vehicleItemType(0))
    }

    @Test
    fun `连续吃两件载具保持骑乘并更新载具类型`() {
        val sim = newSim()
        sim.applyItemToSlot(0, 25) // 飞艇
        assertTrue(sim.isRiding(0))
        assertEquals(25, sim.vehicleItemType(0))

        sim.applyItemToSlot(0, 37) // 幼虫
        assertTrue(sim.isRiding(0), "换载具不应退出骑乘态")
        assertEquals(37, sim.vehicleItemType(0))
    }

    @Test
    fun `阵亡与复活都会清掉骑乘态`() {
        // 关掉自动胜负判定：单槽阵亡会立刻触发平局结算，reviveActor 只在 RUNNING 期可用
        val sim = newSim(enableAutoOutcome = false)
        sim.applyItemToSlot(0, 36)
        assertTrue(sim.isRiding(0))

        assertTrue(sim.killActor(0))
        assertFalse(sim.isRiding(0), "阵亡时客户端会清 m_goShip，服务端必须同步退出骑乘态")
        assertEquals(-1, sim.vehicleItemType(0))

        assertTrue(sim.reviveActor(0))
        assertFalse(sim.isRiding(0), "重生时客户端重建 bomber，骑乘态必须为 false")
    }

    @Test
    fun `开局重置清掉骑乘态并回到步行待机动作`() {
        val sim = newSim()
        sim.applyItemToSlot(0, 36)
        assertTrue(sim.isRiding(0))

        val (p0x, p0y) = px(3, 1)
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        assertFalse(sim.isRiding(0))
        assertEquals(-1, sim.vehicleItemType(0))
        assertEquals(BotMoveDirection.DOWN.idleAction, sim.slot(0)!!.action, "开局必须是步行待机 15")
    }

    // ------------------------------------------------------------------
    // 真人路径与观测视图
    // ------------------------------------------------------------------

    @Test
    fun `真人拾取路径经 BattleSimulation 同样置骑乘态`() {
        val sim = newSim()
        assertFalse(sim.isRiding(0))

        sim.applyItemToSlot(0, 36)
        assertTrue(sim.isRiding(0), "C→S op 110 路径也必须同步骑乘态")
        assertEquals(36, sim.vehicleItemType(0))

        sim.setRiding(0, riding = false)
        assertFalse(sim.isRiding(0))
        assertEquals(-1, sim.vehicleItemType(0))
    }

    @Test
    fun `观测视图暴露骑乘态`() {
        val sim = newSim()
        val view = sim.observationView(0)
        assertFalse(view.selfIsRiding)
        assertEquals(-1, view.selfVehicleItemType)

        sim.applyItemToSlot(0, 33) // 小鸡
        val view2 = sim.observationView(0)
        assertTrue(view2.selfIsRiding)
        assertTrue(view2.slotIsRiding(0))
        assertEquals(33, view2.selfVehicleItemType)
        assertEquals(33, view2.slotVehicleItemType(0))
    }

    // ------------------------------------------------------------------
    // 载具速度、穿箱与受击下马 (CA.exe CShipAttr / sub_460A4A / op 146 state=1)
    // ------------------------------------------------------------------

    @Test
    fun `载具覆盖移速并在下马后恢复角色原有移速`() {
        val sim = newSim()
        val view = sim.observationView(0)
        val baseSpeed = view.selfSpeedPxPerSec

        // 飞艇 (itemType=25) -> Ship/Airship speedLevel=10 -> 333 px/s
        sim.applyItemToSlot(0, 25)
        assertEquals(BattleAttrCatalog.speedLevelToPxPerSec(10), view.selfSpeedPxPerSec)

        // 慢速乌龟 (itemType=27) -> Ship/Turtle0 speedLevel=2 -> 67 px/s
        sim.applyItemToSlot(0, 27)
        assertEquals(BattleAttrCatalog.speedLevelToPxPerSec(2), view.selfSpeedPxPerSec)

        // 下马后恢复角色原本积累的移速
        assertTrue(sim.dismountActor(0))
        assertFalse(sim.isRiding(0))
        assertEquals(baseSpeed, view.selfSpeedPxPerSec)
    }

    @Test
    fun `飞艇类载具可飞越箱子且不拾取地面道具，普通墙体仍阻挡`() {
        val grid = openGrid().also { g ->
            g[3 * 7 + 2] = InitialCellTile(TileKind.BOX, durability = 1)
            g[3 * 7 + 4] = InitialCellTile(TileKind.WALL)
        }
        val sim = BattleSimulation(width = 7, height = 7)
        val (p0x, p0y) = px(3, 1)
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        // 在箱子后面 (3,3) 放一件药水道具
        sim.board.addGroundItem(itemSeq = 901, row = 3, col = 3, itemType = 1, nowMs = sim.nowMs)

        // 步行无法越过 (3,2) 的箱子
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        repeat(10) { sim.stepSingleActorIntent(0, 33L) }
        assertEquals(1, sim.slot(0)!!.gridCol, "步行应被箱子挡在 (3,1)")

        // 骑上飞艇 (itemType=25: m_fAbPassBox=1, m_fAbNotEatItem=1)
        sim.applyItemToSlot(0, 25)
        repeat(20) { sim.stepSingleActorIntent(0, 33L) }
        assertEquals(3, sim.slot(0)!!.gridCol, "飞艇应能飞越箱子并被墙体挡在 (3,3)")
        assertEquals(901, sim.board.itemSeqAt(3, 3), "飞艇 m_fAbNotEatItem=1 不应吃掉地面道具")
    }

    @Test
    fun `骑乘踩火先触发下马与无敌保护，无敌结束后再踩火才进气泡`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(flameWindowMs = 3_000L, dismountInvulnMs = 1_500L, enableAutoOutcome = false),
        )
        val (p0x, p0y) = px(3, 1)
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        val slot = sim.slot(0)!!
        sim.applyItemToSlot(0, 36) // Tank

        val events = mutableListOf<String>()
        val sink = object : BattleEventSink {
            override fun onActorDismounted(slotId: Int, posX: Int, posY: Int) {
                events += "dismount:$slotId:$posX:$posY"
            }

            override fun onActorTrapped(slotId: Int, posX: Int, posY: Int, attackerSlotId: Int) {
                events += "trap:$slotId:$posX:$posY"
            }
        }

        // 在脚下产生持续 3000ms 的火焰
        sim.board.explodeAt(centerRow = slot.gridRow, centerCol = slot.gridCol, power = 1, nowMs = sim.nowMs, ownerSlotId = 0)
        sim.stepTrappedAndFlamePhase(sink)

        assertFalse(sim.isRiding(0), "首次踩火必须先脱骑")
        assertFalse(slot.isTrapped, "骑乘首次踩火不得直接进气泡")
        assertTrue(sim.isRideAnimLocked(0), "脱骑后必须进入 1500ms 下马动画硬直 (m_nShipRideCount=-50)")
        assertEquals(listOf("dismount:0:$p0x:$p0y"), events)

        // 1000ms 时仍在 1500ms 下马硬直与无敌期内：不得移动、不得放泡、不得发 UDP Move、不得再次被火困住
        val moveActions = mutableListOf<Int>()
        val moveSink = object : BattleEventSink {
            override fun onActorMoved(slotId: Int, posX: Int, posY: Int, action: Int) {
                moveActions += action
            }
        }
        sim.syncClock(1_000L)
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = true)
        sim.stepSingleActorIntent(0, 33L, moveSink)
        assertEquals(p0x, slot.posX, "下马动画 1500ms 内不得移动")
        assertEquals(0, sim.activeBombCount, "下马动画 1500ms 内不得放泡")
        assertTrue(moveActions.isEmpty(), "下马动画 1500ms 内不得发 UDP Move")

        sim.board.explodeAt(centerRow = slot.gridRow, centerCol = slot.gridCol, power = 1, nowMs = sim.nowMs, ownerSlotId = 0)
        sim.stepTrappedAndFlamePhase(sink)
        assertFalse(slot.isTrapped, "脱骑无敌期内不得再次被火困住")

        // 超过 1500ms 硬直与无敌期后：恢复步行段移动，且再踩火正常进气泡
        sim.syncClock(1_600L)
        assertFalse(sim.isRideAnimLocked(0))
        sim.setIntent(0, BotMoveDirection.RIGHT, placeBomb = false)
        sim.stepSingleActorIntent(0, 33L, moveSink)
        assertTrue(BotMoveDirection.isWalkAction(moveActions.last()))
        assertTrue(slot.posX > p0x, "硬直结束后应恢复移动")

        sim.board.explodeAt(centerRow = slot.gridRow, centerCol = slot.gridCol, power = 1, nowMs = sim.nowMs, ownerSlotId = 0)
        sim.stepTrappedAndFlamePhase(sink)
        assertTrue(slot.isTrapped, "脱骑无敌结束后踩火应进气泡")
        assertTrue(events.any { it.startsWith("trap:0:") })
    }

    @Test
    fun `已骑乘 Bot 踩到第二个载具道具不换乘也不重触发上马硬直`() {
        val sim = newSim()
        val slot = sim.slot(0)!!
        sim.applyItemToSlot(0, 25) // 飞艇 (cannotEatItem=true)，改用非飞艇载具测试地面拾取
        sim.setRiding(0, riding = true, vehicleItemType = 36) // 坦克 (cannotEatItem=false)
        sim.board.addGroundItem(itemSeq = 905, row = slot.gridRow, col = slot.gridCol, itemType = 33, nowMs = sim.nowMs)

        sim.setIntent(0, BotMoveDirection.NONE, placeBomb = false)
        sim.stepSingleActorIntent(0, 33L)

        assertEquals(36, sim.vehicleItemType(0), "已骑乘时不得被第二个地面载具替换（对齐 sub_460990）")
        assertEquals(905, sim.board.itemSeqAt(slot.gridRow, slot.gridCol), "地面载具应保留在原地")
        assertFalse(sim.isRideAnimLocked(0), "未发生新上马时不应触发上马硬直")
    }

    @Test
    fun `上马动画期间踩火仍可立即被炸下马并切换为 1500ms 下马硬直`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(flameWindowMs = 3_000L, mountLockMs = 450L, dismountLockMs = 1_500L, dismountInvulnMs = 1_500L, enableAutoOutcome = false),
        )
        val (p0x, p0y) = px(3, 1)
        sim.reset(
            initialTiles = openGrid(),
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = p0x, spawnPosY = p0y)),
        )
        val slot = sim.slot(0)!!
        sim.board.addGroundItem(itemSeq = 906, row = slot.gridRow, col = slot.gridCol, itemType = 36, nowMs = sim.nowMs)
        sim.stepSingleActorIntent(0, 33L)
        assertTrue(sim.isRiding(0))
        assertTrue(sim.isRideAnimLocked(0))
        assertEquals(0L, sim.observationView(0).selfInvulnRemainingMs, "上马动画期没有无敌保护")

        // 200ms 时还在 450ms 上马硬直内，脚下起火 -> 必须立刻下马并转为 1500ms 下马硬直
        sim.syncClock(200L)
        sim.board.explodeAt(centerRow = slot.gridRow, centerCol = slot.gridCol, power = 1, nowMs = sim.nowMs, ownerSlotId = 0)
        sim.stepTrappedAndFlamePhase()
        assertFalse(sim.isRiding(0))
        assertFalse(slot.isTrapped)
        assertEquals(1_500L, sim.observationView(0).selfRideAnimLockRemainingMs)
        assertEquals(1_500L, sim.observationView(0).selfInvulnRemainingMs)
    }

    @Test
    fun `在线 Bot 骑乘、受击下马广播 op146 state=1 与真人 op112 action=0x10 下马同步`() {
        OpcodeManager.init()
        PlayerService.repository = InMemoryPlayerRepository()
        Room.leave()
        // 本用例只关心自己手动加入的 Bot：关掉「建房自动补位机器人」，否则槽位与 UDP 计数都会被干扰。
        ServerConfig.overrideRoom(RoomConfig(autoBotCount = 0))
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val human = PlayerService.registerProfile(
                PlayerProfile(userId = 98215, username = "ride_host", charName = "RideHost", bomber = 0, level = 5)
            )
            cs.playerId = human.userId

            val req = Unpooled.buffer().also {
                SendPacketBase(it).apply {
                    EncodeCipherStr("Ride Sync Room")
                    EncodeCipherStr("")
                    Encode1(1)
                    Encode1(1)
                    Encode1(0)
                    Encode1(SESSION_TYPE_NORMAL)
                    Encode4(0)
                }
            }
            with(CreateSessionReq) { req.handle(cs) }
            val room = Room.current!!
            room.battleConfig.sim = room.battleConfig.sim.copy(gameOverDelayMs = 0L)

            var botIntent = BotBattleIntent(move = BotMoveDirection.RIGHT, placeBomb = false)
            BotBrainRegistry.register("test_ride_online") {
                object : BotBrain {
                    override val id = "test_ride_online"
                    override fun decideBattle(obs: BattleObservationView): BotBattleIntent = botIntent
                }
            }
            val botSlot = room.addServerBot(color = 3, brainId = "test_ride_online")!!
            while (ch.readOutbound<PKT>() != null) {}

            val mapTpl = MapCatalog.byName.getValue("Village10")
            val mapId = MapCatalog.refByName("Village10")!!.mapId
            val openPair = (0 until mapTpl.height).asSequence().flatMap { r ->
                (0 until mapTpl.width - 1).asSequence().map { c -> r to c }
            }.first { (r, c) ->
                mapTpl.initialTileAt(r, c).walkable && mapTpl.initialTileAt(r, c + 1).walkable
            }
            val startPx = (openPair.second * 40) to (openPair.first * 40 + 39)
            val battle = room.startGame(loadedMapId = mapId, spawnPixels = mapOf(botSlot to startPx))
            battle.stopSimulation()

            // 在 Bot 右侧一格放置坦克载具 (itemType = 36)
            battle.sim.board.addGroundItem(
                itemSeq = 701,
                row = openPair.first,
                col = openPair.second + 1,
                itemType = 36,
                nowMs = 1_000L,
            )

            val sentActions = mutableListOf<Int>()
            val runner = BotBattleRunner(
                battle = battle,
                mapId = mapId,
                spawnPixels = mapOf(botSlot to startPx),
                sendProbe = {},
                sendMove = { _, _, _, _, action, _ -> sentActions += action },
            )
            battle.botRunner = runner
            val t0 = 2_000L
            runner.init(t0)
            battle.onIntroFinished()

            // 1) 步行阶段发 22 (RIGHT)
            var curNowMs = t0 + 30L
            runner.tick(nowMs = curNowMs, dtMs = 30L)
            assertEquals(22, sentActions.last())

            // 2) 走过 (openPair.first, openPair.second + 1) 捡起坦克 -> op 143 下发，进入 450ms 上马硬直
            var mountedAtMs = -1L
            while (curNowMs <= t0 + 1_000L) {
                curNowMs += 30L
                runner.tick(nowMs = curNowMs, dtMs = 30L)
                if (battle.sim.isRiding(botSlot)) {
                    mountedAtMs = curNowMs
                    break
                }
            }
            assertTrue(mountedAtMs > 0L, "在线 Bot 踩到坦克后必须置为骑乘态")
            assertTrue(battle.sim.isRideAnimLocked(botSlot), "刚上马时必须进入 450ms 上马动画硬直")

            // 450ms 上马硬直期间不得发 UDP Move
            val sentCountAtMount = sentActions.size
            while (curNowMs < mountedAtMs + 420L) {
                curNowMs += 30L
                runner.tick(nowMs = curNowMs, dtMs = 30L)
            }
            assertEquals(sentCountAtMount, sentActions.size, "上马硬直期间不得发送 UDP Move")

            // 超过 450ms 后恢复移动 -> action 6 (4+2)
            curNowMs = mountedAtMs + 480L
            runner.tick(nowMs = curNowMs, dtMs = 30L)
            assertFalse(battle.sim.isRideAnimLocked(botSlot))
            assertEquals(6, sentActions.last(), "骑乘向右移动 UDP action 必须为 4+2=6")

            // 停步待机 -> action 10 (8+2)
            botIntent = BotBattleIntent(move = BotMoveDirection.NONE, placeBomb = false)
            curNowMs += 30L
            runner.tick(nowMs = curNowMs, dtMs = 30L)
            assertEquals(10, sentActions.last(), "骑乘向右待机 UDP action 必须为 8+2=10")

            while (ch.readOutbound<PKT>() != null) {}

            // 3) Bot 踩火 -> 广播 op 146 state=1 (下马) 而非 state=2 (气泡)，并锁定 1500ms 下马动画
            val botState = battle.slotState(botSlot)!!
            val dismountAtMs = curNowMs + 30L
            battle.sim.explodeAt(centerRow = botState.gridX, centerCol = botState.gridY, power = 1, nowMs = curNowMs)
            runner.tick(nowMs = dismountAtMs, dtMs = 30L)
            assertFalse(battle.sim.isRiding(botSlot))
            assertFalse(botState.isTrapped)
            assertTrue(battle.sim.isRideAnimLocked(botSlot), "下马后必须进入 1500ms 下马硬直")

            // 1500ms 下马动画期间不发 UDP Move，客户端不会出现原地播动画但 Bot 已跑走的不同步
            val sentCountAtDismount = sentActions.size
            runner.tick(nowMs = dismountAtMs + 600L, dtMs = 30L)
            assertEquals(sentCountAtDismount, sentActions.size, "下马硬直 1500ms 内不得发送 UDP Move")

            // 满 1500ms 后解锁，恢复步行待机动作 14 (12+2)
            runner.tick(nowMs = dismountAtMs + 1_530L, dtMs = 30L)
            assertFalse(battle.sim.isRideAnimLocked(botSlot))
            assertEquals(14, sentActions.last(), "脱骑硬直结束后待机动作应回到 14")

            val outPkts = mutableListOf<Pair<Int, ByteBuf>>()
            while (true) {
                val pkt = ch.readOutbound<PKT>() ?: break
                val op = OpcodeManager.getSendOp(pkt::class.java)
                val buf = Unpooled.buffer()
                pkt.encode(SendPacketBase(buf))
                outPkts += op to buf
            }
            val op146 = outPkts.firstOrNull { it.first == 146 }?.second
            assertTrue(op146 != null, "Bot 骑乘受击必须广播 S→C op 146")
            val headerByte = op146!!.Decode1
            assertEquals(BOMBER_STATE_DISMOUNT, headerByte ushr 4, "op 146 state 必须为 1 (下马)")
            assertEquals(botSlot, headerByte and 0x0F)
            assertTrue(outPkts.none { it.first == 146 && (it.second.getUnsignedByte(0).toInt() ushr 4) == BOMBER_STATE_TRAPPED })

            // 4) 真人骑乘后上报 C→S op 112 action=0x10 -> 同步下马并广播 op 146 state=1
            battle.sim.applyItemToSlot(0, 36)
            assertTrue(battle.sim.isRiding(0))
            val actionReq = Unpooled.buffer().also {
                SendPacketBase(it).apply {
                    Encode1(0x10 or 0)
                    Encode2(80)
                    Encode2(119)
                }
            }
            with(BomberActionReq) { actionReq.handle(cs) }
            assertFalse(battle.sim.isRiding(0), "收到 op 112 action=0x10 后真人槽应退出骑乘态")
        } finally {
            Room.leave()
            PlayerService.repository = InMemoryPlayerRepository()
            ServerConfig.resetToDefaults()
            if (ch.isOpen) ch.finishAndReleaseAll()
        }
    }
}
