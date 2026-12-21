package bnbemu.packet.battle

import bnbemu.netty.PKT

// S→C SetSlotFlag (Opcode 137 in EN / CA.exe 0x5480C1 S2C_Op137_SetSlotFlag)
// 将 CGameStage+0x30A4 (this+3113+slotId) 槽位就绪标志置 1：
// - 右侧局内玩家列表 (sub_5686C5) 据此将对应槽位名字由灰 RGB(196,196,196) 变为白 RGB(255,255,255)
// - 对本机槽位同时停止 sub_54994C 的 1000ms UDP 周期探测
// 结构 (1 字节):
//   Decode1: slotId (0..7，客户端底层数组容量 10 项但无越界检查)
fun SetSlotFlag(slotId: Int) = PKT {
    require(slotId in 0..7) { "SetSlotFlag slotId out of range: $slotId" }
    Encode1(slotId)
}
