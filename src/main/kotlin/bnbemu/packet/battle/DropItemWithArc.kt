package bnbemu.packet.battle

import bnbemu.netty.PKT

// ============================================================================
// S→C op 173 DropItemWithArc —— 局内「一件道具带弧线落到指定格」
// ============================================================================
// 逆向结论 (CA.exe, Locale=EN / v18):
//   分发: 局内分发器 0x0055A4D8 `case 173: S2C_Op173_DropItemWithArc` → 处理函数 0x00548130
//         (宽度已用反汇编核对: 0x78F030 = ReadUInt8 / 0x78F090 = ReadUInt16 / 0x78F100 = ReadUInt32)
//     E1 itemType   → 0x00548130 第一个 E1
//     E2 itemSeq    → `CItemMan` 槽号(本项目的动态道具池 600..999)
//     E4 sourceX    → 抛物线起点的像素 X
//     E4 sourceY    → 抛物线起点的像素 Y
//     E1 row        → 落点行 (0..12)
//     E1 col        → 落点列 (0..14)
//   处理: `if (sub_56133D(map, row, col, 1, 0) == 0) CGameMap_SpawnGroundItem(map, sourceX, sourceY,
//         row, col, itemSeq, itemType, 10);`
//         —— `sub_56133D` 就是「该格是地板且没有东西」的检查, 不通过则**整件不生成**;
//         —— `CGameMap_SpawnGroundItem` (`0x0055C96F`) 内部只做 CItemMan 登记 + 占格 +
//            `CGOItem_Spawn`, 不区分道具种类, 所以任意 `ItemAttr` 下标都能发。
//   `CGOItem_Init` (`0x00471728`) 里 `a6/a7` 就是这里的 sourceX/sourceY:
//     · 两个都是 -1 → 直接落在格子像素上, 标志 `+40 = 5`(无飞行, 用于 op 293 状态恢复);
//     · 否则起点写进 `+38/+39`, 标志 `+40 = 15`(从起点抛物线飞到落点)。
//   ⚠️ **永远不要传 -1**(-1 会被当成"原地生成"), 真端的飞机落点是从飞机当前位置飞出来的。
//
// 与 op 295 (`DynamicItemDrop`, 金银岛金币) 的区别:
//   · 295 是「一次多件 + 起终点都用 E2 + 每件 row/col」, 173 是「一件 + 起点用 E4」;
//   · 295 的 handler 不校验格子上是否已有道具(`sub_56133D` 只在 `!` 分支里 spawn),
//     173 同样, 所以服务端必须自己在**落点为空**时才发, 否则客户端静默丢弃这一件。
fun DropItemWithArc(
    itemType: Int,
    itemSeq: Int,
    sourceX: Int,
    sourceY: Int,
    row: Int,
    col: Int
) = PKT {
    Encode1(itemType)
    Encode2(itemSeq)
    Encode4(sourceX)
    Encode4(sourceY)
    Encode1(row)
    Encode1(col)
}

/**
 * 一次飞机空投里的单件：`itemType` 是 `ItemAttr` 下标，`(row, col)` 是客户端算出来的落点。
 */
data class AirplaneDropTarget(
    val itemType: Int,
    val row: Int,
    val col: Int
)

/**
 * 空投抛物线起点的像素坐标（只由落点列决定）。
 *
 * 真端这里到底填什么没有抓包可证 —— 客户端只要求「不是 -1」即可走抛物线分支，具体起点只影响
 * 观感。这里取**目标列正上方、棋盘外一格处**：飞机在棋盘上方横掠，飞过该列时松手，道具于是
 * 从屏幕顶部近乎垂直地落到落点格，与 `Game/AirPlane1` 波(飞机横掠整屏)的观感一致。
 *
 * 像素约定与客户端一致：格对齐像素 = `(40 * col, 40 * row + 39)`(`CA.exe sub_459A0B`)。
 */
fun airplaneDropSourcePixel(col: Int): Pair<Int, Int> = (col * 40 + 20) to -40
