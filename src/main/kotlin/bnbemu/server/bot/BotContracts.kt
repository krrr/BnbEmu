package bnbemu.server.bot

import bnbemu.data.BattleItemCategory
import bnbemu.data.TileKind
import bnbemu.domain.CharacterType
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

    fun inBounds(row: Int, col: Int): Boolean = row in 0 until boardRows && col in 0 until boardCols

    fun tileKindAt(row: Int, col: Int): TileKind

    fun isCellBlocked(row: Int, col: Int): Boolean =
        !inBounds(row, col) || !tileKindAt(row, col).walkable

    fun isSolidWall(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.WALL

    fun isDestructible(row: Int, col: Int): Boolean = tileKindAt(row, col).destructible

    fun isMovableBox(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.MOVABLE_BOX

    fun isPassableHide(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.PASSABLE_HIDE

    fun hasBombAt(row: Int, col: Int): Boolean

    fun isWalkableCell(row: Int, col: Int): Boolean =
        !isCellBlocked(row, col) && !hasBombAt(row, col)

    /** 逐格危险时间（ms）：`-1` 安全，`0` 当前燃烧或同帧即爆，`>0` 距最早水柱（含连锁）剩余毫秒。 */
    fun dangerAt(row: Int, col: Int): Int

    fun isOnFlame(row: Int, col: Int): Boolean = dangerAt(row, col) == 0

    fun isSafeNow(row: Int, col: Int): Boolean = dangerAt(row, col) < 0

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
    fun slotActiveBombs(slotId: Int): Int
    fun slotBombPower(slotId: Int): Int
    fun slotSpeedPxPerSec(slotId: Int): Long
    fun slotIsRiding(slotId: Int): Boolean = false
    fun slotVehicleItemType(slotId: Int): Int = -1

    val selfHasSeat: Boolean get() = slotHasSeat(selfSlotId)
    val selfIsAlive: Boolean get() = slotIsAlive(selfSlotId)
    val selfIsTrapped: Boolean get() = slotIsTrapped(selfSlotId)
    val selfPosX: Int get() = slotPosX(selfSlotId)
    val selfPosY: Int get() = slotPosY(selfSlotId)
    val selfGridRow: Int get() = slotGridRow(selfSlotId)
    val selfGridCol: Int get() = slotGridCol(selfSlotId)
    val selfBombCapacity: Int get() = slotBombCapacity(selfSlotId)
    val selfActiveBombs: Int get() = slotActiveBombs(selfSlotId)
    val selfBombPower: Int get() = slotBombPower(selfSlotId)
    val selfSpeedPxPerSec: Long get() = slotSpeedPxPerSec(selfSlotId)
    val selfIsRiding: Boolean get() = slotIsRiding(selfSlotId)
    val selfVehicleItemType: Int get() = slotVehicleItemType(selfSlotId)

    // ---- 活跃水泡零分配遍历 ----

    val bombCount: Int
    fun bombIdAt(index: Int): Int
    fun bombOwnerAt(index: Int): Int
    fun bombRowAt(index: Int): Int
    fun bombColAt(index: Int): Int
    fun bombPowerAt(index: Int): Int
    fun bombRemainingMsAt(index: Int): Long
    fun bombIsRemoteAt(index: Int): Boolean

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
