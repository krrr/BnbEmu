package bnbemu.packet.battle

import bnbemu.netty.PKT

// ============================================================================
// S→C op 172 MapEventSync —— 地图事件(波)时间轴同步
// ============================================================================
// 逆向结论 (CA.exe):
//   分发: 局内分发器 0x0055A76D `sub eax,0xAC; cmp eax,0x18; jmp [eax*4+0x55AA64]`
//         表项 0 → 0x0055A7B0 → call 0x00559FA1 (处理器)
//   处理: 0x00559FA1 按下列顺序读字段, 两个会话字段校验不过则**整包静默丢弃**,
//         通过后把 (eventId, timeMs, 三组条目数组) 交给 CGameContext::OnEvent 0x00533DBE。
//   分发: 0x00533DBE 遍历 CGameContext+0x3D558 的事件链表, 用 0x0047201F 取事件的
//         `[event+0x104]` 事件 id 与包内 eventId 比对, 命中后调用 0x0047299C 激活事件。
//   激活: 0x0047299C 把 "Wave/" + 事件波文件名交给 0x767920 播放; 飞机事件的默认波文件是
//         "Game/AirPlane1" (0x0089377C), 对应 .?AVCAirPlaneEvent@@ / .?AVCMapActionAirplane@@。
//
// body = E2(sessionA) E2(themeId) E1(eventId) E4(timeMs) E1(count)
//        + count × [E1 itemType + E2 itemSeq + E1 dropRow + E1 dropCol]
//   - sessionA: 必须等于 [session->0x30CC]->+0x3E080 (getter 0x00532BC3)，即 CGameContext 槽号(0/1/2)
//   - themeId: 必须等于 0x00687C57 的返回值 (经 0x4DC798 读取会话+0x1F4)
//     —— 两者与 C→S op 132 前两栏是**同一对 getter**，房内是同一份值，所以本包可以整房广播
//   - eventId : 事件 id; 抓包恒 1
//   - timeMs  : 事件时钟，必须与 op136 GameStart 首栏 clockBaseMs 同一时间基准：
//               0x00533DCC 会算 `timeMs - CGameClock+5` 得到 CGOItemBird 的相对启动时刻，
//               即本项目发 `clockBaseMs + 对局已进行毫秒`。抓包样本 401/801/... 只对应当时
//               服务器的 clockBase，不能脱离 op136 基准照抄成「对局已进行毫秒」。
//   - count   : 条目数, 处理器用 0x0055EAAD 校验不超过地图容量; **一次空投 = 一件一条目**
//   - 条目字段（按 0x004725DA 的实际用法命名，每条独立落地）：
//       · itemType / itemSeq : 落地的道具类型 / `CItemMan` 实例序号（动态段 600..999）
//       · dropRow            : 落点行。⚠️ **第一条条目的 row 同时是起飞高度**
//                              `Y = 40*row - 40`（激活函数 0x0047299C：`*(this+54) = 第一条条目的 row`）
//       · dropCol            : 落点列。飞机 X 越过 `40*col` 时抛下这一件
//                              （Tick 里 `birdX + 2 < 40*col` 继续等，否则
//                               `CGameMap_SpawnGroundItem(map, 40*col+20, 40*row-119, row, col, seq, type, 100000)`）
//
// ⚠️ 用途订正 (2026-12): 这条包是**空投飞机的唯一开关，也是落物的载体**。事件链里只有
//    CGameContext 构造时塞进去的那一个 CGOItemBird (事件 id 恒 1)，激活它会加载 "Game/AirPlane1"
//    动画并播 "Wave/Game/AirPlane1" 音效 —— 不发它飞机永远不出现；而条目标里的 `itemType/itemSeq`
//    就是客户端真正生成那件地面道具的参数。见 docs/agents-notes-battle.md。
//    服务端在收到 C→S op 132 且至少一件道具能落地时整房广播一包（两个 session 字段原样取该客户端
//    上报的值，房内一致，别家不会丢包）。
// ⚠️ 命名订正: 旧名 ItemThrow / "AI 道具抛掷" 是错的。客户端 AI 完全在本地运行
//    (CAIPlayer / CAIGoal* 系列, 如 .?AVCAIGoalBomb@@), 与本包无关; 对局推进也不需要
//    服务端周期广播本包。真实服务器用它驱动地图事件(飞机波)的时间轴。
// ⚠️ EN 真实 opcode = 172 (tst.pcap stream4 sq=343~400 逐包 CRC8 验证), 不是局内 +200 偏移的 374。
fun MapEventSync(
    sessionA: Int,
    themeId: Int,
    eventId: Int,
    timeMs: Int,
    entries: List<MapEventEntry> = emptyList()
) = PKT {
    Encode2(sessionA)
    Encode2(themeId)
    Encode1(eventId)
    Encode4(timeMs)
    Encode1(entries.size)

    entries.forEach { entry ->
        Encode1(entry.itemType)
        Encode2(entry.itemSeq)
        Encode1(entry.dropRow)
        Encode1(entry.dropCol)
    }
}

/**
 * op172 单条地图事件参数（线序 = E1 itemType / E2 itemSeq / E1 dropRow / E1 dropCol）。
 *
 * 一条 = 一件空投道具，客户端 `CGOItemBird::Tick`（`0x004725DA`）逐条落地：
 * - [itemType] / [itemSeq]：落地道具的类型（`ItemAttr` 下标）与 `CItemMan` 实例序号；
 *   序号必须是 `600..999` 动态段且不能与场上活着的实例重复（见 `BattleSession.allocateDynamicItemSeq`）。
 * - [dropRow]：落点行；**第一条条目的它同时是起飞高度** `40*row - 40`（`0x0047299C`）。
 * - [dropCol]：落点列；飞机 X 越过 `40*col` 时才抛下这一件。
 *
 * 落地坐标由客户端算：`sourceX = 40*col + 20`、`sourceY = 40*row - 119`（比落点高三格，自带抛物线）。
 */
class MapEventEntry(
    val itemType: Int = 0,
    val itemSeq: Int = 0,
    val dropRow: Int = 0,
    val dropCol: Int = 0,
)
