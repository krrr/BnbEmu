package bnbemu.handler.battle

import bnbemu.utils.debugMode
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.server.Room
import bnbemu.server.SlotOccupant
import org.tinylog.kotlin.Logger

// C→S (op 154 / 0x9A)
// 逆向定位:
//   CA.exe 0x0053DD81 / 0x0053DDD1 / 0x00461399 / 0x0046D5C3 / 0x0046D986 / 0x0046D9F8 / 0x0046DB1D
//   客户端在多种状态下复用 op 154 进行事件/状态上报:
//   1. action = 5 (0x0046DAE4, CGOGameBomber::vtable[+0x1E0]): 人参（Wild Ginseng）状态清除/到期上报 (4 字节)
//      Decode2(slotId) + Decode2(action = 5)
//      注意：该函数在人参 500 帧到期（0x0046892C）与角色死亡清状态（0x00464199）时均会被调用，并非死亡上报；
//      真正的角色死亡上报走 C→S op 112 action=0x40（BomberActionReq）。
//   2. action = 4 (0x0053DDD1): 水泡爆炸炸开箱子生成地面道具列表上报 (变长)
//      Decode2(subType = 0) + Decode2(action = 4) + Decode2(slotId) + Decode2(count)
//      + count * [Decode2(itemSeq) + Decode2(gridY) + Decode2(gridX) + Decode1(flag)]
//   3. action = 1 (0x0046D5C3 / 0x0053DD81): 炸弹/实体状态同步 (8 字节)
//      Decode2(slotId) + Decode2(action = 1) + Decode4(token)
//   4. action = 2 (0x0046D959, vtable[+0x1D4]): 超人道具（ItemSuperMan）状态结束/清零通知 (4 字节)
//      Decode2(slotId) + Decode2(action = 2)
//      注意：不是角色进泡；真正的进泡上报走 C→S op 112 action=0x20（BomberActionReq）。
//   5. action = 3 (0x0046D9CB, vtable[+0x1D8]): 道具/能力标志位（bomber+0x53C）清零通知 (4 字节)
//      Decode2(slotId) + Decode2(action = 3)
//      注意：不是角色脱困；真正的脱困/被救上报走 C→S op 112 action=0x30（BomberActionReq）。
//   6. action = 0 (0x0046133A C2S_Op154_Action0): 拾取主动道具放入快捷栏时，上报槽位内原有的旧道具 (8 字节)
//      Decode2(slotId) + Decode2(action = 0) + Decode2(prevItemId, 空为 0xFFFF) + Decode2(prevCount)
val BomberEventReportReq = PKTHandler { c ->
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
            // CA.exe 0x0046DAE4: 人参（Wild Ginseng）计时器 +0x2AC4 归零（15s 到期）或死亡清状态时发送。
            // 不是角色死亡；真正死亡上报走 op 112 action=0x40。
            if (debugMode) Logger.debug("[op154] slot=$first action=5 人参状态结束/清除通知")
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
            // CA.exe 0x0046D546 / 0x0053DD08: 本地主泡早爆与同波连锁引爆后上报各己方泡的 bombToken (+316)。
            // 仅接受该槽位归属连接（或房主代报客户端本地 AI 槽）的上报，防止跨端伪造清泡。
            val token = Decode4
            val room = Room.current
            val battle = room?.battle
            if (battle != null) {
                val ownerSlot = room.resolveHumanSlot(c, first)
                val isHostReportingClientAi = first in room.slots.indices &&
                    room.slots[first].occupant is SlotOccupant.ClientAi &&
                    battle.isHostClient(c)
                if (ownerSlot != null || isHostReportingClientAi) {
                    battle.onClientBombExplodedReport(slotId = ownerSlot ?: first, bombToken = token)
                }
            }
        }
        2 -> {
            // CA.exe 0x0046D959 (vtable+0x1D4): 超人道具（ItemSuperMan）144 帧到期或被关闭时发送。
            // 不是角色进泡；真正进泡上报走 op 112 action=0x20。
            if (debugMode) Logger.debug("[op154] slot=$first action=2 超人状态结束通知")
        }
        3 -> {
            // CA.exe 0x0046D9CB (vtable+0x1D8): sub_45E800(a2=0) 清零道具/能力标志位时发送。
            // 不是角色脱困；真正脱困/被救上报走 op 112 action=0x30。
            if (debugMode) Logger.debug("[op154] slot=$first action=3 能力标志位清零通知")
        }
        0 -> {
            val prevItemId = Decode2
            val prevCount = Decode2
            // 0x0046133A: 客户端拾取主动道具 (ItemAttr.d2 != 0，如飞镖/针/盾) 覆盖快捷栏时，
            // 上报槽位里原本持有的旧道具 ID 与剩余数量（空槽时 prevItemId=0xFFFF, prevCount=0）。
            if (debugMode) Logger.debug("[op154] slot=$first action=0 prevItem=$prevItemId prevCount=$prevCount")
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
