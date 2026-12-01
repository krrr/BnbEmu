package bnbemu.packet.room

import bnbemu.netty.PKT
import bnbemu.server.Encode
import bnbemu.server.Slot
import bnbemu.server.SlotOccupant

fun SetSlotState(slotId: Int, slot: Slot) = PKT {
    Encode1(slotId)
    slot.Encode(this)

    val clientAi = slot.occupant as? SlotOccupant.ClientAi
    Encode1Bool(clientAi != null)
    if (clientAi != null) {
        Encode2(clientAi.level)
    }
}
