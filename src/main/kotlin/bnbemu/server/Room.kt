package bnbemu.server

import bnbemu.server.bot.BotBattleRunner
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotCatalog
import bnbemu.server.bot.BotRoomObservation
import bnbemu.server.sim.SimConfig
import bnbemu.data.MapCatalog
import bnbemu.data.MapRef
import bnbemu.domain.CharacterRules
import bnbemu.domain.CharacterType
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.domain.PlayerProfile
import bnbemu.netty.BattleUdpBridge
import bnbemu.netty.ClientSocket
import bnbemu.netty.NettyServer.workerGroup
import bnbemu.netty.PKT
import bnbemu.packet.ClientStage
import bnbemu.packet.battle.BackToRoom
import bnbemu.packet.battle.GameResultSlotSnapshot
import bnbemu.packet.battle.serverClockMs
import bnbemu.packet.battle.WINNER_TEAM_AI
import bnbemu.packet.battle.WINNER_TEAM_HUMAN
import bnbemu.packet.lobby.RoomEntry
import bnbemu.packet.lobby.SESSION_TYPE_BATTLE
import bnbemu.packet.lobby.SESSION_TYPE_MONSTER
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.packet.lobby.SESSION_TYPE_PRACTICE
import bnbemu.packet.lobby.SESSION_TYPE_REVIVAL
import bnbemu.packet.room.PracticeSetSlotAI
import bnbemu.packet.room.PracticeSlotReady
import bnbemu.packet.room.RemovePlayer
import bnbemu.packet.room.SelectColor
import bnbemu.packet.room.SetPlayer
import bnbemu.packet.room.SetPlayerReadyResult
import bnbemu.packet.room.SetSlotState
import bnbemu.packet.room.SlotBomber
import bnbemu.packet.user.UserDynamicInfoValue
import bnbemu.service.PlayerService
import bnbemu.service.humanProfile
import bnbemu.service.player
import bnbemu.service.protocolProfile
import bnbemu.utils.ServerConfig
import io.netty.channel.EventLoop
import org.tinylog.kotlin.Logger
import kotlin.random.Random

/* 单机版房间实例（每房间单线程 Actor，所有状态读写与战斗定时器均串行运行于所属 [executor] EventLoop）。 */
class Room(
    val executor: EventLoop = workerGroup.next(),
) {
    /** 断言当前调用位于本房间专属 [executor] 事件循环内，防止跨线程无锁读写。 */
    fun assertInEventLoop() {
        check(executor.inEventLoop()) {
            "Room 操作必须在所属 EventLoop 内执行，当前线程=${Thread.currentThread().name}"
        }
    }

    /**
     * 投递任务到本房间的单线程 Actor 邮箱（[executor]）：
     * - 已在所属 EventLoop 内时直接同步执行；
     * - 否则通过 [executor.execute] 异步串行入队。
     */
    fun post(block: () -> Unit) {
        if (executor.inEventLoop()) {
            block()
        } else {
            executor.execute(block)
        }
    }

    val slots = Array(MAX_SESSION_SLOTS) { Slot() }
    var mapId = 89

    /** 当前对局实际加载的棋盘 mapId（怪物模式换盘推进 1→2→3 时随小关递增，而 [mapId] 保持第 1 小关不变）。 */
    var activeMapId = mapId
    var themeId = 0

    /** 默认战斗配置；每次开局创建 [BattleSession] 时传入快照。 */
    val battleConfig = ServerConfig.current.battle.copy()

    /** 当前活跃的战斗会话；仅在进入战斗（[startGame]）时创建，回到房间（[backToRoom]）或销毁房间（[destroy]）时销毁并置 null。 */
    var battle: BattleSession? = null
        private set

    var sessionId = DEFAULT_SESSION_ID

    /** sub_517233 的 a4: 0 = 练习 / AI 房, 1 = 普通房 */
    var sessionMode = 0

    /** a5 房型: 15 = 练习房, 0 = 普通房, 14 = 怪物模式, 16 = 激战模式; 需原样回显到 S→C op 83 */
    var sessionType = SESSION_TYPE_PRACTICE

    /** sub_516C5A 按房型查表算出的规则 id: 15 → 66, 0 → 0 */
    var ruleId = 66

    /** 房间名 / 密码明文 (线上是 EncodeCipherStr 的 3 度混淆串) */
    var name = ""
    var password = ""

    /** 每个本地玩家一个 bomber id, 长度 = 玩家数 */
    var localBombers: List<Int> = emptyList()

    val mode: RoomMode
        get() = RoomMode.fromSession(sessionMode, sessionType)

    val isAIBattle: Boolean
        get() = mode == RoomMode.AI_BATTLE

    val isMonsterMode: Boolean
        get() = mode == RoomMode.MONSTER

    val isNormalPvp: Boolean
        get() = mode == RoomMode.NORMAL_PVP

    val isRevivalMode: Boolean
        get() = mode == RoomMode.REVIVAL

    /** 是否属于标准 PvP 房间舞台（CPrepareStage：普通 PvP 或 Revival 复活模式），支持自由分队与服务端 Bot。 */
    val isPvpRoom: Boolean
        get() = mode == RoomMode.NORMAL_PVP || mode == RoomMode.REVIVAL

    fun chiefSlotIndex(): Int =
        slots.indexOfFirst { it.occupant is SlotOccupant.Human && (it.state.toInt() and FLAG_CHIEF) != 0 }
            .takeIf { it >= 0 } ?: 0

    /**
     * 解析客户端上报的真人槽位（支持同一 TCP 连接挂 1P/2P，并兼容单人房 `255`/`65535` 哨兵值）。
     */
    fun resolveHumanSlot(client: ClientSocket, reportedSlot: Int): Int? {
        val owned = slots.indices.filter { slots[it].humanClient === client }
        if (reportedSlot in owned) return reportedSlot
        if ((reportedSlot == 255 || reportedSlot == 65535) && owned.size == 1) return owned.single()
        return null
    }

    /** 按玩法返回槽位归属阵营编号。 */
    fun teamIdForSlot(slotIdx: Int): Int {
        val slot = slots.getOrNull(slotIdx) ?: return WINNER_TEAM_HUMAN
        return when (mode) {
            RoomMode.NORMAL_PVP, RoomMode.REVIVAL -> slot.color.toInt() and SLOT_COLOR_MASK
            RoomMode.PRACTICE, RoomMode.AI_BATTLE, RoomMode.MONSTER -> when (slot.occupant) {
                is SlotOccupant.ClientAi -> WINNER_TEAM_AI
                else -> WINNER_TEAM_HUMAN
            }
        }
    }

    /**
     * 练习房 (`sessionType == 15`) 布局初始化：槽 0 真人房主，槽 1..7 客户端本地 AI。
     */
    fun setupPracticeSlots(
        player: PlayerProfile?,
        client: ClientSocket? = null,
        requestedBombers: List<Int> = emptyList(),
    ) {
        if (player != null) {
            val effectiveBomber = resolveAndSaveHumanBomber(player, requestedBombers)
            slots[0].apply {
                assignHuman(player.userId, client)
                state = FLAG_CHIEF
                bomber = effectiveBomber
                color = 0
            }
        }
        for (i in 1 until MAX_SESSION_SLOTS) {
            slots[i].apply {
                assignClientAi(DEFAULT_AI_LEVEL)
                state = 0
                bomber = CharacterType.Boz.value
                color = 7
            }
        }
    }

    /**
     * 普通 PvP 房 (`sessionMode != 0 && sessionType == 0`) 布局初始化：
     * - 0 号槽：真人房主 (`FLAG_CHIEF`, 颜色 0)
     * - 1..7 号槽：空闲开放 (`SlotOccupant.Empty`, `state = 0`)，等待服务端 Bot 入座，绝不填客户端 AI。
     */
    fun setupNormalPvpSlots(
        player: PlayerProfile?,
        client: ClientSocket? = null,
        requestedBombers: List<Int> = emptyList(),
    ) {
        if (player != null) {
            val effectiveBomber = resolveAndSaveHumanBomber(player, requestedBombers)
            slots[0].apply {
                assignHuman(player.userId, client)
                state = FLAG_CHIEF
                bomber = effectiveBomber
                color = 0
            }
        }
        for (i in 1 until MAX_SESSION_SLOTS) {
            slots[i].apply {
                clear()
                state = 0
                bomber = 0
                color = 0
            }
        }
        autoFillServerBots()
    }

    /**
     * 预置 Bot PvP 房（Bot 1v1 / 2v2 / 3v3 / 4v4）布局初始化：
     * - 0 号槽：始终为真人玩家（房主 `FLAG_CHIEF`，A 队颜色 [teamAColor]）；
     * - `1 until teamSize` 号槽：`teamSize - 1` 个 A 队（队友）服务端 Bot；
     * - `teamSize until teamSize * 2` 号槽：`teamSize` 个 B 队（敌方）服务端 Bot；
     * - 其余高槽位：封闭（`FLAG_CLOSED`）。
     */
    fun setupPresetBotPvpSlots(
        player: PlayerProfile?,
        client: ClientSocket? = null,
        requestedBombers: List<Int> = emptyList(),
        teamSize: Int,
        teamAColor: Int = PresetBotRoom.TEAM_A_COLOR,
        teamBColor: Int = PresetBotRoom.TEAM_B_COLOR,
        brainId: String = ServerConfig.current.room.autoBotBrain,
        botBomber: Int = ServerConfig.current.room.autoBotBomber,
    ) {
        assertInEventLoop()
        val clampedTeamSize = teamSize.coerceIn(1, MAX_SESSION_SLOTS / 2)
        val totalOpenSlots = clampedTeamSize * 2

        if (player != null) {
            val effectiveBomber = resolveAndSaveHumanBomber(player, requestedBombers)
            slots[0].apply {
                assignHuman(player.userId, client)
                state = FLAG_CHIEF
                bomber = effectiveBomber
                color = teamAColor and SLOT_COLOR_MASK
            }
        } else {
            slots[0].apply {
                clear()
                state = 0
                bomber = 0
                color = teamAColor and SLOT_COLOR_MASK
            }
        }

        for (i in 1 until MAX_SESSION_SLOTS) {
            slots[i].apply {
                clear()
                state = if (i < totalOpenSlots) 0 else FLAG_CLOSED
                bomber = 0
                color = 0
            }
        }

        val resolvedBrainId = resolveBotBrainId(brainId)
        for (slotIdx in 1 until clampedTeamSize) {
            addServerBot(
                slotIdx = slotIdx,
                color = teamAColor,
                brainId = resolvedBrainId,
                bomber = botBomber,
                broadcast = false,
            )
        }
        for (slotIdx in clampedTeamSize until totalOpenSlots) {
            addServerBot(
                slotIdx = slotIdx,
                color = teamBColor,
                brainId = resolvedBrainId,
                bomber = botBomber,
                broadcast = false,
            )
        }
    }

    private fun resolveBotBrainId(brainId: String): String =
        brainId.trim().lowercase().takeIf { BotBrainRegistry.exists(it) } ?: run {
            Logger.warn(
                "[Room] 配置的自动 Bot 大脑 '$brainId' 不存在（可用: " +
                    "${BotBrainRegistry.registeredIds().sorted()}），回落 ${BotBrainRegistry.DEFAULT_BRAIN_ID}"
            )
            BotBrainRegistry.DEFAULT_BRAIN_ID
        }

    /**
     * 按怪物模式 (`sessionType == 14`) 布局初始化 4 个槽位（该模式只有4个，不是8个）：
     * - 0 号槽：真人房主 (`FLAG_CHIEF`)
     * - 1..3 号槽：默认封闭 (`FLAG_CLOSED`, `SlotOccupant.Empty`，绝不放 AI 机器人)
     */
    fun setupMonsterSlots(
        player: PlayerProfile?,
        client: ClientSocket? = null,
        requestedBombers: List<Int> = emptyList(),
    ) {
        if (player != null) {
            val effectiveBomber = resolveAndSaveHumanBomber(player, requestedBombers)
            slots[0].apply {
                assignHuman(player.userId, client)
                state = FLAG_CHIEF
                bomber = effectiveBomber
                color = 0
            }
        }
        for (i in 1..3) {
            slots[i].apply {
                clear()
                state = FLAG_CLOSED
                bomber = 0
                color = 0
            }
        }
        for (i in 4 until MAX_SESSION_SLOTS) {
            slots[i].apply {
                clear()
                state = FLAG_CLOSED
                bomber = 0
                color = 0
            }
        }
    }

    /**
     * 按激战模式 (sessionType=16) 布局初始化 8 个槽位:
     * - 0 号槽: 真人房主 (`FLAG_CHIEF`)
     * - 1..3 号槽: 真人空位默认封闭 (`FLAG_CLOSED`, `SlotOccupant.Empty`, 不放机器人)
     * - 4..7 号槽: NPC 敌方队伍 (`SlotOccupant.ClientAi`, 默认角色 `20..23`, 难度 `DEFAULT_AI_LEVEL`)
     */
    fun setupAiBattleSlots(
        player: PlayerProfile?,
        client: ClientSocket? = null,
        requestedBombers: List<Int> = emptyList(),
    ) {
        if (player != null) {
            val effectiveBomber = resolveAndSaveHumanBomber(player, requestedBombers)
            slots[0].apply {
                assignHuman(player.userId, client)
                state = FLAG_CHIEF
                bomber = effectiveBomber
                color = 0
            }
        }
        for (i in 1..3) {
            slots[i].apply {
                clear()
                state = FLAG_CLOSED
                bomber = 0
                color = 0
            }
        }
        for (i in 4 until MAX_SESSION_SLOTS) {
            slots[i].apply {
                assignClientAi(DEFAULT_AI_LEVEL)
                state = 0
                bomber = npcDefaultBomberForSlot(i)
                color = 7
            }
        }
    }

    private fun resolveAndSaveHumanBomber(player: PlayerProfile, requestedBombers: List<Int>): Int {
        val requestedBomber = requestedBombers.firstOrNull() ?: player.bomber
        val chosenBomber = if (requestedBomber in 0..15) requestedBomber else player.bomber
        val effectiveBomber = CharacterRules.resolveEffectiveBomber(chosenBomber, player)
        PlayerService.selectBomber(player.userId, effectiveBomber)
        return effectiveBomber
    }

    // ========================================================================
    // 统一房间业务命令（真人 Handler 与服务端 Bot 共用同一入口与广播逻辑）
    // ========================================================================

    /**
     * 在普通 PvP 房中添加一名服务端 Bot（以普通玩家身份入座，走 op 100 / 104 / 102，不发 op 103）。
     *
     * @return 成功入座的槽号；无可用空槽或大脑 ID 非法/模式不符时返回 null。
     */
    fun addServerBot(
        slotIdx: Int? = null,
        bomber: Int? = null,
        color: Int? = null,
        brainId: String = BotBrainRegistry.DEFAULT_BRAIN_ID,
        name: String? = null,
        broadcast: Boolean = true,
    ): Int? {
        assertInEventLoop()
        if (!isPvpRoom || battle != null) return null
        if (!BotBrainRegistry.exists(brainId)) return null

        val targetIdx = if (slotIdx != null) {
            slotIdx.takeIf { it in slots.indices && slots[it].occupant == SlotOccupant.Empty }
        } else {
            slots.indices.firstOrNull {
                slots[it].occupant == SlotOccupant.Empty && (slots[it].state.toInt() and FLAG_CLOSED) == 0
            } ?: slots.indices.firstOrNull { slots[it].occupant == SlotOccupant.Empty }
        } ?: return null

        val profile = BotCatalog.createProfile(slotIndex = targetIdx, bomber = bomber, name = name)
        val chiefColor = slots[chiefSlotIndex()].color.toInt() and SLOT_COLOR_MASK
        val chosenColor = (color ?: defaultOpponentColor(chiefColor)) and SLOT_COLOR_MASK

        val slot = slots[targetIdx]
        slot.assignServerBot(profile = profile, brainId = brainId)
        slot.state = 0
        slot.bomber = profile.bomber
        slot.color = chosenColor

        // 询问可替换房间大脑（默认 DummyBotBrain 会返回 ready=true）
        val brain = BotBrainRegistry.create(brainId)
        val roomIntent = brain.decideRoom(
            BotRoomObservation(
                selfSlotId = targetIdx,
                selfReady = false,
                selfColor = chosenColor,
                selfBomber = profile.bomber,
                mapId = mapId,
            )
        )
        roomIntent.color?.let { slot.color = it and SLOT_COLOR_MASK }
        roomIntent.bomber?.let {
            slot.bomber = it and SLOT_BOMBER_MASK
            profile.bomber = it and SLOT_BOMBER_MASK
        }
        val ready = roomIntent.ready ?: true
        if (ready) {
            slot.state = FLAG_READY
        }

        if (broadcast && uniqueClients.any()) {
            val packets = mutableListOf<PKT>(
                PracticeSlotReady(slot = targetIdx, state = 2),
                SetPlayer(slotId = targetIdx, slot = slot, player = profile),
                SelectColor(slot = targetIdx, color = slot.color.toInt(), extended = true),
                SlotBomber(slot = targetIdx, bomber = slot.bomber.toInt()),
            )
            if (ready) {
                packets += SetPlayerReadyResult(slotId = targetIdx, slot = slot)
            }
            BC(*packets.toTypedArray())
        }

        Logger.info(
            "[Room] 服务端 Bot 入座 slot=$targetIdx name='${profile.charName}' userId=${profile.userId} " +
                "brain='$brainId' bomber=${slot.bomber.toInt()} color=${slot.color.toInt()} ready=$ready"
        )
        return targetIdx
    }

    /** 从普通 PvP 房移除指定槽位的服务端 Bot，并广播 S→C op 101 RemovePlayer。 */
    fun removeServerBot(
        slotIdx: Int,
        banned: Boolean = false,
        broadcast: Boolean = true,
    ): Boolean {
        assertInEventLoop()
        if (battle != null) return false
        val slot = slots.getOrNull(slotIdx) ?: return false
        val bot = slot.botOccupant ?: return false
        slot.clear()
        slot.state = 0
        slot.bomber = 0
        slot.color = 0

        if (broadcast && uniqueClients.any()) {
            BC(RemovePlayer(slotId = slotIdx, userId = bot.profile.userId, banned = banned))
        }
        Logger.info("[Room] 服务端 Bot 离座 slot=$slotIdx name='${bot.profile.charName}' banned=$banned")
        return true
    }

    /**
     * 建房时按配置自动补位服务端 Bot（普通 PvP 房专用，见 [RoomConfig.autoBotCount]）。
     *
     * 阵营按「对手-房主」交替分配，让默认 3 个 Bot 形成 2v2 而不是一边倒：
     * 第 1 个与房主敌对、第 2 个与房主同队、第 3 个再次敌对……单数名额始终凑出两个阵营，
     * 满足 [validateNormalPvpStart] 的「至少两队」校验。
     *
     * 建房链调用时应传 `broadcast = false`：紧随其后的 [sendRoomEntryChain] 会逐槽把
     * op 100 / 104 / 105 / 102 一并下发，避免重复广播。
     *
     * @return 实际入座的槽号列表（按入座顺序）；关闭或模式不符时为空。
     */
    fun autoFillServerBots(
        count: Int = ServerConfig.current.room.autoBotCount,
        brainId: String = ServerConfig.current.room.autoBotBrain,
        bomber: Int = ServerConfig.current.room.autoBotBomber,
        broadcast: Boolean = false,
    ): List<Int> {
        assertInEventLoop()
        if (!isPvpRoom || battle != null) return emptyList()
        val want = count.coerceIn(0, MAX_SESSION_SLOTS - 1)
        if (want == 0) return emptyList()

        val resolvedBrainId = brainId.trim().lowercase().takeIf { BotBrainRegistry.exists(it) } ?: run {
            Logger.warn(
                "[Room] 配置的自动 Bot 大脑 '$brainId' 不存在（可用: " +
                    "${BotBrainRegistry.registeredIds().sorted()}），回落 ${BotBrainRegistry.DEFAULT_BRAIN_ID}"
            )
            BotBrainRegistry.DEFAULT_BRAIN_ID
        }

        val chiefColor = slots[chiefSlotIndex()].color.toInt() and SLOT_COLOR_MASK
        val opponentColor = defaultOpponentColor(chiefColor)
        val added = ArrayList<Int>(want)
        repeat(want) { _ ->
            addServerBot(color = opponentColor, brainId = resolvedBrainId, bomber = bomber, broadcast = broadcast)?.let { added += it }
        }
        Logger.info(
            "[Room] 自动补位 Bot $want 个 -> 入座 slots=$added brain='$resolvedBrainId' " +
                "(配置 autoBotCount=${ServerConfig.current.room.autoBotCount})"
        )
        return added
    }

    fun setSlotReady(slotIdx: Int, ready: Boolean, broadcast: Boolean = true): Boolean {
        val slot = slots.getOrNull(slotIdx) ?: return false
        if (!slot.isProtocolHuman) return false
        val prevState = slot.state.toInt() and 0xFF
        // 房主位 (FLAG_CHIEF) 在客户端 sub_524EA0 约定下绝不保持 FLAG_READY (0x04)
        slot.state = if (ready && (prevState and FLAG_CHIEF) == 0) {
            prevState or FLAG_READY
        } else {
            prevState and FLAG_READY.inv()
        }
        if (broadcast && uniqueClients.any()) {
            BC(SetPlayerReadyResult(slotId = slotIdx, slot = slot))
        }
        return true
    }

    fun setSlotColor(slotIdx: Int, colorIdx: Int, broadcast: Boolean = true): Boolean {
        val slot = slots.getOrNull(slotIdx) ?: return false
        slot.color = colorIdx and SLOT_COLOR_MASK
        if (broadcast && uniqueClients.any()) {
            BC(SelectColor(slot = slotIdx, color = slot.color.toInt(), extended = isPvpRoom))
        }
        return true
    }

    fun setSlotBomber(slotIdx: Int, bomberId: Int, broadcast: Boolean = true): Boolean {
        val slot = slots.getOrNull(slotIdx) ?: return false
        slot.bomber = bomberId and SLOT_BOMBER_MASK
        slot.botOccupant?.profile?.bomber = bomberId and SLOT_BOMBER_MASK
        if (broadcast && uniqueClients.any()) {
            BC(SlotBomber(slot = slotIdx, bomber = slot.bomber.toInt()))
        }
        return true
    }

    /** PvP 房开局前校验：返回 null 表示允许开局，否则返回 S→C op 111 失败原因码。 */
    fun validateNormalPvpStart(): Int? {
        if (!isPvpRoom) return null
        val seated = slots.indices.filter { slots[it].isProtocolHuman }
        if (seated.size < 2) return START_ERR_NEED_MORE_PLAYERS
        val chief = chiefSlotIndex()
        val unready = seated.any { it != chief && (slots[it].state.toInt() and FLAG_READY) == 0 }
        if (unready) return START_ERR_NOT_ALL_READY
        val distinctTeams = seated.map { teamIdForSlot(it) }.distinct()
        if (distinctTeams.size < 2) return START_ERR_NEED_OPPONENT_TEAM
        return null
    }

    val activeSlotCount: Int
        get() = slots.count { it.isOccupied }

    val uniqueClients: Sequence<ClientSocket>
        get() = slots.asSequence()
            .mapNotNull { it.humanClient }
            .filter { runCatching { it.ch }.isSuccess && runCatching { it.ctx }.isSuccess }
            .distinctBy { it.ch }

    /**
     * 把房间人数裁剪到地图上限以内, 并向房间内所有客户端下发踢人同步包。
     * 只做减法、幂等: 同一张图重复选不会重复踢。
     */
    fun applyMapPlayerLimit(mapId: Int, broadcast: Boolean = true): List<Int> {
        val limit = MapCatalog.maxPlayerOf(mapId).coerceIn(1, MAX_SESSION_SLOTS)
        val seated = slots.indices.filter { slots[it].isOccupied }
        val overflow = (seated.size - limit).coerceAtLeast(0)
        if (overflow == 0) return emptyList()

        // 优先从高槽位裁剪 ClientAi，普通 PvP 下裁剪 ServerBot；永不裁剪真人槽。
        val removable = slots.indices
            .filter { slots[it].occupant is SlotOccupant.ClientAi || slots[it].occupant is SlotOccupant.ServerBot }
            .sortedDescending()
            .take(overflow)

        val packets = mutableListOf<PKT>()
        for (slotIdx in removable) {
            val slot = slots[slotIdx]
            when (val occ = slot.occupant) {
                is SlotOccupant.ClientAi -> {
                    slot.clear()
                    slot.state = FLAG_CLOSED
                    packets += PracticeSlotReady(slot = slotIdx, state = 1)
                    packets += PracticeSetSlotAI(slot = slotIdx, isAI = false)
                }
                is SlotOccupant.ServerBot -> {
                    slot.clear()
                    slot.state = FLAG_CLOSED
                    packets += RemovePlayer(slotId = slotIdx, userId = occ.profile.userId, banned = false)
                    packets += PracticeSlotReady(slot = slotIdx, state = 1)
                }
                is SlotOccupant.Human, SlotOccupant.Empty -> Unit
            }
        }

        if (broadcast && packets.isNotEmpty()) BC(*packets.toTypedArray())
        return removable
    }

    /**
     * 进入战斗：销毁可能残留的旧战斗，按当前房间槽位与 [battleConfig] 创建新的 [BattleSession] 并启动主循环。
     */
    fun startGame(
        loadedMapId: Int = mapId,
        spawnPixels: Map<Int, Pair<Int, Int>> = emptyMap(),
        randomSeed: Int = Random.nextInt(0x7FFFFFFF),
        channelGrade: Int = 0,
        /**
         * 本局 op 136 首欄寫給客戶端的時鐘基準；op 172 的 timeMs 必須用它換算。
         *
         * 正常開局由 StartGameReq 传入与 op 136 完全相同的那份值；測試/頭less 路径
         * 用 [serverClockMs] 兜底，不影響 Only-Bot 對局。
         */
        gameClockBaseMs: Int = serverClockMs(),
    ): BattleSession {
        assertInEventLoop()
        battle?.destroy()
        activeMapId = loadedMapId
        val initialSlots = Array(MAX_SESSION_SLOTS) { idx ->
            val s = slots[idx]
            val actor = when (val occ = s.occupant) {
                SlotOccupant.Empty -> BattleActor.None
                is SlotOccupant.Human -> BattleActor.Human(occ.userId)
                is SlotOccupant.ServerBot -> BattleActor.ServerBot(occ.profile.userId, occ.brainId)
                is SlotOccupant.ClientAi -> BattleActor.ClientAi(occ.level)
            }
            val spawn = spawnPixels[idx]
            BattleSlotInit(
                slotId = idx,
                actor = actor,
                teamId = teamIdForSlot(idx),
                bomberId = s.bomber.toInt(),
                spawnPosX = spawn?.first ?: -1,
                spawnPosY = spawn?.second ?: -1,
            )
        }
        val monsterStage = if (isMonsterMode) MapCatalog.monsterStageOf(loadedMapId) else null
        val sessionConfig = battleConfig.copy()
        if (monsterStage != null && sessionConfig.sim.matchTimeoutMs == SimConfig.DEFAULT_MATCH_TIMEOUT_MS) {
            sessionConfig.sim = sessionConfig.sim.copy(matchTimeoutMs = monsterStage.playTimeMs)
        } else if (isRevivalMode && sessionConfig.sim.matchTimeoutMs == SimConfig.DEFAULT_MATCH_TIMEOUT_MS) {
            sessionConfig.sim = sessionConfig.sim.copy(matchTimeoutMs = SurvivalBattleController.MATCH_DURATION_MS)
        }
        if (isMonsterMode || isRevivalMode) {
            sessionConfig.sim = sessionConfig.sim.copy(enableAutoOutcome = false)
        }
        val hasServerBots = initialSlots.any { it.actor is BattleActor.ServerBot }
        if (hasServerBots) {
            BattleUdpBridge.resetBattleLogFlags()
        }
        val newBattle = BattleSession(
            executor = executor,
            config = sessionConfig,
            // 客户端 sub_55596B 实证: sessionType == 14 时全关卡（无论普通小关还是 Boss 关）
            // CGameContext 槽号恒为 BATTLE_CONTEXT_MONSTER (2)，普通对局恒为 0。
            contextSlot = if (isMonsterMode) BATTLE_CONTEXT_MONSTER else BATTLE_CONTEXT_NORMAL,
            mapId = loadedMapId,
            randomSeed = randomSeed,
            channelGrade = channelGrade,
            gameClockBaseMs = gameClockBaseMs,
            isPracticeMode = (mode == RoomMode.PRACTICE),
            initialSlots = initialSlots,
            broadcastAll = { packets -> BC(*packets) },
            clientsProvider = { uniqueClients },
            // 房主 = FLAG_CHIEF 那个真人槽的连接
            hostClientProvider = {
                slots.getOrNull(chiefSlotIndex())?.humanClient ?: uniqueClients.firstOrNull()
            },
            resultSlotsProvider = { resultSlotSnapshots() },
            onMatchFinished = { outcome -> settleMatch(outcome) },
            onReturnToRoom = { session -> backToRoomFromBattle(session) },
        ).also { session ->
            if (monsterStage != null) {
                session.monster = MonsterBattleController(
                    battle = session,
                    initialMapId = loadedMapId,
                    initialStage = monsterStage,
                    chiefSlotProvider = { chiefSlotIndex() },
                    resolveHumanSlotProvider = { client, reported -> resolveHumanSlot(client, reported) },
                    onBoardChanged = { nextRef -> activeMapId = nextRef.mapId },
                )
            } else if (isRevivalMode) {
                session.survival = SurvivalBattleController(
                    battle = session,
                    mapId = loadedMapId,
                )
            }
            if (hasServerBots) {
                session.botRunner = BotBattleRunner(
                    battle = session,
                    mapId = loadedMapId,
                    spawnPixels = spawnPixels,
                    sendProbe = { botSlot -> BattleUdpBridge.sendProbe(botSlot) },
                    sendMove = { botSlot, userId, posX, posY, action, seq ->
                        BattleUdpBridge.sendBotMove(
                            slotId = botSlot,
                            userId = userId,
                            posX = posX,
                            posY = posY,
                            action = action,
                            seq = seq,
                            sessionKey = 0,
                        )
                    },
                )
            }
            battle = session
        }
        newBattle.start()
        return newBattle
    }

    private fun backToRoomFromBattle(session: BattleSession): Boolean {
        assertInEventLoop()
        if (battle !== session) return false
        return backToRoom(sendRoomChain = session.config.reenterRoomAfterBack)
    }

    /**
     * 下发 S→C op 155 [BackToRoom] 并销毁当前 [BattleSession]（唯一能把客户端从游戏阶段拉回房间的出口）。
     *
     * 时序参照真实服务器「结果窗显示几秒后自动返回」: 结算包之后
     * [BattleConfig.resultReturnDelayMs] 再发（见 [BattleSession] 的结算调度）。
     *
     * ⚠️ 光有 155 只能把客户端「切回 stage 12」，房间对象/会话是空的（实机验证
     * 能回房、AI 还在，但「开始」按钮退化成「准备」= 房主位丢了）。
     * 所以默认再补推整条房间链（[sendRoomEntryChain]，与 C→S op 75 的回应同一串），
     * 把房主/座位/房间名/选图重新灌一遍；[BattleConfig.reenterRoomAfterBack] 置 false 可只发 155。
     *
     * 调试入口: 直接调用 `backToRoom(force = true)` —— 可强制重发、可指定槽位状态字节、可只发 155。
     *
     * @param sendRoomChain 是否在 155 之后补推房间链
     * @param slotStates    槽 0..2 的状态字节（null = 用 [slots] 的真实 state，槽 0 保住房主位）
     * @param chState       op155 首个 E1（`0x687393` → player+0x1AC，默认 0）
     * @param force         true = 忽略「本局已发过 / 当前无战斗」的去重（调试重试用）
     * @return 是否真的发出了包
     */
    fun backToRoom(
        sendRoomChain: Boolean = battleConfig.reenterRoomAfterBack,
        slotStates: List<Int>? = null,
        chState: Int = 0,
        force: Boolean = false
    ): Boolean {
        assertInEventLoop()
        val current = battle
        if (current != null) {
            if (!current.claimBackToRoom(force)) return false
            current.destroy()
            battle = null
        } else if (!force) {
            return false
        }

        // 回房前由每个服务端 Bot 的房间大脑刷新准备态（默认自动重新准备）
        slots.forEachIndexed { idx, slot ->
            val bot = slot.botOccupant ?: return@forEachIndexed
            val brain = runCatching { BotBrainRegistry.create(bot.brainId) }.getOrNull()
            val intent = brain?.decideRoom(
                BotRoomObservation(
                    selfSlotId = idx,
                    selfReady = false,
                    selfColor = slot.color.toInt() and SLOT_COLOR_MASK,
                    selfBomber = slot.bomber.toInt() and SLOT_BOMBER_MASK,
                    mapId = mapId,
                )
            )
            val ready = intent?.ready ?: true
            slot.state = if (ready) FLAG_READY else 0
        }

        val states = slotStates ?: (0 until 3).map { slots.getOrNull(it)?.state?.toInt() ?: 0 }
        BC(BackToRoom(chState = chState, slotStates = states))
        // op 155 让客户端切回 stage 12; 同步服务端舞台状态, 之后从房间进商城才能正确返回房间
        uniqueClients.forEach { it.stage = ClientStage.Room.value }
        Logger.info(
            "[Room] 下发 op155 BackToRoom（回房间, stage 12）| chState=$chState " +
                "slotStates=$states roomChain=$sendRoomChain"
        )

        if (sendRoomChain) {
            uniqueClients.forEach {
                sendRoomEntryChain(it, this, init = false)
                val lucci = it.player?.lucci
                if (lucci != null) {
                    it.send(UserDynamicInfoValue(0, lucci))
                }
            }
            Logger.info("[Room] op155 之后补推房间链sendRoomEntryChain")
        }
        return true
    }

    fun BC(vararg packets: PKT) {
        uniqueClients.forEach { client ->
            packets.forEach { client.ctx.write(it) }
            client.ctx.flush()
        }
    }

    infix fun BC(packet: PKT) {
        uniqueClients.forEach { client ->
            client.ctx.writeAndFlush(packet)
        }
    }

    fun encodeSlots(c: ClientSocket) {
        slots.forEachIndexed { index, slot ->
            val profile = slot.protocolProfile
            if (profile != null) {
                c send SetPlayer(index, slot, profile)
            } else {
                c send SetSlotState(index, slot)
            }
        }
    }

    /**
     * 对局结束写回所有参战**真实人类玩家**的战绩、金币、经验与等级（跳过 [SlotOccupant.ServerBot]），
     * 并按每个槽位所属阵营计算独立奖励快照。
     */
    internal fun settleMatch(outcome: BattleSession.MatchOutcome): BattleSession.MatchSettlement {
        val draw = outcome == BattleSession.MatchOutcome.Draw
        val config = battle?.config ?: battleConfig
        val slotRewards = linkedMapOf<Int, BattleSession.SlotReward>()
        val settledUserIds = mutableSetOf<Int>()

        slots.forEachIndexed { idx, slot ->
            val occ = slot.occupant as? SlotOccupant.Human ?: return@forEachIndexed
            val teamId = battle?.slotState(idx)?.teamId ?: teamIdForSlot(idx)
            val won = outcome is BattleSession.MatchOutcome.TeamWin && outcome.teamId == teamId
            val expGain = when {
                draw -> config.drawExpAfter
                won -> config.winExpAfter
                else -> config.loseExpAfter
            }
            val baseLucciGain = when {
                draw -> config.drawLucci
                won -> config.winLucci
                else -> config.loseLucci
            }
            val pickedLucci = battle?.consumePickedLucci(idx) ?: 0
            val lucciGain = baseLucciGain + pickedLucci

            val liveProfile = slot.humanProfile
            if (liveProfile != null) {
                val expBefore = liveProfile.exp.coerceIn(0, 999)
                val settled = if (settledUserIds.add(occ.userId)) {
                    PlayerService.settleMatch(
                        profile = liveProfile,
                        won = won,
                        draw = draw,
                        expGained = expGain,
                        lucciGained = lucciGain,
                    )
                } else {
                    liveProfile
                }
                val expAfter = settled.exp.coerceIn(0, 999)
                slotRewards[idx] = BattleSession.SlotReward(expBefore, expAfter, lucciGain)
            } else {
                slotRewards[idx] = BattleSession.SlotReward(0, expGain.coerceIn(0, 999), lucciGain)
            }
        }

        return BattleSession.MatchSettlement(slotRewards = slotRewards)
    }

    fun resultSlotSnapshots(): List<GameResultSlotSnapshot> = slots.mapIndexed { idx, slot ->
        val teamId = battle?.slotState(idx)?.teamId ?: teamIdForSlot(idx)
        when (val occ = slot.occupant) {
            is SlotOccupant.Human -> {
                val p = slot.humanProfile
                GameResultSlotSnapshot.Human(
                    level = p?.level ?: 5,
                    win = p?.win ?: 0,
                    lose = p?.lose ?: 0,
                    draw = p?.draw ?: 0,
                    teamId = teamId,
                )
            }
            // 纯显示结果表格那一行用的
            is SlotOccupant.ServerBot -> {
                val botExp = occ.profile.exp.coerceIn(0, 999)
                GameResultSlotSnapshot.Human(
                    level = occ.profile.level,
                    win = occ.profile.win,
                    lose = occ.profile.lose,
                    draw = occ.profile.draw,
                    teamId = teamId,
                    expBefore = botExp,
                    expAfter = botExp,
                    lucciGained = 0,
                )
            }
            is SlotOccupant.ClientAi -> GameResultSlotSnapshot.Ai(
                aiLevel = occ.level,
                teamId = teamId,
            )
            SlotOccupant.Empty -> GameResultSlotSnapshot.Empty
        }
    }

    /** 将当前房间元数据与槽位人数转换为协议层 [RoomEntry]（供 op 87 [bnbemu.packet.lobby.RoomList] 下发）。 */
    fun toRoomEntry(defaultHandle: Int? = null): RoomEntry {
        val closedSlots = slots.count { (it.state.toInt() and FLAG_CLOSED) != 0 }
        val protocolHumanCount = slots.count { it.isProtocolHuman }.coerceAtLeast(1)
        val chiefUserId = slots[chiefSlotIndex()].humanUserId
            ?: slots.firstNotNullOfOrNull { it.humanUserId }
            ?: defaultHandle
            ?: PlayerService.activeProfile.userId
        return RoomEntry(
            roomId = sessionId,
            handle = chiefUserId,
            name = name,
            hasPassword = password.isNotEmpty(),
            isPlaying = battle != null,
            curPlusClosed = protocolHumanCount + closedSlots,
            closedSlots = closedSlots,
            maxPlusClosed = MAX_SESSION_SLOTS,
            sessionType = sessionType,
            mapId = mapId,
        )
    }

    /** 销毁当前房间：终止活跃战斗会话并清空全部槽位引用。 */
    fun destroy() {
        assertInEventLoop()
        battle?.destroy()
        battle = null
        slots.forEach { it.clear() }
    }

    companion object {
        const val DEFAULT_SESSION_ID = 54

        /** S→C op 111 StartGameResult 拒绝码（CA.exe sub_5285BD）。 */
        const val START_ERR_NOT_ALL_READY = 2
        const val START_ERR_NEED_MORE_PLAYERS = 3
        const val START_ERR_NEED_OPPONENT_TEAM = 4

        /** 当前活跃房间（由 [Channel.current] 统一维护，确保频道房间列表与 Room 单例零漂移）。 */
        val current: Room?
            get() = Channel.current.activeRoom

        /** 进入新房间（先销毁可能残留的旧房间实例），并返回新实例。 */
        fun enter(room: Room = Room()): Room = Channel.current.enterRoom(room)

        /** 离开并销毁当前房间（若存在）。 */
        fun leave() = Channel.current.leaveRoom()

        /**
         * 仅当 [client] 属于当前房间槽位时销毁房间（用于连接断开，避免登录短连线或无关连接断开误伤活跃房间）。
         * 当 [allowUnbound] 为 true 且房间未绑定任何客户端连接时也会清理（用于切回大厅的测试或兜底路径）。
         */
        fun leaveIfMember(client: ClientSocket, allowUnbound: Boolean = false): Boolean =
            Channel.current.leaveRoomIfMember(client, allowUnbound)

        fun npcDefaultBomberForSlot(slotIdx: Int): Int = 20 + (slotIdx - 4).coerceAtLeast(0)

        /* 激战模式的特殊NPC */
        fun isBattleNpcBomber(bomber: Int): Boolean = bomber in 20..25

        fun defaultOpponentColor(chiefColor: Int): Int = if (chiefColor == 0) 3 else 0

        /** 怪物模式默认首关（优先 `MonPen01`，确保落在正式怪物分组且具备 `<StageClearScript>`）。 */
        fun defaultMonsterMap(): MapRef? =
            MapCatalog.refByName("MonPen01")?.takeIf { MapCatalog.monsterStageOf(it.mapId) != null }
                ?: MapCatalog.refs.firstOrNull { MapCatalog.monsterStageOf(it.mapId) != null }
    }
}

/**
 * 房间玩法模式枚举：取代散落的 `isAIBattle` / `isMonsterMode` / `sessionMode` 布尔组合，
 * 让建房布局、进房链、槽位开关、开局队标与结算在编译期强制穷尽检查。
 */
enum class RoomMode {
    /** 练习房（sessionType = 15，1 真人 + 客户端本地 AI） */
    PRACTICE,

    /** 激战模式（sessionType = 16，0..3 真人队 vs 4..7 客户端 NPC 队） */
    AI_BATTLE,

    /** 怪物/通关模式（sessionType = 14，0..3 真人合作打怪） */
    MONSTER,

    /** 普通 PvP 房（sessionType = 0 且 sessionMode != 0，真人与服务端 Bot 均按普通玩家参战） */
    NORMAL_PVP,

    /** Revival / 复活模式（sessionType = 10 且 sessionMode != 0，PvP 房间布局 + 阵亡 4.5s 复活 + 2 分钟击杀计分） */
    REVIVAL,
    ;

    companion object {
        fun fromSession(sessionMode: Int, sessionType: Int): RoomMode = when {
            sessionType == SESSION_TYPE_MONSTER -> MONSTER
            sessionType == SESSION_TYPE_BATTLE -> AI_BATTLE
            sessionType == SESSION_TYPE_PRACTICE -> PRACTICE
            sessionType == SESSION_TYPE_REVIVAL && sessionMode != 0 -> REVIVAL
            sessionType == SESSION_TYPE_NORMAL && sessionMode != 0 -> NORMAL_PVP
            sessionMode != 0 -> NORMAL_PVP
            else -> PRACTICE
        }
    }
}