package bnbemu.server.sim

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.BomberBaseStats
import bnbemu.data.ShipSpec
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.BotMoveDirection
import kotlinx.serialization.Serializable

/**
 * 纯确定性战斗仿真参数（零 Netty / 协议 / 墙钟依赖）。
 *
 * 在线模式由 [bnbemu.server.BattleConfig] 映射生成；无头进化评测与 RL 可自由调节引信、超时与结算缓冲。
 */
@Serializable
data class SimConfig(
    /** 水泡引信时长（ms）。 */
    val bombFuseMs: Long = 2_800L,
    /** 水柱伤害持续窗口（ms，对齐客户端 Fire00 19 帧 ≈ 570ms）。 */
    val flameWindowMs: Long = 570L,
    /**
     * 角色被水泡困住后超时自动阵亡时长（ms）。
     * 对齐 CA.exe `m_goBubble.counter`：30ms/帧（`sub_55ADDD`），`counter > 150` 开始变白（`sub_45CF30`），
     * `counter >= 200` 爆泡死亡（`sub_54E4EC`，叠加 `"Bomb/Bubble"` 起手动画帧约 6.5~7.0s）。
     */
    val trappedTimeoutMs: Long = DEFAULT_TRAPPED_TIMEOUT_MS,
    /**
     * 角色刚被水泡困住后的碰触保护锁时长（ms）。
     * 对齐 CA.exe `CGameStage_CheckBomberBubbleAndTouch`（`0x54E4EC`）与 `CSpriteAnim_StepFrame`（`0x47A7EC`）：
     * `"Bomb/Bubble"` `00 Lock` 前 3 帧包裹动画（`4 + 4 + 4 = 12` 帧，每切帧清零 `frameCounter`）+
     * 末帧（`duration = -1`）上 `CGOBomber_GetBubbleCounter < 16` 的 16 帧 = 28 帧 × 30ms = 840ms，
     * 期间屏蔽队友触碰救援与敌方触碰补刀（自救针与情侣针不受此锁限制）。
     */
    val bubbleTouchLockMs: Long = DEFAULT_BUBBLE_TOUCH_LOCK_MS,
    /**
     * 道具脱困（自救针 / 情侣针）后的短暂无敌闪烁时长（ms）。
     * 对齐 CA.exe `CGOBomber_RescueFromBubble`（`0x4605ED`）：`a2 != 0` 时写 `bomber+0x5B4 = 33` 帧 × 30ms = 990ms；
     * 队友触碰救援（`0x54E4EC`）传入 `a2 = 0`，不触发此无敌。
     */
    val rescueInvulnMs: Long = DEFAULT_RESCUE_INVULN_MS,
    /**
     * 水泡脱困（自救针 / 情侣针 / 队友触碰救援）后的 `26 Release` 动作硬直时长（ms）。
     * 对齐 CA.exe `CGOBomber_RescueFromBubble` (`0x4605ED` -> `SetAction(26)`) 与 `ObjectTable.bin`
     * `26 Release` 帧序 `[(0,8), (3,4), (0,4)]` = 16 帧 × 30ms = 480ms；期间禁止移动、放泡与使用主动道具。
     */
    val releaseAnimLockMs: Long = DEFAULT_RELEASE_ANIM_LOCK_MS,
    /** 骑乘上马动画硬直时长（ms，对齐 CA.exe `sub_460990` `m_nShipRideCount = 15` 帧 × 30ms；期间角色禁止移动/放泡，客户端亦拦截 UDP Move）。 */
    val mountLockMs: Long = DEFAULT_MOUNT_LOCK_MS,
    /** 骑乘受击下马后的短暂无敌时长（ms，对齐 CA.exe `m_nShipRideCount = -50` 帧 × 30ms）。 */
    val dismountInvulnMs: Long = 1_500L,
    /** 骑乘受击下马动画硬直时长（ms，对齐 CA.exe `sub_460A4A` `m_nShipRideCount = -50` 帧 × 30ms；期间角色禁止移动/放泡，客户端亦拦截 UDP Move）。 */
    val dismountLockMs: Long = DEFAULT_DISMOUNT_LOCK_MS,
    /** 同一槽位两次投掷飞镖的最小冷却间隔（ms，对齐 CA.exe `sub_53961A` 200ms 队列节流）。 */
    val dartCooldownMs: Long = DEFAULT_DART_COOLDOWN_MS,
    /** 持续顶住可移动箱子触发推动的蓄力时长（ms，对齐 CA.exe `sub_5393C2` 6 帧 × 30ms = 180ms）。 */
    val boxPushHoldMs: Long = DEFAULT_BOX_PUSH_HOLD_MS,
    /** 踢泡与坦克发泡共享的起手队列延时（ms，模拟 CA.exe `sub_53A6E4` 200ms 刷包队列延时）。 */
    val bombKickDelayMs: Long = DEFAULT_BOMB_KICK_DELAY_MS,
    /** 可移动箱子单格滑行动画时长（ms，对齐 CA.exe `CGOTileMovableBox::Update` `sub_4770DE` 4px/帧 × 10 帧 = 300ms）。 */
    val boxSlideMs: Long = DEFAULT_BOX_SLIDE_MS,
    /**
     * 方块缺少 `ObjectTable.bin` 精确 `Broken` 动作时的兜底破坏阻挡时长（ms）。
     * 含真实 `blockTileId` 的箱子始终优先使用 [bnbemu.data.ObjectTableCatalog.brokenDurationMsOf] 逐砖精确时长（210~540ms）。
     */
    val defaultBoxBreakMs: Long = DEFAULT_BOX_BREAK_MS,
    /** 是否启用破箱 `Broken` 动画碰撞阻挡期（对齐 CA.exe `sub_476F31`/`sub_476E27`；置 false 可退回旧的当帧解锁行为）。 */
    val enableBoxBreakDelay: Boolean = true,
    /** 飞/踢水泡落地后的续命引信（ms）。 */
    val defaultLandingFuseMs: Long = 2_000L,
    /**
     * 发射型水泡（坦克炮泡）的「落地激活」延时（ms）：
     * 飞行动画播完后切为已激活（`state=1`），并继续沿用总引信剩余时长。
     */
    val launchedBombActivationDelayMs: Long = DEFAULT_LAUNCHED_BOMB_ACTIVATION_DELAY_MS,
    /** 对局超时上限（ms，<= 0 表示不超时）。 */
    val matchTimeoutMs: Long = DEFAULT_MATCH_TIMEOUT_MS,
    /** 终局结算缓冲期（ms；0 表示命中终局条件当帧立即完成结算，无头推荐 0）。 */
    val gameOverDelayMs: Long = 0L,
    /** 是否启用服务端连锁引爆（在线与无头仿真均开启以匹配客户端真实水柱连锁行为）。 */
    val enableChainDetonation: Boolean = true,
    /** 是否由仿真内核自动执行阵营胜负判定（怪物模式等由外层接管胜负时置 false）。 */
    val enableAutoOutcome: Boolean = true,
    /** 是否启用“角色阵亡时将本局吃过的道具爆回棋盘”（对齐 CA.exe `sub_65EBF1` + `S2C op 146 state=4`）。 */
    val enableDeathItemDrop: Boolean = true,
    /** 阵亡时每件已吃道具爆落的百分比概率（`0..100`；EN `ItemAttr.bin` 默认 `60`）。 */
    val deathDropPercent: Int = DEFAULT_DEATH_DROP_PERCENT,
    /** 超人道具（`Item/ItemSuperMan`, `p0=11`）临时满属性持续时长（ms，对齐 CA.exe `sub_460C0A` `144` 帧 × 30ms = 4320ms）。 */
    val supermanDurationMs: Long = DEFAULT_SUPERMAN_DURATION_MS,
) {
    init {
        require(bombKickDelayMs > 0L) { "bombKickDelayMs must be > 0, got $bombKickDelayMs" }
    }

    companion object {
        const val CLIENT_TICK_MS = 30L
        /** 受困水泡内极慢移动步进周期（对齐 CA.exe `0x469728` case 52..55：每 2 tick = 60ms 移动 1px ≈ 16.67 px/s）。 */
        const val TRAPPED_MOVE_TICK_MS = CLIENT_TICK_MS * 2L
        const val DEFAULT_TICK_MS = CLIENT_TICK_MS
        const val DEFAULT_MATCH_TIMEOUT_MS = 180_000L
        const val DEFAULT_TRAPPED_TIMEOUT_MS = 7_000L
        /** `"Bomb/Bubble"` `00 Lock` 起手 3 帧包裹动画时长（`4 + 4 + 4 = 12` 帧，每帧结束清零 `frameCounter`）。 */
        const val _BUBBLE_LOCK_INTRO_TICKS = 12L
        /** 末帧（`duration = -1`）上 `CGOBomber_GetBubbleCounter < 16` 的保护帧数（CA.exe `0x54E4EC`）。 */
        const val _BUBBLE_TOUCH_COUNTER_LOCK_TICKS = 16L
        /** 角色进泡后的碰触保护锁总时长（12 帧起手包裹 + 16 帧末帧计数 = 28 帧 × 30ms = 840ms）。 */
        const val DEFAULT_BUBBLE_TOUCH_LOCK_MS =
            (_BUBBLE_LOCK_INTRO_TICKS + _BUBBLE_TOUCH_COUNTER_LOCK_TICKS) * CLIENT_TICK_MS
        const val DEFAULT_RESCUE_INVULN_MS = 33L * CLIENT_TICK_MS
        const val DEFAULT_RELEASE_ANIM_LOCK_MS = 16L * CLIENT_TICK_MS
        const val DEFAULT_MOUNT_LOCK_MS = 450L
        const val DEFAULT_DISMOUNT_LOCK_MS = 1_500L
        const val DEFAULT_DART_COOLDOWN_MS = 250L
        const val DEFAULT_SHIELD_DURATION_MS = BattleAttrCatalog.DEFAULT_SHIELD_DURATION_MS
        const val DEFAULT_SHIELD_FLASH_MS = BattleAttrCatalog.DEFAULT_SHIELD_FLASH_MS
        /** 超人道具（`Item/ItemSuperMan`, `p0=11`）临时满属性持续时长（144 帧 × 30ms = 4320ms）。 */
        const val DEFAULT_SUPERMAN_DURATION_MS = 144L * CLIENT_TICK_MS
        const val DEFAULT_BOX_PUSH_HOLD_MS = 180L
        /** 踢泡与坦克发泡共享的起手队列延时（3 帧 × 30ms = 90ms，短于推箱 180ms）。 */
        const val DEFAULT_BOMB_KICK_DELAY_MS = 90L
        const val DEFAULT_BOX_SLIDE_MS = 300L
        /** 缺少 `ObjectTable.bin` `Broken` 动作时的兜底破箱阻挡时长（12 帧 × 30ms = 360ms）。 */
        const val DEFAULT_BOX_BREAK_MS = 360L
        const val DEFAULT_LAUNCHED_BOMB_ACTIVATION_DELAY_MS = 600L
        const val DEFAULT_DEATH_DROP_PERCENT = BattleAttrCatalog.DEFAULT_DEATH_DROP_PERCENT
        const val CELL_PX = 40
        const val DEFAULT_BOARD_COLS = 15
        const val DEFAULT_BOARD_ROWS = 13
        const val TOUCH_RADIUS_PX = 32
        const val MAX_SUBSTEP_PX = 16
        const val MIN_POS_X = 0
        const val MIN_POS_Y = CELL_PX - 1

        /**
         * 水泡第二段碰撞四边内缩像素（对齐 CA.exe `sub_4636D2`）：
         * - 第一段（`sub_56133D`/`sub_560803`）：砖块、可毁块与水泡共用完整 `40×40` 盒，完全离开水泡格或从外部靠近时
         *   水泡等同于普通实心方块，不允许探入；
         * - 第二段（`sub_53447C`）：针对尚未完全脱离 `40×40` 盒、但四边内缩 15px 的 `10×10` 中心盒
         *   （`x ∈ [posX + 15, posX + 24]`、`y ∈ [posY - 24, posY - 15]`）已离开水泡格的情况，禁止折返穿回水泡。
         */
        const val BOMB_COLLISION_INSET_PX = 15

        /**
         * 角色受火脚底包围盒偏移与尺寸（对齐 CA.exe `sub_45BD2E`：`(posX + 4, posY - 15, 32, 15)`）。
         * 判定采用半开矩形交集累加（`sub_75B630` + `CGameContext_CheckBomberInFlame` `0x5335E5`），
         * 默认水柱命中阈值为 `2/3`（`CGameStage_CheckFlameHitBomber` `0x54C8B3`：`a4 = 0.66666669` → `320 px²`）。
         */
        const val FLAME_HITBOX_OFFSET_X = 4
        const val FLAME_HITBOX_OFFSET_Y = -15
        const val FLAME_HITBOX_WIDTH = 32
        const val FLAME_HITBOX_HEIGHT = 15
        const val FLAME_HITBOX_AREA = FLAME_HITBOX_WIDTH * FLAME_HITBOX_HEIGHT
        const val FLAME_HIT_MIN_AREA = (FLAME_HITBOX_AREA * 2) / 3
        /** 单侧紧邻火格时不被命中的最大单轴重叠像素（`21 * 15 = 315 < 320`，`32 * 9 = 288 < 320`）。 */
        const val FLAME_HIT_SAFE_HORIZ_OVERLAP_PX = (FLAME_HIT_MIN_AREA - 1) / FLAME_HITBOX_HEIGHT
        const val FLAME_HIT_SAFE_VERT_OVERLAP_PX = (FLAME_HIT_MIN_AREA - 1) / FLAME_HITBOX_WIDTH

        /**
         * 服务端单调递增水泡 ID 区间（`1000..0x5FFF`，含端点）：
         * 全量玩家（op 106）与 Bot 放泡统一在此分配，与 `600..999` 炮台泡、`0x6000..0x7FFF` 怪物泡彻底隔离。
         */
        const val SERVER_BOMB_ID_FIRST = 1000
        const val SERVER_BOMB_ID_LAST = 0x5FFF

        fun pixelToGridCol(posX: Int, cols: Int = DEFAULT_BOARD_COLS): Int =
            ((posX + CELL_PX / 2) / CELL_PX).coerceIn(0, cols - 1)

        fun pixelToGridRow(posY: Int, rows: Int = DEFAULT_BOARD_ROWS): Int =
            ((posY - (CELL_PX / 2 - 1)) / CELL_PX).coerceIn(0, rows - 1)

        /**
         * 计算 `(posX, posY)` 处脚底 `32×15` 包围盒与满足 [isCellFlaming] 的所有棋盘格相交面积之和（px²，半开区间）。
         * 遍历顺序与 CA.exe `CGameContext_CheckBomberInFlame`（`0x5335E5`）一致。
         */
        inline fun flameOverlapArea(
            posX: Int,
            posY: Int,
            rows: Int,
            cols: Int,
            isCellFlaming: (row: Int, col: Int) -> Boolean,
        ): Int {
            val left = posX + FLAME_HITBOX_OFFSET_X
            val top = posY + FLAME_HITBOX_OFFSET_Y
            val right = left + FLAME_HITBOX_WIDTH
            val bottom = top + FLAME_HITBOX_HEIGHT
            val minCol = Math.floorDiv(left, CELL_PX).coerceAtLeast(0)
            val maxCol = Math.floorDiv(right - 1, CELL_PX).coerceAtMost(cols - 1)
            val minRow = Math.floorDiv(top, CELL_PX).coerceAtLeast(0)
            val maxRow = Math.floorDiv(bottom - 1, CELL_PX).coerceAtMost(rows - 1)
            if (minCol > maxCol || minRow > maxRow) return 0
            var area = 0
            for (c in minCol..maxCol) {
                val cellLeft = c * CELL_PX
                val overlapW = minOf(right, cellLeft + CELL_PX) - maxOf(left, cellLeft)
                if (overlapW <= 0) continue
                for (r in minRow..maxRow) {
                    if (!isCellFlaming(r, c)) continue
                    val cellTop = r * CELL_PX
                    val overlapH = minOf(bottom, cellTop + CELL_PX) - maxOf(top, cellTop)
                    if (overlapH > 0) {
                        area += overlapW * overlapH
                    }
                }
            }
            return area
        }

        /** 判断 `(posX, posY)` 是否满足 CA.exe 水柱受击条件（覆盖格燃烧总面积 `>= minArea`，默认 `320 px²`）。 */
        inline fun isHitboxInFlame(
            posX: Int,
            posY: Int,
            rows: Int,
            cols: Int,
            minArea: Int = FLAME_HIT_MIN_AREA,
            isCellFlaming: (row: Int, col: Int) -> Boolean,
        ): Boolean = flameOverlapArea(posX, posY, rows, cols, isCellFlaming) >= minArea

        /** 地图模板缺失时的兜底格对齐像素坐标（对应 CA.exe `(40 * col, 40 * row + 39)`）。 */
        fun defaultSpawnPixel(slotId: Int): Pair<Int, Int> {
            val cell = when (slotId and 7) {
                0 -> 1 to 1
                1 -> 1 to 13
                2 -> 11 to 1
                3 -> 11 to 13
                4 -> 1 to 7
                5 -> 11 to 7
                6 -> 6 to 1
                else -> 6 to 13
            }
            return (cell.second * CELL_PX) to (cell.first * CELL_PX + CELL_PX - 1)
        }
    }
}

/** 单个槽位的开局规格描述。 */
data class SimSlotSpec(
    val slotId: Int,
    val teamId: Int,
    val bomberId: Int = 0,
    /** true = 由仿真内核执行物理移动/踩火/拾取/放泡；false = 外部驱动（如真人客户端 UDP/TCP 上报）。 */
    val isSimulated: Boolean = true,
    val spawnPosX: Int = -1,
    val spawnPosY: Int = -1,
)

/** 纯仿真终局结果。 */
sealed interface SimMatchOutcome {
    data class TeamWin(val teamId: Int) : SimMatchOutcome
    data object Draw : SimMatchOutcome
}

/** 仿真生命周期阶段。 */
enum class SimPhase {
    RUNNING,
    PENDING_RESULT,
    FINISHED,
}

/** 单个槽位在局内的实时成长属性（开局由 `BomberAttr` 初始化，吃道具实时更新）。 */
data class ActorBattleStats(
    var bombCapacity: Int,
    val maxBombCapacity: Int,
    var bombPower: Int,
    val maxBombPower: Int,
    var speedLevel: Int,
    val maxSpeedLevel: Int,
    var canKick: Boolean = false,
    var canPunch: Boolean = false,
    /** 单口袋主动道具 `ItemAttr` 下标（`-1` 表示口袋空；对齐 CA.exe `CBomber+8196`）。 */
    var activeItemType: Int = -1,
    /** 单口袋主动道具剩余使用次数（对齐 CA.exe `CBomber+8208`：`d2` = 飞镖3/弹簧3/盾2/针1）。 */
    var activeItemCount: Int = 0,
    var vehicleItemType: Int = -1,
    /** 超人道具（`Item/ItemSuperMan`）临时满属性状态标志（由 [SimSlotState.supermanUntilMs] 与仿真时钟托管过期）。 */
    var isSuperman: Boolean = false,
) {
    val activeItemKind: ActiveItemKind
        get() = if (activeItemType >= 0 && activeItemCount > 0) {
            BattleAttrCatalog.activeItemKind(activeItemType)
        } else {
            ActiveItemKind.NONE
        }

    val hasShield: Boolean
        get() = activeItemKind == ActiveItemKind.SHIELD && activeItemCount > 0

    val needleCount: Int
        get() = if (activeItemKind == ActiveItemKind.NEEDLE) activeItemCount else 0

    val dartCount: Int
        get() = if (activeItemKind == ActiveItemKind.DART) activeItemCount else 0

    val springCount: Int
        get() = if (activeItemKind == ActiveItemKind.SPRING) activeItemCount else 0

    val shieldCount: Int
        get() = if (activeItemKind == ActiveItemKind.SHIELD) activeItemCount else 0

    val isRiding: Boolean
        get() = vehicleItemType >= 0

    val activeShipSpec: ShipSpec?
        get() = if (vehicleItemType >= 0) BattleAttrCatalog.shipSpecForItem(vehicleItemType) else null

    /** 实时有效水泡容量：骑乘坦克或超人期间临时提升至角色允许的最大值 [maxBombCapacity]，结束后自动恢复为 [bombCapacity]。 */
    val effectiveBombCapacity: Int
        get() = if (activeShipSpec?.isTank == true || isSuperman) maxBombCapacity else bombCapacity

    /** 实时有效水泡威力：超人期间临时提升至角色允许的最大值 [maxBombPower]，到期后自动恢复为 [bombPower]。 */
    val effectiveBombPower: Int
        get() = if (isSuperman) maxBombPower else bombPower

    /** 实时有效移速档位：骑乘时优先坐骑移速，未骑乘且超人期间临时拉满至 [maxSpeedLevel]，否则为 [speedLevel]。 */
    val effectiveSpeedLevel: Int
        get() = activeShipSpec?.speedLevel ?: if (isSuperman) maxSpeedLevel else speedLevel

    val speedPxPerSec: Long
        get() = BattleAttrCatalog.speedLevelToPxPerSec(effectiveSpeedLevel)

    val canPassBox: Boolean
        get() = activeShipSpec?.canPassBox ?: false

    val cannotEatItem: Boolean
        get() = activeShipSpec?.cannotEatItem ?: false

    fun setActiveItem(itemType: Int, count: Int) {
        if (itemType >= 0 && count > 0) {
            activeItemType = itemType
            activeItemCount = count
        } else {
            clearActiveItem()
        }
    }

    fun consumeActiveItem(amount: Int = 1): Boolean {
        if (amount <= 0 || activeItemType < 0 || activeItemCount < amount) return false
        activeItemCount -= amount
        if (activeItemCount <= 0) clearActiveItem()
        return true
    }

    fun clearActiveItem() {
        activeItemType = -1
        activeItemCount = 0
    }

    fun resetFromBase(base: BomberBaseStats) {
        bombCapacity = base.initBomb
        bombPower = base.initPower
        speedLevel = base.initSpeed
        canKick = false
        canPunch = false
        clearActiveItem()
        vehicleItemType = -1
        isSuperman = false
    }

    fun applyItem(itemType: Int) {
        if (itemType < 0) return
        val spec = BattleAttrCatalog.itemSpec(itemType)
        // 对齐 CA.exe sub_66064D + C2S_Op154_Action0 (0x0046133A)：
        // 凡 ItemAttr.d2 (pocketCount) > 0 的主动道具均覆盖单口袋槽并置次数为 d2。
        if (spec != null && spec.pocketCount > 0) {
            setActiveItem(itemType, spec.pocketCount)
            return
        }
        when (spec?.category ?: BattleItemCategory.OTHER) {
            BattleItemCategory.BOMB -> bombCapacity = (bombCapacity + 1).coerceAtMost(maxBombCapacity)
            BattleItemCategory.POWER -> bombPower = (bombPower + 1).coerceAtMost(maxBombPower)
            BattleItemCategory.MAX_POWER -> bombPower = maxBombPower
            BattleItemCategory.SPEED -> speedLevel = (speedLevel + 1).coerceAtMost(maxSpeedLevel)
            BattleItemCategory.MAX_SPEED -> speedLevel = maxSpeedLevel
            BattleItemCategory.KICK -> canKick = true
            BattleItemCategory.PUNCH -> canPunch = true
            BattleItemCategory.SUPERMAN -> {
                // 对齐 CA.exe sub_65F4C0 case 11 -> sub_460C0A：不改永久底值；
                // 144 帧 (4.32s) 临时满移速/满水泡量/满威力由 SimSlotState.supermanUntilMs 与 BattleSimulation 托管。
            }
            BattleItemCategory.RED_DEVIL -> {
                // 对齐 ItemAttr.bin RedDevil (idx=76, action=1, p=(4,3,3,3)) 与 CA.exe sub_65F4C0 4 槽顺序执行：
                // 1 次踢泡 (p0=4) + 3 次移速 +1 (p1=p2=p3=3)，受角色 maxSpeedLevel 截断。
                speedLevel = (speedLevel + 3).coerceAtMost(maxSpeedLevel)
                canKick = true
            }
            BattleItemCategory.VEHICLE -> vehicleItemType = itemType
            BattleItemCategory.NEEDLE,
            BattleItemCategory.SHIELD,
            BattleItemCategory.DART,
            BattleItemCategory.SPRING,
            BattleItemCategory.LUCCI,
            BattleItemCategory.SPECIAL,
            BattleItemCategory.OTHER -> Unit
        }
    }

    companion object {
        fun fromBase(base: BomberBaseStats = BomberBaseStats.DEFAULT): ActorBattleStats =
            ActorBattleStats(
                bombCapacity = base.initBomb,
                maxBombCapacity = base.maxBomb,
                bombPower = base.initPower,
                maxBombPower = base.maxPower,
                speedLevel = base.initSpeed,
                maxSpeedLevel = base.maxSpeed,
            )
    }
}

/** 单个槽位阵亡时爆回棋盘的道具条目。 */
data class SimDeathDropEntry(
    val itemSeq: Int,
    val itemType: Int,
    val row: Int,
    val col: Int,
)

/** 单槽运行时仿真状态（紧凑可变对象，每局固定分配 8 槽，运行期零分配）。 */
class SimSlotState(val slotId: Int) {
    var hasSeat: Boolean = false
    var isSimulated: Boolean = false
    var teamId: Int = 0
    var bomberId: Int = 0
    var isAlive: Boolean = false
    var isTrapped: Boolean = false
    /** 最近一次进入水泡受困态的仿真时钟时刻（ms，用于 [SimConfig.bubbleTouchLockMs] 前 28 帧 / 840ms 碰触保护锁）。 */
    var trappedAtMs: Long = 0L
    var trappedUntilMs: Long = 0L
    var dismountInvulnUntilMs: Long = 0L
    /** 道具脱困（自救针 / 情侣针）后的无敌闪烁截止时刻（ms，对齐 CA.exe `bomber+0x5B4 = 33` 帧 = 990ms）。 */
    var rescueInvulnUntilMs: Long = 0L
    /** 水泡脱困 `26 Release` 动画硬直截止时刻（ms，对齐 CA.exe 16 帧 = 480ms；期间禁止移动、放泡及用主动道具）。 */
    var releaseAnimLockUntilMs: Long = 0L
    /** 上马 (`+15` 帧) / 下马 (`-50` 帧) 动画硬直截止时刻（ms，期间禁止移动、放泡及发 UDP Move）。 */
    var rideAnimLockUntilMs: Long = 0L
    /** 护盾生效截止时刻（ms；`nowMs < shieldUntilMs` 时免疫火焰与触碰伤害）。 */
    var shieldUntilMs: Long = 0L
    /** 当前激活护盾的受击闪烁剩余阈值（ms，默认 1000ms）。 */
    var shieldFlashMs: Long = SimConfig.DEFAULT_SHIELD_FLASH_MS
    /** 本次护盾是否已触发过一次受击缩盾/闪烁（避免同护盾在火焰窗口内重复广播 op 146 state=10）。 */
    var shieldHitTriggered: Boolean = false
    /**
     * 超人道具（`Item/ItemSuperMan`, `p0=11`）临时满属性截止时刻（ms，对齐 CA.exe `CGOBomber+1520` = 144 帧 = 4320ms）。
     * `nowMs < supermanUntilMs` 期间临时生效：
     * - 未骑乘坐骑时移速 = [ActorBattleStats.maxSpeedLevel]（`sub_464545`）；
     * - 水泡容量 = [ActorBattleStats.maxBombCapacity]（`sub_44BB9D`）；
     * - 水泡威力 = [ActorBattleStats.maxBombPower]（`sub_44BC9A`）。
     */
    var supermanUntilMs: Long = 0L
    /** 弹簧鞋空中跳跃截止时刻（ms；`springDstRow >= 0 && nowMs < springJumpUntilMs` 为跳跃滞空态）。 */
    var springJumpUntilMs: Long = 0L
    var springDstRow: Int = -1
    var springDstCol: Int = -1
    var springDir: BotMoveDirection = BotMoveDirection.NONE
    /** 最近一次投掷飞镖时刻（ms）。 */
    var lastDartAtMs: Long = Long.MIN_VALUE / 4
    var posX: Int = 0
    var posY: Int = 0
    var gridRow: Int = 0
    var gridCol: Int = 0
    var action: Int = BotMoveDirection.DOWN.idleAction
    var lastMoveDir: BotMoveDirection = BotMoveDirection.DOWN
    /** 亚像素步进余数（分母为 [SimConfig.CLIENT_TICK_MS] = 30ms：`effectiveSpeedLevel * dtMs % 30`）。 */
    var moveRemainderSubPx: Long = 0L
    /** 当前正在蓄力推动的可移动箱子格下标（`-1` 表示未在推箱）。 */
    var pushTargetCell: Int = -1
    /** 当前正在蓄力推动的方向。 */
    var pushDir: BotMoveDirection = BotMoveDirection.NONE
    /** 已连续顶住该箱子的累计蓄力时长（ms）。 */
    var pushHoldMs: Long = 0L
    /** 已触碰待起飞的踢泡目标水泡 ID（`-1` 表示无待踢水泡；用于模拟原客户端踢泡起脚前的短暂阻力）。 */
    var pendingKickBombId: Int = -1
    var pendingKickRow: Int = -1
    var pendingKickCol: Int = -1
    var pendingKickDir: BotMoveDirection = BotMoveDirection.NONE
    var pendingKickExecuteAtMs: Long = 0L
    var stats: ActorBattleStats = ActorBattleStats.fromBase()

    val isRiding: Boolean
        get() = stats.isRiding

    val isSuperman: Boolean
        get() = stats.isSuperman

    val vehicleItemType: Int
        get() = stats.vehicleItemType

    fun isRideAnimLocked(nowMs: Long): Boolean = nowMs < rideAnimLockUntilMs

    fun isReleaseAnimLocked(nowMs: Long): Boolean = nowMs < releaseAnimLockUntilMs

    fun isRescueInvulnActive(nowMs: Long): Boolean = nowMs < rescueInvulnUntilMs

    fun isBubbleTouchLocked(nowMs: Long, lockMs: Long): Boolean =
        isTrapped && lockMs > 0L && nowMs >= trappedAtMs && nowMs - trappedAtMs < lockMs

    fun isShieldActive(nowMs: Long): Boolean = nowMs < shieldUntilMs

    fun isSpringJumping(nowMs: Long): Boolean = springDstRow >= 0 && nowMs < springJumpUntilMs

    fun hasPendingSpringLanding(): Boolean = springDstRow >= 0

    /** 本帧待执行的意图（无分配写入）。 */
    var intentMove: BotMoveDirection = BotMoveDirection.NONE
    var intentPlaceBomb: Boolean = false
    var intentUseActiveItem: Boolean = false
    var intentActiveItemDir: BotMoveDirection = BotMoveDirection.NONE

    /** 本局吃过的可爆落道具记录（定长原语数组，零堆分配，对齐 CItemMan owner == slotId 语义）。 */
    val eatenItemSeqs: IntArray = IntArray(MAX_EATEN_ITEMS_PER_SLOT)
    val eatenItemTypes: IntArray = IntArray(MAX_EATEN_ITEMS_PER_SLOT)
    var eatenItemCount: Int = 0

    /** 最近一次阵亡产生的爆落条目缓冲（由 [BattleSimulation.killActor] 写入、在线广播层读取）。 */
    val deathDropSeqs: IntArray = IntArray(MAX_EATEN_ITEMS_PER_SLOT)
    val deathDropTypes: IntArray = IntArray(MAX_EATEN_ITEMS_PER_SLOT)
    val deathDropRows: IntArray = IntArray(MAX_EATEN_ITEMS_PER_SLOT)
    val deathDropCols: IntArray = IntArray(MAX_EATEN_ITEMS_PER_SLOT)
    var deathDropCount: Int = 0

    fun recordEatenItem(itemSeq: Int, itemType: Int) {
        if (itemSeq !in 0..MAX_CITEMMAN_SEQ || itemType < 0) return
        for (i in 0 until eatenItemCount) {
            if (eatenItemSeqs[i] == itemSeq) {
                eatenItemTypes[i] = itemType
                return
            }
        }
        if (eatenItemCount < MAX_EATEN_ITEMS_PER_SLOT) {
            eatenItemSeqs[eatenItemCount] = itemSeq
            eatenItemTypes[eatenItemCount] = itemType
            eatenItemCount++
        }
    }

    fun removeEatenItemSeq(itemSeq: Int): Boolean {
        for (i in 0 until eatenItemCount) {
            if (eatenItemSeqs[i] == itemSeq) {
                val last = --eatenItemCount
                if (i < last) {
                    eatenItemSeqs[i] = eatenItemSeqs[last]
                    eatenItemTypes[i] = eatenItemTypes[last]
                }
                return true
            }
        }
        return false
    }

    fun clearEatenItems() {
        eatenItemCount = 0
    }

    fun clearDeathDrops() {
        deathDropCount = 0
    }

    fun clearSpringJump() {
        springJumpUntilMs = 0L
        springDstRow = -1
        springDstCol = -1
        springDir = BotMoveDirection.NONE
    }

    fun clearShield() {
        shieldUntilMs = 0L
        shieldFlashMs = SimConfig.DEFAULT_SHIELD_FLASH_MS
        shieldHitTriggered = false
    }

    fun activateSuperman(nowMs: Long, durationMs: Long) {
        supermanUntilMs = nowMs + durationMs
        stats.isSuperman = true
    }

    fun clearSuperman() {
        supermanUntilMs = 0L
        stats.isSuperman = false
    }

    fun clearTimedBuffs() {
        clearSuperman()
    }

    fun clearPendingKick() {
        pendingKickBombId = -1
        pendingKickRow = -1
        pendingKickCol = -1
        pendingKickDir = BotMoveDirection.NONE
        pendingKickExecuteAtMs = 0L
    }

    fun resetEmpty() {
        hasSeat = false
        isSimulated = false
        teamId = 0
        bomberId = 0
        isAlive = false
        isTrapped = false
        trappedAtMs = 0L
        trappedUntilMs = 0L
        dismountInvulnUntilMs = 0L
        rescueInvulnUntilMs = 0L
        releaseAnimLockUntilMs = 0L
        rideAnimLockUntilMs = 0L
        clearShield()
        clearTimedBuffs()
        clearSpringJump()
        lastDartAtMs = Long.MIN_VALUE / 4
        posX = 0
        posY = 0
        gridRow = 0
        gridCol = 0
        action = BotMoveDirection.DOWN.idleAction
        lastMoveDir = BotMoveDirection.DOWN
        moveRemainderSubPx = 0L
        pushTargetCell = -1
        pushDir = BotMoveDirection.NONE
        pushHoldMs = 0L
        clearPendingKick()
        stats = ActorBattleStats.fromBase()
        intentMove = BotMoveDirection.NONE
        intentPlaceBomb = false
        intentUseActiveItem = false
        intentActiveItemDir = BotMoveDirection.NONE
        clearEatenItems()
        clearDeathDrops()
    }

    companion object {
        const val MAX_EATEN_ITEMS_PER_SLOT = 128
        const val MAX_CITEMMAN_SEQ = 999
    }
}

/** 紧凑水泡实体（固定槽位池复用，运行期免 GC）。 */
class SimBomb {
    var active: Boolean = false
    var id: Int = 0
    var ownerSlotId: Int = 0
    var gridRow: Int = 0
    var gridCol: Int = 0
    /** 水泡爆炸威力（格数）。 */
    var power: Int = 1
    var expireAtMs: Long = 0L
    /** 飞行/滑行落地后的续命引信 (ms)；常规踢/抛泡 2000ms，海豹系冲击即爆泡置 0ms（落地即同 tick 引爆）。 */
    var landingFuseMs: Long = 2_000L
    var isMoving: Boolean = false
    /** 是否为遥控水泡（C→S op 106 `bombFlags & 0x40`），用于危险时间图识别。 */
    var isRemote: Boolean = false
    var isSpecial: Boolean = false
    /** `-1` = 飞行/初始， `1` = 落地静止， `0` = 引爆。 */
    var state: Int = -1
    /** 坦克发射起飞前在炮口格的短暂驻留截止时刻（ms，`0L` 表示非待发射态；共享 [SimConfig.bombKickDelayMs]）。 */
    var pendingLaunchAtMs: Long = 0L
    /** 坦克待发射方向（驻留到期时按实时盘面沿该方向重算落点）。 */
    var pendingLaunchDir: BotMoveDirection = BotMoveDirection.NONE
    /**
     * 发射型水泡（如坦克炮泡）的激活时刻（ms，`0L` 表示已激活，对齐 CA.exe `CGOBomb+192`）。
     * 在 `nowMs < activateAtMs` 期间（含滑行期与落地后的短暂未激活窗口），该水泡不会被同波次爆炸连锁引爆。
     */
    var activateAtMs: Long = 0L

    fun isUnactivated(nowMs: Long): Boolean = activateAtMs > 0L && nowMs < activateAtMs

    fun clearPendingLaunch() {
        pendingLaunchAtMs = 0L
        pendingLaunchDir = BotMoveDirection.NONE
    }

    /** 返回与对象池解耦的独立副本（供锁外查询或移除后返回，避免后续复用覆写）。 */
    fun copy(): SimBomb = SimBomb().also { dst ->
        dst.active = active
        dst.id = id
        dst.ownerSlotId = ownerSlotId
        dst.gridRow = gridRow
        dst.gridCol = gridCol
        dst.power = power
        dst.expireAtMs = expireAtMs
        dst.landingFuseMs = landingFuseMs
        dst.isMoving = isMoving
        dst.isRemote = isRemote
        dst.isSpecial = isSpecial
        dst.state = state
        dst.pendingLaunchAtMs = pendingLaunchAtMs
        dst.pendingLaunchDir = pendingLaunchDir
        dst.activateAtMs = activateAtMs
    }

    fun clear() {
        active = false
        state = 0
        clearPendingLaunch()
        activateAtMs = 0L
    }
}

/**
 * 零堆分配的仿真事件回调接口（所有参数均为原语，避免装箱事件对象）。
 *
 * - 无头高速仿真传 `null`：JIT 内联后零额外开销；
 * - 在线 Netty 适配层实现此接口：将事件翻译为 TCP `PKT` 与 UDP 帧；
 * - 进化评测 / RL 训练可挂 [SimMetricsSink] 记录击杀、炸箱、吃道具等奖励与适应度指标。
 */
interface BattleEventSink {
    fun onActorMoved(slotId: Int, posX: Int, posY: Int, action: Int) {}
    fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {}
    fun onBombLaunched(
        slotId: Int,
        bombId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        launchDirIndex: Int,
        power: Int,
    ) {}
    fun onBombKicked(
        slotId: Int,
        bombId: Int,
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        dirIndex: Int,
        moveDurationMs: Long,
    ) {}
    fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {}
    fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {}
    fun onBoxDestroyed(row: Int, col: Int, revealedItemSeq: Int, revealedItemType: Int, ownerSlotId: Int) {}
    fun onBoxPushed(slotId: Int, boxSeq: Int, fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {}
    fun onItemPicked(slotId: Int, row: Int, col: Int, itemSeq: Int, itemType: Int) {}
    fun onObstacleConsumed(slotId: Int, row: Int, col: Int) {}
    fun onActorTrapped(slotId: Int, posX: Int, posY: Int, attackerSlotId: Int) {}
    fun onActorDismounted(slotId: Int, posX: Int, posY: Int) {}
    fun onActorRescued(slotId: Int, saverSlotId: Int, posX: Int, posY: Int) {}
    fun onActorUsedNeedle(slotId: Int, posX: Int, posY: Int) {}
    fun onActorSpringJumped(
        slotId: Int,
        fromX: Int,
        fromY: Int,
        dstRow: Int,
        dstCol: Int,
        jumpCount: Int,
        dirIndex: Int,
    ) {}
    fun onActorShieldActivated(slotId: Int, durationMs: Long) {}
    fun onActorShieldBroken(slotId: Int, remainingMs: Long) {}
    fun onActorThrewDart(
        slotId: Int,
        startX: Int,
        startY: Int,
        dirIndex: Int,
        rangePx: Int,
        targetBombId: Int,
        delayMs: Int,
    ) {}
    fun onItemDropped(slotId: Int, itemSeq: Int, itemType: Int, row: Int, col: Int) {}
    fun onActorDied(slotId: Int, killerSlotId: Int) {}
    fun onMatchOutcomePending(outcome: SimMatchOutcome, winnerSlotId: Int) {}
    fun onMatchFinished(outcome: SimMatchOutcome) {}
}

/** 单个槽位在一局无头仿真中的细粒度统计（进化适应度 & RL 奖励塑造数据源）。 */
data class SlotMatchMetrics(
    val slotId: Int,
    val teamId: Int,
    val survived: Boolean,
    val survivalMs: Long,
    val kills: Int,
    val deaths: Int,
    val trapsInflicted: Int,
    val trapsSuffered: Int,
    val rescues: Int,
    val boxesDestroyed: Int,
    val itemsPicked: Int,
    val bombsPlaced: Int,
    val stepsMoved: Int,
    val boxesPushed: Int = 0,
    val needlesUsed: Int = 0,
    val springsUsed: Int = 0,
    val shieldsUsed: Int = 0,
    val dartsThrown: Int = 0,
    val bombsKicked: Int = 0,
)

/**
 * 轻量级零分配指标采集器（实现 [BattleEventSink]）：
 * - 可在单局中实时增量读取（供 RL 每步计算 Shaped Reward）；
 * - 终局可汇总为 [SlotMatchMetrics]（供进化算法计算适应度）。
 */
class SimMetricsSink : BattleEventSink {
    val kills = IntArray(MAX_SESSION_SLOTS)
    val deaths = IntArray(MAX_SESSION_SLOTS)
    val trapsInflicted = IntArray(MAX_SESSION_SLOTS)
    val trapsSuffered = IntArray(MAX_SESSION_SLOTS)
    val rescues = IntArray(MAX_SESSION_SLOTS)
    val boxesDestroyed = IntArray(MAX_SESSION_SLOTS)
    val boxesPushed = IntArray(MAX_SESSION_SLOTS)
    val itemsPicked = IntArray(MAX_SESSION_SLOTS)
    val bombsPlaced = IntArray(MAX_SESSION_SLOTS)
    val bombsKicked = IntArray(MAX_SESSION_SLOTS)
    val stepsMoved = IntArray(MAX_SESSION_SLOTS)
    val needlesUsed = IntArray(MAX_SESSION_SLOTS)
    val springsUsed = IntArray(MAX_SESSION_SLOTS)
    val shieldsUsed = IntArray(MAX_SESSION_SLOTS)
    val dartsThrown = IntArray(MAX_SESSION_SLOTS)
    val deathTimeMs = LongArray(MAX_SESSION_SLOTS) { -1L }
    private val lastPosX = IntArray(MAX_SESSION_SLOTS) { Int.MIN_VALUE }
    private val lastPosY = IntArray(MAX_SESSION_SLOTS) { Int.MIN_VALUE }

    var currentElapsedMs: Long = 0L

    fun reset() {
        kills.fill(0)
        deaths.fill(0)
        trapsInflicted.fill(0)
        trapsSuffered.fill(0)
        rescues.fill(0)
        boxesDestroyed.fill(0)
        boxesPushed.fill(0)
        itemsPicked.fill(0)
        bombsPlaced.fill(0)
        bombsKicked.fill(0)
        stepsMoved.fill(0)
        needlesUsed.fill(0)
        springsUsed.fill(0)
        shieldsUsed.fill(0)
        dartsThrown.fill(0)
        deathTimeMs.fill(-1L)
        lastPosX.fill(Int.MIN_VALUE)
        lastPosY.fill(Int.MIN_VALUE)
        currentElapsedMs = 0L
    }

    override fun onActorMoved(slotId: Int, posX: Int, posY: Int, action: Int) {
        if (slotId !in 0 until MAX_SESSION_SLOTS) return
        if (lastPosX[slotId] != Int.MIN_VALUE && (lastPosX[slotId] != posX || lastPosY[slotId] != posY)) {
            stepsMoved[slotId]++
        }
        lastPosX[slotId] = posX
        lastPosY[slotId] = posY
    }

    override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
        if (slotId in 0 until MAX_SESSION_SLOTS) bombsPlaced[slotId]++
    }

    override fun onBombLaunched(
        slotId: Int,
        bombId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        launchDirIndex: Int,
        power: Int,
    ) {
        if (slotId in 0 until MAX_SESSION_SLOTS) bombsPlaced[slotId]++
    }

    override fun onBombKicked(
        slotId: Int,
        bombId: Int,
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        dirIndex: Int,
        moveDurationMs: Long,
    ) {
        if (slotId in 0 until MAX_SESSION_SLOTS) bombsKicked[slotId]++
    }

    override fun onBoxDestroyed(row: Int, col: Int, revealedItemSeq: Int, revealedItemType: Int, ownerSlotId: Int) {
        if (ownerSlotId in 0 until MAX_SESSION_SLOTS) boxesDestroyed[ownerSlotId]++
    }

    override fun onBoxPushed(slotId: Int, boxSeq: Int, fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {
        if (slotId in 0 until MAX_SESSION_SLOTS) boxesPushed[slotId]++
    }

    override fun onItemPicked(slotId: Int, row: Int, col: Int, itemSeq: Int, itemType: Int) {
        if (slotId in 0 until MAX_SESSION_SLOTS) itemsPicked[slotId]++
    }

    override fun onActorTrapped(slotId: Int, posX: Int, posY: Int, attackerSlotId: Int) {
        if (slotId in 0 until MAX_SESSION_SLOTS) trapsSuffered[slotId]++
        if (attackerSlotId in 0 until MAX_SESSION_SLOTS && attackerSlotId != slotId) {
            trapsInflicted[attackerSlotId]++
        }
    }

    override fun onActorRescued(slotId: Int, saverSlotId: Int, posX: Int, posY: Int) {
        if (saverSlotId in 0 until MAX_SESSION_SLOTS) rescues[saverSlotId]++
    }

    override fun onActorUsedNeedle(slotId: Int, posX: Int, posY: Int) {
        if (slotId in 0 until MAX_SESSION_SLOTS) needlesUsed[slotId]++
    }

    override fun onActorSpringJumped(
        slotId: Int,
        fromX: Int,
        fromY: Int,
        dstRow: Int,
        dstCol: Int,
        jumpCount: Int,
        dirIndex: Int,
    ) {
        if (slotId in 0 until MAX_SESSION_SLOTS) springsUsed[slotId]++
    }

    override fun onActorShieldActivated(slotId: Int, durationMs: Long) {
        if (slotId in 0 until MAX_SESSION_SLOTS) shieldsUsed[slotId]++
    }

    override fun onActorThrewDart(
        slotId: Int,
        startX: Int,
        startY: Int,
        dirIndex: Int,
        rangePx: Int,
        targetBombId: Int,
        delayMs: Int,
    ) {
        if (slotId in 0 until MAX_SESSION_SLOTS) dartsThrown[slotId]++
    }

    override fun onActorDied(slotId: Int, killerSlotId: Int) {
        if (slotId in 0 until MAX_SESSION_SLOTS) {
            deaths[slotId]++
            if (deathTimeMs[slotId] < 0L) deathTimeMs[slotId] = currentElapsedMs
        }
        if (killerSlotId in 0 until MAX_SESSION_SLOTS && killerSlotId != slotId) {
            kills[killerSlotId]++
        }
    }

    fun snapshotSlot(slot: SimSlotState, totalElapsedMs: Long): SlotMatchMetrics {
        val s = slot.slotId
        val survived = slot.isAlive
        val survival = if (survived || deathTimeMs[s] < 0L) totalElapsedMs else deathTimeMs[s]
        return SlotMatchMetrics(
            slotId = s,
            teamId = slot.teamId,
            survived = survived,
            survivalMs = survival,
            kills = kills[s],
            deaths = deaths[s],
            trapsInflicted = trapsInflicted[s],
            trapsSuffered = trapsSuffered[s],
            rescues = rescues[s],
            boxesDestroyed = boxesDestroyed[s],
            itemsPicked = itemsPicked[s],
            bombsPlaced = bombsPlaced[s],
            stepsMoved = stepsMoved[s],
            boxesPushed = boxesPushed[s],
            needlesUsed = needlesUsed[s],
            springsUsed = springsUsed[s],
            shieldsUsed = shieldsUsed[s],
            dartsThrown = dartsThrown[s],
            bombsKicked = bombsKicked[s],
        )
    }
}
