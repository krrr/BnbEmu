package bnbemu.packet.battle

import bnbemu.netty.PKT

/**
 * S→C op 154 (`0x9A`): Revival / Survival 模式击杀与连杀计分同步 (`CA.exe 0x00573F55 -> sub_573D23`).
 *
 * 客户端 `CSurvivalComponent::OnPacket` (`0x00573F55`, 由 `CGameStage::OnPacket` `LABEL_108` 转发) 读 5 字节：
 * - `Decode1(victimSlot)`: 死者槽位 (`0..7`, 无效/跳过传 `0xFF`) → 清零其连杀 (`combo = -1`) 并写累计死亡数 `deaths` (`+24`)
 * - `Decode1(killerSlot)`: 击杀者槽位 (`0..7`, 自爆/超时/无击杀者传 `0xFF`) → 写累计击杀数 `kills` (`+16`) 与连杀 `combo` (`+28`)
 * - `Decode1(victimDeaths)`: 死者累计死亡数
 * - `Decode1(killerKills)`: 击杀者累计击杀数（`1..99` 时在击杀者头顶绘制击杀数精灵）
 * - `Decode1(killerCombo)`: 击杀者当前连杀数（`1..99` 时在击杀者头顶绘制连杀图标与数字；`0` 不显示连杀）
 *
 * 写入后客户端自动调用 `sub_573A3B` 重算各阵营排名与领先队皇冠 (`Game/Kill_Crown`) 并刷新右侧 HUD 杀敌数。
 */
fun SurvivalScoreSync(
    victimSlot: Int,
    killerSlot: Int,
    victimDeaths: Int,
    killerKills: Int,
    killerCombo: Int,
) = PKT {
    Encode1(victimSlot and 0xFF)
    Encode1(killerSlot and 0xFF)
    Encode1(victimDeaths.coerceIn(0, 255))
    Encode1(killerKills.coerceIn(0, 255))
    Encode1(killerCombo.coerceIn(0, 255))
}
