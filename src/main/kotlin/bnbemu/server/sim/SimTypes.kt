package bnbemu.server.sim

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.BomberBaseStats
import bnbemu.data.ShipSpec
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.BotMoveDirection

/** 服务端水泡连锁引爆策略。 */
enum class SimChainDetonationMode {
    /** 全量连锁引爆（无头仿真与纯服务端对局默认，水柱命中任意在场水泡均同帧 BFS 连锁）。 */
    ALL,
    /**
     * 仅自动连锁「无在线客户端上报兜底」的水泡（在线人机混战模式）：
     * - 服务端托管槽位（[SimSlotState.isSimulated] == true，如 `ServerBot`）与非玩家槽位（炮台/怪物）自动连锁；
     * - 真人与客户端 AI 槽位（`isSimulated == false`）交由其所属客户端 `CGOBomb::Update` 上报 `C→S op 108` 触发。
     */
    SERVER_OWNED_ONLY,
    /** 完全关闭服务端连锁引爆。 */
    NONE,
}

/**
 * 纯确定性战斗仿真参数（零 Netty / 协议 / 墙钟依赖）。
 *
 * 在线模式由 [bnbemu.server.BattleConfig] 映射生成；无头进化评测与 RL 可自由调节引信、超时与结算缓冲。
 */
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
    /** 骑乘上马动画硬直时长（ms，对齐 CA.exe `sub_460990` `m_nShipRideCount = 15` 帧 × 30ms；期间角色禁止移动/放泡，客户端亦拦截 UDP Move）。 */
    val mountLockMs: Long = DEFAULT_MOUNT_LOCK_MS,
    /** 骑乘受击下马后的短暂无敌时长（ms，对齐 CA.exe `m_nShipRideCount = -50` 帧 × 30ms）。 */
    val dismountInvulnMs: Long = 1_500L,
    /** 骑乘受击下马动画硬直时长（ms，对齐 CA.exe `sub_460A4A` `m_nShipRideCount = -50` 帧 × 30ms；期间角色禁止移动/放泡，客户端亦拦截 UDP Move）。 */
    val dismountLockMs: Long = DEFAULT_DISMOUNT_LOCK_MS,
    /** 同一槽位两次放泡的最小冷却间隔（ms）。 */
    val minBombCooldownMs: Long = 350L,
    /** 同一槽位两次投掷飞镖的最小冷却间隔（ms，对齐 CA.exe `sub_53961A` 200ms 队列节流）。 */
    val dartCooldownMs: Long = DEFAULT_DART_COOLDOWN_MS,
    /** 持续顶住可移动箱子触发推动的蓄力时长（ms，对齐 CA.exe `sub_5393C2` 6 帧 × 30ms = 180ms）。 */
    val boxPushHoldMs: Long = DEFAULT_BOX_PUSH_HOLD_MS,
    /** 可移动箱子单格滑行动画时长（ms，对齐 CA.exe `CGOTileMovableBox::Update` `sub_4770DE` 4px/帧 × 10 帧 = 300ms）。 */
    val boxSlideMs: Long = DEFAULT_BOX_SLIDE_MS,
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
    /** 服务端连锁引爆策略（无头仿真默认 [SimChainDetonationMode.ALL] 以匹配客户端水柱连锁）。 */
    val chainDetonationMode: SimChainDetonationMode = SimChainDetonationMode.ALL,
    /** 是否由仿真内核自动执行阵营胜负判定（怪物模式等由外层接管胜负时置 false）。 */
    val enableAutoOutcome: Boolean = true,
    /** 是否启用“角色阵亡时将本局吃过的道具爆回棋盘”（对齐 CA.exe `sub_65EBF1` + `S2C op 146 state=4`）。 */
    val enableDeathItemDrop: Boolean = true,
    /** 阵亡时每件已吃道具爆落的百分比概率（`0..100`；EN `ItemAttr.bin` 默认 `60`）。 */
    val deathDropPercent: Int = DEFAULT_DEATH_DROP_PERCENT,
) {
    companion object {
        const val CLIENT_TICK_MS = 30L
        const val DEFAULT_TICK_MS = CLIENT_TICK_MS
        const val DEFAULT_MATCH_TIMEOUT_MS = 180_000L
        const val DEFAULT_TRAPPED_TIMEOUT_MS = 7_000L
        const val DEFAULT_MOUNT_LOCK_MS = 450L
        const val DEFAULT_DISMOUNT_LOCK_MS = 1_500L
        const val DEFAULT_DART_COOLDOWN_MS = 250L
        const val DEFAULT_SHIELD_DURATION_MS = BattleAttrCatalog.DEFAULT_SHIELD_DURATION_MS
        const val DEFAULT_SHIELD_FLASH_MS = BattleAttrCatalog.DEFAULT_SHIELD_FLASH_MS
        const val DEFAULT_BOX_PUSH_HOLD_MS = 180L
        const val DEFAULT_BOX_SLIDE_MS = 300L
        const val DEFAULT_LAUNCHED_BOMB_ACTIVATION_DELAY_MS = 500L
        const val DEFAULT_DEATH_DROP_PERCENT = BattleAttrCatalog.DEFAULT_DEATH_DROP_PERCENT
        const val CELL_PX = 40
        const val DEFAULT_BOARD_COLS = 15
        const val DEFAULT_BOARD_ROWS = 13
        const val TOUCH_RADIUS_PX = 32
        const val MAX_SUBSTEP_PX = 16
        const val MIN_POS_X = 0
        const val MIN_POS_Y = CELL_PX - 1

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

    val effectiveSpeedLevel: Int
        get() = activeShipSpec?.speedLevel ?: speedLevel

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
                bombCapacity = maxBombCapacity
                bombPower = maxBombPower
                speedLevel = maxSpeedLevel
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
    var trappedUntilMs: Long = 0L
    var dismountInvulnUntilMs: Long = 0L
    /** 上马 (`+15` 帧) / 下马 (`-50` 帧) 动画硬直截止时刻（ms，期间禁止移动、放泡及发 UDP Move）。 */
    var rideAnimLockUntilMs: Long = 0L
    /** 护盾生效截止时刻（ms；`nowMs < shieldUntilMs` 时免疫火焰与触碰伤害）。 */
    var shieldUntilMs: Long = 0L
    /** 当前激活护盾的受击闪烁剩余阈值（ms，默认 1000ms）。 */
    var shieldFlashMs: Long = SimConfig.DEFAULT_SHIELD_FLASH_MS
    /** 本次护盾是否已触发过一次受击缩盾/闪烁（避免同护盾在火焰窗口内重复广播 op 146 state=10）。 */
    var shieldHitTriggered: Boolean = false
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
    var lastBombAtMs: Long = Long.MIN_VALUE / 4
    var stats: ActorBattleStats = ActorBattleStats.fromBase()

    val isRiding: Boolean
        get() = stats.isRiding

    val vehicleItemType: Int
        get() = stats.vehicleItemType

    fun isRideAnimLocked(nowMs: Long): Boolean = nowMs < rideAnimLockUntilMs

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

    fun resetEmpty() {
        hasSeat = false
        isSimulated = false
        teamId = 0
        bomberId = 0
        isAlive = false
        isTrapped = false
        trappedUntilMs = 0L
        dismountInvulnUntilMs = 0L
        rideAnimLockUntilMs = 0L
        clearShield()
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
        lastBombAtMs = Long.MIN_VALUE / 4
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
    }

    fun clear() {
        active = false
        state = 0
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
        )
    }
}
