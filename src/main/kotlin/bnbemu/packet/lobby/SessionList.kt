package bnbemu.packet.lobby

import bnbemu.codec.encodeName
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.server.Channel

// 频道在线用户列表 — op 72 (CA.exe sub_4E086B, 每页最多 11 条)
// 条目 = E2(len)+角色名令牌(encodeName) + 16 个固定栏位; 默认以 Channel.current.sessionEntries() 为唯一事实来源
fun SessionList(entries: List<SessionEntry> = Channel.current.sessionEntries()) = PKT {
    Encode2(0)
    Encode1(entries.size)
    entries.forEach { it.Encode(this) }
}

data class SessionEntry(
    val name: String,
    val level: Int,
    /** +0x068 等级图标特效组（官方对所有玩家恒发 50） */
    val maxCount: Int = 50,
    /** +0x0D4 名牌背景 IDDeco 序号（见 AppearanceRules.namePlateStyle） */
    val listItemBg: Int = 0,
    /** +0x02C 段位码 */
    val grade: Int = 0,
    /** +0x13C 段位子档 */
    val state2: Int = 0,
) {
    fun Encode(p: SendPacketBase) {
        val token = encodeName(name)
        p.Encode2(token.size)
        p.EncodeBuffer(token)
        p.Encode1(0)
        p.Encode1(grade)
        p.Encode4(0)
        p.Encode1(0)
        p.Encode4(0)
        p.Encode2(level)
        p.Encode4(maxCount)
        p.Encode4(listItemBg)
        p.Encode4(0)
        p.Encode4(0)
        p.Encode1(0)
        p.Encode4(0)
        p.Encode2(0)
        p.Encode2(state2)
        p.Encode2(0)
        p.Encode2(0)
    }
}
