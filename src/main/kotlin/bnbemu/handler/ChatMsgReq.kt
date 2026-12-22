package bnbemu.handler

import bnbemu.utils.debugMode
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.DecodeTokenStr
import bnbemu.netty.PKTHandler
import bnbemu.packet.ChatMessage
import bnbemu.packet.ClientStage
import bnbemu.packet.TeamChatMessage
import bnbemu.server.Channel
import bnbemu.server.ChatDebugCommands
import bnbemu.server.Room
import bnbemu.server.color
import bnbemu.service.player
import org.tinylog.kotlin.Logger

/**
 * C→S op 18：大廳聊天發言（EN 客戶端在聊天框送出文字）
 *
 * 逆向依據（CA.exe 0x004EB856 的 `push 0x12` + `Init(0x12)`，實測封包 body
 * `5A 5B A5 6A D6 08 3C` 對應文字 "asf"：
 *   body = E1(chatType) + E1(1) + DecodeStr(文字)
 *   - E1(chatType)：0 = 全體頻道（`ChatToAll`，字串鍵 0x008A0670）；1 = 隊伍
 *     （`ChatToOurTeam`）。隊伍聊天另有 C→S op 111 TeamChat。
 *   - E1(1)：觀測恆為 1，語義未定，伺服器僅跳過。
 *   - 文字欄**已套角色名令牌變換**（"asf" → `D6 08 3C`，與 op 72/81 同款 encodeName，
 *     見 packet/SessionList.kt 的 encodeName/decodeName）。解碼必須走 `DecodeTokenStr` →
 *     `decodeName`：**不能用 `DecodeStr`** —— 它先按 ACP 轉字串，windows-1252 對
 *     `0x81/0x8D/0x8F/0x90/0x9D` 是有損的，令牌會壞。
 *
 * 客戶端不做本地回顯，需由服務端回傳 S→C 顯示封包（見 `packet/ChatMessage.kt`）：
 *   - `chatType == 0`（全體）→ 回傳 **S→C op 21** `ChatMessage`（`EncodeCipherStr("$senderName : $text") + Encode1(0)`）：
 *     大廳走 `CLobbyStage` → `CChatStage::sub_4EEB50` → `sub_4ED834`；
 *     房間走 `CSessionStage::sub_4F5924` → `sub_4F5593` → `sub_4ED834`；
 *     對局走 `S2C_Op21_BattleChat`（角色頭頂 3000ms 氣泡）+ `sub_4F5924` → `sub_4ED834`（局內聊天框）。
 *   - `chatType == 1`（隊伍）→ 回傳 **S→C op 23** `TeamChatMessage`（`EncodeCipherStr("$senderName : $text")`）。
 *
 * ⚠️ `0x004EDBBE` 不是死代碼：它是 `CChatStage::sub_4EEB50` 的 op 18 分支（公會聊天，
 *    需匹配 `sub_6CF40E(dword_993C40, 0)` 公會 ID），別再當成可以忽略的分支。
 */
val ChatMsgReq = PKTHandler { c ->
    val chatType = Decode1
    Decode1 // 觀測恆為 1，語義未定
    val text = DecodeTokenStr

    Logger.info("[ChatMsgReq] 收到聊天 type=$chatType 文字=\"$text\"")

    if (!(debugMode && ChatDebugCommands.dispatch(c, text))) {
        broadcastChat(c, chatType, text)
    }
}

/**
 * 将 C→S op 18 收到的聊天消息广播回客户端显示：
 * - 在房间/对局内：广播给房间内成员（team 模式仅发给同 color 队友）
 * - 在广场内：仅广播给当前广场内在线玩家（不混入仍未断开的旧大厅连接）
 * - 在大厅/房间外：广播给当前大厅活跃连接（并包含发送者自身）
 */
private fun broadcastChat(c: ClientSocket, chatType: Int, text: String) {
    if (text.isBlank()) return

    val senderName = c.player?.charName?.takeIf { it.isNotBlank() } ?: "Player"
    val room = Room.current
    val inRoom = room != null && room.uniqueClients.any { it === c }
    val inSquare = !inRoom && (c.stage == ClientStage.Square.value || Channel.current.square.findByClient(c) != null)

    val (pkt, targets) = if (chatType == 1) {
        TeamChatMessage(senderName, text) to if (inRoom) teamRecipients(room, c) else listOf(c)
    } else {
        ChatMessage(senderName, text) to when {
            inRoom -> room.uniqueClients.toList()
            inSquare -> (Channel.current.square.players.mapNotNull { it.client } + c).distinct()
            else -> (ClientSocket.lobbyClients() + c).distinct()
        }
    }

    targets.filter { it.isConnected }.forEach { it send pkt }
}

private fun teamRecipients(room: Room, sender: ClientSocket): List<ClientSocket> {
    val senderColor = room.slots.firstOrNull { it.humanClient === sender }?.color?.toInt()
        ?: return listOf(sender)
    val teammates = room.slots
        .filter { it.color.toInt() == senderColor }
        .mapNotNull { it.humanClient }
        .distinct()
    return if (sender in teammates) teammates else teammates + sender
}
