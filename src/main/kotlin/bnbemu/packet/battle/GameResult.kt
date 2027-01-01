package bnbemu.packet.battle

import bnbemu.netty.PKT

// S→C GameResult (Opcode 150 in EN / CA.exe 0x00559854)
// 结构 (约 119 字节):
//   1. Header (11 字节, CA.exe 0x0053E09C -> CGameResultDocument)
//      Decode1: gameType   -> doc+6612  (0 = 普通对局; 非 0 = 任务/通关，见下)
//      Decode1: winnerTeam -> doc+6616  (0 = 蓝队/玩家胜, 1 = 红队/AI 胜)
//      Decode1: unk3       -> doc+6620
//      Decode1: unk4       -> doc+6624  (0 = 第 4 列画 KILLS/SAVES; 非 0 = 画 EXP/LUCCI)
//      Decode1: unk5       -> doc+6628
//      Decode4: delayMs    -> doc+6636  (2500 / 倒计时毫秒数)
//      Decode1: unk7       -> doc+6640  (0xFF / -1 跳过子结构；越界会被钳成 -1)
//      Decode1: unk8       -> doc+6644  (0xFF / -1)
//   2. 8 Slots (CA.exe 0x00541205, 每槽记录 244 字节)
//      slotType = 1 (Human) 共 63 字节字段; slotType = 2 (AI) 只读 5 字节:
//        Decode1 -> +68 结果标签帧索引, Decode1 -> +72 KILLS, Decode1 -> +76 SAVES,
//        Decode2 -> +132 玩家等级徽章显示
//      Human 的关键字段偏移（与 0x00541205 的读取顺序一一对应）:
//        +68 结果标签帧索引 / +72 KILLS / +76 SAVES /
//        +84/+88/+100/+104 CLadderInfo 与房间槽天梯字段（0x5599A8..0x559A75，且 header unk4!=0 时 +84/+92 作 EXP/LUCCI 备用列）/
//        +124 战前等级进度 / +128 战后等级进度（EXP% 列真正的数据源）/
//        +132 房间槽位(edi+0x6C) 与 CUserMap(0x4E03C1) 玩家等级 /
//        +136 CUserDynamicInfo(0x6E4AAD -> CUDI+12*idx+24) 本机玩家战后等级（⚠️ 绝不可写 0，否则回房时 sub_67CAC3(1) 门禁因 0 < 1 弹 InvalidLevelPlayGame 并踢回大厅）/
//        +240/+241/+242 CUserDynamicInfo 胜/负/平场次（0x6E4C72/0x6E4C8C/0x6E4CA6）/
//        +148 带正负号的 EXP 变体（仅 feature 36 分支）/ +152 LUCCI 数字（同时写回房间槽 edi+0xB8）
//   3. Trailer (CA.exe 0x0053E034):
//      每 Human 槽 (slotType=1): 2 字节 (Decode1 × 2)
//
// ⚠️ 2026-11-08 修正两处字段语义（此前都是按布尔量猜的）:
//   1) gameType 必须为 0。客户端结果页装配函数 CA.exe 0x558EE1 第一句就是
//        if (*(dword *)sub_53E1B4(doc) != 0)   // doc+6612 = gameType
//            -> new CGOMissionGlyph，加载贴图 "Game/Mission"（MISSION PERFECT!! 印章）
//      也就是说 gameType=1 会让**普通练习房**的结果页顶部多盖一个 "MISSION PERFECT!!"
//      通关印章（0x44DAE3/0x44DB94）。这就是"普通练习模式不该出现 MISSION"的来源。
//   2) 每槽 +68 不是 win/loss 布尔量，而是"结果标签贴图帧索引"（0..4）：
//        CA.exe 0x46F544(列 2) -> 0x53E7CF(target, x, y, slot+68)
//      实测 0 -> "YOU WIN!!"，1 -> "PERFECT!!"。此前我们给真人写 `winnerTeam==0 ? 1 : 0`、
//      给所有 AI 槽写 0，于是**两行都落到"赢"的帧**：真人 1 = PERFECT!!、
//      电脑对手 0 = YOU WIN!!（正是截图里的现象）。
//      僵尸模式 0x5B574B 里还把它与 header.winnerTeam 做 (0,0)/(1,2) 配对比较，
//      说明它同时充当"阵营/结果"编号，绝不能当 0/1 布尔用。
//   3) EXP% / LUCCI 两列的数据源不是 +84/+92：
//      · EXP% 列（0x46F544 case 5）对真人槽走 0x53E617 = min(槽+124 + 动画进度, 槽+128)，
//        单位是千分比（1000 = 100.0%，0x53F998 里按 /10 与 %10 拆成 "xx.x" + "%"）。
//        动画进度来自 doc+6251（0x46F38F 里由结果窗计时器逐帧写入），初值 0，
//        **所以 +128 只要还是 0，这一列就永远是 00.0%**。+124 = 战前进度，+128 = 战后进度，
//        两者都 < 1000 时按 "+1000 取模" 处理升级回卷。
//      · LUCCI 列（0x46F544 case 6）读 槽+152（E4，有符号，负值会画减号）。
const val WINNER_TEAM_HUMAN = 0
const val WINNER_TEAM_AI = 1
const val WINNER_TEAM_DRAW = 0xFF

private const val RESULT_FRAME_WIN = 0   // "YOU WIN!!"
private const val RESULT_FRAME_LOSE = 2  // "YOU LOSE!!"（0..4 共 5 帧，2 为失去方，需实机复核）
private const val RESULT_FRAME_DRAW = 3  // "DRAW!!"（CA.exe 0x558EE1: v21==3 → CGODrawGlyph "Game/Draw"）

val AI_LEVEL_TO_LEVEL = mapOf(
    0 to 3,
    1 to 10,
    2 to 52,
    3 to 109,
    4 to 163,
)

/**
 * 对局结算单槽位只读快照（让 GameResult 脱离对 Room 单例的直接读取）。
 */
sealed class GameResultSlotSnapshot {
    data object Empty : GameResultSlotSnapshot()
    data class Human(
        val level: Int = 5,
        val win: Int = 0,
        val lose: Int = 0,
        val draw: Int = 0,
        val teamId: Int = WINNER_TEAM_HUMAN,
        val expBefore: Int = 0,      // +124 战前等级进度，千分比（0..1000 = 00.0%..100.0%）
        val expAfter: Int = 50,      // +128 战后等级进度，EXP% 列动画的终点（0 → 5.0%）
        val lucciGained: Int = 100,  // +152 本局获得金币
        val kills: Int = 0,          // +72  KILLS
        val saves: Int = 0,          // +76  SAVES
        val deaths: Int = 0,         // +208 Revival/Survival 扩展列 1 (CA.exe sub_5416AB)
        val maxCombo: Int = 0,       // +212 Revival/Survival 扩展列 2 (CA.exe sub_5416AB)
    ) : GameResultSlotSnapshot()
    data class Ai(
        val aiLevel: Int = 1,
        val teamId: Int = WINNER_TEAM_AI,
        val kills: Int = 0,
        val saves: Int = 0,
    ) : GameResultSlotSnapshot()
}

fun GameResult(
    winnerTeam: Int = 1,
    delayMs: Int = 2500,
    /** 本局结算名册（必填）。抓包基准见测试侧 `CaptureFixtures.OP150_PRACTICE_SLOTS`。 */
    slots: List<GameResultSlotSnapshot>,
    /** 怪物模式最终 Boss 关胜利时置 true（header[0]=1，触发 "MISSION PERFECT!!" 印章）；其余场景恒 false。 */
    missionClear: Boolean = false,
    /**
     * Revival / Survival 模式 (`sessionType = 10`) 时置 true：
     * 客户端 `CSurvivalComponent::sub_573269 -> sub_5416AB` 在每个 `slotType == 1` (Human)
     * 槽位 63 字节末尾立即额外读取 `E1(deaths) + E1(maxCombo)` 写入 `+208 / +212`；
     * 若少写这 2 字节会导致后续槽位解析全部错位。
     */
    survivalMode: Boolean = false,
) = PKT {
    val isDraw = winnerTeam < 0 || winnerTeam == WINNER_TEAM_DRAW
    val headerWinnerTeam = if (isDraw) WINNER_TEAM_DRAW else winnerTeam

    // 1. Header (11 字节)
    Encode1(if (missionClear) 1 else 0) // gameType: 0 = 普通/中间关/失败; 1 = 怪物模式通关印章
    Encode1(headerWinnerTeam)    // winnerTeam / slot (0=玩家胜, 1=AI 胜, 0xFF=平局)
    Encode1(0)                   // unk3
    Encode1(0)                   // unk4 (0 = 第 4 列显示 KILLS/SAVES)
    Encode1(0)                   // unk5
    Encode4(delayMs)             // delayMs
    Encode1(0xFF)                // unk7 (-1)
    Encode1(0xFF)                // unk8 (-1)

    // 2. 8 Slots
    for (slotIndex in 0 until 8) {
        val slot = slots.getOrNull(slotIndex) ?: GameResultSlotSnapshot.Empty
        val slotTeam = when (slot) {
            is GameResultSlotSnapshot.Human -> slot.teamId
            is GameResultSlotSnapshot.Ai -> slot.teamId
            GameResultSlotSnapshot.Empty -> -1
        }
        // 按槽位所属阵营独立计算胜负帧（兼容练习房 0 vs 1 与普通 PvP 多阵营/混战）；平局全员 DRAW
        val frame = when {
            isDraw -> RESULT_FRAME_DRAW
            slotTeam == winnerTeam -> RESULT_FRAME_WIN
            else -> RESULT_FRAME_LOSE
        }

        when (slot) {
            is GameResultSlotSnapshot.Human -> {
                // EXP% 是千分比 0..1000，超界会被客户端当成"升级回卷"（+1000 取模），这里先钳住
                val expFrom = slot.expBefore.coerceIn(0, 1000)
                val expTo = slot.expAfter.coerceIn(0, 1000)
                val slotLucci = slot.lucciGained
                val playerLevel = slot.level.coerceAtLeast(1)
                Encode1(1) // slotType = 1 (Human)
                Encode4(0) // score / unk（客户端读完即丢弃）
                Encode1(frame) // +68 结果标签帧 (RESULT_FRAME_WIN / RESULT_FRAME_LOSE)
                Encode1(slot.kills.coerceIn(0, 255)) // +72 KILLS
                Encode1(slot.saves.coerceIn(0, 255)) // +76 SAVES
                Encode1(0) // +80
                Encode4(expTo) // +84 EXP（备用列布局，header unk4 != 0 时用；0x5599B4 写入 CLadderInfo / 房间槽 +0x3C）
                Encode1(0) // +88 exp bonus % / CLadderInfo / 房间槽 +0x30
                Encode4(slotLucci) // +92 LUCCI（备用列布局）
                Encode1(0) // +96 lucci bonus %
                Encode4(0) // +100 CLadderInfo / 房间槽 +0x54
                Encode1(0) // +104 CLadderInfo / 房间槽 +0x48
                Encode4(0) // +108
                Encode1(0) // +112
                Encode1(0) // +116
                Encode1(0) // +120
                Encode2(expFrom) // +124 战前等级进度
                Encode2(expTo) // +128 战后等级进度 —— EXP% 列真正的数据源
                Encode2(playerLevel) // +132 房间槽位 (edi+0x6C) / CUserMap (0x4E03C1) 玩家等级
                Encode2(playerLevel) // +136 CUserDynamicInfo (0x6E4AAD) 战后等级（>=1，防回房触发 InvalidLevelPlayGame）
                Encode1(0) // +140
                Encode1(slot.win) // +240 CUserDynamicInfo 胜场 (0x6E4C72)
                Encode1(slot.lose) // +241 CUserDynamicInfo 负场 (0x6E4C8C)
                Encode1(slot.draw) // +242 CUserDynamicInfo 平局/场次统计第三项 (0x6E4CA6)
                Encode4(0) // +144
                Encode2(0) // +148 带正负号的 EXP 变体（feature 36 分支才读）
                Encode4(slotLucci) // +152 LUCCI 列 (同时 0x559965 写入房间槽 edi+0xB8)
                // (feature 6 disabled, skipped)
                Encode2(0) // +160
                Encode4(0) // +164
                Encode4(0) // +168
                Encode1(0) // +172
                if (survivalMode) {
                    // CA.exe 0x005416AB (CSurvivalComponent::sub_573269): 每 Human 槽额外 2B
                    Encode1(slot.deaths.coerceIn(0, 255))   // +208
                    Encode1(slot.maxCombo.coerceIn(0, 255)) // +212
                }
            }
            is GameResultSlotSnapshot.Ai -> {
                val aiPlayerLevel = AI_LEVEL_TO_LEVEL[slot.aiLevel] ?: 1
                Encode1(2) // slotType = 2 (AI Bot)
                Encode1(frame) // +68 结果标签帧 —— 输的一方必须写 LOSE 帧，
                               // 写 0 会让电脑对手那行显示 "YOU WIN!!"
                Encode1(slot.kills.coerceIn(0, 255)) // +72 KILLS
                Encode1(slot.saves.coerceIn(0, 255)) // +76 SAVES
                Encode2(aiPlayerLevel) // +132
            }
            GameResultSlotSnapshot.Empty -> {
                Encode1(0) // slotType = 0 (Empty)
            }
        }
    }

    // 3. Trailer (CA.exe 0x0053E034)
    for (slotIndex in 0 until 8) {
        if (slots.getOrNull(slotIndex) is GameResultSlotSnapshot.Human) {
            Encode1(0)
            Encode1(0)
        }
    }
}
