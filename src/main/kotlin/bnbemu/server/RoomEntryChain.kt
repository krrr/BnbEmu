package bnbemu.server

import bnbemu.codec.encodeName
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.netty.ClientSocket
import bnbemu.packet.SessionInfoResult
import bnbemu.packet.UserSimpleInfoResult
import bnbemu.packet.WelcomeNotice
import bnbemu.packet.lobby.EnterSessionResult
import bnbemu.packet.lobby.RoomEntry
import bnbemu.packet.lobby.RoomList
import bnbemu.packet.room.NpcAvailability
import bnbemu.packet.room.PracticeSetPlayer
import bnbemu.packet.room.PracticeSetSlotAI
import bnbemu.packet.room.PracticeSlotReady
import bnbemu.packet.room.RoomName
import bnbemu.packet.room.SelectColor
import bnbemu.packet.room.SelectMap
import bnbemu.packet.room.SetPlayer
import bnbemu.packet.room.SetPlayerReadyResult
import bnbemu.packet.room.SetSlotColor
import bnbemu.packet.room.SetSlotFanfare
import bnbemu.service.PlayerService
import bnbemu.service.player
import bnbemu.service.protocolProfile

/**
 * 整条「进房间」S→C 推送链（按 [Room.mode] 分流）。
 */
fun sendRoomEntryChain(c: ClientSocket, room: Room, init: Boolean = true) {
    val player = c.player ?: PlayerService.activeProfile
    val closedSlots = room.slots.count { (it.state.toInt() and FLAG_CLOSED) != 0 }
    val protocolHumanCount = room.slots.count { it.isProtocolHuman }.coerceAtLeast(1)
    val roomEntry = RoomEntry(
        roomId = room.sessionId,
        handle = player.userId,
        name = room.name,
        hasPassword = room.password.isNotEmpty(),
        curPlusClosed = protocolHumanCount + closedSlots,
        closedSlots = closedSlots,
        maxPlusClosed = MAX_SESSION_SLOTS,
        sessionType = room.sessionType,
        mapId = room.mapId,
    )
    c.send(
        RoomList(listOf(roomEntry)),
        // 进房结果 (op 83): 房型必须原样回显, 客户端 0x0068626F 存进 CFxContext[0x570]。
        EnterSessionResult(sessionId = room.sessionId, sessionType = room.sessionType),
        UserSimpleInfoResult(), SessionInfoResult(userId = player.userId, session = encodeName(player.charName)),
        // op 113 房名同步: 客户端把字符串直接写进会话对象 +0x1C4 并刷新房间标题。
        // 必须发 room.name 而不是空串 —— 空串会把 op 87/op 83 刚填好的房名清掉（变空白）。
        RoomName(room.name),
        SetPlayer(slotId = 0, slot = room.slots[0], player = room.slots[0].protocolProfile ?: c.player),
    )
    if (init) {
        c.send(SelectMap(result = 0, themeId = room.themeId, mapId = room.mapId))
    }

    // 106×8 —— 按服务端权威的 room.slots[].state 回灌「封闭 / 开放」位。
    repeat(MAX_SESSION_SLOTS) { slot ->
        val closed = (room.slots[slot].state.toInt() and FLAG_CLOSED) != 0
        c.send(PracticeSlotReady(slot, state = if (closed) 1 else 2))
    }

    when (room.mode) {
        RoomMode.MONSTER -> {
            // 怪物模式 (sessionType=14) 仅有真人槽位、无 AI 机器人：只为有人槽位回灌 114/104/105，不发 op 103。
            repeat(4) { slot ->
                val s = room.slots[slot]
                if (s.occupant !is SlotOccupant.Human) return@repeat
                val slotBomber = s.bomber.toInt()
                c.send(
                    SetSlotFanfare(slot, bomber = slotBomber),
                    SetSlotColor(slot),
                    PracticeSetPlayer(slot, bomber = slotBomber),
                )
            }
        }
        RoomMode.AI_BATTLE -> {
            val refSlot = room.chiefSlotIndex()
            repeat(MAX_SESSION_SLOTS) { slot ->
                val s = room.slots[slot]
                val slotBomber = s.bomber.toInt()
                c.send(
                    SetSlotFanfare(slot, bomber = slotBomber),
                    SetSlotColor(slot),
                    PracticeSetPlayer(slot, bomber = slotBomber),
                )
                // 激战模式只有 4..7 号槽属于 NPC 队伍; refSlot 指向房主真人槽 (0),
                // 避免 1..3 真人空槽误挂载机器人。
                if (slot in 4..7) {
                    c.send(
                        PracticeSetSlotAI(
                            slot = slot,
                            isAI = s.clientAiOccupant != null,
                            refSlot = refSlot,
                            aiLevel = s.clientAiOccupant?.level ?: 0,
                        )
                    )
                }
            }
            c.send(NpcAvailability())
        }
        RoomMode.NORMAL_PVP -> {
            // 普通 PvP 房（CPrepareStage）：绝不发 op 103；逐槽下发已有普通玩家（含服务端 Bot）的 op 100 / 104 / 105 / 102。
            for (slotIdx in 0 until MAX_SESSION_SLOTS) {
                val s = room.slots[slotIdx]
                if (!s.isProtocolHuman) continue
                val profile = s.protocolProfile ?: continue
                if (slotIdx != 0) {
                    c.send(SetPlayer(slotId = slotIdx, slot = s, player = profile))
                }
                c.send(
                    SelectColor(slot = slotIdx, color = s.color.toInt(), extended = true),
                    PracticeSetPlayer(slot = slotIdx, bomber = s.bomber.toInt()),
                )
                if ((s.state.toInt() and FLAG_READY) != 0) {
                    c.send(SetPlayerReadyResult(slotId = slotIdx, slot = s))
                }
            }
        }
        RoomMode.PRACTICE -> {
            // 练习房基准（CSlotStage）：每槽先发 [114, 104, 105]，随后补「下一槽」的 AI 槽属性包 103。
            repeat(MAX_SESSION_SLOTS) { slot ->
                c.send(
                    SetSlotFanfare(slot),
                    SetSlotColor(slot),
                    PracticeSetPlayer(slot, bomber = room.slots[slot].bomber.toInt()),
                )
                if (slot < 7) {
                    val idx = slot + 1
                    val ai = room.slots[idx].clientAiOccupant
                    c.send(
                        PracticeSetSlotAI(
                            slot = idx,
                            isAI = ai != null,
                            refSlot = idx,
                            aiLevel = ai?.level ?: 0,
                        )
                    )
                }
            }
        }
    }
    c.send(WelcomeNotice())
}
