package bnbemu.packet.battle

import bnbemu.netty.PKT

// 局内炸弹状态/引爆 (S→C op 138 in EN / op 353 in TW_5)
// EN 结构 (CA.exe 0x5481BD):
//   Encode1(count) + N * [Encode2(bombId) + Encode1(state) + if (state == 0) Encode4(param)]
fun SetBombState(bombId: Int, state: Int = 0, param: Int = 0) = PKT {
    Encode1(1)
    Encode2(bombId)
    Encode1(state)
    if (state == 0) {
        Encode4(param)
    }
}

fun SetBombStateBatch(bombIds: List<Int>, state: Int = 0, param: Int = 0) = PKT {
    Encode1(bombIds.size)
    bombIds.forEach { id ->
        Encode2(id)
        Encode1(state)
        if (state == 0) {
            Encode4(param)
        }
    }
}