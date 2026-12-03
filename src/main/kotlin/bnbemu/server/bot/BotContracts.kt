package bnbemu.server.bot

import bnbemu.data.BattleItemCategory
import bnbemu.data.TileKind
import bnbemu.domain.CharacterType
import bnbemu.domain.PlayerProfile
import java.util.concurrent.ConcurrentHashMap

/**
 * 角色移动方向（映射到 CA.exe `CBomber` 步行/待机动作编号）：
 * - 方向序号（`sub_45B831` / `sub_4618B1`）：`0=LEFT, 1=UP, 2=RIGHT, 3=DOWN`
 * - 步行动作（`20..23`）：`20 + dir`（注意 `4..11` 为骑乘态，非骑乘时 `sub_4618B1` 会整包丢弃）
 * - 待机动作（`12..15`）：`12 + dir`（`sub_463F17` 停步时 `action - 8`）
 */
enum class BotMoveDirection(val dx: Int, val dy: Int, val moveAction: Int, val idleAction: Int) {
    NONE(0, 0, moveAction = 15, idleAction = 15),
    LEFT(-1, 0, moveAction = 20, idleAction = 12),
    UP(0, -1, moveAction = 21, idleAction = 13),
    RIGHT(1, 0, moveAction = 22, idleAction = 14),
    DOWN(0, 1, moveAction = 23, idleAction = 15),
}

/** 局内只读槽位快照，供 AI 决策模块消费（零 Netty / 协议依赖）。 */
data class ObservedSlot(
    val slotId: Int,
    val teamId: Int,
    val isSelf: Boolean,
    val isAlive: Boolean,
    val isTrapped: Boolean,
    val posX: Int,
    val posY: Int,
    val gridRow: Int,
    val gridCol: Int,
    val bombCapacity: Int = 1,
    val activeBombs: Int = 0,
    val bombPower: Int = 1,
    val speedPxPerSec: Long = 140L,
)

/** 局内只读水泡快照。 */
data class ObservedBomb(
    val bombId: Int,
    val ownerSlotId: Int,
    val gridRow: Int,
    val gridCol: Int,
    val power: Int,
    val remainingMs: Long,
    val isRemote: Boolean = false,
)

/** 局内只读地面道具快照。 */
data class ObservedItem(
    val itemSeq: Int,
    val gridRow: Int,
    val gridCol: Int,
    val itemType: Int,
    val category: BattleItemCategory,
)

/** 局内单帧感知快照（完全不可变、零协议依赖，可安全跨线程传递）。 */
data class BotBattleObservation(
    val nowMs: Long,
    val elapsedMs: Long,
    val mapId: Int,
    val selfSlotId: Int,
    val selfTeamId: Int,
    val slots: List<ObservedSlot>,
    val bombs: List<ObservedBomb>,
    val boardRows: Int = 13,
    val boardCols: Int = 15,
    /** 行主序 `boardRows * boardCols` 精细地形表。 */
    val tiles: List<TileKind> = emptyList(),
    /** 当前棋盘上的地面道具快照列表。 */
    val groundItems: List<ObservedItem> = emptyList(),
    /**
     * 行主序 `boardRows * boardCols` 逐格危险时间图（毫秒）：
     * - `-1`：当前安全；
     * - `0`：当前正在燃烧或本帧即爆；
     * - `> 0`：距最早水柱（含连锁引爆传导）到达该格的剩余毫秒数。
     */
    val dangerTimeMs: List<Int> = emptyList(),
) {
    val self: ObservedSlot? get() = slots.firstOrNull { it.slotId == selfSlotId }

    fun inBounds(row: Int, col: Int): Boolean = row in 0 until boardRows && col in 0 until boardCols

    fun tileKindAt(row: Int, col: Int): TileKind {
        if (!inBounds(row, col)) return TileKind.WALL
        return tiles.getOrElse(row * boardCols + col) { TileKind.EMPTY }
    }

    fun isCellBlocked(row: Int, col: Int): Boolean =
        !inBounds(row, col) || !tileKindAt(row, col).walkable

    fun isSolidWall(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.WALL

    fun isDestructible(row: Int, col: Int): Boolean = tileKindAt(row, col).destructible

    fun isMovableBox(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.MOVABLE_BOX

    fun isPassableHide(row: Int, col: Int): Boolean = tileKindAt(row, col) == TileKind.PASSABLE_HIDE

    fun hasBombAt(row: Int, col: Int): Boolean =
        bombs.any { it.gridRow == row && it.gridCol == col }

    fun isWalkableCell(row: Int, col: Int): Boolean =
        !isCellBlocked(row, col) && !hasBombAt(row, col)

    fun dangerAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return 0
        val idx = row * boardCols + col
        return dangerTimeMs.getOrElse(idx) { -1 }
    }

    fun isOnFlame(row: Int, col: Int): Boolean = dangerAt(row, col) == 0

    fun isSafeNow(row: Int, col: Int): Boolean = dangerAt(row, col) < 0

    fun itemAt(row: Int, col: Int): ObservedItem? =
        groundItems.firstOrNull { it.gridRow == row && it.gridCol == col }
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
    fun decideBattle(obs: BotBattleObservation): BotBattleIntent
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
