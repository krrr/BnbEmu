package bnbemu.server

import bnbemu.data.MapCatalog
import bnbemu.data.MapCell
import bnbemu.domain.PlayerProfile
import bnbemu.netty.ClientSocket
import bnbemu.netty.PKT
import bnbemu.packet.SquareMoveEntry
import bnbemu.packet.SquareMoveSync
import bnbemu.packet.SquarePlayerEnter
import bnbemu.packet.SquarePlayerLeave
import bnbemu.service.PlayerService
import java.util.concurrent.ConcurrentHashMap

/** 广场最大槽位数：客户端 CSquareStage 构造 (0x00641F33) 分配 220 (0xDC) 个玩家槽。 */
const val MAX_SQUARE_SLOTS = 220

/** 默认广场地图名与主题名（对应 resource/fx/Map/Square01.bin 与 resource/fx/Theme/Square.bin）。 */
const val DEFAULT_SQUARE_MAP = "Square01"
const val DEFAULT_SQUARE_THEME = "Square"

/**
 * 广场内在线玩家实体（绑定 0..219 广场槽位与当前像素坐标/朝向）。
 *
 * 坐标约定（CA.exe `sub_640D09` -> `sub_535DB5`）：
 * - S→C op 353 / 355 携带 `posX` / `posY`（像素坐标），客户端除以 40 转为格坐标 `(col, row)`；
 * - C→S op 370 / S→C op 357 携带 `slot, dir, x, y`（像素坐标，8B 经 ssdEncode 混淆）。
 */
data class SquarePlayer(
    val slot: Int,
    val userId: Int,
    val client: ClientSocket?,
    @Volatile var posX: Int,
    @Volatile var posY: Int,
    @Volatile var dir: Int = 0,
    @Volatile var status: Int = 0,
    @Volatile var extraId: Int = 0,
    @Volatile var extraParam: Int = 0,
) {
    val profile: PlayerProfile?
        get() = PlayerService.findByUserId(userId)
}

/**
 * 广场大地图运行时状态（挂在 [Channel.square] 下，随频道生命周期重置）。
 */
class SquareWorld(
    val mapName: String = DEFAULT_SQUARE_MAP,
    val themeName: String = DEFAULT_SQUARE_THEME,
) {
    private val playersBySlot = ConcurrentHashMap<Int, SquarePlayer>()

    /** 默认出生格：优先读取 `MapCatalog.byName["Square01"]` 的出生点，兜底 `(row=17, col=24)`。 */
    val defaultSpawnCell: MapCell
        get() = MapCatalog.byName[mapName]?.spawns?.firstOrNull()
            ?: MapCell(row = 17, col = 24)

    /** 默认出生像素坐标 `(col * 40, row * 40)`。 */
    val defaultSpawnPixel: Pair<Int, Int>
        get() = defaultSpawnCell.let { (it.col * 40) to (it.row * 40) }

    /** 当前广场内全部玩家（按槽位升序）。 */
    val players: List<SquarePlayer>
        get() = playersBySlot.values.sortedBy { it.slot }

    fun findBySlot(slot: Int): SquarePlayer? = playersBySlot[slot]

    fun findByClient(client: ClientSocket): SquarePlayer? =
        playersBySlot.values.firstOrNull { it.client === client }

    fun findByUserId(userId: Int): SquarePlayer? =
        playersBySlot.values.firstOrNull { it.userId == userId }

    /**
     * 玩家进入广场：若该 userId 已在广场则复用原槽位并更新连接引用，
     * 否则分配最小空闲槽位 (0..219)，并向其他广场玩家广播 S→C op 355 [SquarePlayerEnter]。
     */
    @Synchronized
    fun enter(client: ClientSocket, profile: PlayerProfile): SquarePlayer {
        val existing = playersBySlot.values.firstOrNull { it.userId == profile.userId }
        val (spawnX, spawnY) = defaultSpawnPixel
        val player = if (existing != null) {
            existing.copy(client = client).also { playersBySlot[it.slot] = it }
        } else {
            val slot = (0 until MAX_SQUARE_SLOTS).firstOrNull { !playersBySlot.containsKey(it) }
                ?: error("广场槽位已满 (max=$MAX_SQUARE_SLOTS)")
            SquarePlayer(
                slot = slot,
                userId = profile.userId,
                client = client,
                posX = spawnX,
                posY = spawnY,
            ).also { playersBySlot[slot] = it }
        }
        broadcast(SquarePlayerEnter(player), exclude = client)
        return player
    }

    /**
     * 玩家离开广场：移除槽位并向其他广场玩家广播 S→C op 356 [SquarePlayerLeave]。
     */
    @Synchronized
    fun leave(client: ClientSocket): SquarePlayer? {
        val existing = findByClient(client) ?: return null
        playersBySlot.remove(existing.slot)
        broadcast(SquarePlayerLeave(existing.slot), exclude = client)
        return existing
    }

    /**
     * 更新玩家位置/朝向并向其他广场玩家广播 S→C op 357 [SquareMoveSync]。
     */
    fun updateMove(
        sender: ClientSocket,
        slot: Int,
        dir: Int,
        x: Int,
        y: Int,
    ): SquarePlayer? {
        val player = playersBySlot[slot] ?: findByClient(sender) ?: return null
        player.dir = dir
        player.posX = x
        player.posY = y
        broadcast(
            SquareMoveSync(listOf(SquareMoveEntry(slot = player.slot, dir = dir, x = x, y = y))),
            exclude = sender,
        )
        return player
    }

    /** 向广场内所有在线连接广播封包（可排除发送者自身）。 */
    fun broadcast(pkt: PKT, exclude: ClientSocket? = null) {
        for (p in playersBySlot.values) {
            val c = p.client ?: continue
            if (c === exclude || !c.isConnected) continue
            c send pkt
        }
    }

    /** 清空广场内全部玩家。 */
    @Synchronized
    fun clear() {
        playersBySlot.clear()
    }
}
