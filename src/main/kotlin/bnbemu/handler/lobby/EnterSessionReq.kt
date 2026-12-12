package bnbemu.handler.lobby

import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.DecodeCipherStr
import bnbemu.netty.PKTHandler
import bnbemu.packet.ClientStage
import bnbemu.packet.lobby.EnterSessionResult
import bnbemu.packet.lobby.SESSION_ENTER_CANT_JOIN
import bnbemu.server.Channel
import bnbemu.server.sendRoomEntryChain
import org.tinylog.kotlin.Logger

/**
 * C→S op 76 — 加入指定房间请求 (EnterSessionReq)
 *
 * 逆向确认（`reference/CA.exe.c:224861-224895`，大厅列表双击/点击加入房间）：
 * - `Decode2`: `roomId`（op 87 `RoomEntry.roomId`）
 * - `Decode4`: `handle`（op 87 `RoomEntry.handle`）
 * - `DecodeCipherStr`: `password`（密码明文，无密码为空串 `E2(0)`）
 * - `Decode1`: `playerCount`（本地玩家数）
 * - `repeat(playerCount) { Decode1 }`: 每个本地玩家的角色 `bomberId`
 *
 * 发包后客户端设置大厅等待锁 `vtable[272](1)`，等待 S→C op 83 [EnterSessionResult] 清锁：
 * - 命中频道预置 Bot PvP 房间（Bot 1v1 / 2v2 / 3v3 / 4v4）时，按需创建真实 `Room`、
 *   将玩家固定安排在 0 号位并分配 A 队、其余槽位填充对应数量的 A/B 队 Bot，随后下发 [sendRoomEntryChain]；
 * - 未命中时返回 `SESSION_ENTER_CANT_JOIN` 清锁并提示无法加入。
 */
val EnterSessionReq = PKTHandler { c ->
    val roomId = Decode2
    val handle = Decode4
    val password = if (readableBytes() >= 2) DecodeCipherStr else ""
    val playerCount = if (readableBytes() >= 1) Decode1.coerceIn(0, MAX_SESSION_SLOTS) else 0
    val bombers = List(playerCount) { if (readableBytes() >= 1) Decode1 else 0 }

    val preset = Channel.current.findPresetRoom(roomId)
    if (preset == null) {
        Logger.warn(
            "[EnterSessionReq] 未找到可加入房间 roomId=$roomId handle=$handle " +
                "pw=${password.isNotEmpty()} players=$playerCount bombers=$bombers -> CantJoinRoom"
        )
        c send EnterSessionResult(sessionId = roomId, result = SESSION_ENTER_CANT_JOIN)
        return@PKTHandler
    }

    val room = Channel.current.joinPresetBotRoom(preset, c, bombers)
    Logger.info(
        "[EnterSessionReq] 加入预置房间 '${preset.name}' (roomId=${preset.roomId}, ${preset.teamSize}v${preset.teamSize}) " +
            "players=$playerCount bombers=$bombers allyBots=${preset.allyBotCount} enemyBots=${preset.enemyBotCount}"
    )

    sendRoomEntryChain(c, room)
    c.stage = ClientStage.Room.value
}
