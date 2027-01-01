package bnbemu.server

import bnbemu.server.bot.BotBrainRegistry
import bnbemu.data.MapCatalog
import bnbemu.domain.CharacterType
import bnbemu.domain.MAX_BOMBER_ID
import bnbemu.netty.ClientSocket
import bnbemu.packet.ChatMessage
import bnbemu.packet.ClientStage
import bnbemu.packet.ROOM_STAGE_IDS
import bnbemu.packet.SYSTEM_CHAT_SENDER
import bnbemu.packet.StageNotice
import bnbemu.packet.battle.ItemDropEntry
import bnbemu.packet.battle.DynamicItemDrop
import bnbemu.packet.room.SlotBomber
import bnbemu.packet.user.UserDynamicInfo
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.service.PlayerService
import bnbemu.service.player



/** 角色 id → 可读名；`CharacterType` 里没有的 id 也照样接受（调试命令不拦），只是标 "undefined" */
private fun bomberLabel(id: Int): String =
    CharacterType.entries.firstOrNull { it.value == id }?.let { "$id(${it.name})" } ?: "$id(undefined)"

/** 角色参数解析：接受 `0..MAX_BOMBER_ID` 整数，或 [CharacterType] 枚举名（忽略大小写）；非法返回 `null` */
internal fun resolveBomberId(raw: String): Int? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    trimmed.toIntOrNull()?.let { id ->
        return id.takeIf { it in 0..MAX_BOMBER_ID }
    }
    return CharacterType.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.value
}

/** 将所有 [CharacterType] 按 id 升序打包成紧凑的帮助行（每行约 <= 80 字符，避免聊天框截断/刷屏） */
internal fun formatCharHelpLines(maxLineLen: Int = 80): List<String> {
    val items = CharacterType.entries
        .sortedBy { it.value }
        .map { "${it.value}:${it.name}" }
    val lines = mutableListOf<String>()
    val sb = StringBuilder()
    for (item in items) {
        if (sb.isNotEmpty() && sb.length + 1 + item.length > maxLineLen) {
            lines += sb.toString()
            sb.setLength(0)
        }
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(item)
    }
    if (sb.isNotEmpty()) lines += sb.toString()
    return lines
}

/** op 22 公告文本上限：客户端公告控件按单行横幅排版，过长的文本会被截断或溢出 */
private const val MAX_NOTICE_LEN = 120

/** 一格 = 40px（客户端 `SetPos` 按 40 换算；行 y = 40*row+39，列 x = 40*col） */
private const val CELL_PX = 40

/**
 * 载具名 → `ItemAttr` 记录下标（= op 295 / op 143 的 `itemType` 字节）。
 *
 * 客户端把这一栏当**记录下标**用：`S2C_Op143_EatItemResult`（`CA.exe 0x0054BE87`）里是
 * `244 * itemType + CItemAttr`，再取 `+172` 作 action。`action == 2` 就是「骑乘」，
 * 同一条记录的 `+184` 是船 id；拾取后 `sub_534E41 → sub_66064D → sub_65FE86(case 2)`
 * 调 `CBomber::vtable+260(船id, 像素x, 像素y)` 把角色直接放到载具上（本地动作，服务端不下发）。
 *
 * 下标来自 `tools/ItemAttr.bin` 的顺序解析，⚠️ **必须连 11 条 `Item/EventItem00..10` 一起数**：
 * 那 11 条的资源名是 `Icon/...`，`tools/parse_item_attr.py` 会把它们过滤掉，
 * 直接拿脚本打印的序号会整体少 11（于是把 25 号飞艇错当成 14 号）。
 * 键值 = 记录下标；括号里是客户端的船 id（`ItemAttr` 记录 `+184`）。
 */
private val RIDE_ITEMS: Map<String, Int> = linkedMapOf(
    "airship" to 25,   // 飞艇      ship 1   Item/ItemAirship
    "owl" to 26,       // 猫头鹰    ship 2   Item/ItemOwl
    "turtle" to 27,    // 乌龟      ship 3   Item/ItemTurtle0
    "turtle0" to 27,   // 乌龟      ship 3
    "turtle1" to 28,   // 乌龟(变)  ship 4
    "airshipbroken" to 29, // 破飞艇 ship 5
    "octopus" to 30,   // 章鱼      ship 6   Item/ItemOctopus0
    "octopus0" to 30,  // 章鱼      ship 6
    "octopus1" to 31,  // 章鱼(变)  ship 7
    "railcar" to 32,   // 轨道车    ship 8
    "chicken" to 33,   // 小鸡      ship 9
    "kart" to 34,      // 卡丁车    ship 11  Item/ItemKart
    "kart0" to 35,     // 卡丁车    ship 11  Item/ItemKart0
    "tank" to 36,      // 坦克      ship 12  Tank
    "larva" to 37,     // 幼虫      ship 13  Larva
)

/** 合法的载具 itemType 集合（`!ride <数字>` 时用它挡掉非载具道具） */
private val RIDE_ITEM_TYPES: Set<Int> = RIDE_ITEMS.values.toSet()



object ChatDebugCommands {
    private val PREFIXES = setOf('!', '#', '@', '~')
    private val SPLIT_REGEX = Regex("[,\\s]+")

    private class CommandContext(val client: ClientSocket, val args: Args) {
        val battle get() = Room.current?.battle

        /** 回执给敲命令的那条连线（S→C op 21 系统行，大厅/房间/对局都能看到） */
        fun reply(text: String) {
            client.send(ChatMessage(SYSTEM_CHAT_SENDER, text))
        }

        /** 取当前对局；不在对局里直接抛出，由 [dispatch] 统一转成聊天框回执 */
        fun battleOrFail(): BattleSession =
            battle ?: throw IllegalStateException("not in a battle (no active room)")

        /**
         * 校验槽位本局真的有玩家/AI 坐着，避免底层函数静默 return 时命令"看起来成功了"。
         * 顺手把非空状态返回，调用方不必再 `slotState()?.` 兜一圈。
         */
        fun requireSeat(b: BattleSession, slotId: Int): BattleSlotState =
            b.slotState(slotId)?.takeIf { it.hasSeat }
                ?: throw IllegalStateException("slot $slotId is not seated in this battle")
    }

    private data class Command(
        val name: String,
        val usage: String,
        val desc: String,
        val action: CommandContext.() -> Unit,
    )

    private val commands = linkedMapOf<String, Command>()

    // ⚠️ / 开头的整行会被客户端本地吃掉：CA.exe 0x004EB22D 先判首字节 == 47 ('/')，
    //    命中就转 CChatCommand 命令表（0x008785C0：/who /w /st /start ...），
    //    查不到只弹 "NotValidCommand"，然后直接 return，**op 18 根本不会发出**。
    // 命令列表（前缀后接命令名，如 !die 3）。所有命令都会把结果**直接回执到聊天框**，
    // 回执文本一律英文（客户端是 EN 版，非 ASCII 字符会显示成方块/乱码）：
    //   die <slot> [slot...]       -> 广播 S->C op146 state=5「死亡名单」（实测：当场死亡 + 死亡音 0x2A）
    //   trap <slot>                -> op146 state=2「困住」；坐标自动取该槽位当前上报位置（op112）
    //   free <slot> [saverSlot]    -> op146 state=12「脱困」；state 3「被救」需要坐标，本命令不传，自动退回 12
    //   shield <slot>              -> op146 state=9「护盾」；被撞时客户端会自己破盾并报 op112 0xA0
    //   st   <state> <slot> [x y]  -> 广播任意 state 的 op146，用来试每个 state 的语义
    //   notice <text>              -> 广播 S→C op22「舞台顶部公告横幅」，10 秒自动消失
    //   char <id|name>             -> 强制设置当前角色（bomber id 0..31 或 CharacterType 名称，忽略大小写）：服务端档案/房间槽位
    //                                 与客户端 CUDI(op20)/房间头像(op105) 一起改，见 forceSetCurrentBomber
    //   ride <vehicle> [row col]   -> 在（默认自己的）格子「爆出」一件载具道具（S→C op295），
    //                                 客户端站上去吃掉 → 本地骑上坦克/猫头鹰/飞艇…
    //                                 可用名见 RIDE_ITEMS；也接受 itemType 数字
    //   help                       -> 逐条列出命令
    // 详见 packet/room/SetBomberState.kt 的 state 表。
    init {
        register("die", "<slot...>", "broadcast death list (op146 state=5)") {
            val b = battleOrFail()
            val slots = args.ints()
            slots.forEach { requireSeat(b, it) }
            b.broadcastDeathList(slots, debug = true)
            reply("!die: death list broadcast, slots=$slots")
        }

        register("trap", "<slot>", "trap a bomber at its current position (op146 state=2)") {
            val b = battleOrFail()
            val slot = args.int(0)
            val s = requireSeat(b, slot)
            // 服务端 Bot 两边都要改：sim 里置 trapped（否则 AI 继续跑），再广播 op146（客户端出泡泡）
            val sent = when (s.actor) {
                is BattleActor.ServerBot -> b.trapBotSlot(slot, s.posX, s.posY)
                else -> b.trapBomber(slot, s.posX, s.posY)
            }
            require(sent) { "slot $slot cannot be trapped now (not running / already trapped / no coords)" }
            reply("!trap: slot $slot trapped at (${s.posX}, ${s.posY})")
        }

        register("free", "<slot> [saverSlot]", "release a trapped bomber (op146 state=12)") {
            val b = battleOrFail()
            val slot = args.int(0)
            requireSeat(b, slot)
            // state 3（被救）必须有坐标，本命令不给坐标 → freeBomber 内部自动退回 state 12
            b.freeBomber(slot, args.int(1, -1))
            reply("!free: slot $slot released (state 12)")
        }

        register("shield", "<slot>", "grant shield (op146 state=9)") {
            val b = battleOrFail()
            val slot = args.int(0)
            requireSeat(b, slot)
            b.setBomberState(slot, 9, -1, -1)
            reply("!shield: slot $slot state=9")
        }

        register("st", "<state> <slot> [x y]", "broadcast any op146 state (0..13)") {
            val b = battleOrFail()
            val state = args.int(0)
            val slot = args.int(1)
            require(state in 0..13) { "state must be 0..13, got $state" }
            requireSeat(b, slot)
            // state 2/3/4 会将后两栏作坐标；缺省给 -1 避免瞬移到左上角 (0, 0)
            val x = args.int(2, -1)
            val y = args.int(3, -1)
            b.setBomberState(slot, state, x, y)
            reply("!st: slot $slot state=$state x=$x y=$y")
        }

        register("notice", "<text>", "broadcast the top banner (op22, 10s)") {
            val msg = args.raw
            require(msg.isNotEmpty()) { "missing text, e.g. !notice hello" }
            require(msg.length <= MAX_NOTICE_LEN) { "text too long (${msg.length} > $MAX_NOTICE_LEN)" }

            val pkt = StageNotice(msg)
            val targets = Room.current?.uniqueClients?.toList().orEmpty().ifEmpty { listOf(client) }
            targets.forEach { it send pkt }
            reply("!notice: broadcast to ${targets.size} connection(s)")
        }

        register("char", "<id|name>", "force the current bomber (0..$MAX_BOMBER_ID or name)") {
            val raw = args.str(0)
            val bomber = raw?.let(::resolveBomberId)
            if (bomber == null) {
                sendCharHelp(client, raw)
                return@register
            }
            forceSetCurrentBomber(client, bomber)
        }

        register("ride", "<vehicle> [row col]", "drop a ride item under you and mount it") {
            spawnRideItem()
        }

        register("bot", "<add|team|ready|trap|kill|brains> ...", "manage server bots") {
            handleBotCommand()
        }

        register("help", "", "list all debug commands") {
            reply("Debug commands:")
            commands.values.forEach { reply("!${it.name} ${it.usage}".trim() + " - " + it.desc) }
        }
    }

    /**
     * 调试命令（仅 debugMode，聊天框输入；前缀 !，不能用 /）：
     * @return `true` 表示已作为调试命令消费（调用方可拦截，不再广播到普通聊天频道）
     */
    fun dispatch(c: ClientSocket, text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.first() !in PREFIXES) return false

        val body = trimmed.dropWhile { it in PREFIXES }.trimStart()
        if (body.isEmpty()) return false

        val spaceIdx = body.indexOfFirst { it.isWhitespace() }
        val name = (if (spaceIdx == -1) body else body.substring(0, spaceIdx)).lowercase()
        val rawArgs = if (spaceIdx == -1) "" else body.substring(spaceIdx + 1).trim()

        val command = commands[name]
        if (command == null) {
            c.send(ChatMessage(SYSTEM_CHAT_SENDER, "Unknown command: !$name (type !help)"))
            return true
        }

        runCatching {
            CommandContext(c, Args(rawArgs)).apply(command.action)
        }.onFailure { e ->
            val reason = e.message ?: e::class.simpleName ?: "failed"
            c.send(ChatMessage(SYSTEM_CHAT_SENDER, "!$name: $reason"))
        }
        return true
    }

    private fun sendCharHelp(c: ClientSocket, invalid: String?) {
        val header = if (invalid.isNullOrEmpty()) {
            "!char: usage !char <0..$MAX_BOMBER_ID|name> (case-insensitive):"
        } else {
            "!char: invalid '$invalid'. Use 0..$MAX_BOMBER_ID or name (case-insensitive):"
        }
        c.send(ChatMessage(SYSTEM_CHAT_SENDER, header))
        formatCharHelpLines().forEach { line ->
            c.send(ChatMessage(SYSTEM_CHAT_SENDER, line))
        }
    }

    /**
     * 调试命令 `!char <id|name>`：按角色 id 或 [CharacterType] 名称（忽略大小写）强制设置当前角色，服务端与客户端一起改；
     *
     * 「强制」= 不做规则换算、不校验持有：
     *   - 不走 `CharacterRules.resolveEffectiveBomber`（蓝蓝 4 → 进阶 10 的映射对调试是干扰，
     *     想要蓝妹妹就直接敲 10）；
     *   - 不检查玩家是否持有对应角色/进阶卡，id 在 0..31 内一律照写。
     *
     * 两端各有**两份互不相干**的存储，少写一份就会出现「服务端是 A、画面还是 B」：
     *   服务端
     *     1. `PlayerProfile.bomber` —— 走 [PlayerService.selectBomber]（只写角色 ID），之后
     *        op 60 (`cat=3` 模型) / op 20 / op 73 都按新角色生效（`cat=15` 角色卡已不再进背包/装备）；
     *     2. `Room.slots[i].bomber`（meta[1]）—— 开局名册 op 112、回房链 op 105 读的都是它。
     *   客户端
     *     3. `CUserDynamicInfo` 当前角色字段（S→C op 20 第 12 栏，CA.exe `CUDI + 3s + 111`）——
     *        客户端唯一的「当前角色」真相：op 73 上报、名片、进房链全从它取；
     *     4. 房间槽位头像（S→C op 105，2B = E1(slot)+E1(bomber)）—— 只有它会让房间界面的
     *        槽位角色**当场**换形象（客户端 `sub_4EFBF6` 读两个 Encode1 后重绘该槽）。
     *
     * ⚠️ op 20 是「整包快照」，第 8 栏就是 Lucci（`CUDI + 3s + 12`，与 op 122 同一个 setter），
     *   所以这里必须把 `player.lucci` 一起带上；发 0 会把金币清零（见 packet/UserDynamicInfo.kt）。
     * ⚠️ 不补发 op 198 / op 60：op 198 会先清空客户端背包再按 op 60 重建实际装扮；
     *   房间/对局里的形象只依赖 op 20 与 op 105，等下次进频道握手（op 81）再按新角色发 op 60 即可。
     * ⚠️ 对局中（stage 13）不发 op 105：bomber 对象在开局 op 112 时已按槽位建好，
     *   中途改 meta 不会重载模型，只会让房间界面的隐藏槽位状态和服务端不一致。
     */
    fun forceSetCurrentBomber(c: ClientSocket, bomber: Int) {
        if (bomber !in 0..MAX_BOMBER_ID) {
            sendCharHelp(c, bomber.toString())
            return
        }
        val player = c.player
        if (player == null) {
            c.send(
                ChatMessage(
                    SYSTEM_CHAT_SENDER,
                    "!char: no player profile on this connection (playerId=${c.playerId}), ignored",
                ),
            )
            return
        }

        val before = player.bomber
        // 1) 服务端档案：只写 bomber（角色卡已不再作为背包物品下发，见 EquipSlot 注释）
        PlayerService.selectBomber(player.userId, bomber)

        // 2) 服务端房间槽位：只有真占着槽位才改，大厅期 Room.current 为 null
        val room = Room.current
        val slotIdx = room?.slots?.indexOfFirst {
            it.humanClient === c || it.humanUserId == player.userId
        } ?: -1
        if (room != null && slotIdx != -1) room.slots[slotIdx].bomber = bomber

        // 3) 客户端 CUDI：op 20 第 12 栏（角色）+ 第 8 栏（Lucci，按档案当前值，无需再补 op 122）
        c.send(
            UserDynamicInfo(
                bomber = bomber,
                level = player.level,
                lucci = player.lucci,
                win = player.win,
                lose = player.lose,
                draw = player.draw,
            ),
        )

        // 4) 客户端房间槽位头像：只在房间类舞台发（对局中模型已建好，见函数头注释）
        val roomStage = c.stage in ROOM_STAGE_IDS
        if (room != null && slotIdx != -1 && roomStage) {
            val pkt = SlotBomber(slotIdx, bomber)
            if (room.uniqueClients.any()) room.BC(pkt) else c.send(pkt)
        }

        val where = when {
            room == null || slotIdx == -1 -> "not in a room slot, profile + CUDI only"
            roomStage -> "room slot $slotIdx, op105 broadcast"
            c.stage == ClientStage.Game.value -> "in battle, op105 skipped (model stays this match)"
            else -> "stage ${c.stage} is not a room stage, op105 skipped"
        }
        c.send(
            ChatMessage(
                SYSTEM_CHAT_SENDER,
                "!char: ${bomberLabel(before)} -> ${bomberLabel(bomber)}" +
                        " | server bomber=${player.bomber} equips=${player.equips.size}" +
                        " | op20 bomber=$bomber lucci=${player.lucci} | $where",
            ),
        )
        if (CharacterType.entries.none { it.value == bomber }) {
            c.send(
                ChatMessage(
                    SYSTEM_CHAT_SENDER,
                    "!char: warning: $bomber is not a known CharacterType, sent as-is; model/animation may be missing",
                ),
            )
        }
    }

    /**
     * 调试命令 `!ride <vehicle> [row col]`：把一件载具道具「爆」在当前角色脚下。
     *
     * 这是让角色**当场坐上载具**的唯一可行路径 —— 骑乘完全是客户端本地行为：
     * 服务端只能「把道具放到格子上」（S→C op 295 `DynamicItemDrop`，客户端 `sub_548AF3`
     * 逐格调 `CGameMap_SpawnGroundItem(map, srcX, srcY, row, col, itemSeq, itemType, 10)`）；
     * 之后客户端每帧检查自己所在格（`sub_5607AB(map, x, y)` → `sub_45CD3A`），
     * 见到道具就发 C→S op 110，收到回显的 S→C op 143 后走
     * `CBomber::OnEatItem(0x462A32) → sub_534E41 → sub_66064D → sub_65FE86(case 2)`
     * → `CBomber::vtable+260(船id, 像素x, 像素y)`，本地把角色放到载具上。
     * 所以道具落在脚下时是「下一帧就骑上」，没落中则留在地上，走过去照样能骑。
     *
     * ⚠️ 坐标来源：客户端不为「移动」单独发包，服务端唯一能拿到位置的只有动作类
     *    C→S op112（带像素坐标，见 `handler/battle/BomberActionReq.kt`）与放泡 op106
     *    （`SetBomberEventReq` 已写进 [BattleSlotState.gridX]/[gridY]）。
     *    一次都没收到过时是 (0,0)（地图左上角），这时必须显式给 `row col`。
     */
    private fun CommandContext.spawnRideItem() {
        val b = battleOrFail()
        val room = Room.current ?: throw IllegalStateException("not in a room")
        val slotIdx = room.slots.indexOfFirst { it.humanClient === client }
        require(slotIdx >= 0) { "you are not seated in a room slot" }
        requireSeat(b, slotIdx)

        val spec = args.str(0)
            ?: throw IllegalStateException("missing vehicle, known: ${RIDE_ITEMS.keys.joinToString(", ")}")
        val key = spec.lowercase()
        val itemType = RIDE_ITEMS[key] ?: spec.toIntOrNull()
            ?: throw IllegalStateException("unknown vehicle '$spec', known: ${RIDE_ITEMS.keys.joinToString(", ")}")
        require(itemType in RIDE_ITEM_TYPES) {
            "itemType $itemType is not a ride item (action=2), use one of: " +
                RIDE_ITEMS.entries.joinToString(", ") { "${it.key}=${it.value}" }
        }

        val seat = b.slotState(slotIdx) ?: throw IllegalStateException("slot $slotIdx has no battle state")
        val hasRow = args.has(1)
        val hasCol = args.has(2)
        require(hasRow == hasCol) { "give both row and col, e.g. !ride $spec 7 7" }
        val row = if (hasRow) args.int(1) else seat.gridX
        val col = if (hasCol) args.int(2) else seat.gridY
        require(row in 0..12 && col in 0..14) { "cell out of board: row=$row col=$col (row 0..12, col 0..14)" }
        require(MapCatalog.of(room.activeMapId)?.containsCell(col, row) != false) {
            "($row,$col) is outside map ${room.activeMapId}"
        }

        val itemSeq = b.allocateDynamicItemSeq()
        b.sim.board.addGroundItem(itemSeq = itemSeq, row = row, col = col, itemType = itemType, nowMs = b.nowMs())
        // 起飞像素 = 该格中心（x = 40*col + 20，y = 40*row + 39），抛物线极短，视觉上就是"脚下冒出"
        b.broadcast(
            DynamicItemDrop(
                itemId = itemType,
                sourceX = col * CELL_PX + CELL_PX / 2,
                sourceY = row * CELL_PX + CELL_PX - 1,
                drops = listOf(ItemDropEntry(itemSeq = itemSeq, row = row, col = col)),
            )
        )
        reply("!ride: $key itemType=$itemType -> ground item seq=$itemSeq at ($row,$col)")
        if (!hasRow && row == 0 && col == 0) {
            reply("!ride: no position seen yet, assumed (0,0); pass row col to aim, e.g. !ride $spec 7 7")
        }
    }

    private fun CommandContext.handleBotCommand() {
        val sub = args.str(0)?.lowercase()
            ?: throw IllegalStateException("usage: !bot <add|team|ready|trap|kill|brains>")

        when (sub) {
            "brains" -> {
                reply("!bot brains: ${BotBrainRegistry.registeredIds().sorted().joinToString(", ")}")
            }
            "add" -> {
                val room = Room.current ?: throw IllegalStateException("not in a room")
                require(room.isPvpRoom) { "room is ${room.mode}, !bot add requires PvP room" }
                require(room.battle == null) { "cannot add bot during battle" }
                val count = args.int(1, 1).coerceIn(1, 7)
                val brainId = args.str(2)?.lowercase() ?: TacticalBotBrain.BRAIN_ID
                require(BotBrainRegistry.exists(brainId)) {
                    "unknown brain '$brainId', available: ${BotBrainRegistry.registeredIds().sorted().joinToString(", ")}"
                }
                val added = mutableListOf<Int>()
                repeat(count) {
                    room.addServerBot(brainId = brainId, bomber = CharacterType.PoshEvie.value)?.let { added += it }
                }
                require(added.isNotEmpty()) { "no free slot available" }
                reply("!bot add: seated ${added.size} bot(s) at slots=$added brain=$brainId")
            }
            "team" -> {
                val room = Room.current ?: throw IllegalStateException("not in a room")
                val slot = args.int(1)
                val color = args.int(2)
                require(room.slots.getOrNull(slot)?.botOccupant != null) { "slot $slot is not a server bot" }
                room.setSlotColor(slot, color)
                reply("!bot team: slot $slot color=$color")
            }
            "ready" -> {
                val room = Room.current ?: throw IllegalStateException("not in a room")
                val slot = args.int(1)
                val ready = args.int(2, 1) != 0
                require(room.slots.getOrNull(slot)?.botOccupant != null) { "slot $slot is not a server bot" }
                room.setSlotReady(slot, ready)
                reply("!bot ready: slot $slot ready=$ready")
            }
            "trap" -> {
                val b = battleOrFail()
                val slot = args.int(1)
                val state = b.slotState(slot) ?: throw IllegalStateException("invalid slot $slot")
                require(state.actor is BattleActor.ServerBot) { "slot $slot is not a server bot" }
                require(b.trapBotSlot(slot, state.posX, state.posY)) { "bot slot $slot cannot be trapped now" }
                reply("!bot trap: slot $slot trapped at (${state.posX},${state.posY})")
            }
            "kill" -> {
                val b = battleOrFail()
                val slot = args.int(1)
                val state = b.slotState(slot) ?: throw IllegalStateException("invalid slot $slot")
                require(state.actor is BattleActor.ServerBot) { "slot $slot is not a server bot" }
                b.onBomberDie(slot)
                reply("!bot kill: slot $slot eliminated")
            }
            else -> throw IllegalStateException("unknown subcommand '$sub' (add|team|ready|trap|kill|brains)")
        }
    }

    private fun register(
        name: String,
        usage: String,
        desc: String,
        action: CommandContext.() -> Unit,
    ) {
        commands[name.lowercase()] = Command(name, usage, desc, action)
    }

    private class Args(val raw: String) {
        private val tokens by lazy {
            if (raw.isEmpty()) emptyList() else raw.split(SPLIT_REGEX)
        }

        fun int(index: Int): Int =
            tokens.getOrNull(index)?.toIntOrNull()
                ?: throw IllegalArgumentException("argument ${index + 1} must be an integer")

        fun int(index: Int, default: Int): Int =
            tokens.getOrNull(index)?.toIntOrNull() ?: default

        /** 第 index 个词是否存在（区分「没给」和「给了 0」） */
        fun has(index: Int): Boolean = tokens.getOrNull(index) != null

        /** 第 index 个词原样返回，缺省 null（载具名这类非数字参数用） */
        fun str(index: Int): String? = tokens.getOrNull(index)

        fun ints(): List<Int> =
            tokens.map {
                it.toIntOrNull() ?: throw IllegalArgumentException("invalid integer argument: $it")
            }.also {
                require(it.isNotEmpty()) { "at least one slot is required" }
            }
    }
}
