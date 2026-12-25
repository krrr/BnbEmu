package bnbemu.packet

import bnbemu.codec.encodeName
import bnbemu.codec.ssdEncode
import bnbemu.domain.AppearanceRules
import bnbemu.domain.CharacterType
import bnbemu.domain.DEFAULT_LEVEL
import bnbemu.domain.PlayerProfile
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.packet.battle.serverClockMs
import bnbemu.packet.room.SlotAccessories
import bnbemu.packet.room.slotAccessoriesOf
import bnbemu.server.Channel
import bnbemu.server.DEFAULT_SQUARE_MAP
import bnbemu.server.DEFAULT_SQUARE_THEME
import bnbemu.server.SquarePlayer

// ============================================================================
// 广场大地图 S→C 封包集 (CSquareStage::OnPacket 0x00642621, CA.exe.c:497276)
// ============================================================================

/**
 * S→C op 395 (0x18B): 广场服务器连接响应 (`CLobbyStage::sub_509475`, CA.exe.c:225491 / 230866)
 *
 * 对应客户端在普通频道大厅点击 Town 按钮发出的 C→S op 386 (`sub_506CC0`)。
 * 线序与 `ResConnectToSvr` (S→C op 7) 完全同构：
 *   - `Encode1(result)`: `1`=成功、`5`=`SquareErrServerNotActive`、其余=`SquareErrCannotConnect`
 *   - `result == 1` 时续接：
 *     - `Encode1(channelId)`: 目标广场频道 `mapNo`（如 `0x78` = `Town`）
 *     - `Encode4(channelIndex)`: 频道子序号（默认 `0`）
 *     - `Encode4(ip)`: 目标广场服 IPv4（大端拼装，如 `127.0.0.1` -> `0x7F000001`）
 *     - `Encode2(port)`: 目标广场服端口（EN 单端口拓扑为 `3838`）
 */
fun SquareConnectRes(
    result: Int = 1,
    channelId: Int = Channel.CHANNEL_ID_TOWN,
    channelIndex: Int = 0,
    serverIp: String = "127.0.0.1",
    port: Int = 3838,
) = PKT {
    Encode1(result)
    if (result != 1) return@PKT

    val parts = serverIp.split('.')
    require(parts.size == 4) { "不是 IPv4 地址: $serverIp" }
    val b = parts.map { it.toInt().also { v -> require(v in 0..255) { "IPv4 段越界: $serverIp" } } }
    val serverIpBin = (b[0] shl 24) or (b[1] shl 16) or (b[2] shl 8) or b[3]

    Encode1(channelId)
    Encode4(channelIndex)
    Encode4(serverIpBin)
    Encode2(port)
}

/**
 * S→C op 352: 广场地图初始化 (`CSquareStage::sub_63C563`, CA.exe.c:492403)
 *
 * 客户端读取顺序:
 *   1. `sub_78FE10` -> `EncodeCipherStr(mapName)`   (如 `"Square01"`, 载入 `Map/Square01.bin`)
 *   2. `sub_78FE10` -> `EncodeCipherStr(themeName)` (如 `"Square"`, 拼 `"Theme/" + themeName`)
 *   3. `Packet_ReadUInt32` -> `Encode4(serverTimeMs)` (传入 `sub_532C2D` 初始化广场时钟)
 *
 * 必须在 S→C op 353 [SquarePlayersInit] 之前下发，否则 `*(this + 18840)` (CSquareGameContext)
 * 尚未创建，客户端会直接丢弃 op 353。
 */
fun SquareMapInit(
    mapName: String = DEFAULT_SQUARE_MAP,
    themeName: String = DEFAULT_SQUARE_THEME,
    serverTimeMs: Int = serverClockMs(),
) = PKT {
    EncodeCipherStr(mapName)
    EncodeCipherStr(themeName)
    Encode4(serverTimeMs)
}

/**
 * S→C op 353: 广场全量玩家初始化 (`CSquareStage::sub_6423D8`, CA.exe.c:497148)
 *
 * 客户端读取顺序:
 *   1. `Encode2(players.size)`
 *   2. 重复 N 次 `sub_641F14` -> `Encode2(slot)` + `sub_640D09` 玩家完整体
 *   3. 客户端通过 `sub_688208` 按 `userId` 匹配本机玩家槽位，绑定视角与输入控制，
 *      开放渲染并自动向服务端回发 **C→S op 365** ([bnbemu.handler.SquareReadyReq])。
 */
fun SquarePlayersInit(players: List<SquarePlayer>) = PKT {
    Encode2(players.size)
    for (p in players) {
        Encode2(p.slot)
        encodeSquarePlayerBody(p)
    }
}

/**
 * S→C op 355: 单个玩家进入广场 (`CSquareStage::sub_641EEC`, CA.exe.c:496950)
 *
 * 客户端读取顺序: `Encode2(slot)` + `sub_640D09` 玩家完整体（与 op 353 单条同构）。
 */
fun SquarePlayerEnter(player: SquarePlayer) = PKT {
    Encode2(player.slot)
    encodeSquarePlayerBody(player)
}

/**
 * S→C op 356: 玩家离开广场 (`CSquareStage::sub_63C66D`, CA.exe.c:492465)
 *
 * 客户端读取顺序: `Encode2(slot)`，销毁该槽位角色并从广场上下文移除。
 */
fun SquarePlayerLeave(slot: Int) = PKT {
    Encode2(slot)
}

/** 广场移动同步单条记录（明文 8B LE: `slot: i16, dir: i16, x: i16, y: i16`）。 */
data class SquareMoveEntry(
    val slot: Int,
    val dir: Int,
    val x: Int,
    val y: Int,
) {
    /** 按客户端 `sub_78F1C0(..., 8u)` 格式做 ssdEncode 混淆编码（8 字节）。 */
    fun toWireBytes(): ByteArray {
        val plain = ByteArray(8)
        plain[0] = (slot and 0xFF).toByte()
        plain[1] = ((slot ushr 8) and 0xFF).toByte()
        plain[2] = (dir and 0xFF).toByte()
        plain[3] = ((dir ushr 8) and 0xFF).toByte()
        plain[4] = (x and 0xFF).toByte()
        plain[5] = ((x ushr 8) and 0xFF).toByte()
        plain[6] = (y and 0xFF).toByte()
        plain[7] = ((y ushr 8) and 0xFF).toByte()
        return ssdEncode(plain)
    }
}

/**
 * S→C op 357: 广场位置/朝向批量同步 (`CSquareStage::sub_63AA96`, CA.exe.c:491119)
 *
 * 客户端读取顺序: `Encode2(count)` + `count × 8B ssdEncode([i16 slot, i16 dir, i16 x, i16 y])`。
 */
fun SquareMoveSync(entries: List<SquareMoveEntry>) = PKT {
    Encode2(entries.size)
    for (e in entries) {
        EncodeBuffer(e.toWireBytes())
    }
}

/**
 * S→C op 358: 广场玩家动作/状态 (`CSquareStage::sub_63AB36`, CA.exe.c:491150)
 *
 * 客户端读取顺序:
 *   `Encode2(slot) + Encode1(actionType) + Encode2(param) + Encode1(hasSubState)`
 *   若 `hasSubState != 0`，追加 `Encode1(subState)`。
 */
fun SquarePlayerState(
    slot: Int,
    actionType: Int,
    param: Int,
    subState: Int? = null,
) = PKT {
    Encode2(slot)
    Encode1(actionType)
    Encode2(param)
    if (subState != null) {
        Encode1(1)
        Encode1(subState)
    } else {
        Encode1(0)
    }
}

/**
 * S→C op 359: 广场表情 (`CSquareStage::sub_63CA02`, CA.exe.c:492643)
 *
 * 客户端读取顺序: `Encode2(slot) + Encode1(emotionId)`。
 */
fun SquareEmotion(
    slot: Int,
    emotionId: Int,
) = PKT {
    Encode2(slot)
    Encode1(emotionId)
}

/**
 * S→C op 360: 广场角色换装/切角刷新 (`CSquareStage::sub_63C6FD`, CA.exe.c:492492)
 *
 * 客户端读取顺序:
 *   `Encode2(slot) + Encode1(bomber) + CSlotAccessoryPacket (sub_44A856)`。
 */
fun SquareChangeEquip(
    slot: Int,
    player: PlayerProfile,
    bomber: Int = player.bomber,
    equips: Map<Int, Int> = player.equips,
) = PKT {
    Encode2(slot)
    Encode1(bomber)
    encodeSlotAccessories(slotAccessoriesOf(equips))
}

/**
 * 编码 `CSquareStage::sub_640D09`（CA.exe.c:496118）单名广场玩家体：
 *   1. `Encode4(userId)`
 *   2. `CUser::Decode` (`sub_4DFCE7`, 与 `SetPlayer.kt` 完全同构)
 *   3. `Encode1(bomber)` + `Encode1(color)` + `Encode2(posX)` + `Encode2(posY)`
 *      + `Encode1(status)` + `Encode2(extraId)` + `[if (extraId != 0) Encode4(extraParam)]`
 *   4. `CSlotAccessoryPacket` (`sub_44A856`, 与 `SetPlayer.kt` 完全同构)
 *   （EN 地区 `sub_6C04F0(1) == false`，尾部无 8B 韩服账号 ID。）
 */
private fun SendPacketBase.encodeSquarePlayerBody(sq: SquarePlayer) {
    val profile = sq.profile
    val charName = profile?.charName?.ifBlank { "Player" } ?: "Player"
    val level = profile?.level ?: DEFAULT_LEVEL
    val bomber = profile?.bomber ?: CharacterType.Boz.value
    val equips = profile?.equips.orEmpty()
    val namePlateStyle = AppearanceRules.namePlateStyle(equips)
    val session = encodeName(charName)
    val acc = slotAccessoriesOf(equips)

    // 1. userId
    Encode4(sq.userId)

    // 2. CUser::Decode (sub_4DFCE7, EN sub_6C054E(6) == 0)
    Encode2(session.size)
    EncodeBuffer(session)
    Encode1(0)              // v4
    Encode1(0)              // v5
    Encode4(0)              // v6
    Encode1(0)              // v22
    Encode4(0)              // v7
    Encode2(level)          // v8: level
    Encode4(0)              // v9
    Encode4(namePlateStyle) // +0xB4: 名牌样式
    Encode4(0)              // v10: guildId
    Encode4(0)              // v11
    Encode1(0)              // v12
    Encode4(0)              // v15 (EN 分支)
    Encode2(0)              // v16
    Encode2(0)              // v17
    Encode2(0)              // v18
    Encode2(0)              // return

    // 3. 广场外观、坐标与状态
    Encode1(bomber)
    Encode1(0)              // colorId
    Encode2(sq.posX)
    Encode2(sq.posY)
    Encode1(sq.status)
    Encode2(sq.extraId)
    if (sq.extraId != 0) {
        Encode4(sq.extraParam)
    }

    // 4. CSlotAccessoryPacket (sub_44A856)
    encodeSlotAccessories(acc)
}

/** 编码 `CSlotAccessoryPacket`（`sub_44A856`），与 `SetPlayer.kt` 保持逐字节一致。 */
private fun SendPacketBase.encodeSlotAccessories(acc: SlotAccessories) {
    Encode2(0) // acc_u16
    Encode1(acc.decorations.size)
    acc.decorations.forEach { (idx, value) ->
        Encode1(idx)
        Encode2(value)
    }
    Encode1(acc.effects.size)
    acc.effects.forEach { (a, b, c) ->
        Encode4(a)
        Encode4(b)
        Encode4(c)
    }
    Encode1(acc.motionBlurType)
    Encode1(acc.motionBlurPlus)
    Encode4(acc.bombSkin)
    Encode1(acc.avatars.size)
    acc.avatars.forEach { (a, b, c) ->
        Encode4(a)
        Encode4(b)
        Encode4(c)
    }
}
