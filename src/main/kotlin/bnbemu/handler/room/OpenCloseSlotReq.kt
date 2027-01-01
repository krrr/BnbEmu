package bnbemu.handler.room

import bnbemu.domain.CharacterType
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.PKT
import bnbemu.netty.PKTHandler
import bnbemu.packet.room.PracticeSetPlayer
import bnbemu.packet.room.PracticeSetSlotAI
import bnbemu.packet.room.PracticeSlotReady
import bnbemu.packet.room.SetSlotColor
import bnbemu.packet.room.SetSlotFanfare
import bnbemu.server.FLAG_CLOSED
import bnbemu.server.Room
import bnbemu.server.RoomMode
import bnbemu.server.SlotOccupant
import bnbemu.server.bomber
import bnbemu.server.color
import bnbemu.server.state

// ============================================================================
// 踢出电脑敌人 / 打开关闭槽位 (OpenCloseSlotReq)
// EN: C→S op 89 (0x59), 载荷 1B = E1((slotIdx << 4) | (action & 0x0F))
//     action & 1 == 1: 踢出 AI / 关闭槽位 (FLAG_CLOSED=1)
//       S→C op 106 (PracticeSlotReady, state=1)
//       S→C op 103 (PracticeSetSlotAI, isAI=false, refSlot=0, aiLevel=0)
//     action & 1 == 0: 开放槽位 / 自动加入 AI (FLAG_CLOSED=0)
//       S→C op 106 (state=2), 114, 104, 105, 103 (与进房槽位设置一致)
// ⚠️ op 103 字段 = E2(slot) + E1Bool(isAI) + E2(refSlot≤7) + E2(aiLevel 0..4)：
//    第 3 字段是槽位引用、第 4 字段才是难度档
// ============================================================================
val OpenCloseSlotReq = PKTHandler { c ->
    val raw = Decode1
    val slotIdx = (raw shr 4) and 0x0F
    val action = raw and 0x0F
    val isClosing = (action and 1) != 0

    val room = Room.current ?: return@PKTHandler
    if (slotIdx !in room.slots.indices) return@PKTHandler

    when (room.mode) {
        RoomMode.NORMAL_PVP, RoomMode.REVIVAL, RoomMode.MONSTER -> {
            handleHumanSlotToggle(room, c, slotIdx, isClosing)
        }
        RoomMode.AI_BATTLE -> {
            if (slotIdx in 0..3) {
                handleHumanSlotToggle(room, c, slotIdx, isClosing)
            } else {
                handleClientAiToggle(room, c, slotIdx, isClosing)
            }
        }
        RoomMode.PRACTICE -> {
            handleClientAiToggle(room, c, slotIdx, isClosing)
        }
    }
}

/**
 * 处理真人/普通玩家槽位的开关请求（普通 PvP 全槽、怪物模式全槽、激战模式 0..3）：
 * - 必须回 S→C op 106 才能清掉 CPrepareStage[+3038]==2 的等待锁，否则客户端会卡死；
 * - 真人已入座时保持开放；服务端 Bot 已入座时踢出该 Bot；空槽按 [isClosing] 切换封闭态且绝不自动填 AI。
 */
private fun handleHumanSlotToggle(
    room: Room,
    c: ClientSocket,
    slotIdx: Int,
    isClosing: Boolean,
) {
    val slot = room.slots[slotIdx]
    when (slot.occupant) {
        is SlotOccupant.Human -> {
            broadcastOrSend(room, c, PracticeSlotReady(slot = slotIdx, state = 2))
        }
        is SlotOccupant.ServerBot -> {
            // 房主点已入座的 Bot 槽位直接踢出该 Bot，并下发 op 106 解除等待锁
            room.removeServerBot(slotIdx, banned = true, broadcast = true)
            broadcastOrSend(room, c, PracticeSlotReady(slot = slotIdx, state = 2))
        }
        is SlotOccupant.Empty, is SlotOccupant.ClientAi -> {
            slot.clear()
            slot.state = if (isClosing) FLAG_CLOSED else 0
            broadcastOrSend(room, c, PracticeSlotReady(slot = slotIdx, state = if (isClosing) 1 else 2))
        }
    }
}

private fun handleClientAiToggle(
    room: Room,
    c: ClientSocket,
    slotIdx: Int,
    isClosing: Boolean,
) {
    val slot = room.slots[slotIdx]
    if (isClosing) {
        slot.clear()
        slot.state = FLAG_CLOSED
        val pkt106 = PracticeSlotReady(slot = slotIdx, state = 1)
        val pkt103 = PracticeSetSlotAI(slot = slotIdx, isAI = false, refSlot = 0, aiLevel = 0)
        broadcastOrSend(room, c, pkt106, pkt103)
    } else {
        val prevLevel = slot.clientAiOccupant?.level ?: slot.rememberedAiLevel
        slot.assignClientAi(prevLevel)
        val bomberId = if (room.isAIBattle) {
            val prev = slot.bomber.toInt()
            if (Room.isBattleNpcBomber(prev)) prev else Room.npcDefaultBomberForSlot(slotIdx)
        } else {
            CharacterType.Boz.value
        }
        slot.bomber = bomberId
        slot.color = 7
        slot.state = 0

        val refSlot = if (room.isAIBattle) room.chiefSlotIndex() else slotIdx
        val pkt106 = PracticeSlotReady(slot = slotIdx, state = 2)
        val pkt114 = SetSlotFanfare(slot = slotIdx, bomber = bomberId)
        val pkt104 = SetSlotColor(slot = slotIdx)
        val pkt105 = PracticeSetPlayer(slot = slotIdx, bomber = bomberId)
        val pkt103 = PracticeSetSlotAI(slot = slotIdx, isAI = true, refSlot = refSlot, aiLevel = prevLevel)
        broadcastOrSend(room, c, pkt106, pkt114, pkt104, pkt105, pkt103)
    }
}

private fun broadcastOrSend(room: Room, fallback: ClientSocket, vararg packets: PKT) {
    if (room.uniqueClients.any()) {
        room.BC(*packets)
    } else {
        fallback.send(*packets)
    }
}
