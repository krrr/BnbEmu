package bnbemu.packet.room

import bnbemu.netty.PKT

/**
 * S→C op 101: RemovePlayer（普通房/准备阶段移出槽位玩家）。
 *
 * 逆向确认（CA.exe `sub_4F5924` op 101 → 虚表 `+412` → `sub_4F61BD`）：
 *   - `Encode1(slotId)` ：槽号 `0..7`（高位 `0x80` 置位则跳过）
 *   - `Encode4(userId)` ：传给 `sub_6892A2(CFxContext, slot, userId)` 清槽
 *   - `Encode1(banned)` ：`0` = `"LeaveSession"` 离开提示，`1` = `"BannedBySuperChief"` 踢出提示
 */
fun RemovePlayer(
    slotId: Int,
    userId: Int,
    banned: Boolean = false,
) = PKT {
    Encode1(slotId and 0x7F)
    Encode4(userId)
    Encode1(if (banned) 1 else 0)
}
