package bnbemu.packet.battle

import bnbemu.netty.PKT

/**
 * S→C op 161 (`0xA1`): Revival / Survival 模式复活排程 (`CA.exe 0x00573F55 -> sub_573130 -> CReviveContext::sub_568F5C`).
 *
 * 客户端 `CSurvivalComponent::OnPacket` (`0x00573F55`, `161 - 154 == 7`) 读 6 字节：
 * - `Decode1(slotId)`: 待复活槽位 (`0..7`)
 * - `Decode1(spawnPosIdx)`: 目标复活出生点索引（传给地图 `sub_55DB7C` 换算格子与像素 `(40*col, 40*row+39)`）
 * - `Decode4(deathTimeMs)`: 死亡时刻对应的对局已流逝毫秒数（对齐客户端 `sub_532B56`）。
 *   ⚠️ **绝不可为 0**：客户端 `CReviveContext::sub_568F94` 以 `deathTimeMs != 0` 判断该槽位是否处于待复活态；
 *   传 0 会导致客户端永远不触发复活。
 *
 * 客户端在 `CReviveContext::sub_5692C2` 每帧检查 `elapsedMs > deathTimeMs && elapsedMs - deathTimeMs > 4500`，
 * 到期后调用 `CGOSurvivalBomber::sub_5741F4(spawnPosIdx)` 瞬移复活并赋予 80 帧无敌闪烁，
 * 若为本机玩家还会上发 `C→S op 144 (SurvivalReviveReq)` 通知服务端。
 */
fun SurvivalReviveSchedule(
    slotId: Int,
    spawnPosIdx: Int,
    deathTimeMs: Int,
) = PKT {
    Encode1(slotId and 0xFF)
    Encode1(spawnPosIdx and 0xFF)
    Encode4(deathTimeMs.coerceAtLeast(1))
}
