package bnbemu.handler.battle

import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.PKTHandler
import bnbemu.server.Room
import bnbemu.utils.debugMode
import io.netty.buffer.ByteBuf
import org.tinylog.kotlin.Logger

// ============================================================================
// C→S op 132 AirplaneDropReq —— 局内「飞机飞过、往某几格投道具」
// ============================================================================
// 逆向结论 (CA.exe, Locale=EN / v18), 发包点唯一:
//
//   CGameStage_StepTicks (0x0055A432)
//     └─ sub_551626 (0x00551626)          ← 每帧调, 飞机的**唯一**调度器
//          if (firstDropMs==0 || intervalMs==0) return;      // 时间轴来自 S→C op 175
//          if (firstDropMs >= elapsed) return;
//          if (lastDropMs && elapsed-lastDropMs <= intervalMs) return;
//          if ((rand()&7) != 0) return;                      // 1/8 概率
//          lastDropMs = elapsed;
//          └─ sub_54FFC6 (0x0054FFC6)     ← 挑格子挑道具 + 发**本包**
//
//   sub_54FFC6 做的事 (没有本地生成任何道具):
//     1. `sub_53755D (0x0053755D)` 枚举候选落点：行 2..rows-1、每列 `sub_5345B3(map, col, row, -1, -1)`
//        为真的格子，按行分桶 → 随机挑一行 → 打乱 → 取 `rand()%min(len-1,2)+1` 个，
//        即一次**最多 2 件**；
//     2. 每件 `sub_65E286 (0x0065E286)` 从 `CItemMan+0x26484` 那个 100 槽池子(由 S→C op 175
//        建立)里 `rand()%100` 抽一件；抽到 `-1` 立即中止；任务图模式下有小概率改走本地列表；
//     3. 组包发送, 然后**什么都不做** —— 本地既不生成道具也没有待确认队列；真正的落地是服务端
//        把每件写成一条 S→C op 172 条目后, 由客户端 CGOItemBird 自己飞过去抛下来的
//        (见 packet/battle/MapEventSync.kt)。
//
// 载荷 (0x0055008A 起逐条写, 宽度已用反汇编核对: 0x78D080=E2 / 0x78D040=E1 / 0x78D060=E1):
//   E2 sessionA   = sub_532BC3(ctx) → CGameContext 在 CGameStage 里的槽号(本项目 0/1/2)
//   E2 themeId   = sub_687C57(session) → 会话 +0x1F4 的字段(与 op 172 的 themeId 同源)
//   E1 count      条目数(实测 1..2)
//     count × [E1 itemType, E1 row, E1 col]     ← 注意线序是 **item → 行 → 列**
//
// 服务端**必须**把每件落成一条 S→C op 172 条目并整房广播: 客户端本地没有道具实例, 不回包=
// 屏幕上一个东西都不出现; 而 op 172 同时承载「飞机出现」与「逐件落地」两件事。
val AirplaneDropReq = PKTHandler { c ->
    val request = decodeAirplaneDropRequest()
    if (request == null) {
        Logger.warn("[op132] 飞机空投包体不符 (剩余 ${readableBytes()}B), 只消费不下发")
        skipBytes(readableBytes())
        return@PKTHandler
    }
    if (readableBytes() > 0) skipBytes(readableBytes())

    val battle = Room.current?.battle
    if (battle == null) return@PKTHandler
    if (debugMode) {
        Logger.debug(
            "[op132] 飞机空投 session=${request.sessionA} themeId=${request.themeId} " +
                "targets=${request.targets.joinToString { "${it.itemType}@(${it.row},${it.col})" }}"
        )
    }
    battle.onAirplaneDrop(
        client = c,
        sessionA = request.sessionA,
        themeId = request.themeId,
        targets = request.targets,
    )
}

/** 客户端算好的一次空投（服务端只校验与转发，不参与挑格子挑道具）。 */
data class AirplaneDropRequest(
    val sessionA: Int,
    val themeId: Int,
    val targets: List<AirplaneDropTarget>,
)

/**
 * 解 C→S op 132；布局不符返回 null（调用方跳掉剩余字节，绝不因坏包断线）。
 *
 * 校验口径：
 * - `count` 按真端同一处 `sub_54FFC6` 的上限取 1..3（实测 1..2，留 1 件余量给不同地图版本）；
 * - 条目必须恰好 `3 * count` 字节，多出来的一律当畸形包丢弃（不能猜着读，字段会错位）；
 * - 具体格子/道具合法性由 [bnbemu.server.BattleSession.onAirplaneDrop] 按本局棋盘判定。
 */
fun ByteBuf.decodeAirplaneDropRequest(): AirplaneDropRequest? {
    if (readableBytes() < 5) return null
    val sessionA = Decode2
    val themeId = Decode2
    val count = Decode1
    if (count !in 1..3) return null
    if (readableBytes() != count * 3) return null
    val targets = List(count) {
        AirplaneDropTarget(itemType = Decode1, row = Decode1, col = Decode1)
    }
    return AirplaneDropRequest(sessionA, themeId, targets)
}

/**
 * 一次飞机空投里的单件：`itemType` 是 `ItemAttr` 下标，`(row, col)` 是客户端算出来的落点。
 */
data class AirplaneDropTarget(
    val itemType: Int,
    val row: Int,
    val col: Int
)