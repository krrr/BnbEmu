package bnbemu.packet.battle

import bnbemu.netty.PKT

/**
 * 动态道具掉落包，地图现存方块炸开掉落不走这套。例子：金银岛钱堆被炸掉落金币等。
 *
 * @property itemSeq `CItemMan` 动态池分配的序号（`600..999`）
 * @property row     落点行（`0..12`），先 row 后 col
 * @property col     落点列（`0..14`）
 */
data class ItemDropEntry(
    val itemSeq: Int,
    val row: Int,
    val col: Int,
)

/**
 * S→C op 295 (`S2C_GamePacket_Dispatch` L293779 → `sub_548AF3` L278795)：
 * 金银岛金钱方块 (`CGOTileLucci`) 被炸到后，广播金币从瓦片 `(sourceX, sourceY)` 飞向目标格 `(row, col)`。
 *
 * 与 `C→S op 134` (`sub_578D5A`) 的两处关键差异：
 * 1. 起飞像素坐标 `sourceX / sourceY` 为 **2 字节** `E2`（`C→S op 134` 为 `E4`）。
 * 2. 服务端按格从 `CItemMan` 动态保留池 (`600..999`) 分配 `itemSeq` 写入 `count × { E2(itemSeq), E1(row), E1(col) }`。
 *
 * 客户端收到后检查 `!sub_56133D(map, row, col, 1, 0)` 并调 `sub_55C96F(map, sourceX, sourceY, row, col, itemSeq, itemId, 10)`
 * 播放抛物线吐金币动画并生成可拾取的 `CGOItem`。
 *
 * ⚠️ 这个包其实是**通用的「在指定格生成一件地面道具」**：`sub_55C96F` 内部只做
 * 「`ItemMan` 登记 itemType + 占格 + `CGOItem_Spawn` 抛物线」，**不区分道具种类**，
 * 所以 [itemId] 可以是任意 `ItemAttr` 记录下标 —— 调试命令 `!ride` 就是用它把载具道具
 * 摆到角色脚下（见 `server/ChatDebugCommands.kt` 的 `spawnRideItem`）。
 */
fun DynamicItemDrop(
    itemId: Int,
    sourceX: Int,
    sourceY: Int,
    drops: List<ItemDropEntry>,
) = PKT {
    require(drops.size in 1..255) { "DynamicItemDrop count must be 1..255, got ${drops.size}" }
    Encode1(itemId)
    Encode2(sourceX)
    Encode2(sourceY)
    Encode1(drops.size)
    for (drop in drops) {
        Encode2(drop.itemSeq)
        Encode1(drop.row)
        Encode1(drop.col)
    }
}
