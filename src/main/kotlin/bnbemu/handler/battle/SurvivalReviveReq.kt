package bnbemu.handler.battle

import bnbemu.netty.Decode1
import bnbemu.netty.PKTHandler
import bnbemu.server.Room

/**
 * C→S op 144 (`0x90`): Revival / Survival 模式角色复活完成上报 (`CA.exe 0x005736C3`).
 *
 * 当客户端 `CReviveContext::sub_5692C2` 判定某本机槽位已满 4500ms 复活倒计时并执行完
 * `CGOSurvivalBomber::sub_5741F4(spawnPosIdx)` 后，由客户端发送 `E1(slotId)`（1 字节）。
 * 服务端据此同步完成该槽位在仿真器中的复活、出生点复位与保护期。
 */
val SurvivalReviveReq = PKTHandler { c ->
    if (readableBytes() < 1) return@PKTHandler
    val reportedSlot = Decode1
    val room = Room.current ?: return@PKTHandler
    val slotId = room.resolveHumanSlot(c, reportedSlot) ?: return@PKTHandler
    room.battle?.onSurvivalClientRevived(slotId)
}
