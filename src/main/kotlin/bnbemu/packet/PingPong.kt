package bnbemu.packet

import bnbemu.netty.PKT

/**
 * S→C op 19 (0x13): 全局心跳 Pong 回包 (`CStage::OnPacket` CA.exe.c:220279 / 220322)
 *
 * 对应客户端 `CMainSystem::sub_68D890` 每 5 秒发送一次的 C→S op 15 心跳包：
 *   - `Encode4(clientTimeMs)`: 原样回显客户端发送的 `timeGetTime()`，客户端调 `sub_68D22A` 计算 3 次滑动平均 RTT
 *   - `Encode4(serverTimeMs)`: 服务端当前毫秒时钟
 */
fun PingPong(
    clientTimeMs: Int,
    serverTimeMs: Int = (System.currentTimeMillis() and 0x7FFFFFFFL).toInt(),
) = PKT {
    Encode4(clientTimeMs)
    Encode4(serverTimeMs)
}
