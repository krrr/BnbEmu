package bnbemu.server

import bnbemu.domain.CharacterType
import bnbemu.domain.MAX_BOMBER_ID
import bnbemu.netty.ClientSocket
import bnbemu.packet.ChatMessage
import bnbemu.packet.ClientStage
import bnbemu.packet.ROOM_STAGE_IDS
import bnbemu.packet.SYSTEM_CHAT_SENDER
import bnbemu.packet.StageNotice
import bnbemu.packet.room.SlotBomber
import bnbemu.packet.user.UserDynamicInfo
import bnbemu.service.PlayerService
import bnbemu.service.player



/** 角色 id → 可读名；`CharacterType` 里没有的 id 也照样接受（调试命令不拦），只是标 "undefined" */
private fun bomberLabel(id: Int): String =
    CharacterType.entries.firstOrNull { it.value == id }?.let { "$id(${it.name})" } ?: "$id(undefined)"

/** op 22 公告文本上限：客户端公告控件按单行横幅排版，过长的文本会被截断或溢出 */
private const val MAX_NOTICE_LEN = 120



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

        /** 校验槽位本局真的有玩家/AI 坐着，避免底层函数静默 return 时命令"看起来成功了" */
        fun requireSeat(b: BattleSession, slotId: Int) {
            if (b.slotState(slotId)?.hasSeat != true) {
                throw IllegalStateException("slot $slotId is not seated in this battle")
            }
        }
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
    //   trap <slot> <x> <y>        -> op146 state=2「困住」；必须给坐标，不给则拒绝下发（避免瞬移到左上角）
    //   free <slot> [saverSlot]    -> op146 state=12「脱困」；state 3「被救」需要坐标，本命令不传，自动退回 12
    //   shield <slot>              -> op146 state=9「护盾」；被撞时客户端会自己破盾并报 op112 0xA0
    //   st   <state> <slot> [x y]  -> 广播任意 state 的 op146，用来试每个 state 的语义
    //   notice <text>              -> 广播 S→C op22「舞台顶部公告横幅」，10 秒自动消失
    //   char <id>                  -> 强制设置当前角色（bomber id 0..31）：服务端档案/房间槽位
    //                                 与客户端 CUDI(op20)/房间头像(op105) 一起改，见 forceSetCurrentBomber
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

        register("trap", "<slot> <x> <y>", "trap a bomber (op146 state=2, coords required)") {
            val b = battleOrFail()
            val slot = args.int(0)
            val x = args.int(1, -1)
            val y = args.int(2, -1)
            requireSeat(b, slot)
            require(x >= 0 && y >= 0) { "coordinates required, e.g. !trap $slot 12 7" }
            b.trapBomber(slot, x, y)
            reply("!trap: slot $slot trapped at ($x, $y)")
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

        register("char", "<id>", "force the current bomber (0..$MAX_BOMBER_ID)") {
            forceSetCurrentBomber(client, args.int(0))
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

    /**
     * 调试命令 `!char <id>`：按角色 id 强制设置当前角色，服务端与客户端一起改；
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
            c.send(
                ChatMessage(
                    SYSTEM_CHAT_SENDER,
                    "!char: id must be 0..$MAX_BOMBER_ID (client has 32 CBomberAttr records), got $bomber",
                ),
            )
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
            it.client === c || it.playerId == player.userId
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

        fun ints(): List<Int> =
            tokens.map {
                it.toIntOrNull() ?: throw IllegalArgumentException("invalid integer argument: $it")
            }.also {
                require(it.isNotEmpty()) { "at least one slot is required" }
            }
    }
}
