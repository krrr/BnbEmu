package bnbemu.handler

import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.packet.PingPong

/**
 * C→S op 15 (0x0F): 全局 5 秒心跳 Ping (`CMainSystem::sub_68DC36` -> `sub_68D890`, CA.exe.c:566908)
 *
 * 载荷为：
 *   - `Encode4(clientTimeMs)` (`timeGetTime()`)
 *   - `Encode4(0x12233322)` (固定常量)
 *   - `Encode4(0x12233322)` (固定常量)
 *   - `[可选 Encode4(lastRtt)]` (当 `sub_6C054E(100) != 0`)
 *
 * 对应回包是 **S→C op 19 [PingPong]** (`CStage::OnPacket` CA.exe.c:220322)，
 */
val PingReq = PKTHandler { c ->
    val clientTimeMs = if (readableBytes() >= 4) Decode4 else 0
    if (readableBytes() >= 4) Decode4 // 0x12233322
    if (readableBytes() >= 4) Decode4 // 0x12233322
    if (readableBytes() >= 4) Decode4 // optional lastRtt
    c send PingPong(clientTimeMs = clientTimeMs)
}
