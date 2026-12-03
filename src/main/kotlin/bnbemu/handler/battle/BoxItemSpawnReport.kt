package bnbemu.handler.battle

import bnbemu.utils.debugMode
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.server.Room
import org.tinylog.kotlin.Logger

// C→S BoxItemSpawnReport (EN op 154 / 0x9A)
// 逆向定位:
//   CA.exe 0x0053DD81 / 0x0053DDD1 / 0x00461399 / 0x0046D5C3 / 0x0046D986 / 0x0046D9F8 / 0x0046DB1D
//   客户端在多种状态下复用 op 154 进行事件/状态上报:
//   1. action = 5 (0x0046DB1D CGOGameBomber::OnDie): 角色死亡上报 (4 字节)
//      Decode2(slotId) + Decode2(action = 5)
//   2. action = 4 (0x0053DDD1): 水泡爆炸炸开箱子生成地面道具列表上报 (变长)
//      Decode2(subType = 0) + Decode2(action = 4) + Decode2(slotId) + Decode2(count)
//      + count * [Decode2(itemSeq) + Decode2(gridY) + Decode2(gridX) + Decode1(flag)]
//   3. action = 1 (0x0046D5C3 / 0x0053DD81): 炸弹/实体状态同步 (8 字节)
//      Decode2(slotId) + Decode2(action = 1) + Decode4(token)
//   4. action = 2 / 3 (0x0046D986 / 0x0046D9F8): 角色受困(水泡中)/被救状态变更 (4 字节)
//      Decode2(slotId) + Decode2(action = 2/3)
//   5. action = 0 (0x00461399): 角色使用道具脱困 (如自救针 Item/Niddle, 8 字节)
//      Decode2(slotId) + Decode2(action = 0) + Decode2(arg1) + Decode2(arg2)
val BoxItemSpawnReport = PKTHandler { c ->
    if (readableBytes() < 4) {
        skipBytes(readableBytes())
        return@PKTHandler
    }
    val first = Decode2
    val action = Decode2
    // 诊断用: 阵亡音效 / 被困音效都依赖这里的 action (见 docs/agents-notes-battle.md)。
    // 目前实战只见过 1 / 4 / 0; 2(被困) 3(被救) 5(阵亡) 对 AI 一律不发, 打日志便于验证。
    if (debugMode) Logger.debug("[op154] slot=$first action=$action 剩余=${readableBytes()}B")
    when (action) {
        5 -> {
            // 角色死亡上报: first 为 slotId
            val slotId = first
            Room.current?.battle?.onBomberDie(slotId)
        }
        4 -> {
            val slotId = Decode2
            val count = Decode2
            val battle = Room.current?.battle
            val nowMs = System.currentTimeMillis()
            repeat(count.coerceIn(0, 64)) {
                if (readableBytes() < 7) return@repeat
                val itemSeq = Decode2
                val gridY = Decode2 // col
                val gridX = Decode2 // row
                val flag = Decode1  // 0 = box, 1 = obstacle
                battle?.onBoxItemSpawnEntry(
                    itemSeq = itemSeq,
                    row = gridX,
                    col = gridY,
                    flag = flag,
                    nowMs = nowMs,
                )
            }
        }
        1 -> {
            val token = Decode4
        }
        2 -> {
            // 真人受困状态同步，供服务端 Bot 感知（救队友 / 补刀敌人）
            // 不会为AI发
            Room.current?.battle?.onHumanTrappedReport(first)
        }
        3 -> {
            // 真人脱困/被救状态同步
            // 不会为AI发
            Room.current?.battle?.onHumanRescuedReport(first)
        }
        0 -> {
            val arg1 = Decode2
            val arg2 = Decode2
            // 真人使用自救针脱困：清状态并广播 S→C op 146 state=12
            Room.current?.battle?.onHumanSelfNeedle(first)
        }
        else -> {
            // 防御式读取剩余字节，防止未预期的变体引发 IndexOutOfBoundsException 导致断线
            if (readableBytes() >= 4) {
                val arg1 = Decode2
                val arg2 = Decode2
            }
        }
    }
    if (readableBytes() > 0) {
        skipBytes(readableBytes())
    }
}
