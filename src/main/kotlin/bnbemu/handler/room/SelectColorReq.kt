package bnbemu.handler.room

import bnbemu.netty.Decode1
import bnbemu.netty.PKTHandler
import bnbemu.packet.room.SelectColor
import bnbemu.server.Room
import bnbemu.server.color

// C→S op 86 (EN, CA.exe 0x4F677B / 0x51C69F): E1((slot<<4)|color)
// ⚠️ 客户端发包成功后立即把等待锁置为 6 (CSlotStage [esi+0x2f64] / CPrepareStage [esi+0x2f78]),
//    只有收到 S→C op 104 才会清零并重新启用队伍按钮。旧实现回 op 108 (实为 SelectMap),
//    客户端不会解锁 → 表现为"点颜色没反应且之后一直点不动"。
val SelectColorReq = PKTHandler { c ->
    val data = Decode1
    val slotIdx = (data shr 4) and 0x0F
    val colorIdx = data and 0x0F

    val room = Room.current ?: return@PKTHandler
    if (slotIdx in room.slots.indices) {
        room.setSlotColor(slotIdx, colorIdx, broadcast = false)
        val pkt = SelectColor(slot = slotIdx, color = colorIdx, extended = room.isNormalPvp)
        if (room.uniqueClients.any()) room BC pkt else c send pkt
    }
}
