package bnbemu.packet

import bnbemu.netty.PKT

/**
 * 格式化服务端下发的聊天行文本：`"角色名 : 内容"`。
 *
 * 客户端在各处都会按 `" : "` / `":"` 解析说话者与正文：
 * - `sub_4ED834` (op 21 聊天框) / `sub_4EDBBE` (op 18)：调 `sub_4E1DCF` 取冒号前名字与本机玩家比对，
 *   命中则使用高亮颜色；并用 `sub_46C125(..., " : ", 0)` 提取发言人写入最近密聊列表。
 * - `S2C_Op21_BattleChat` / `S2C_Op23_BattleTeamChat` (0x00556714 / 0x00556938)：调 `sub_5535A5`
 *   查找 `" :"` 并从 `+3` 取正文，同时按发送者角色名查找场地上的角色显示 3000ms 头顶气泡。
 */
fun formatChatLine(senderName: String, text: String): String {
    val safeName = senderName.trim().ifEmpty { "Player" }
    return "$safeName : $text"
}

/**
 * 传入 [ChatMessage] 的特殊 `senderName`，触发客户端 `sub_4ED834` (0x004ED834) 的系统消息分支：
 * 首串为 `"//"` 且仍有剩余字节时，置 `v29 = 1` 并再读一串作为无前缀系统公告写入全体与系统标签框，
 * 对局内 `S2C_Op21_BattleChat` 因不含 `" :"` 会自动跳过头顶气泡。
 */
const val SYSTEM_CHAT_SENDER = "//"

/**
 * S→C op 21：普通全体聊天 / 系统消息显示（大厅 / 房间 / 对局通用）。
 *
 * ## 逆向依据（CA.exe）
 * - **大厅 (`CLobbyStage::sub_510287`, 0x00510287)**：op 21 落入 `default` 分支后归零读游标并调
 *   `CChatStage::sub_4EEB50` (0x004EEB50) → `sub_4ED834` (0x004ED834)，写入大厅聊天框。
 * - **房间 (`CSessionStage::sub_4F5924`, 0x004F5924)**：直接拦截 op 21 走 `sub_4F5593` → `sub_4ED834`，
 *   写入房间聊天框。
 * - **对局 (`CGameStage::S2C_GamePacket_Dispatch`, 0x0055A4D8)**：先调 `S2C_Op21_BattleChat`
 *   (0x00556714) 在说话者头顶显示 3000ms 聊天气泡并触发 `CMapScript` (`sub_55DB3A`)，
 *   随后落入 `LABEL_108` 归零游标再走 `sub_4F5924` → `sub_4ED834` 写入局内聊天框。
 *
 * ## 包体格式
 * - 普通聊天 (`senderName != "//"`)：`EncodeCipherStr("$senderName : $text") + Encode1(highlight)`
 * - 系统消息 (`senderName == "//"`)：`EncodeCipherStr("//") + EncodeCipherStr(text) + Encode1(highlight)`
 */
fun ChatMessage(
    senderName: String,
    text: String,
    highlight: Boolean = false,
): PKT = PKT {
    if (senderName == SYSTEM_CHAT_SENDER) {
        EncodeCipherStr(SYSTEM_CHAT_SENDER)
        EncodeCipherStr(text)
    } else {
        EncodeCipherStr(formatChatLine(senderName, text))
    }
    Encode1(if (highlight) 1 else 0)
}

/**
 * S→C op 26：聊天框纯系统提示消息（大厅 / 房间 / 对局通用）。
 *
 * ## 逆向依据（CA.exe `CChatStage::sub_4EEB50` → `sub_4EAD8E`, 0x004EAD8E）
 * - 先通过 `sub_78FE10` 读出 `EncodeCipherStr` 字符串，再读 1 字节 `kind`：
 *   - `0`：直接使用原文字符串；
 *   - `1`：按 `dword_993E50` (`CsysStr`) 本地化键查表；
 *   - `2`：按 `dword_99B814` 本地化键查表；
 *   - `3`：读取额外参数后按 `CsysStr` 格式化。
 * - 随后调用 `CChatStage` 虚表 `+304`（`0x004E88xx`）：若末尾无 `\n` 会自动补 `\n`，
 *   并以 `RGB(255, 140, 140)` 写入当前激活的聊天框标签页。
 *
 * @param text 消息文本或本地化键
 * @param kind 解析模式（默认 `0` = 原文直出）
 */
fun ChatSystemNotice(
    text: String,
    kind: Int = 0,
): PKT = PKT {
    EncodeCipherStr(text)
    Encode1(kind)
}

/**
 * S→C op 23：队伍 / 定向聊天显示（大厅 / 房间 / 对局通用）。
 *
 * ## 逆向依据（CA.exe）
 * - **对局 (`CGameStage::S2C_GamePacket_Dispatch`)**：op 23 调 `S2C_Op23_BattleTeamChat`
 *   (0x00556938) 显示 3000ms 气泡，随后落入 `sub_4F5924` → `sub_4EEB50` → `sub_4E3AE6` (0x004E3AE6)。
 * - **大厅 / 房间**：`sub_4EEB50` 在未开启拒收 (`dword_993E64+36` / `+172`) 时调用 `sub_4E3AE6`，
 *   提取发言人并缩进写入当前聊天标签页。
 * - 注意：与 op 21 不同，op 23 包体**只有**字符串字段，末尾没有 `Encode1` 颜色字节。
 */
fun TeamChatMessage(
    senderName: String,
    text: String,
): PKT = PKT {
    EncodeCipherStr(formatChatLine(senderName, text))
}


/*
未实现的消息类型
| S→C Opcode | 客户端函数 | 表现形式 | 包体结构 |
| --- | --- | --- | --- |
| op 30 (`SystemMsg`) | `sub_4E7E92` (CA.exe.c) | 事件/活动列表公告：每条缩进换行写入聊天框，末尾追加 `"--- end of events ---"` | `Encode2(count) + count × EncodeCipherStr(text)`（opcode_send.yaml 已有 `SystemMsg: 30` 占位） |
| op 80 | `sub_4E68F6` (CA.exe.c) | 全服喇叭 / 置顶 3 条轮播队列（`Speaker` 类顶部大喇叭广播，写入 `dword_993C44` 3 槽队列并刷新 `sub_4E2F4B`） | `Encode1(type) + Encode1(count) + count × EncodeCipherStr(text)` |
| op 348 | `sub_4EEB50` (CA.exe.c) | 聊天框直接输出原文（走虚表 `+304`，无需 `" : "` 格式） | `EncodeCipherStr(text)` |
 */