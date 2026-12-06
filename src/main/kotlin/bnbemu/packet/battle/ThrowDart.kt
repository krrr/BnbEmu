package bnbemu.packet.battle

import bnbemu.netty.PKT

// S→C ThrowDart (opcode 147 / 0x93) —— 局内飞镖飞行视觉广播（对齐 CA.exe 0x005496CE / CGODart）
//
// 逆向定位：
//   局内分发器 0x0055A4D8 的 case 147 -> 0x005496CE：
//     Decode1(reserved)    // 必须为 0 才继续创建 CGODart
//     Decode2(startPixelX) // 40 * col
//     Decode2(startPixelY) // 40 * (row + 1)（sub_44CBC9 内部会再减 20px 做居中渲染）
//     Decode1(direction)   // 0=LEFT, 1=UP, 2=RIGHT, 3=DOWN
//     Decode2(rangePx)     // 射程像素（40 的倍数）
//   随后 malloc(0x80) -> CGODart_Ctor(0x44CB79) -> sub_44CBC9(x, y, dir, rangePx) 加载 "Item/ThrownDart"
//   并挂载到全局渲染对象池 dword_993CD0。
//
// ⚠️ 本包仅播放飞镖飞行动画，引爆目标水泡仍由服务端下发 S→C op 138 SetBombState(bombId, state=0)。
fun ThrowDart(
    startPixelX: Int,
    startPixelY: Int,
    direction: Int,
    rangePx: Int,
    reserved: Int = 0,
) = PKT {
    Encode1(reserved and 0xFF)
    Encode2(startPixelX)
    Encode2(startPixelY)
    Encode1(direction and 0xFF)
    Encode2(rangePx)
}
