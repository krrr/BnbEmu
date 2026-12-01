package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.server.Room
import org.tinylog.kotlin.Logger

/**
 * C→S op 90: 房主在房间内直接点击踢人（CA.exe L206067 / L249859）。
 *
 * 封包体（5 字节）：
 * - `Decode4`: `targetUserId`（`sub_686084(CGameContext, slot)`）
 * - `Decode1`: `bySuperChief`（`sub_687191()`，0 = 普通房主踢人，1 = 超级房主）
 *
 * 回应：广播 S→C op 101 `RemovePlayer(slotId, userId, banned)`（客户端 `sub_4F61BD` 移除槽位并刷新 UI）。
 */
val RemovePlayerReq = PKTHandler { c ->
    val targetUserId = Decode4
    val bySuperChief = Decode1

    val room = Room.current ?: return@PKTHandler
    if (room.battle != null) return@PKTHandler

    val chiefSlot = room.slots.getOrNull(room.chiefSlotIndex())
    if (chiefSlot?.humanClient != null && chiefSlot.humanClient !== c) {
        Logger.warn("[HostAskBanPlayer] 非房主请求踢人 targetUserId=$targetUserId，已忽略")
        return@PKTHandler
    }

    val targetSlotIdx = room.slots.indexOfFirst { it.botOccupant?.profile?.userId == targetUserId }
    if (targetSlotIdx < 0) {
        Logger.debug("[HostAskBanPlayer] 未找到对应 Bot 槽位 targetUserId=$targetUserId bySuperChief=$bySuperChief")
        return@PKTHandler
    }

    room.removeServerBot(targetSlotIdx, banned = bySuperChief != 0, broadcast = true)
}
