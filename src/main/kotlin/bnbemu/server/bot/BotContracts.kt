package bnbemu.server.bot

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleItemCategory
import bnbemu.data.TileKind
import bnbemu.domain.CharacterType
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.domain.PlayerProfile
import java.util.concurrent.ConcurrentHashMap

/**
 * 角色移动方向（映射到 CA.exe `CBomber` 步行/骑乘/待机动作编号）：
 * - 方向序号（`sub_45B831` / `sub_4618B1`）：`0=LEFT, 1=UP, 2=RIGHT, 3=DOWN`
 * - 步行动作（`20..23` / `12..15`）：移动 `20 + dir`，待机 `12 + dir`
 * - 骑乘动作（`4..7` / `8..11`）：移动 `4 + dir`，待机 `8 + dir`（`sub_4618B1` 要求当前态与包内 action 同在或同不在 `4..11`，否则整包丢弃）
 */
enum class BotMoveDirection(
    val dx: Int,
    val dy: Int,
    val dirIndex: Int,
    val moveAction: Int,
    val idleAction: Int,
) {
    NONE(0, 0, dirIndex = 3, moveAction = 15, idleAction = 15),
    LEFT(-1, 0, dirIndex = 0, moveAction = 20, idleAction = 12),
    UP(0, -1, dirIndex = 1, moveAction = 21, idleAction = 13),
    RIGHT(1, 0, dirIndex = 2, moveAction = 22, idleAction = 14),
    DOWN(0, 1, dirIndex = 3, moveAction = 23, idleAction = 15);

    fun moveActionFor(riding: Boolean): Int =
        if (this == NONE) idleActionFor(riding) else (if (riding) RIDE_MOVE_BASE else WALK_MOVE_BASE) + dirIndex

    fun idleActionFor(riding: Boolean): Int =
        (if (riding) RIDE_IDLE_BASE else WALK_IDLE_BASE) + dirIndex

    companion object {
        const val RIDE_MOVE_BASE = 4
        const val RIDE_IDLE_BASE = 8
        const val WALK_IDLE_BASE = 12
        const val WALK_MOVE_BASE = 20

        fun isRideAction(action: Int): Boolean = action in 4..11

        fun isWalkAction(action: Int): Boolean = action in 12..15 || action in 20..23
    }
}

/**
 * 零堆分配的局内只读观测视图（供在线 Bot、高速无头进化评测与 RL 特征提取共用）。
 *
 * - 底层直接读取仿真内核的原语数组（无 `List` 拷贝、无 `Integer` 装箱）；
 * - 危险时间图 `dangerAt(row, col)` 支持懒计算（仅在被读取的帧计算一次）。
 */
interface BattleObservationView {
    val nowMs: Long
    val elapsedMs: Long
    val mapId: Int
    val selfSlotId: Int
    val selfTeamId: Int
    val boardRows: Int
    val boardCols: Int

    /** 常规水泡引信时长（ms）。 */
    val bombFuseMs: Long get() = 2_800L

    /** 单次爆炸水柱伤害持续窗口（ms）。 */
    val flameWindowMs: Long get() = 570L

    /** 同一槽位两次放泡最小冷却间隔（ms）。 */
    val minBombCooldownMs: Long get() = 350L

    /** 持续顶住可移动箱子触发推动所需蓄力时长（ms）。 */
    val boxPushHoldMs: Long get() = 180L

    fun inBounds(row: Int, col: Int): Boolean = row in 0 until boardRows && col in 0 until boardCols

    fun tileKindAt(row: Int, col: Int): TileKind

    /** 可破坏方块当前剩余耐久（`0` 表示非可破坏格或越界；`>= 1` 表示尚需引爆次数）。 */
    fun tileHpAt(row: Int, col: Int): Int = if (isDestructible(row, col)) 1 else 0

    /** 该格地面是否为固定钉子/地刺（放泡/落泡其上立即引爆，角色可正常行走）。 */
    fun isPinTileAt(row: Int, col: Int): Boolean = false

    fun isCellBlocked(row: Int, col: Int): Boolean =
        !inBounds(row, col) || !tileKindAt(row, col).walkable

    fun isSolidWall(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.WALL

    fun isDestructible(row: Int, col: Int): Boolean = tileKindAt(row, col).destructible

    fun isMovableBox(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.MOVABLE_BOX

    /** 可移动箱子单格滑行动画剩余毫秒（`0` = 非滑行中或无可移动箱）。 */
    fun boxSlideRemainingMsAt(row: Int, col: Int): Int = 0

    /** 判定槽位能否将 `(boxRow, boxCol)` 处的可移动箱子沿 `dir` 推入下一格（与仿真规则一致）。 */
    fun canPushMovableBox(slotId: Int, boxRow: Int, boxCol: Int, dir: BotMoveDirection): Boolean {
        if (dir == BotMoveDirection.NONE || slotCanPassBox(slotId)) return false
        if (!inBounds(boxRow, boxCol) || !isMovableBox(boxRow, boxCol)) return false
        if (boxSlideRemainingMsAt(boxRow, boxCol) > 0) return false
        val toRow = boxRow + dir.dy
        val toCol = boxCol + dir.dx
        if (!inBounds(toRow, toCol) || !tileKindAt(toRow, toCol).walkable) return false
        if (hasBombAt(toRow, toCol) || hasObstacleAt(toRow, toCol)) return false
        val itemType = itemTypeAt(toRow, toCol)
        if (itemType == 138 || itemType == 139) return false
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (!slotHasSeat(s) || !slotIsAlive(s)) continue
            if (slotGridRow(s) == toRow && slotGridCol(s) == toCol) return false
        }
        return true
    }

    /** 当前自身能否将 `(boxRow, boxCol)` 处的可移动箱子沿 `dir` 推入下一格。 */
    fun selfCanPushMovableBox(boxRow: Int, boxCol: Int, dir: BotMoveDirection): Boolean =
        canPushMovableBox(selfSlotId, boxRow, boxCol, dir)

    fun isPassableHide(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.PASSABLE_HIDE

    fun hasBombAt(row: Int, col: Int): Boolean

    fun isWalkableCell(row: Int, col: Int): Boolean =
        !isCellBlocked(row, col) && !hasBombAt(row, col)

    /** 考虑指定槽位穿箱能力（如飞艇载具）的格可通行判定（不含当前已站格内水泡特判）。 */
    fun isPassableForSlot(slotId: Int, row: Int, col: Int): Boolean {
        if (!inBounds(row, col) || hasBombAt(row, col)) return false
        val kind = tileKindAt(row, col)
        return kind.walkable || (slotCanPassBox(slotId) && kind.destructible)
    }

    /** 逐格危险时间（ms）：`-1` 安全，`0` 当前燃烧或同帧即爆，`>0` 距最早水柱（含连锁）剩余毫秒。 */
    fun dangerAt(row: Int, col: Int): Int

    /** 单格当前活跃火焰距熄灭的剩余毫秒（`0` = 无活跃火焰；`> 0` = 正在燃烧）。 */
    fun flameRemainingMsAt(row: Int, col: Int): Int = 0

    fun isOnFlame(row: Int, col: Int): Boolean = dangerAt(row, col) == 0

    fun isSafeNow(row: Int, col: Int): Boolean = dangerAt(row, col) < 0

    /** 地面陷阱/障碍物类型（`-1` = 无陷阱；`>= 0` = 地雷/陷阱/香蕉皮/图钉等）。 */
    fun obstacleTypeAt(row: Int, col: Int): Int = -1

    fun hasObstacleAt(row: Int, col: Int): Boolean = obstacleTypeAt(row, col) >= 0

    fun hasItemAt(row: Int, col: Int): Boolean = itemTypeAt(row, col) >= 0

    fun itemTypeAt(row: Int, col: Int): Int

    fun itemCategoryAt(row: Int, col: Int): BattleItemCategory?

    // ---- 槽位零分配查询 (slotId in 0 until MAX_SESSION_SLOTS) ----

    fun slotHasSeat(slotId: Int): Boolean
    fun slotTeamId(slotId: Int): Int
    fun slotIsAlive(slotId: Int): Boolean
    fun slotIsTrapped(slotId: Int): Boolean
    fun slotPosX(slotId: Int): Int
    fun slotPosY(slotId: Int): Int
    fun slotGridRow(slotId: Int): Int
    fun slotGridCol(slotId: Int): Int
    fun slotBombCapacity(slotId: Int): Int
    fun slotMaxBombCapacity(slotId: Int): Int = slotBombCapacity(slotId)
    fun slotActiveBombs(slotId: Int): Int
    fun slotBombPower(slotId: Int): Int
    fun slotMaxBombPower(slotId: Int): Int = slotBombPower(slotId)
    fun slotSpeedLevel(slotId: Int): Int = 5
    fun slotMaxSpeedLevel(slotId: Int): Int = slotSpeedLevel(slotId)
    fun slotSpeedPxPerSec(slotId: Int): Long
    fun slotIsRiding(slotId: Int): Boolean = false
    fun slotVehicleItemType(slotId: Int): Int = -1
    fun slotCanPassBox(slotId: Int): Boolean = false
    fun slotCannotEatItem(slotId: Int): Boolean = false
    fun slotCanKick(slotId: Int): Boolean = false
    fun slotCanPunch(slotId: Int): Boolean = false
    fun slotHasShield(slotId: Int): Boolean = false
    fun slotNeedleCount(slotId: Int): Int = 0
    fun slotActiveItemType(slotId: Int): Int = -1
    fun slotActiveItemKind(slotId: Int): ActiveItemKind = ActiveItemKind.NONE
    fun slotActiveItemCount(slotId: Int): Int = 0

    /** 护盾生效剩余毫秒（`0` 表示当前未开盾或已结束）。 */
    fun slotShieldRemainingMs(slotId: Int): Long = 0L

    /** 是否处于弹簧鞋滞空跳跃中。 */
    fun slotIsSpringJumping(slotId: Int): Boolean = false

    /** 弹簧鞋滞空跳跃剩余毫秒（`0` 表示未处于跳跃中）。 */
    fun slotSpringJumpRemainingMs(slotId: Int): Long = 0L

    /** 距下次允许投掷飞镖的冷却剩余毫秒（`0` 表示冷却已就绪）。 */
    fun slotDartCooldownRemainingMs(slotId: Int): Long = 0L

    /** 无敌保护剩余毫秒（含下马无敌与护盾激活窗口；`0` 表示当前不处于无敌状态）。 */
    fun slotInvulnRemainingMs(slotId: Int): Long = 0L

    /** 骑乘上马/下马动画硬直剩余毫秒（`0` 表示当前未处于硬直锁定中）。 */
    fun slotRideAnimLockRemainingMs(slotId: Int): Long = 0L

    /** 受困爆泡倒计时剩余毫秒（`0` 表示未受困或已到期）。 */
    fun slotTrappedRemainingMs(slotId: Int): Long = 0L

    /** 距下次允许放泡的冷却剩余毫秒（`0` 表示冷却已就绪）。 */
    fun slotBombCooldownRemainingMs(slotId: Int): Long = 0L

    /** 角色当前朝向（对应最近一次移动/待机方向）。 */
    fun slotFacingDir(slotId: Int): BotMoveDirection = BotMoveDirection.DOWN

    /**
     * 计算指定槽位从 `(fromRow, fromCol)` 沿 `dir` 使用弹簧鞋可跨越的障碍格数（`1..3`，`0` 表示不可跳跃）。
     * 对齐 CA.exe `sub_4660E6`：跳过连续 1..min(3, maxCharges) 个障碍格（墙/箱/铁丝网/水泡/陷阱），
     * 落在紧随其后的首个界内空地（walkable、无泡、无陷阱）。
     */
    fun computeSpringJumpCount(fromRow: Int, fromCol: Int, dir: BotMoveDirection, maxCharges: Int): Int {
        if (dir == BotMoveDirection.NONE || maxCharges <= 0) return 0
        if (!inBounds(fromRow, fromCol)) return 0
        val limit = maxCharges.coerceAtMost(3)
        for (step in 1..(limit + 1)) {
            val r = fromRow + dir.dy * step
            val c = fromCol + dir.dx * step
            if (!inBounds(r, c)) return 0
            val isObstacle = !tileKindAt(r, c).walkable || hasBombAt(r, c) || hasObstacleAt(r, c)
            if (!isObstacle) {
                return step - 1
            }
            if (step > limit) return 0
        }
        return 0
    }

    /** 判定当前槽位站在当前格能否立即沿 `dir` 起跳（返回跨越格数 `1..3`，不可跳返回 `0`）。 */
    fun selfCanSpringJump(dir: BotMoveDirection): Int {
        if (!selfHasSeat || !selfIsAlive || selfIsTrapped || selfIsRiding || selfIsSpringJumping || selfRideAnimLockRemainingMs > 0L) {
            return 0
        }
        if (selfActiveItemKind != ActiveItemKind.SPRING || selfActiveItemCount <= 0) return 0
        return computeSpringJumpCount(selfGridRow, selfGridCol, dir, selfActiveItemCount)
    }

    val selfHasSeat: Boolean get() = slotHasSeat(selfSlotId)
    val selfIsAlive: Boolean get() = slotIsAlive(selfSlotId)
    val selfIsTrapped: Boolean get() = slotIsTrapped(selfSlotId)
    val selfPosX: Int get() = slotPosX(selfSlotId)
    val selfPosY: Int get() = slotPosY(selfSlotId)
    val selfGridRow: Int get() = slotGridRow(selfSlotId)
    val selfGridCol: Int get() = slotGridCol(selfSlotId)
    val selfBombCapacity: Int get() = slotBombCapacity(selfSlotId)
    val selfMaxBombCapacity: Int get() = slotMaxBombCapacity(selfSlotId)
    val selfActiveBombs: Int get() = slotActiveBombs(selfSlotId)
    val selfBombPower: Int get() = slotBombPower(selfSlotId)
    val selfMaxBombPower: Int get() = slotMaxBombPower(selfSlotId)
    val selfSpeedLevel: Int get() = slotSpeedLevel(selfSlotId)
    val selfMaxSpeedLevel: Int get() = slotMaxSpeedLevel(selfSlotId)
    val selfSpeedPxPerSec: Long get() = slotSpeedPxPerSec(selfSlotId)
    val selfIsRiding: Boolean get() = slotIsRiding(selfSlotId)
    val selfVehicleItemType: Int get() = slotVehicleItemType(selfSlotId)
    val selfCanPassBox: Boolean get() = slotCanPassBox(selfSlotId)
    val selfCannotEatItem: Boolean get() = slotCannotEatItem(selfSlotId)
    val selfCanKick: Boolean get() = slotCanKick(selfSlotId)
    val selfCanPunch: Boolean get() = slotCanPunch(selfSlotId)
    val selfHasShield: Boolean get() = slotHasShield(selfSlotId)
    val selfNeedleCount: Int get() = slotNeedleCount(selfSlotId)
    val selfActiveItemType: Int get() = slotActiveItemType(selfSlotId)
    val selfActiveItemKind: ActiveItemKind get() = slotActiveItemKind(selfSlotId)
    val selfActiveItemCount: Int get() = slotActiveItemCount(selfSlotId)
    val selfShieldRemainingMs: Long get() = slotShieldRemainingMs(selfSlotId)
    val selfIsShieldActive: Boolean get() = selfShieldRemainingMs > 0L
    val selfIsSpringJumping: Boolean get() = slotIsSpringJumping(selfSlotId)
    val selfSpringJumpRemainingMs: Long get() = slotSpringJumpRemainingMs(selfSlotId)
    val selfDartCooldownRemainingMs: Long get() = slotDartCooldownRemainingMs(selfSlotId)
    val selfInvulnRemainingMs: Long get() = slotInvulnRemainingMs(selfSlotId)
    val selfRideAnimLockRemainingMs: Long get() = slotRideAnimLockRemainingMs(selfSlotId)
    val selfTrappedRemainingMs: Long get() = slotTrappedRemainingMs(selfSlotId)
    val selfBombCooldownRemainingMs: Long get() = slotBombCooldownRemainingMs(selfSlotId)
    val selfFacingDir: BotMoveDirection get() = slotFacingDir(selfSlotId)
    val selfCanUseNeedleNow: Boolean
        get() = selfHasSeat &&
            selfIsAlive &&
            selfIsTrapped &&
            selfActiveItemKind == ActiveItemKind.NEEDLE &&
            selfActiveItemCount > 0
    val selfCanUseShieldNow: Boolean
        get() = selfHasSeat &&
            selfIsAlive &&
            !selfIsTrapped &&
            !selfIsSpringJumping &&
            selfRideAnimLockRemainingMs <= 0L &&
            !selfIsShieldActive &&
            selfActiveItemKind == ActiveItemKind.SHIELD &&
            selfActiveItemCount > 0
    val selfCanUseDartNow: Boolean
        get() = selfHasSeat &&
            selfIsAlive &&
            !selfIsTrapped &&
            !selfIsSpringJumping &&
            selfRideAnimLockRemainingMs <= 0L &&
            selfDartCooldownRemainingMs <= 0L &&
            selfActiveItemKind == ActiveItemKind.DART &&
            selfActiveItemCount > 0
    val selfCanPlaceBombNow: Boolean
        get() = selfHasSeat &&
            selfIsAlive &&
            !selfIsTrapped &&
            !selfIsSpringJumping &&
            selfRideAnimLockRemainingMs <= 0L &&
            selfActiveBombs < selfBombCapacity &&
            selfBombCooldownRemainingMs <= 0L &&
            inBounds(selfGridRow, selfGridCol) &&
            tileKindAt(selfGridRow, selfGridCol).walkable &&
            !hasBombAt(selfGridRow, selfGridCol)

    // ---- 活跃水泡零分配遍历 ----

    val bombCount: Int
    fun bombIdAt(index: Int): Int
    fun bombOwnerAt(index: Int): Int
    fun bombRowAt(index: Int): Int
    fun bombColAt(index: Int): Int
    fun bombPowerAt(index: Int): Int
    fun bombRemainingMsAt(index: Int): Long
    fun bombIsRemoteAt(index: Int): Boolean
    fun bombIsMovingAt(index: Int): Boolean = false
    fun bombLandingFuseMsAt(index: Int): Long = 2_000L

    // ---- 地面道具零分配遍历 ----

    val groundItemCount: Int
    fun groundItemSeqAt(index: Int): Int
    fun groundItemRowAt(index: Int): Int
    fun groundItemColAt(index: Int): Int
    fun groundItemTypeAt(index: Int): Int
    fun groundItemCategoryAt(index: Int): BattleItemCategory
}

/** AI 局内单帧意图输出。 */
data class BotBattleIntent(
    val move: BotMoveDirection = BotMoveDirection.NONE,
    val placeBomb: Boolean = false,
    val useActiveItem: Boolean = false,
    /** 方向型主动道具（飞镖/弹簧鞋）的目标方向；`NONE` 时回退至 `move` 或角色当前朝向。 */
    val activeItemDir: BotMoveDirection = BotMoveDirection.NONE,
)

/** 房间阶段只读快照。 */
data class BotRoomObservation(
    val selfSlotId: Int,
    val selfReady: Boolean,
    val selfColor: Int,
    val selfBomber: Int,
    val mapId: Int,
)

/** 房间阶段意图输出。 */
data class BotRoomIntent(
    val ready: Boolean? = null,
    val color: Int? = null,
    val bomber: Int? = null,
)

/** 可替换的房间阶段 AI 策略接口。 */
interface BotRoomBrain {
    fun decideRoom(obs: BotRoomObservation): BotRoomIntent = BotRoomIntent(ready = true)
}

/** 可替换的对局阶段 AI 策略接口。 */
interface BotBattleBrain {
    fun reset() {}

    /** 零分配对局决策入口。 */
    fun decideBattle(obs: BattleObservationView): BotBattleIntent
}

/** 组合大脑接口（模块化 AI 的统一替换边界）。 */
interface BotBrain : BotRoomBrain, BotBattleBrain {
    val id: String
}

/** AI 策略工厂注册表：按字符串 ID 创建可替换大脑实例。 */
object BotBrainRegistry {
    const val DEFAULT_BRAIN_ID = "dummy"

    private val factories = ConcurrentHashMap<String, () -> BotBrain>()

    init {
        register(DEFAULT_BRAIN_ID) { DummyBotBrain() }
        register(BasicBotBrain.BRAIN_ID) { BasicBotBrain() }
        register(TacticalBotBrain.BRAIN_ID) { TacticalBotBrain() }
    }

    fun register(id: String, factory: () -> BotBrain) {
        factories[id.lowercase()] = factory
    }

    fun create(id: String = DEFAULT_BRAIN_ID): BotBrain {
        val factory = factories[id.lowercase()]
            ?: throw IllegalArgumentException("Unknown bot brain '$id', available: ${registeredIds().sorted()}")
        return factory()
    }

    fun exists(id: String): Boolean = factories.containsKey(id.lowercase())

    fun registeredIds(): Set<String> = factories.keys.toSet()
}

/**
 * 单机版虚拟 Bot 档案工厂（纯内存，不落盘，userId 号段 900001..900099）。
 *
 * 保证不同槽位的 userId 低 8 位唯一，避免 UDP 校验头 `(sessionKey & 0xFF) ^ (userId & 0xFF)` 冲突。
 */
object BotCatalog {
    const val BASE_BOT_USER_ID = 900_000

    private val defaultBombers = listOf(
        CharacterType.Dao.value,
        CharacterType.Diz.value,
        CharacterType.Moss.value,
        CharacterType.Melvin.value,
        CharacterType.Marid.value,
        CharacterType.Boz.value,
        CharacterType.Ike.value,
    )

    fun createProfile(
        slotIndex: Int,
        bomber: Int? = null,
        name: String? = null,
        level: Int = 5,
    ): PlayerProfile {
        val idx = slotIndex.coerceIn(0, 99)
        val userId = BASE_BOT_USER_ID + idx + 1
        val charName = name?.takeIf { it.isNotBlank() } ?: "Bot${idx + 1}"
        val chosenBomber = bomber ?: defaultBombers[idx % defaultBombers.size]
        return PlayerProfile(
            userId = userId,
            username = charName.lowercase(),
            charName = charName,
            level = level.coerceAtLeast(1),
            bomber = chosenBomber,
        )
    }
}
