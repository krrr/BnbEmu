package bnbemu.packet.lobby

import bnbemu.codec.encodeName
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.server.Channel

// 大廳名冊 — S→C op 81
// 結構: E4(人數 N) + N × [E1(槽位序號) E4(帳號數值) E2(名長) 角色名令牌]
// 與 op 72 SessionList 同玩家集合但結構不同: 無等級/頻道容量欄, 多帳號數值與槽位序號, 按槽位排序;
// 預設直接從 Channel.current.rosterEntries() 讀取，與 SessionList 共享同一在線用戶列表。
fun JoinSessionResult(entries: List<RosterEntry> = Channel.current.rosterEntries()) = PKT {
    Encode4(entries.size)
    entries.forEachIndexed { i, e -> e.Encode(this, i) }
}

data class RosterEntry(val name: String, val accountId: Int) {
    fun Encode(p: SendPacketBase, slot: Int) {
        val token = encodeName(name)
        p.Encode1(slot)
        p.Encode4(accountId)
        p.Encode2(token.size)
        p.EncodeBuffer(token)
    }
}
