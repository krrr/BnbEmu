package bnbemu.handler.battle

import bnbemu.utils.debugMode
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.packet.battle.SetBomberEvent
import bnbemu.packet.battle.BOMB_FLAG_LAUNCHED
import bnbemu.server.Room
import org.tinylog.kotlin.Logger

// 局内角色/AI 放置水泡请求 (C→S op 106)
// 逆向定位: CA.exe 0x006375A1 / 0x00534CCA -> CBombBag::0x0044C056 -> CGameMsgCache::0x005391AB -> 0x00539A4B (push 0x6a)
// 触发机制: 角色 (玩家 Slot 0 或 AI Slot 1~7) 放置水泡时，先在本地分配待确认水泡并生成 bombToken (普通模式 slotId + 10*k，怪物模式步长 223)，随后发出本包。
// 载荷结构:
// 定长部分 (11B) = E2(contextSlot) E1(slotId) E4(bombToken)
//                   E1(originGridX) E1(originGridY) E1(isSquareExplosion) E1(bombFlags)
//   · contextSlot   : 客户端 `CGameContext` 在 `CGameStage` 里的槽号 (普通对局 0)。op 139 开头
//                     用 `sub_532BC3(ctx)` 校验, 不符整包丢弃, 所以必须原样回显。
//   · bombToken     : 客户端待确认水泡令牌 (0x0044BFE0: slotId + stride*k，普通/12人模式 stride=10，怪物模式 stride=223)
//   · originGridX/Y : 发射者(角色)所在格, 坦克炮泡这里是炮口而非落点
//   · isSquareExplosion : 客户端 v6+36 保留栏 (sub_539A4B 的 E1(*(v6+36)))
//   · bombFlags     : 低 4 位 = 威力; 0x80 / 0x40 / 0x20 是 sub_539A4B 按队列状态置位的特性位
// 变长部分 (bombFlags & 0x20, 即发射型/坦克水泡, +5B → 16B):
//   E1(landingGridX) E1(landingGridY) E1(launchDirection) E2(flightRange)
//   · 前 3 个 E1 就是客户端 sub_54A3EA → sub_534C3D → sub_4598AB 写入水泡 +156/+168/+304 的
//     格子落点与方向 (sub_459A0B 按 40px/格换算像素)。S→C op 139 必须把这 3B 原样补回,
//     否则客户端会把 bombId 的字节当成落点, 水泡被画到屏幕外。
//   · flightRange 只上报、客户端在 op 139 不读, 无需回显。
//
// 服务端处理:
//   1) 用落点格 (无扩展时退回发射格) 调用 BattleSession.addBomb 注册水泡 2.8s 倒计时;
//   2) 回显 S→C op 139 (SetBomberEvent)，原样带回 bombToken / bombFlags / 落点扩展及服务端分配的 bombId，
//      客户端在 0x0054A3EA -> 0x0044BD9B 匹配 bombToken 后将 bombId 写入水泡对象 (+0x90) 并扣减待确认计数。
//   3) ⚠️ 发射型水泡需要延时补一包 S→C op 138 SetBombState(bombId, state=1)「落地激活」:
//      · 普通泡由 sub_45AB56 写入 +192=1 (已激活)、+292=0 (非飞行)，2.8s 后单发 state=0 就能引爆;
//      · 发射泡被 op139 的 sub_534C3D -> sub_4598AB 改成 +192=0 (未激活)、+292=1 (飞行中)，
//        且只 sub_5606C6 清旧格、不 sub_560693 占新格。sub_565E9F 引爆要求水泡已激活。
//      · 客户端本地撞到图钉 (obstacleType=4) 时有补偿 `if (+192 == 0) sub_45976E(this,-1)` 再引爆
//        (CA.exe.c:79375) —— 这就是「只有射到钉子才会炸」的原因; 服务端 state=0 路径 (sub_534B18)
//        没有这段补偿, 直接调 sub_565E9F 对未激活泡无效, 水泡永远不炸。
//      · sub_534B18 的 state=1 分支正好调 sub_45976E(v7,-1) 设 +192=1、清 +292、sub_560693 占格,
//        且不覆盖 bombId (a2 == -1 时不写 +0x90), 所以后续 state=0 仍可按同一 id 找到这颗泡。
//      · 顺序上 op139 必须先到 (创建/匹配水泡), state=1 后到。但不能紧跟着发 —— 会截断发射动画,
//        所以由 BattleSession.scheduleLaunchedBombActivation 延时 BattleConfig.launchedBombActivationDelayMs
//        (默认 500ms) 下发; **不改 expireAt**, 2.8s 引信仍从收到 op106 起算。到点若水泡已被提前引爆
//        (飞镖/钉子 BattleSession.onObjectHit 或 onTick 到期移除) 则 BattleSession.activateLaunchedBomb
//        直接跳过, 不给死泡发激活包。
// server = CGameSession::OnSetBomberEvent
val SetBomberEventReq = PKTHandler { c ->
    if (readableBytes() < 11) {
        skipBytes(readableBytes())
        return@PKTHandler
    }

    val contextSlot = Decode2
    val slotId = Decode1
    val bombToken = Decode4
    val originGridX = Decode1
    val originGridY = Decode1
    val isSquareExplosion = Decode1
    val bombFlags = Decode1

    val isLaunchedBomb = (bombFlags and BOMB_FLAG_LAUNCHED) != 0
    val isRemoteBomb = (bombFlags and 0x40) != 0
    // 残包防御: 标志声明了扩展但字节不足时退回发射点, 不能越界读导致 exceptionCaught 断线。
    // 注意回显包仍按 isLaunchedBomb 补 3B (由 bombFlags 决定), 保证客户端读序始终对齐。
    val hasLandingData = isLaunchedBomb && readableBytes() >= 5
    val landingGridX = if (hasLandingData) Decode1 else originGridX
    val landingGridY = if (hasLandingData) Decode1 else originGridY
    val launchDirection = if (hasLandingData) Decode1 else 0
    val flightRange = if (hasLandingData) Decode2 else 0

    // 防御式消费: 客户端未来追加字段时不影响下一包解析。
    if (readableBytes() > 0) skipBytes(readableBytes())

    val battle = Room.current?.battle ?: return@PKTHandler

    if (slotId in 0..7) {
        battle.updateSlotGrid(slotId, originGridX, originGridY)
    }

    val power = (bombFlags and 0x0F).coerceAtLeast(1)
    val bombId = if (isLaunchedBomb) {
        battle.addLaunchedBomb(
            slotId = slotId,
            originRow = originGridX,
            originCol = originGridY,
            landingRow = landingGridX,
            landingCol = landingGridY,
            power = power,
        )
    } else {
        battle.addBomb(
            slotId = slotId,
            gridX = landingGridX,
            gridY = landingGridY,
            isSpecial = false,
            broadcastInitialState = false,
            power = power,
            isRemote = isRemoteBomb,
        )
    }

    if (bombId < 0) {
        Logger.warn(
            "[BattleAudit][op106] 真人放泡登记失败: slot=$slotId token=$bombToken " +
                "origin=($originGridX,$originGridY) landing=($landingGridX,$landingGridY) " +
                "flags=0x${bombFlags.toString(16)}"
        )
    } else if (debugMode) {
        val launchSuffix = if (isLaunchedBomb) " dir=$launchDirection range=$flightRange" else ""
        Logger.debug(
            "[BattleAudit][op106->op139] +${battle.elapsedAuditMs()}ms slot=$slotId token=$bombToken " +
                "bombId=$bombId origin=($originGridX,$originGridY) landing=($landingGridX,$landingGridY) " +
                "power=$power ctx=$contextSlot flags=0x${bombFlags.toString(16)} " +
                "launched=$isLaunchedBomb remote=$isRemoteBomb$launchSuffix"
        )
    }

    val pkt = SetBomberEvent(
        slotId = slotId,
        originGridX = originGridX,
        originGridY = originGridY,
        bombToken = bombToken,
        bombId = bombId,
        // 客户端 op 139 会校验这个 context 槽号 (sub_54A3EA 开头), 不符整包丢弃。
        // 本包必须原样回显; 炮台等没有请求包可回显的消息用对局级 BattleSession.contextSlot,
        contextSlot = contextSlot,
        isSquareExplosion = isSquareExplosion,
        bombFlags = bombFlags,
        landingGridX = landingGridX,
        landingGridY = landingGridY,
        launchDirection = launchDirection
    )

    battle.broadcast(pkt)
}
