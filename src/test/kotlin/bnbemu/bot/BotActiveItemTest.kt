package bnbemu.bot

import bnbemu.data.ActiveItemKind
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
import bnbemu.packet.battle.BOMBER_STATE_FREE
import bnbemu.packet.battle.BOMBER_STATE_SHIELD
import bnbemu.packet.battle.BOMBER_STATE_SHIELD_END
import bnbemu.packet.battle.BOMBER_STATE_SPRING
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.repository.InMemoryPlayerRepository
import bnbemu.server.Room
import bnbemu.server.bot.BasicBotBrain
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotBattleRunner
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMetricsSink
import bnbemu.server.sim.SimSlotSpec
import bnbemu.service.PlayerService
import bnbemu.utils.RoomConfig
import bnbemu.utils.ServerConfig
import bnbemu.utils.headless.HeadlessMatchRunner
import bnbemu.utils.headless.HeadlessMatchSpec
import bnbemu.utils.headless.HeadlessSlotConfig
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 服务端 Bot 四大主动道具（飞镖 Dart、针 Needle、弹簧鞋 Spring、盾牌 Shield）完整回归测试：
 * 覆盖属性表解析、单口袋覆盖规则、纯仿真物理状态机、AI 战术决策、Camp 铁丝网实战突破与在线协议字节级验证。
 */
class BotActiveItemTest {

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    private val dartItemType: Int get() = BattleAttrCatalog.findItemType("Item/ItemDart")
    private val needleItemType: Int get() = BattleAttrCatalog.findItemType("Item/ItemNiddle")
    private val springItemType: Int get() = BattleAttrCatalog.findItemType("Spring")
    private val shieldItemType: Int get() = BattleAttrCatalog.findItemType("Item/ItemShield")

    // ========================================================================
    // 1. ItemAttr 目录与单口袋覆盖规则
    // ========================================================================

    @Test
    fun `ItemAttr classifies Dart, Needle, Spring and Shield with exact pocket counts and shield durations`() {
        val dart = BattleAttrCatalog.itemSpec(dartItemType)!!
        assertEquals(BattleItemCategory.DART, dart.category)
        assertEquals(ActiveItemKind.DART, dart.activeKind)
        assertEquals(3, dart.pocketCount)

        val needle = BattleAttrCatalog.itemSpec(needleItemType)!!
        assertEquals(BattleItemCategory.NEEDLE, needle.category)
        assertEquals(ActiveItemKind.NEEDLE, needle.activeKind)
        assertEquals(1, needle.pocketCount)

        val cpNeedle = BattleAttrCatalog.itemSpec(BattleAttrCatalog.findItemType("Item/ItemCpNiddle"))!!
        assertEquals(ActiveItemKind.OTHER, cpNeedle.activeKind, "情侣针 (action=45) 不得误判为自救针")

        val spring = BattleAttrCatalog.itemSpec(springItemType)!!
        assertEquals(BattleItemCategory.SPRING, spring.category)
        assertEquals(ActiveItemKind.SPRING, spring.activeKind)
        assertEquals(3, spring.pocketCount)

        val shield = BattleAttrCatalog.itemSpec(shieldItemType)!!
        assertEquals(BattleItemCategory.SHIELD, shield.category)
        assertEquals(ActiveItemKind.SHIELD, shield.activeKind)
        assertEquals(2, shield.pocketCount)
        assertEquals(2_000L to 1_000L, BattleAttrCatalog.shieldDurationsMs(shieldItemType))
    }

    @Test
    fun `single active item pocket overwrites previous item on pickup matching CA 0x46133A`() {
        val sim = BattleSimulation(width = 7, height = 7)
        sim.reset(
            initialTiles = Array(49) { InitialCellTile.EMPTY },
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 3).first, spawnPosY = px(3, 3).second)),
        )
        val stats = sim.slots[0].stats

        sim.applyItemToSlot(0, springItemType)
        assertEquals(ActiveItemKind.SPRING, stats.activeItemKind)
        assertEquals(3, stats.activeItemCount)

        sim.applyItemToSlot(0, dartItemType)
        assertEquals(ActiveItemKind.DART, stats.activeItemKind)
        assertEquals(3, stats.activeItemCount)
        assertEquals(0, stats.springCount)

        sim.applyItemToSlot(0, shieldItemType)
        assertEquals(ActiveItemKind.SHIELD, stats.activeItemKind)
        assertEquals(2, stats.activeItemCount)
        assertTrue(stats.hasShield)

        sim.applyItemToSlot(0, needleItemType)
        assertEquals(ActiveItemKind.NEEDLE, stats.activeItemKind)
        assertEquals(1, stats.activeItemCount)
        assertEquals(1, stats.needleCount)
        assertFalse(stats.hasShield)
    }

    // ========================================================================
    // 2. 针（Needle）：受困火焰等待与脱困自救
    // ========================================================================

    @Test
    fun `Basic and Tactical hold needle until flame clears then self-rescue from bubble`() {
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(
                width = 7,
                height = 7,
                config = SimConfig(flameWindowMs = 300L, trappedTimeoutMs = 7_000L),
            )
            sim.reset(
                initialTiles = Array(49) { InitialCellTile.EMPTY },
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 3).first, spawnPosY = px(3, 3).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(6, 6).first, spawnPosY = px(6, 6).second),
                ),
            )
            sim.applyItemToSlot(0, needleItemType)
            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()

            // 在脚下起火并困住 slot 0（火焰持续 300ms）
            sim.board.explodeAt(centerRow = 3, centerCol = 3, power = 1, nowMs = sim.nowMs, ownerSlotId = 1)
            sim.step(30L, metrics)
            assertTrue(sim.slots[0].isTrapped, "$name 应先被水柱困住")

            // 火焰燃烧期间（前 5 帧 = 150ms），敌人远离时应先等火熄灭再扎针，避免二次进泡
            repeat(5) {
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertEquals(0, metrics.needlesUsed[0], "$name 脚下仍有火且无近敌时不应提前白交针")
            assertTrue(sim.slots[0].isTrapped)

            // 继续推进至火焰熄灭后：立刻扎针脱困且恢复自由
            repeat(15) {
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertEquals(1, metrics.needlesUsed[0], "$name 火焰熄灭后必须立即使用自救针")
            assertFalse(sim.slots[0].isTrapped, "$name 扎针后必须成功脱困")
            assertTrue(sim.slots[0].isAlive, "$name 脱困后必须存活")
            assertEquals(0, sim.slots[0].stats.activeItemCount, "$name 扎针后口袋次数应扣减为 0")
        }
    }

    // ========================================================================
    // 3. 盾牌（Shield）：绝境开盾挡水柱、受击缩盾与优先于骑乘下马
    // ========================================================================

    @Test
    fun `shield blocks flame with higher priority than mount dismount and shrinks duration once on hit`() {
        val sim = BattleSimulation(
            width = 7,
            height = 7,
            config = SimConfig(flameWindowMs = 600L, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = Array(49) { InitialCellTile.EMPTY },
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(3, 3).first, spawnPosY = px(3, 3).second)),
        )
        sim.applyItemToSlot(0, 36) // 骑上坦克
        sim.applyItemToSlot(0, shieldItemType) // 口袋 2 个盾

        var activatedCount = 0
        var brokenCount = 0
        val sink = object : BattleEventSink {
            override fun onActorShieldActivated(slotId: Int, durationMs: Long) {
                activatedCount++
            }
            override fun onActorShieldBroken(slotId: Int, remainingMs: Long) {
                brokenCount++
            }
        }

        // 开盾 -> 消耗 1 次，开启 2000ms 无敌
        assertTrue(sim.tryUseShield(0, sink))
        assertEquals(1, activatedCount)
        assertEquals(1, sim.slots[0].stats.activeItemCount)
        assertEquals(2_000L, sim.observationView(0).selfShieldRemainingMs)

        // 100ms 后脚下起火 -> 护盾挡火不掉载具不进泡，剩余时长缩减至 1000ms 且只广播一次破盾闪烁
        sim.syncClock(100L)
        sim.board.explodeAt(centerRow = 3, centerCol = 3, power = 1, nowMs = sim.nowMs, ownerSlotId = 0)
        sim.stepTrappedAndFlamePhase(sink)
        assertTrue(sim.isRiding(0), "护盾挡火时不得先触发骑乘下马")
        assertFalse(sim.slots[0].isTrapped)
        assertEquals(1, brokenCount)
        assertEquals(1_000L, sim.observationView(0).selfShieldRemainingMs, "首次挡火应把护盾收缩至 1000ms 闪烁窗")

        // 同一波火焰后续 tick 不重复触发 broken 回调
        sim.syncClock(200L)
        sim.stepTrappedAndFlamePhase(sink)
        assertEquals(1, brokenCount, "同一护盾不得重复触发破盾回调")
        assertFalse(sim.slots[0].isTrapped)
    }

    @Test
    fun `Basic and Tactical activate shield to survive inescapable lethal bomb trap`() {
        // 1x1 死角：周围全是墙，脚下 240ms 后爆炸且无法移动 -> 唯一活路是开盾抗爆
        val grid = Array(5 * 5) { InitialCellTile(TileKind.WALL) }.apply {
            this[2 * 5 + 2] = InitialCellTile.EMPTY
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(
                width = 5,
                height = 5,
                config = SimConfig(flameWindowMs = 570L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 2).first, spawnPosY = px(2, 2).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(0, 0).first, spawnPosY = px(0, 0).second),
                ),
            )
            sim.applyItemToSlot(0, shieldItemType)
            sim.registerBomb(bombId = 10, ownerSlotId = 1, row = 2, col = 2, power = 2, fuseMs = 240L)

            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            repeat(35) { // 1050ms，覆盖引爆 + 570ms 火焰窗
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertEquals(1, metrics.shieldsUsed[0], "$name 绝境无解时必须开启护盾")
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "$name 开盾抗过水柱后必须存活且未进泡")
        }
    }

    // ========================================================================
    // 4. 飞镖（Dart）：穿透铁丝网狙爆敌人 + 友军安全护栏
    // ========================================================================

    @Test
    fun `Basic and Tactical shoot dart across barbed wire to detonate bomb on enemy while respecting ally safety`() {
        // 场景 A：Bot 在 (2,1)，铁丝网在 (2,3)，水泡在 (2,5)（剩余 2500ms 威力 2），敌人在 (2,6)
        // 飞镖穿过铁丝网击中 (2,5) 水泡（rangePx=160px -> delayMs=192ms），提前引爆瞬间困住敌人！
        val grid = Array(5 * 8) { InitialCellTile.EMPTY }.apply {
            for (r in 0 until 5) this[r * 8 + 3] = InitialCellTile(TileKind.BARBED_WIRE)
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(width = 8, height = 5, config = SimConfig(enableAutoOutcome = false))
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = true, spawnPosX = px(2, 6).first, spawnPosY = px(2, 6).second),
                ),
            )
            sim.applyItemToSlot(0, dartItemType)
            sim.registerBomb(bombId = 1001, ownerSlotId = 0, row = 2, col = 5, power = 2, fuseMs = 2_500L)

            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            repeat(15) { // 450ms << 2500ms 原引信
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertTrue(metrics.dartsThrown[0] >= 1, "$name 应隔着铁丝网发射飞镖狙爆水泡")
            assertEquals(0, sim.activeBombCount, "$name 飞镖命中后目标水泡应提前引爆")
            assertTrue(sim.slots[1].isTrapped, "$name 提前引爆的水柱必须成功困住敌人")

            // 场景 B：若队友站在水泡覆盖范围内，严禁开镖坑队友
            val simAlly = BattleSimulation(width = 8, height = 5, config = SimConfig(enableAutoOutcome = false))
            simAlly.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(2, 6).first, spawnPosY = px(2, 6).second),
                    SimSlotSpec(slotId = 2, teamId = 0, isSimulated = false, spawnPosX = px(1, 5).first, spawnPosY = px(1, 5).second),
                ),
            )
            simAlly.applyItemToSlot(0, dartItemType)
            simAlly.registerBomb(bombId = 1002, ownerSlotId = 0, row = 2, col = 5, power = 2, fuseMs = 2_500L)
            val brainB = factory().also { it.reset() }
            val intent = brainB.decideBattle(simAlly.observationView(0))
            assertFalse(intent.useActiveItem, "$name 队友位于水柱范围内时不得射飞镖坑队友")
        }
    }

    // ========================================================================
    // 5. 弹簧鞋（Spring）：物理规则、绝境跳逃 & Camp 真实地图铁丝网跨越
    // ========================================================================

    @Test
    fun `spring jump validates 1 to 3 obstacle counts, charges, airborne flame immunity and landing snap`() {
        // row 2: . [self(2,1)] X B . # # # .
        val grid = Array(5 * 9) { InitialCellTile.EMPTY }.apply {
            this[2 * 9 + 2] = InitialCellTile(TileKind.BARBED_WIRE)
            this[2 * 9 + 3] = InitialCellTile(TileKind.BOX, 1)
            this[2 * 9 + 5] = InitialCellTile(TileKind.WALL)
            this[2 * 9 + 6] = InitialCellTile(TileKind.WALL)
            this[2 * 9 + 7] = InitialCellTile(TileKind.WALL)
            this[2 * 9 + 8] = InitialCellTile(TileKind.WALL)
        }
        val sim = BattleSimulation(width = 9, height = 5, config = SimConfig(flameWindowMs = 600L, enableAutoOutcome = false))
        sim.reset(
            initialTiles = grid,
            slotSpecs = listOf(SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second)),
        )
        sim.applyItemToSlot(0, springItemType) // 3 charges

        // 向右跨越 (2,2)铁丝网 + (2,3)箱子 = 2 格，落到 (2,4)，消耗 2 次剩 1 次
        assertEquals(2, sim.computeSpringJumpCount(2, 1, BotMoveDirection.RIGHT, 3))
        assertEquals(0, sim.computeSpringJumpCount(2, 1, BotMoveDirection.RIGHT, 1), "剩余 1 次不能跳 2 格障碍")
        assertEquals(0, sim.computeSpringJumpCount(2, 1, BotMoveDirection.LEFT, 3), "前方是空地不能用弹簧跳")

        val jumped = sim.tryUseSpring(0, BotMoveDirection.RIGHT)
        assertEquals(2, jumped)
        assertEquals(1, sim.slots[0].stats.activeItemCount, "跳 2 格应消耗 2 次剩余 1 次")
        assertTrue(sim.isSpringJumping(0))
        assertEquals(33, sim.slots[0].action, "向右跳跃动画编号必须为 31+2=33")

        // 滞空期间起跳格爆发火焰不得击中空中角色
        sim.board.explodeAt(centerRow = 2, centerCol = 1, power = 1, nowMs = sim.nowMs, ownerSlotId = 0)
        sim.step(30L)
        assertFalse(sim.slots[0].isTrapped, "弹簧鞋滞空期必须免疫火焰")

        // 推进至落地（120px / 7px ≈ 18 tick = 540ms）
        repeat(20) { sim.step(30L) }
        assertFalse(sim.isSpringJumping(0))
        assertEquals(2, sim.slots[0].gridRow)
        assertEquals(4, sim.slots[0].gridCol)
        assertEquals(px(2, 4).first, sim.slots[0].posX)
        assertEquals(px(2, 4).second, sim.slots[0].posY)
        assertEquals(BotMoveDirection.RIGHT.idleAction, sim.slots[0].action)

        // (2,5)..(2,8) 是 4 格墙且仅剩 1 次，不能跳
        assertEquals(0, sim.tryUseSpring(0, BotMoveDirection.RIGHT))
    }

    @Test
    fun `Basic and Tactical use spring in emergency to jump over blocking bomb and survive`() {
        // 死胡同：row 2: # [self(2,1)] [bomb(2,2)] . . #
        // 上下全是墙，水泡挡在 (2,2)（威力 2，覆盖 (2,1)..(2,4)? 改为威力 1 覆盖 (2,1),(2,2),(2,3)，但垂直 (1,3) 空着可躲，或跳到安全 (2,3)）
        val grid = Array(5 * 6) { InitialCellTile(TileKind.WALL) }.apply {
            this[2 * 6 + 1] = InitialCellTile.EMPTY
            this[2 * 6 + 2] = InitialCellTile.EMPTY
            this[2 * 6 + 3] = InitialCellTile.EMPTY
            this[1 * 6 + 3] = InitialCellTile.EMPTY
        }
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(width = 6, height = 5, config = SimConfig(enableAutoOutcome = false))
            sim.reset(
                initialTiles = grid,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 1).first, spawnPosY = px(2, 1).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(1, 3).first, spawnPosY = px(1, 3).second),
                ),
            )
            sim.applyItemToSlot(0, springItemType)
            // 水泡在 (2,2) 威力 1，1.5s 后引爆（覆盖 (2,1)/(2,2)/(2,3)），不跳过水泡必死；跳到 (2,3) 后可立即拐进 (1,3) 逃生
            sim.registerBomb(bombId = 20, ownerSlotId = 1, row = 2, col = 2, power = 1, fuseMs = 1_500L)

            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            repeat(80) { // 2.4s
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
            }
            assertTrue(metrics.springsUsed[0] >= 1, "$name 被水泡堵死在走廊时必须使用弹簧鞋跳越水泡逃生")
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "$name 弹簧鞋跳逃后必须存活")
        }
    }

    @Test
    fun `Basic and Tactical cross Camp barbed-wire barrier using spring to engage opposite team`() {
        // 真实 Camp02 地图：第 7 列是整列 BARBED_WIRE，左半场(0..6)与右半场(8..14)完全被铁丝网隔离
        // 并在己方半场放入地面弹簧鞋与一枚会覆盖口袋的针（验证单口袋保护不被针顶掉！）
        val camp02 = MapCatalog.byName.getValue("Camp02")
        val brains: List<Pair<String, () -> BotBrain>> = listOf(
            "basic" to { BasicBotBrain() },
            "tactical" to { TacticalBotBrain() },
        )
        for ((name, factory) in brains) {
            val sim = BattleSimulation(
                width = camp02.width,
                height = camp02.height,
                config = SimConfig(matchTimeoutMs = 45_000L, enableAutoOutcome = false),
            )
            // Bot 在左半场 (5, 3)，敌人在右半场 (5, 11)
            sim.reset(
                initialTiles = camp02.copyInitialTileGrid(),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(5, 3).first, spawnPosY = px(5, 3).second),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(5, 11).first, spawnPosY = px(5, 11).second),
                ),
            )
            // 在左半场可达空地 (5, 4) 放一枚弹簧鞋，(5, 2) 放一枚针（测试优先抢弹簧且拿到后不被针覆盖）
            sim.board.addGroundItem(itemSeq = 801, row = 5, col = 4, itemType = springItemType, nowMs = 0L)
            sim.board.addGroundItem(itemSeq = 802, row = 5, col = 2, itemType = needleItemType, nowMs = 0L)
            // 给一点基础火力，模拟开局发育后能炸开铁丝网旁箱子
            sim.slots[0].stats.bombCapacity = 2
            sim.slots[0].stats.bombPower = 2

            val brain = factory().also { it.reset() }
            val metrics = SimMetricsSink()
            var crossedToRightHalf = false
            repeat(600) { // 18 秒内必须捡到弹簧、开出跳点并跳过第 7 列铁丝网到达右半场 (col >= 8)
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L, metrics)
                if (sim.slots[0].gridCol >= 8) {
                    crossedToRightHalf = true
                    return@repeat
                }
            }
            assertTrue(
                metrics.springsUsed[0] >= 1,
                "$name@Camp02 必须使用弹簧鞋跨越铁丝网 (springs=${metrics.springsUsed[0]}, pos=(${sim.slots[0].gridRow},${sim.slots[0].gridCol}), " +
                    "item=${sim.slots[0].stats.activeItemKind}x${sim.slots[0].stats.activeItemCount}, " +
                    "bombs=${metrics.bombsPlaced[0]}, alive=${sim.slots[0].isAlive}, trapped=${sim.slots[0].isTrapped})",
            )
            assertTrue(crossedToRightHalf, "$name@Camp02 必须成功跨过第 7 列铁丝网进入敌方右半场 (finalCol=${sim.slots[0].gridCol})")
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "$name@Camp02 跨网过程不得自杀")
        }
    }

    @Test
    fun `full headless Camp18 match with natural fixed Spring spawns crosses barbed wire`() {
        // Camp18 自然开局：两队分立第 7 列铁丝网两侧，每侧 (6,3)/(6,11) 各藏 1 个定点 Spring（100% 掉落）
        val spec = HeadlessMatchSpec.forMapName(
            mapName = "Camp18",
            slots = listOf(
                HeadlessSlotConfig(slotId = 0, teamId = 0, brainFactory = { TacticalBotBrain() }),
                HeadlessSlotConfig(slotId = 1, teamId = 1, brainFactory = { TacticalBotBrain() }),
            ),
            seed = 7,
            config = SimConfig(matchTimeoutMs = 90_000L),
            maxTicks = 2_400,
        )
        // 验证两方出生点确实被第 7 列铁丝网分在左右两侧
        val camp18 = MapCatalog.byName.getValue("Camp18")
        assertTrue(camp18.spawns[0].col < 7 && camp18.spawns[2].col > 7)

        val sim = BattleSimulation(width = camp18.width, height = camp18.height, config = SimConfig(matchTimeoutMs = 90_000L))
        sim.resetFromMapTemplate(
            template = camp18,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = camp18.spawns[0].toBomberPixel().first, spawnPosY = camp18.spawns[0].toBomberPixel().second),
                SimSlotSpec(slotId = 1, teamId = 1, spawnPosX = camp18.spawns[2].toBomberPixel().first, spawnPosY = camp18.spawns[2].toBomberPixel().second),
            ),
            randomSeed = 7,
        )
        val b0 = TacticalBotBrain().also { it.reset() }
        val b1 = TacticalBotBrain().also { it.reset() }
        val metrics = SimMetricsSink()
        var someoneCrossed = false
        repeat(2_000) {
            if (sim.isFinished) return@repeat
            if (sim.slots[0].isAlive) sim.setIntent(0, b0.decideBattle(sim.observationView(0)))
            if (sim.slots[1].isAlive) sim.setIntent(1, b1.decideBattle(sim.observationView(1)))
            sim.step(30L, metrics)
            if (sim.slots[0].gridCol > 7 || sim.slots[1].gridCol < 7) {
                someoneCrossed = true
            }
        }
        val totalSprings = metrics.springsUsed[0] + metrics.springsUsed[1]
        assertTrue(totalSprings >= 1, "Camp18 自然开局对局中 Bot 应挖出定点弹簧鞋并完成跨网跳跃 (springs=$totalSprings)")
        assertTrue(someoneCrossed, "Camp18 自然开局对局中至少有一方 Bot 成功跨越第 7 列铁丝网进入对方半场")

        // 也确认 HeadlessMatchRunner 对带针受困 Bot 完整兼容
        val runnerRes = HeadlessMatchRunner.runMatch(spec)
        assertNotNull(runnerRes.outcome)
    }

    // ========================================================================
    // 6. 在线协议层：字节级验证 op 146 (state=8/9/10/12) 与 op 147 (ThrowDart)
    // ========================================================================

    @Test
    fun `online BotBattleRunner broadcasts exact wire packets for Spring, Shield, Needle and Dart`() {
        OpcodeManager.init()
        PlayerService.repository = InMemoryPlayerRepository()
        Room.leave()
        ServerConfig.overrideRoom(RoomConfig(autoBotCount = 0))
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            val human = PlayerService.registerProfile(
                PlayerProfile(userId = 99100, username = "active_host", charName = "ActiveHost", bomber = 0, level = 5)
            )
            cs.playerId = human.userId

            val req = Unpooled.buffer().also {
                SendPacketBase(it).apply {
                    EncodeCipherStr("Active Item Wire Test")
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
            room.battleConfig.resultReturnDelayMs = -1L

            var scriptedIntent = BotBattleIntent()
            BotBrainRegistry.register("test_active_wire") {
                object : BotBrain {
                    override val id = "test_active_wire"
                    override fun decideBattle(obs: BattleObservationView): BotBattleIntent = scriptedIntent
                }
            }
            val botSlot = room.addServerBot(color = 3, brainId = "test_active_wire")!!
            while (ch.readOutbound<PKT>() != null) {}

            // 使用 Camp02，(5, 6) 紧邻第 7 列铁丝网 (5, 7)，右侧 (5, 8) 若清除为草丛/空地可直接一跳跨网
            val campRef = MapCatalog.refByName("Camp02")!!
            val startPx = px(5, 6)
            val battle = room.startGame(
                loadedMapId = campRef.mapId,
                spawnPixels = mapOf(0 to px(1, 1), botSlot to startPx),
            )
            battle.stopSimulation()
            // 清掉 (5, 8) 上的可移动箱让 (5, 8) 成为可落地空地，保留 (5, 7) 铁丝网
            battle.sim.board.onBoxDestroyed(5, 8)
            assertEquals(TileKind.BARBED_WIRE, battle.sim.board.tileKindAt(5, 7))
            assertTrue(battle.sim.board.isWalkable(5, 8))

            val udpMoves = mutableListOf<Triple<Int, Int, Int>>()
            val runner = BotBattleRunner(
                battle = battle,
                mapId = campRef.mapId,
                spawnPixels = mapOf(0 to px(1, 1), botSlot to startPx),
                sendProbe = {},
                sendMove = { _, _, x, y, act, _ -> udpMoves += Triple(x, y, act) },
            )
            battle.botRunner = runner
            var now = 1_000L
            runner.init(now)
            battle.onIntroFinished()

            fun drain(): List<Pair<Int, ByteBuf>> {
                val list = mutableListOf<Pair<Int, ByteBuf>>()
                while (true) {
                    val p = ch.readOutbound<PKT>() ?: break
                    val op = OpcodeManager.getSendOp(p::class.java)
                    val b = Unpooled.buffer()
                    p.encode(SendPacketBase(b))
                    list += op to b
                }
                return list
            }
            drain()

            // A) 弹簧鞋跨铁丝网 -> 精确 8B S→C op 146 state=8，且滞空期零 UDP Move
            battle.sim.applyItemToSlot(botSlot, springItemType)
            scriptedIntent = BotBattleIntent(useActiveItem = true, activeItemDir = BotMoveDirection.RIGHT)
            now += 30L
            runner.tick(nowMs = now, dtMs = 30L)
            scriptedIntent = BotBattleIntent()

            val springPkt = drain().firstOrNull { it.first == 146 }?.second
            assertNotNull(springPkt, "Bot 使用弹簧鞋必须广播 S→C op 146 state=8")
            val spHeader = springPkt!!.Decode1
            assertEquals(BOMBER_STATE_SPRING, spHeader ushr 4)
            assertEquals(botSlot, spHeader and 0x0F)
            assertEquals(startPx.first, springPkt.Decode2)
            assertEquals(startPx.second, springPkt.Decode2)
            assertEquals(5, springPkt.Decode1) // dstRow
            assertEquals(8, springPkt.Decode1) // dstCol
            val packedJump = springPkt.Decode1
            assertEquals(1, packedJump ushr 4, "跨越 1 格铁丝网 jumpCount=1")
            assertEquals(BotMoveDirection.RIGHT.dirIndex, packedJump and 0x0F)
            assertEquals(0, springPkt.readableBytes(), "op 146 state=8 载荷必须精确 8 字节")

            val movesAtTakeoff = udpMoves.size
            repeat(8) {
                now += 30L
                runner.tick(nowMs = now, dtMs = 30L)
            }
            assertEquals(movesAtTakeoff, udpMoves.size, "弹簧滞空期不得发送 UDP Move 打断客户端跳跃动画")

            // 推进至落地（12 tick = 360ms）
            repeat(6) {
                now += 30L
                runner.tick(nowMs = now, dtMs = 30L)
            }
            assertFalse(battle.sim.isSpringJumping(botSlot))
            assertEquals(5, battle.slotState(botSlot)!!.gridX)
            assertEquals(8, battle.slotState(botSlot)!!.gridY)
            assertTrue(udpMoves.size > movesAtTakeoff, "落地后应恢复正常 UDP 位置同步")
            assertEquals(px(5, 8).first, udpMoves.last().first)
            assertEquals(px(5, 8).second, udpMoves.last().second)

            // B) 护盾开启 (op 146 state=9) + 挡火闪烁 (op 146 state=10)
            drain()
            battle.sim.applyItemToSlot(botSlot, shieldItemType)
            scriptedIntent = BotBattleIntent(useActiveItem = true)
            now += 30L
            runner.tick(nowMs = now, dtMs = 30L)
            scriptedIntent = BotBattleIntent()

            val shieldOn = drain().firstOrNull { it.first == 146 }?.second
            assertNotNull(shieldOn, "Bot 开盾必须广播 S→C op 146 state=9")
            val onHdr = shieldOn!!.Decode1
            assertEquals(BOMBER_STATE_SHIELD, onHdr ushr 4)
            assertEquals(botSlot, onHdr and 0x0F)

            // 脚下起火 -> 广播 op 146 state=10，不进泡
            battle.sim.explodeAt(centerRow = 5, centerCol = 8, power = 1, nowMs = now)
            now += 30L
            runner.tick(nowMs = now, dtMs = 30L)
            val shieldBreak = drain().firstOrNull { it.first == 146 }?.second
            assertNotNull(shieldBreak, "Bot 护盾挡火必须广播 S→C op 146 state=10")
            val brkHdr = shieldBreak!!.Decode1
            assertEquals(BOMBER_STATE_SHIELD_END, brkHdr ushr 4)
            assertEquals(botSlot, brkHdr and 0x0F)
            assertFalse(battle.slotState(botSlot)!!.isTrapped)

            // C) 自救针 (op 146 state=12)：先跳过 Step B 的 570ms 火焰窗，避免刚脱困又被同一波火焰二次困住
            now += 700L
            drain()
            assertTrue(battle.trapBotSlot(botSlot, x = px(5, 8).first, y = px(5, 8).second, nowMs = now))
            drain()
            battle.sim.applyItemToSlot(botSlot, needleItemType)
            scriptedIntent = BotBattleIntent(useActiveItem = true)
            now += 30L
            runner.tick(nowMs = now, dtMs = 30L)
            scriptedIntent = BotBattleIntent()

            val needlePkt = drain().firstOrNull { it.first == 146 }?.second
            assertNotNull(needlePkt, "Bot 自救针脱困必须广播 S→C op 146 state=12")
            val ndHdr = needlePkt!!.Decode1
            assertEquals(BOMBER_STATE_FREE, ndHdr ushr 4)
            assertEquals(botSlot, ndHdr and 0x0F)
            assertFalse(battle.slotState(botSlot)!!.isTrapped)

            // D) 飞镖 (S→C op 147 ThrowDart 8B + 延时引爆)
            drain()
            // 清空 (5,9) 让水泡放在 (5,10)，从 (5,8) 向右射 2 格 = 80px
            battle.sim.board.onBoxDestroyed(5, 9)
            battle.sim.board.onBoxDestroyed(5, 10)
            battle.sim.registerBomb(bombId = 1234, ownerSlotId = botSlot, row = 5, col = 10, power = 2, fuseMs = 2_800L)
            battle.sim.applyItemToSlot(botSlot, dartItemType)
            scriptedIntent = BotBattleIntent(useActiveItem = true, activeItemDir = BotMoveDirection.RIGHT)
            now += 30L
            runner.tick(nowMs = now, dtMs = 30L)
            scriptedIntent = BotBattleIntent()

            val dartPkt = drain().firstOrNull { it.first == 147 }?.second
            assertNotNull(dartPkt, "Bot 发射飞镖必须广播 S→C op 147 ThrowDart")
            assertEquals(0, dartPkt!!.Decode1, "reserved 必须为 0 否则客户端不建 CGODart")
            assertEquals(8 * 40, dartPkt.Decode2, "startPixelX = 40 * col")
            assertEquals((5 + 1) * 40, dartPkt.Decode2, "startPixelY = 40 * (row + 1)")
            assertEquals(BotMoveDirection.RIGHT.dirIndex, dartPkt.Decode1)
            assertEquals(80, dartPkt.Decode2, "rangePx = 2 格 = 80px")
            assertEquals(0, dartPkt.readableBytes(), "op 147 载荷必须精确 8 字节")

            // 延时 1200 * 80 / 1000 = 96ms 后，advanceBombsAt 必须引爆 1234 号水泡
            val detonated = mutableListOf<Int>()
            battle.sim.advanceBombsAt(now + 120L, object : BattleEventSink {
                override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                    if (newState == 0) detonated += bombId
                }
            })
            assertEquals(listOf(1234), detonated, "飞镖延时到期后必须精确引爆目标水泡")

            // E) 真人 op 112 action=0x00(盾) / 0xA0(破盾) / 0x80(弹簧) 状态同步不报错
            with(BomberActionReq) {
                Unpooled.buffer().apply {
                    SendPacketBase(this).apply {
                        Encode1(0x00 or 0); Encode2(40); Encode2(79); Encode1(1); Encode1(shieldItemType); Encode1(0)
                    }
                }.handle(cs)
            }
            assertTrue(battle.sim.isShieldActive(0), "真人使用盾牌 op112:0x00 后 sim 应同步护盾激活")
            with(BomberActionReq) {
                Unpooled.buffer().apply {
                    SendPacketBase(this).apply {
                        Encode1(0xA0 or 0); Encode2(40); Encode2(79)
                    }
                }.handle(cs)
            }
            with(BomberActionReq) {
                Unpooled.buffer().apply {
                    SendPacketBase(this).apply {
                        Encode1(0x80 or 0); Encode2(40); Encode2(79); Encode1(3); Encode1(5); Encode1((1 shl 4) or 2)
                    }
                }.handle(cs)
            }
            assertEquals(3, battle.slotState(0)!!.gridX)
            assertEquals(5, battle.slotState(0)!!.gridY)
        } finally {
            Room.leave()
            PlayerService.repository = InMemoryPlayerRepository()
            ServerConfig.resetToDefaults()
            if (ch.isOpen) ch.finishAndReleaseAll()
        }
    }
}
