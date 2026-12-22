package bnbemu.server

import bnbemu.data.MapCatalog
import bnbemu.domain.AppearanceRules
import bnbemu.domain.DEFAULT_LEVEL
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.domain.PlayerProfile
import bnbemu.netty.ClientSocket
import bnbemu.netty.NettyServer
import bnbemu.netty.PKT
import bnbemu.packet.EN_CHANNELS
import bnbemu.packet.lobby.JoinSessionResult
import bnbemu.packet.lobby.RoomDetailSlot
import bnbemu.packet.lobby.RoomEntry
import bnbemu.packet.lobby.RoomList
import bnbemu.packet.lobby.RosterEntry
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.packet.lobby.SessionEntry
import bnbemu.packet.lobby.SessionList
import bnbemu.server.bot.BotCatalog
import bnbemu.service.PlayerService
import bnbemu.service.player
import bnbemu.utils.RoomConfig
import bnbemu.utils.ServerConfig

/**
 * 频道内在线用户条目。
 *
 * 单机版同一时刻最多只有 1 名真人玩家在线，绑定其 [userId] 与可选 TCP 连接 [client]；
 * 生成 [SessionEntry] / [RosterEntry] 时实时读取 [PlayerService] 中的最新档案，
 * 确保升级、改名、穿脱名牌等变更无需手动同步缓存即可生效。
 */
data class ChannelUser(
    val userId: Int,
    val client: ClientSocket? = null,
    val fallbackName: String = "",
    val fallbackLevel: Int = DEFAULT_LEVEL,
    val grade: Int = 0,
    val state2: Int = 0,
) {
    val profile: PlayerProfile?
        get() = PlayerService.findByUserId(userId)

    val charName: String
        get() = profile?.charName?.ifBlank { fallbackName } ?: fallbackName.ifBlank { "Player" }

    val level: Int
        get() = profile?.level ?: fallbackLevel

    val nameplate: Int
        get() = profile?.let { AppearanceRules.namePlateStyle(it) } ?: 0

    fun toSessionEntry(): SessionEntry = SessionEntry(
        name = charName,
        level = level,
        listItemBg = nameplate,
        grade = grade,
        state2 = state2,
    )

    fun toRosterEntry(): RosterEntry = RosterEntry(
        name = charName,
        accountId = userId,
    )
}

/**
 * 频道固定预置的 Bot PvP 房间模板（轻量占位，玩家实际进入时再按需创建真实 [Room] 实例）。
 *
 * 阵营与槽位布局：
 * - 槽 `0`：始终预留给真人玩家（加入后在 0 号位、设为房主 `FLAG_CHIEF`、分配 A 队颜色 [teamAColor]）；
 * - 槽 `1 until teamSize`：`teamSize - 1` 个 A 队（队友）服务端 Bot；
 * - 槽 `teamSize until teamSize * 2`：`teamSize` 个 B 队（敌方）服务端 Bot；
 * - 槽 `teamSize * 2 until MAX_SESSION_SLOTS`：封闭槽位（`FLAG_CLOSED`）。
 */
data class PresetBotRoom(
    val roomId: Int,
    val handle: Int,
    val name: String,
    val teamSize: Int,
    val mapId: Int = RoomConfig.DEFAULT_MAP_ID,
    val themeId: Int = MapCatalog.ref(mapId)?.themeId ?: 0,
    val teamAColor: Int = TEAM_A_COLOR,
    val teamBColor: Int = TEAM_B_COLOR,
) {
    init {
        require(teamSize in 1..(MAX_SESSION_SLOTS / 2)) {
            "PresetBotRoom teamSize 必须在 1..${MAX_SESSION_SLOTS / 2} 之间，当前=$teamSize"
        }
    }

    val allyBotCount: Int get() = teamSize - 1
    val enemyBotCount: Int get() = teamSize
    val botCount: Int get() = allyBotCount + enemyBotCount
    val maxPlayers: Int get() = teamSize * 2
    val closedSlots: Int get() = MAX_SESSION_SLOTS - maxPlayers

    /** 大厅房间列表条目（玩家尚未进入前显示 `botCount / maxPlayers`）。 */
    fun toRoomEntry(): RoomEntry = RoomEntry(
        roomId = roomId,
        handle = handle,
        name = name,
        hasPassword = false,
        isPlaying = false,
        curPlusClosed = botCount + closedSlots,
        closedSlots = closedSlots,
        maxPlusClosed = MAX_SESSION_SLOTS,
        sessionType = SESSION_TYPE_NORMAL,
        mapId = mapId,
    )

    /** 玩家尚未进入时的房间详情预览槽位（0 号位空出留给玩家，1..botCount 显示对应 Bot）。 */
    fun previewDetailSlots(): List<RoomDetailSlot?> = List(MAX_SESSION_SLOTS) { slotIdx ->
        if (slotIdx in 1..botCount) {
            val bot = BotCatalog.createProfile(
                slotIndex = slotIdx,
                bomber = ServerConfig.current.room.autoBotBomber,
            )
            RoomDetailSlot(
                name = bot.charName,
                level = bot.level,
                playState = 0,
                chief = if (slotIdx == 1) 1 else 0,
            )
        } else {
            null
        }
    }

    companion object {
        const val TEAM_A_COLOR = 0
        const val TEAM_B_COLOR = 3
    }
}

/**
 * 单机版频道实例（定位类比 [Room]）：
 *
 * - 永远只有一个活跃频道（[Channel.current]）、最多一个活跃房间（[activeRoom]）、
 *   同一时刻最多一名真人玩家在线（[onlineUser]）；
 * - 固定预置 Bot PvP 房间列表（[presetRooms]：Bot 1v1 / 2v2 / 3v3 / 4v4），玩家实际进入时再创建真实 [Room]；
 * - 统一维护当前频道的**房间列表**（[rooms] / [roomEntries]）与**在线用户列表**
 *   （[onlineUsers] / [sessionEntries] / [rosterEntries]）；
 * - 作为 [SessionEntry] 与 [SessionList]（以及 [RosterEntry] / [RoomEntry]）的唯一事实来源。
 */
class Channel(
    val name: String = EN_CHANNELS.first().name,
    val channelId: Int = EN_CHANNELS.first().mapNo,
    val maxCount: Int = EN_CHANNELS.first().maxCount,
    val presetRooms: List<PresetBotRoom> = DEFAULT_PRESET_BOT_ROOMS,
) {
    /** 当前频道是否为广场大地图频道（Town=0x78 / SquareCompat=0x50）。 */
    val isSquare: Boolean
        get() = channelId == CHANNEL_ID_TOWN || channelId == CHANNEL_ID_SQUARE_COMPAT

    /** 当前频道的广场大地图运行时状态。 */
    val square: SquareWorld = SquareWorld()
    // ========================================================================
    // 在线用户列表（单机版最多 1 名真人玩家，SessionEntry / SessionList 唯一事实来源）
    // ========================================================================

    /** 当前频道在线的唯一真人玩家（未登录或已断线时为 null）。 */
    var onlineUser: ChannelUser? = null
        private set

    /** 当前频道在线用户列表只读视图（0 或 1 人）。 */
    val onlineUsers: List<ChannelUser>
        get() = listOfNotNull(onlineUser)

    /** 当前频道在线人数（0 或 1）。 */
    val onlineCount: Int
        get() = if (onlineUser != null) 1 else 0

    /**
     * 登记真人玩家进入当前频道（单机版直接替换为当前唯一在线玩家）。
     */
    fun enterUser(
        profile: PlayerProfile,
        client: ClientSocket? = null,
        grade: Int = 0,
        state2: Int = 0,
    ): ChannelUser {
        val user = ChannelUser(
            userId = profile.userId,
            client = client,
            fallbackName = profile.charName,
            fallbackLevel = profile.level,
            grade = grade,
            state2 = state2,
        )
        onlineUser = user
        return user
    }

    /**
     * 通过客户端连接登记在线玩家（若 [profile] 未传则从 [ClientSocket.player] 读取）。
     */
    fun enterUser(
        client: ClientSocket,
        profile: PlayerProfile? = client.player,
        grade: Int = 0,
        state2: Int = 0,
    ): ChannelUser? {
        val resolved = profile ?: return null
        return enterUser(resolved, client, grade, state2)
    }

    /**
     * 确保已绑定玩家的连接已登记在当前频道在线列表中（便于直接发大厅请求或单测跳过 op 7）。
     */
    fun ensureUser(client: ClientSocket): ChannelUser? {
        val profile = client.player ?: return onlineUser
        val existing = onlineUser
        if (existing != null && existing.userId == profile.userId && existing.client === client) {
            return existing
        }
        return enterUser(profile, client)
    }

    /**
     * 仅当断开的连接 [client] 就是当前在线玩家绑定的连接时移除，
     * 避免登录短连线或商城连线关闭时误清活跃频道玩家。
     */
    fun leaveUser(client: ClientSocket): Boolean {
        val existing = onlineUser ?: return false
        if (existing.client !== client) return false
        onlineUser = null
        return true
    }

    /** 清空当前频道在线用户列表。 */
    fun clearUsers() {
        onlineUser = null
    }

    /** 按角色名（忽略大小写）在当前频道在线用户中查找。 */
    fun findOnlineUser(charName: String): ChannelUser? =
        onlineUser?.takeIf { it.charName.equals(charName, ignoreCase = true) }

    /**
     * 生成当前频道在线用户的 [SessionEntry] 列表（[SessionEntry] 唯一事实来源）。
     */
    fun sessionEntries(): List<SessionEntry> = onlineUsers.map { it.toSessionEntry() }

    /**
     * 构建 S→C op 72 [SessionList] 封包（[SessionList] 唯一事实来源）。
     */
    fun sessionListPacket(): PKT = SessionList(sessionEntries())

    /**
     * 生成当前频道在线用户的 [RosterEntry] 列表（供 S→C op 81 [JoinSessionResult]）。
     */
    fun rosterEntries(): List<RosterEntry> = onlineUsers.map { it.toRosterEntry() }

    /**
     * 构建 S→C op 81 [JoinSessionResult] 名册封包。
     */
    fun rosterPacket(): PKT = JoinSessionResult(rosterEntries())

    // ========================================================================
    // 频道房间列表（单机版最多 1 个活跃房间，与 Room.current 共享同一事实源）
    // ========================================================================

    /** 当前频道内唯一活跃房间（不在房间内时为 null）。 */
    var activeRoom: Room? = null
        private set

    /** 当前频道房间列表只读视图（0 或 1 个房间）。 */
    val rooms: List<Room>
        get() = listOfNotNull(activeRoom)

    /** 进入/注册新房间：先销毁可能残留的旧房间再替换，返回新实例。 */
    fun enterRoom(room: Room = Room()): Room {
        val prev = activeRoom
        if (prev !== room) {
            prev?.destroy()
            activeRoom = room
        }
        return room
    }

    /** 离开并销毁当前频道的活跃房间（若存在）。 */
    fun leaveRoom() {
        activeRoom?.destroy()
        activeRoom = null
    }

    /**
     * 仅当 [client] 属于当前房间槽位时销毁房间（避免登录短连线或无关连接断开误伤活跃房间）。
     * 当 [allowUnbound] 为 true 且房间未绑定任何客户端连接时也会清理（用于切回大厅的测试或兜底路径）。
     */
    fun leaveRoomIfMember(client: ClientSocket, allowUnbound: Boolean = false): Boolean {
        val room = activeRoom ?: return false
        val matchesClient = room.slots.any { it.humanClient === client }
        val unboundRoom = allowUnbound && room.slots.none { it.humanClient != null }
        if (!matchesClient && !unboundRoom) return false
        room.destroy()
        activeRoom = null
        return true
    }

    /** 按房号查找当前频道内的真实活跃房间。 */
    fun findRoom(sessionId: Int): Room? = activeRoom?.takeIf { it.sessionId == sessionId }

    /** 按房号查找预置 Bot PvP 房间模板。 */
    fun findPresetRoom(roomId: Int): PresetBotRoom? = presetRooms.firstOrNull { it.roomId == roomId }

    /**
     * 玩家加入预置 Bot PvP 房间：按需创建真实 [Room] 实例，将玩家固定放在 0 号位并分配 A 队，
     * 其余槽位填充 `teamSize - 1` 个 A 队 Bot 与 `teamSize` 个 B 队 Bot，超出人数上限的槽位封闭。
     */
    fun joinPresetBotRoom(
        preset: PresetBotRoom,
        client: ClientSocket,
        requestedBombers: List<Int> = emptyList(),
    ): Room {
        val roomLoop = runCatching { client.ch.eventLoop() }.getOrElse { NettyServer.workerGroup.next() }
        val room = enterRoom(Room(executor = roomLoop)).apply {
            sessionId = preset.roomId
            sessionMode = 1
            sessionType = SESSION_TYPE_NORMAL
            ruleId = 0
            name = preset.name
            password = ""
            localBombers = requestedBombers
            themeId = preset.themeId
            mapId = preset.mapId
            activeMapId = preset.mapId
        }
        room.setupPresetBotPvpSlots(
            player = client.player,
            client = client,
            requestedBombers = requestedBombers,
            teamSize = preset.teamSize,
            teamAColor = preset.teamAColor,
            teamBColor = preset.teamBColor,
        )
        return room
    }

    /**
     * 生成当前频道房间列表对应的 [RoomEntry] 列表（供 S→C op 87 [RoomList]）：
     * - 包含全部预置 Bot PvP 房间（若当前活跃房间正好对应某个预置房，则以实时 [RoomEntry] 覆盖该条）；
     * - 若玩家自建了非预置房（如房号 75），追加在列表末尾。
     */
    fun roomEntries(): List<RoomEntry> {
        val active = activeRoom
        val activeEntry = active?.toRoomEntry(defaultHandle = onlineUser?.userId)
        val entries = ArrayList<RoomEntry>(presetRooms.size + 1)
        var activeMatchedPreset = false
        for (preset in presetRooms) {
            if (activeEntry != null && activeEntry.roomId == preset.roomId) {
                entries += activeEntry
                activeMatchedPreset = true
            } else {
                entries += preset.toRoomEntry()
            }
        }
        if (activeEntry != null && !activeMatchedPreset) {
            entries += activeEntry
        }
        return entries
    }

    /** 构建 S→C op 87 [RoomList] 封包。 */
    fun roomListPacket(compress: Boolean = true): PKT = RoomList(roomEntries(), compress = compress)

    /** 清理频道内全部运行时状态（销毁活跃房间、清空广场并清空在线用户）。 */
    fun clear() {
        leaveRoom()
        square.clear()
        clearUsers()
    }

    companion object {
        /** 广场大地图频道 mapNo：Town (0x78 = 120) / SquareCompat (0x50 = 80)。 */
        const val CHANNEL_ID_TOWN = 0x78
        const val CHANNEL_ID_SQUARE_COMPAT = 0x50
        /**
         * 频道固定预置的 4 个 Bot PvP 房间（按 1v1 / 2v2 / 3v3 / 4v4 排列）。
         *
         * CA.exe 中 `roomId < 50` 显示为特殊房 `S01..S50`，`roomId >= 50` 显示为普通房 `001..`，
         * 因此从 `50` 起编排（界面显示 `001` / `002` / `003` / `004`）。
         */
        val DEFAULT_PRESET_BOT_ROOMS: List<PresetBotRoom> = listOf(
            PresetBotRoom(roomId = 50, handle = 1050, name = "Bot 1v1", teamSize = 1),
            PresetBotRoom(roomId = 51, handle = 1051, name = "Bot 2v2", teamSize = 2),
            PresetBotRoom(roomId = 52, handle = 1052, name = "Bot 3v3", teamSize = 3),
            PresetBotRoom(roomId = 53, handle = 1053, name = "Bot 4v4", teamSize = 4),
        )

        /** 当前唯一活跃频道（单机版永远只有一个活跃频道）。 */
        var current: Channel = Channel()
            private set

        /** 切换/进入新频道（先清理旧频道状态），并返回新实例。 */
        fun enter(channel: Channel = Channel()): Channel {
            val prev = current
            if (prev !== channel) {
                prev.clear()
                current = channel
            }
            return channel
        }

        /**
         * 按 `ReqConnectToSvr` 传入的 `(channelId, index)` 解析频道元数据并切换 [current]。
         * 找不到匹配项时回落首个默认频道。
         */
        fun enterByChannelId(channelId: Int, index: Int = 0): Channel {
            val matched = EN_CHANNELS.filter { it.mapNo == channelId }.getOrNull(index)
                ?: EN_CHANNELS.first()
            return enter(
                Channel(
                    name = matched.name,
                    channelId = matched.mapNo,
                    maxCount = matched.maxCount,
                )
            )
        }

        /** 重置当前频道为默认初始空状态（用于停机清理与测试隔离）。 */
        fun reset(): Channel = enter(Channel())
    }
}
