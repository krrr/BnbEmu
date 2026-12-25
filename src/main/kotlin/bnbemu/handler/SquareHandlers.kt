package bnbemu.handler

import bnbemu.codec.encodeName
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.packet.ChannelsExtraInfo
import bnbemu.packet.ChannelsGameState
import bnbemu.packet.ChannelsInfo
import bnbemu.packet.ChannelsState
import bnbemu.packet.ClientStage
import bnbemu.packet.DynamicMapInfo
import bnbemu.packet.EN_CHANNELS
import bnbemu.packet.FxConfig
import bnbemu.packet.ItemDef
import bnbemu.packet.SessionInfoResult
import bnbemu.packet.WelcomeNotice
import bnbemu.packet.shop.ShopVersion
import bnbemu.packet.SquareConnectRes
import bnbemu.packet.SquareEmotion
import bnbemu.packet.SquareMapInit
import bnbemu.packet.SquarePlayerState
import bnbemu.packet.SquarePlayersInit
import bnbemu.packet.battle.serverClockMs
import bnbemu.packet.user.MyPageInfo
import bnbemu.packet.user.MyPageSlots
import bnbemu.packet.user.MyPageUser
import bnbemu.packet.user.UserDynamicInfo
import bnbemu.packet.user.UserInventory
import bnbemu.packet.user.UserInventoryInfo
import bnbemu.packet.user.inventoryEntries
import bnbemu.server.Channel
import bnbemu.server.Room
import bnbemu.service.PlayerService
import bnbemu.service.player
import org.tinylog.kotlin.Logger

@Volatile
private var lastLobbyChannelId: Int = 0x0A

@Volatile
private var lastLobbyChannelIndex: Int = 0

/**
 * C→S op 386 (0x182): 大厅点击 Town 按钮请求进入广场服务器 (`CLobbyStage::sub_506CC0`, CA.exe.c:223434, 空包)
 *
 * 逆向确认：
 *   1. 玩家在普通频道大厅点击 Town 按钮发出空包 op 386。
 *   2. 服务端切换当前活跃频道至 Town (`0x78`, index `0`)，并回发 S→C op 395 [SquareConnectRes]。
 *   3. 客户端收到 `result=1` 后保留旧大厅连接、在副 Socket 上连接 `(ip, port)` 并发送 C→S op 7 (`OnConnEstablished`)，
 *      新连接自动路由至 `ChangeStage(20)` 进入广场大地图。
 */
val SquareConnectReq = PKTHandler { c ->
    val prev = Channel.current
    if (!prev.isSquare) {
        lastLobbyChannelId = prev.channelId
        lastLobbyChannelIndex = EN_CHANNELS
            .filter { it.mapNo == prev.channelId }
            .indexOfFirst { it.name == prev.name }
            .coerceAtLeast(0)
    }
    val targetChannelId = Channel.CHANNEL_ID_TOWN
    val targetIndex = 0
    Channel.enterByChannelId(targetChannelId, targetIndex)
    Logger.info("[SquareConnectReq] 大厅请求进入广场 (op 386) -> 切至频道 0x${targetChannelId.toString(16)} 并回发 op 395")
    c send SquareConnectRes(
        result = 1,
        channelId = targetChannelId,
        channelIndex = targetIndex,
    )
}

/**
 * C→S op 364: 广场舞台进入上报 (`CSquareStage::Init` 0x0063F1xx, 空包)
 *
 * 客户端在 `SetStage(20)` 构造并初始化 `CSquareStage` 时发出，早于/紧邻 `sub_68D84E` 的 op 366。
 */
val SquareEnterReq = PKTHandler { c ->
    c.stage = ClientStage.Square.value
    Logger.debug("[SquareEnterReq] 玩家进入广场舞台 (op 364)")
}

/**
 * C→S op 366: 广场阶段初始化请求 (`sub_68D84E`, CA.exe.c:566894, 空包)
 *
 * 逆向确认:
 *   1. 客户端收到 S→C op 97 `ChangeStage(20)` 后，在 `sub_4F895D` 调 `SetStage(20)` + `sub_68D84E()` 发出此包。
 *   2. 服务端按序下发:
 *      - `ItemDef` (op 60) / `SessionInfoResult` (op 4) / `MyPageInfo` (op 227): 基础档案与物品定义
 *      - `FxConfig` (op 212) / `DynamicMapInfo` (op 210): 特效与动态地图配置 (`CSquareStage::sub_639944`)
 *      - `SquareMapInit` (op 352, `sub_63C563`): 载入 `Map/Square01.bin` + `Theme/Square.bin` 并创建 `CSquareGameContext`
 *      - `SquarePlayersInit` (op 353, `sub_6423D8`): 生成广场内所有角色（含本机玩家），客户端完成后自动回发 C→S op 365。
 */
val SquareStageInitReq = PKTHandler { c ->
    c.stage = ClientStage.Square.value
    Room.leaveIfMember(c, allowUnbound = true)

    val profile = c.player ?: PlayerService.activeProfile
    Channel.current.ensureUser(c)
    val sqPlayer = Channel.current.square.enter(c, profile)
    val session = encodeName(profile.charName)
    val serverTimeMs = serverClockMs()

    Logger.info(
        "[SquareStageInitReq] 初始化广场: user=${profile.charName}(id=${profile.userId}), " +
            "slot=${sqPlayer.slot}, pos=(${sqPlayer.posX},${sqPlayer.posY}), " +
            "map=${Channel.current.square.mapName}, theme=${Channel.current.square.themeName}"
    )

    c.send(
        ItemDef(profile.bomber),
        SessionInfoResult(userId = profile.userId, session = session),
        MyPageInfo(
            session = session,
            users = listOf(MyPageUser(slotIndex = 0, userId = profile.userId, session = session)),
        ),
        FxConfig(),
        DynamicMapInfo(),
        SquareMapInit(
            mapName = Channel.current.square.mapName,
            themeName = Channel.current.square.themeName,
            serverTimeMs = serverTimeMs,
        ),
        SquarePlayersInit(Channel.current.square.players),
    )
}

/**
 * C→S op 365: 广场地图与玩家加载完成回执 (`CSquareStage::sub_6423D8` 末尾, 空包)
 *
 * 客户端完成 op 353 渲染与视角绑定后发出；服务端补推背包、商城版本与在线用户列表，
 * 使广场内个人资料卡 (MyPage)、背包换装、商城与右侧用户列表全部可用。
 */
val SquareReadyReq = PKTHandler { c ->
    val profile = c.player ?: PlayerService.activeProfile
    val inventory = inventoryEntries(profile.inventory)
    Logger.info("[SquareReadyReq] 广场加载完成 (op 365): user=${profile.charName}")
    c.send(
        UserInventoryInfo(),
        UserInventory(listOf(inventory, inventory)),
        MyPageSlots(),
        UserDynamicInfo(
            bomber = profile.bomber,
            level = profile.level,
            lucci = profile.lucci,
            win = profile.win,
            lose = profile.lose,
            draw = profile.draw,
        ),
        ShopVersion(),
        WelcomeNotice(),
        UserInventoryInfo(),
        Channel.current.sessionListPacket(),
    )
}

/**
 * C→S op 370: 广场移动同步 (`CSquareMsgCache::sub_639168`, CA.exe.c:489854)
 *
 * 载荷为 8 字节经 `sub_78D140` (`ssdEncode`) 混淆的 2 个 LE32 字：
 *   - word0 (`Decode4`): `(slot & 0xFFFF) | ((dir & 0xFFFF) << 16)`
 *   - word1 (`Decode4`): `(x & 0xFFFF) | ((y & 0xFFFF) << 16)`
 */
val SquareMoveReq = PKTHandler { c ->
    if (readableBytes() < 8) return@PKTHandler
    val w0 = Decode4
    val w1 = Decode4

    val slot = (w0 and 0xFFFF).toShort().toInt()
    val dir = ((w0 ushr 16) and 0xFFFF).toShort().toInt()
    val x = (w1 and 0xFFFF).toShort().toInt()
    val y = ((w1 ushr 16) and 0xFFFF).toShort().toInt()

    Channel.current.square.updateMove(c, slot, dir, x, y)
}

/**
 * C→S op 371: 广场玩家动作 (`CSquareStage::sub_63A802` / `sub_63A94B`)
 *
 * 载荷: `Encode2(slot) + Encode1(actionType) + Encode2(param)` → 广播 S→C op 358 [SquarePlayerState]。
 */
val SquareActionReq = PKTHandler { c ->
    if (readableBytes() < 5) return@PKTHandler
    val slot = Decode2
    val actionType = Decode1
    val param = Decode2
    Channel.current.square.broadcast(
        SquarePlayerState(slot = slot, actionType = actionType, param = param),
        exclude = c,
    )
}

/**
 * C→S op 372: 广场表情 (`CSquareStage` 0x0063A6xx)
 *
 * 载荷: `Encode2(slot) + Encode1(emotionId)` → 广播 S→C op 359 [SquareEmotion]。
 */
val SquareEmotionReq = PKTHandler { c ->
    if (readableBytes() < 3) return@PKTHandler
    val slot = Decode2
    val emotionId = Decode1
    Channel.current.square.broadcast(
        SquareEmotion(slot = slot, emotionId = emotionId),
        exclude = c,
    )
}

/**
 * C→S op 387 (0x183): 从广场切回旧大厅连接后的恢复通知 (`CMainSystem::sub_68E9E3`, CA.exe.c:567790)
 *
 * 客户端流程：
 *   1. `sub_6CE078` 切回保留的旧大厅主 Socket，`sub_6CDF6B` 关闭广场副 Socket；
 *   2. `sub_68D890` 发 op 15 PingReq，`sub_68DC53(11)` 本地切回 Stage 11 大厅；
 *   3. 在旧大厅 Socket 上发送 op 387，载荷为 `Encode4(guildId)` (`sub_6CF40E(dword_993C40, 0)`，无公会为 0)。
 */
val SquareReturnToLobbyReq = PKTHandler { c ->
    val guildId = if (readableBytes() >= 4) Decode4 else 0
    c.stage = ClientStage.Lobby.value
    if (Channel.current.isSquare) {
        Channel.enterByChannelId(lastLobbyChannelId, lastLobbyChannelIndex)
    }
    c.player?.let { Channel.current.enterUser(it, c) }
    Logger.info("[SquareReturnToLobbyReq] 玩家从广场返回大厅 (op 387): guildId=$guildId, channel=${Channel.current.name}")
    c send Channel.current.roomListPacket()
}

/**
 * C→S op 389: 离开广场 (`CSquareStage::sub_63AD89`, CA.exe.c:491271)
 */
val SquareLeaveReq = PKTHandler { c ->
    if (readableBytes() >= 1) Decode1
    val removed = Channel.current.square.leave(c)
    Logger.info("[SquareLeaveReq] 玩家离开广场 (op 389): slot=${removed?.slot}")
}

/**
 * C→S op 14: 广场底部出口返回选区 (`CSquareStage::sub_63BD8D`, CA.exe.c:492102)
 */
val SquareExitToChannelReq = PKTHandler { c ->
    val removed = Channel.current.square.leave(c)
    Logger.info("[SquareExitToChannelReq] 玩家从广场返回选区 (op 14): slot=${removed?.slot}")
    c.send(
        ChannelsInfo(),
        ChannelsState(),
        ChannelsGameState(),
        ChannelsExtraInfo(),
    )
}
