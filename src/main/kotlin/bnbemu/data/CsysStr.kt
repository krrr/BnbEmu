package bnbemu.data

import bnbemu.codec.buildSsdBlock
import bnbemu.codec.ss
import bnbemu.codec.ssdEncode
import bnbemu.codec.u16le
import java.io.ByteArrayOutputStream

// ============================================================================
// S→C op 2：csysstr.ssd 系统字串字典（首连推送 #2）
// ============================================================================
// 归属已按客户端反编译钉死：CStringMan（不是 CQuestStringMan，后者是 op 67 / csysqstr.ssd）。
//   reference/CA.exe.c:556772 sub_682B7C = 首连握手，先发 op 0（带 5 个 revision），
//   再**硬编码**顺序等 193 → 2 → 67 → [61] → 1 → 51；:556805 判 opcode==2 后
//   调 sub_6C406B(CStringMan 单例 dword_993E50)。客户端还会校验包序，缺包即判登录失败。
//   :615262 sub_6C406B 收包：ReadUInt8 作 hasNew —— 1 = 后面跟资料块（解析+比对校验和+写盘），
//   0 = 复制本地缓存流(this+17)后解析，不写盘（此时客户端沿用本地 csysstr.ssd）。
//   :615187 sub_6C3ED6 解析：ReadUInt16 取条数，循环 ReadString(key)/ReadString(value)
//   （sub_78CE60，u32 LE 串长），key 经 sub_75C7E0 逐字符 _mbctolower 后**逐条 merge**
//   进字典 this+3（`sub_57E47F` = map operator[]，不清表；覆盖同名 key、保留本地既有条目）。
//   注意 sub_6B8F7E 会把**收到的这一块**（不是合并后的全表）写回本地 csysstr.ssd：
//   == 所以服务端发的表等于客户端磁盘缓存的新基准，缺的 key 下次启动也补不回来。
//   :615148 sub_6C3E2B 构造 CStringMan：:615164 拼 "csysstr.ssd" → sub_6B9141 读盘。
//   :605273 sub_6B8F7E 写盘：只有块校验和变化才 sub_6B8E3F 覆写文件。
//
// 包体（payload + 2 B opcode）：
//   Encode1Bool(true)       // hasNew = 1
//   Encode4(块长)            // = 下面 SSD 块字节数
//   EncodeBuffer(块)         // = ssdEncode(buildSsdBlock(plain, compress = false))
// 块 = [0x18][u32 LE 块长-5][compress=0][plain]：
//   plain = u16 LE count + count × [ u32 LE keyLen | key | u32 LE valLen | value ]
//   ⚠ 末 2/1 字节走 ssdEncode 的 0xA569 / 0x5A 分支（sub_75DA10 :709321），客户端一直接 4/2/1 三档解码。
//
// 为什么 compress 固定 false：真服就是发未压缩块（抓包 compress=0）。客户端把这个未压缩块的
// 校验和（[compress..末端] 的 Adler-32 变体，sub_78BB60 :747990）与本地文件比对，而本地文件由
// 客户端自己压成 compress=1 后存盘，两者本来就不会相等 —— 所以真服也永远发 hasNew=1，
// 客户端每次登录重写一次内容相同的 csysstr.ssd。改成 compress=true 会偏离基准且没有收益。
//
// 表内容 = 运营可热更的文案子集，不是全部 UI 文本（例如 "ErrCannotLogin" 就不在表内，
// 它在客户端自带 ClientData/ClientString 里）。key 由代码动态拼：CCharacterNameMan 用
// "Ch%02d"（:181615）取角色名，频道描述用 "ChannelDesc%d"（:187140），激战 NPC 台词用
// "AIBattleSay_*"（:354613）；值里的 %s/%d 由客户端在显示时格式化
// （"JoinSession" = "%s has joined.\n" 就是大厅系统消息）。
// ============================================================================

/**
 * csysstr.ssd 单一事实源：文案全部在这里定义，包体实时派生。
 * 条数变化会自动改包长，不需要同步任何 hex 常量。
 */
object CsysStr {

    /**
     * 线上实际下发的系统字串表（key 在客户端会转小写后建索引，查询大小写不敏感）。
     *
     * 包含三部分：
     * - EN 原服热更基础文案；
     * - 激战模式 NPC 台词补全（EN 客户端自带 ClientString 无 AIBattleSay_*，走热更通道补齐，
     *   NPC 序号 0..3 = type 20..23，event 0..6 parameter=0，Prepare parameter=0..3）；
     * - 客户端 `CCharacterNameMan` (`sub_4D7320` :181611) 缺失的 `"Ch%02d"` 角色名映射。
     */
    val entries: Map<String, String> = mapOf(
        // ---- EN 原服基础文案 ----
        "Wriggle" to "Trap and pop goobies to send them to the other team!\nSend the most goobies to win!",
        "MissionWriggleMsg" to "Pop goobies to send them to the other team!\nSend the most goobies to win!",
        "Ch14" to "Posh Dao",
        "Ch18" to "Posh Diz",
        "Ch17" to "Posh Moss",
        "LuxuryKephi" to "Posh Plunk",
        "SuperUni" to "Posh Ike",
        "RoomGameTypeSelectToolTip" to "Filtered Selection",
        "ChannelDesc0" to "Come on in!",
        "WriggleRandom" to "Trap and pop goobies to send them to the other team!\nSend the most goobies to win!",
        "NoItemFound" to "The item you are looking for has not been found or is not currently available. ",
        "QuestStart" to "Start",
        "QuestStop" to "Stop",
        "SquareToolTipGBB" to "Rock Paper Scissors",
        "SquareToolTipAIBattleGuide" to "Battle Mode Tips",
        "SquareToolTipPlayGame" to "Find Match",
        "SquareToolTipFriendSearch" to "Friend Search",
        "Luca" to "Luca is the BEST!!",
        "CreateDlgGameTypeAll" to "All",
        "CreateDlgGameTypeNpcBattle" to "Monster",
        "WannaLeaveLadderRoom" to "CRAZYARCADE orbs collected in this room will be lost. Are you sure you want to leave?",
        "ChannelDesc50" to "Test your skill!",
        "Gather11Balls" to "Collect all CRAZYARCADE orbs for a bonus!",
        "ShowWaitRoomToolTip" to "Only show open rooms",
        "ShowAllRoomToolTip" to "Show all rooms",
        "CreatePracticeRoomToolTip" to "Practice your moves!",
        "ChatIgnoreToolTip" to "Ignore List",
        "ShoutToolTip" to "Megaphone",
        "UserRejectJoinSession" to "You cannot join this room.",
        "SSNMismatched2" to "Your inventory is full. Please delete items in order to buy more. ",
        "SquareMsgDisconnect" to "Disconnected from Town. Please try again.",
        "LobbyButton" to "Return To Lobby",
        "ConnectedTo" to "Online - %s",
        "ConnectedTo2" to "Online - %s [%s]",
        "JoinSession" to "%s has joined.\n",
        "LeaveSession" to "%s has left.\n",
        "MasterJoinSession" to "[Ladder Grade %d %s has joined.]\n",
        "CannotJoinOverflow" to "This channel is full. Please join another channel. ",

        // ---- 激战模式 NPC 台词：Prepare（房间准备阶段 / 开局前，每 NPC 4 句）----
        "AIBattleSay_Prepare_0_0" to "Yo! Let's get this started!",
        "AIBattleSay_Prepare_0_1" to "Ready to get popped?",
        "AIBattleSay_Prepare_0_2" to "I'm taking this one, easy!",
        "AIBattleSay_Prepare_0_3" to "Come on, bring it!",
        "AIBattleSay_Prepare_1_0" to "Let's see what you've got.",
        "AIBattleSay_Prepare_1_1" to "I hope you're not scared.",
        "AIBattleSay_Prepare_1_2" to "I'll try not to hurt you.",
        "AIBattleSay_Prepare_1_3" to "Don't disappoint me.",
        "AIBattleSay_Prepare_2_0" to "Let's play! Come on!",
        "AIBattleSay_Prepare_2_1" to "I'm ready! Are you?",
        "AIBattleSay_Prepare_2_2" to "I'll do my best!",
        "AIBattleSay_Prepare_2_3" to "Ready or not, here I come!",
        "AIBattleSay_Prepare_3_0" to "Boo! Did I scare you?",
        "AIBattleSay_Prepare_3_1" to "Let's play... forever.",
        "AIBattleSay_Prepare_3_2" to "The dark is my friend.",
        "AIBattleSay_Prepare_3_3" to "Welcome to my nightmare.",
        // ---- 激战模式 NPC 台词：AIDie（AI 自己被打倒）----
        "AIBattleSay_AIDie_0_0" to "Aw man! I got popped!",
        "AIBattleSay_AIDie_1_0" to "Heh... not bad, kid.",
        "AIBattleSay_AIDie_2_0" to "Waaah! No fair!",
        "AIBattleSay_AIDie_3_0" to "Even ghosts... can lose...",
        // ---- 激战模式 NPC 台词：UserDie（玩家被 AI 打倒）----
        "AIBattleSay_UserDie_0_0" to "Ha! Told ya I'm the best!",
        "AIBattleSay_UserDie_1_0" to "Too slow, too slow.",
        "AIBattleSay_UserDie_2_0" to "Yay! I win!",
        "AIBattleSay_UserDie_3_0" to "Your soul is mine. Just kidding.",
        // ---- 激战模式 NPC 台词：使用道具（针 / 盾 / 弹簧）----
        "AIBattleSay_AIUseItemNeedle_0_0" to "Catch me if you can!",
        "AIBattleSay_AIUseItemNeedle_1_0" to "Zip! Out of my way.",
        "AIBattleSay_AIUseItemNeedle_2_0" to "Wheee! Here I go!",
        "AIBattleSay_AIUseItemNeedle_3_0" to "You can't catch a ghost.",
        "AIBattleSay_AIUseItemShield_0_0" to "Ha! Can't touch this!",
        "AIBattleSay_AIUseItemShield_1_0" to "Try harder, loser.",
        "AIBattleSay_AIUseItemShield_2_0" to "Nope! Not today!",
        "AIBattleSay_AIUseItemShield_3_0" to "Nothing gets through me.",
        "AIBattleSay_AIUseItemSpring_0_0" to "Boing! See ya up there!",
        "AIBattleSay_AIUseItemSpring_1_0" to "Up, up and away.",
        "AIBattleSay_AIUseItemSpring_2_0" to "Wheee! So high!",
        "AIBattleSay_AIUseItemSpring_3_0" to "Come fly with me... if you dare.",
        // ---- 激战模式 NPC 台词：结算（AI 胜 / AI 负）----
        "AIBattleSay_AIWin_0_0" to "Yeah! Nobody beats G-sta!",
        "AIBattleSay_AIWin_1_0" to "That was almost fun.",
        "AIBattleSay_AIWin_2_0" to "Yay! I'm the best!",
        "AIBattleSay_AIWin_3_0" to "The dark always wins.",
        "AIBattleSay_AILose_0_0" to "No way! Rematch, rematch!",
        "AIBattleSay_AILose_1_0" to "Hmph. You got lucky.",
        "AIBattleSay_AILose_2_0" to "Waaah! I wanna go again!",
        "AIBattleSay_AILose_3_0" to "I'll be back... I always am.",

        // ---- 缺失角色名补全（0..7 与 10..12 由客户端/上表覆盖）----
        "Ch08" to "Sue",
        "Ch09" to "HooU",
        "Ch15" to "Posh Sue",
        "Ch16" to "Posh Boz",
        "Ch19" to "Ray",
        "Ch25" to "Posh HooU",
        "Ch26" to "Lucy",
        "Ch27" to "Posh Ray",
        "Ch28" to "Posh Lucy",
        "Ch30" to "Erini",
        "Ch31" to "Posh Erini",

        // ---- 创建房间 / 房间信息对话框：游戏子模式说明 Tooltip ----
        "CreateDlgRenewGTSurvival" to "Respawn after getting popped! Score the most KOs to win!",
        "CreateDlgRenewGTHedgehog" to "Popped players turn into spiky hedgehogs that can pop foes or rescue teammates!",
        "CreateDlgRenewGTCaptain" to "Protect your Captain! If the Captain is popped, the whole team loses!",
        "CreateDlgRenewGTTimebomb" to "Pass the ticking time bomb to another player before it explodes!",
    )

    /** csysstr.ssd 缓存体明文：u16 LE 条数 + 逐条两个 u32 LE 长度前缀串。 */
    val plain: ByteArray by lazy { serializePlain(entries) }

    /** 未编码的 SSD 块：[0x18][u32 LE 块长-5][compress=0][plain]。 */
    val block: ByteArray by lazy { buildSsdBlock(plain, compress = false) }

    /** 上线的块字节（ssdEncode 的 4/2/1 三档变换结果），供 FirstInfoInit 直接下发。 */
    val wireBlock: ByteArray by lazy { ssdEncode(block) }

    /** 序列化缓存体；条数上限是线上 u16，超了客户端会截断。 */
    fun serializePlain(entries: Map<String, String>): ByteArray {
        require(entries.size <= 0xFFFF) { "csysstr 条数 ${entries.size} 超出 u16 上限" }
        val w = ByteArrayOutputStream()
        w.u16le(entries.size)
        for ((key, value) in entries) {
            w.ss(key)
            w.ss(value)
        }
        return w.toByteArray()
    }
}
