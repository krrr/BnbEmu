package bnbemu.packet

import bnbemu.netty.PKT
import bnbemu.packet.battle.serverClockMs

/**
 * S→C op 19 (0x13): 全局心跳 Pong 回包 (`CStage::OnPacket` CA.exe.c:220279 / 220322)
 *
 * 对应客户端 `CMainSystem::sub_68D890` 每 5 秒发送一次的 C→S op 15 心跳包：
 *   - `Encode4(clientTimeMs)`: 原样回显客户端发送的 `timeGetTime()`，客户端调 `sub_68D22A` 计算 3 次滑动平均 RTT
 *   - `Encode4(serverTimeMs)`: 服务端当前毫秒时钟；**必须与 op 136 [bnbemu.packet.battle.GameStart] 共用
 *     [serverClockMs] 同一基准**，否则 `CGameStage::sub_548257` 计算 `serverTimeMs + RTT/2 - clockBaseMs`
 *     会产生巨大偏移，直接把对局 `CGameClock` 快进或冻结（导致倒计时归零、飞机提早空投等异常）。
 */
fun PingPong(
    clientTimeMs: Int,
    serverTimeMs: Int = serverClockMs(),
) = PKT {
    Encode4(clientTimeMs)
    Encode4(serverTimeMs)
}
