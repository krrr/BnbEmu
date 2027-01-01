package bnbemu.handler.room

import bnbemu.data.AirplaneItemTable
import bnbemu.data.MapCatalog
import bnbemu.domain.CharacterRules
import bnbemu.domain.CharacterType
import bnbemu.netty.BattleUdpBridge
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKT
import bnbemu.netty.PKTHandler
import bnbemu.packet.battle.DynamicItemTable
import bnbemu.packet.battle.GameStart
import bnbemu.packet.battle.GameStartMapInfo
import bnbemu.packet.battle.GameStartPeer
import bnbemu.packet.battle.GameStartSlotConfig
import bnbemu.packet.battle.RANDOM_CHARACTER_ID
import bnbemu.packet.battle.SetSlotFlag
import bnbemu.packet.battle.serverClockMs
import bnbemu.packet.battle.UdpEndpoint
import bnbemu.packet.battle.assignSpawnPositions
import bnbemu.packet.lobby.SESSION_TYPE_BATTLE
import bnbemu.packet.lobby.SESSION_TYPE_MONSTER
import bnbemu.packet.lobby.SESSION_TYPE_NORMAL
import bnbemu.packet.lobby.SESSION_TYPE_PRACTICE
import bnbemu.packet.lobby.SESSION_TYPE_REVIVAL
import bnbemu.packet.room.SetPlayer
import bnbemu.packet.room.StartGameResult
import bnbemu.server.Room
import bnbemu.server.RoomMode
import bnbemu.server.SlotOccupant
import bnbemu.server.SurvivalBattleController
import bnbemu.server.bomber
import bnbemu.service.player
import bnbemu.service.protocolProfile
import org.tinylog.kotlin.Logger
import kotlin.random.Random

// ============================================================================
// 地图表: 唯一事实源是 data/fxdynmapinfo.json，join 逻辑在 data/map/MapCatalog
// ============================================================================
// 客户端 CDynamicMapMan 只把 flag==0 的记录按数组顺序装入选图数组，其 0-based 下标
// 就是 C→S op 85 / op 92 的 mapId；themeId 等于记录的 sort_order。
// 这里只取「名字」（下发 op 112 的 mapName），元数据（人数/等级/会员）用 MapCatalog.of(mapId)。
private const val FALLBACK_MAP_NAME = "Cemetery03"

// ============================================================================
// C→S op 92: 開始遊戲請求 (StartGameReq) — 房間/練習房內點擊"開始"後發出
// ============================================================================
// 逆向確認:
//   CA.exe 0x00528071 (CPrepareStrategyAIBattle::OnButtonClick / 房間開始序列).
//   客戶端在 0x00528076 構造 CSendPacket(0x5C = 92), 並於 0x00531A09 寫入欄位:
//     Encode4: mapId 地圖 ID
//     Encode2: themeId 地图主题 ID
//     Encode1: subtype 子模式 固定0
//     Encode4: roomSelectedMapId (房间界面原始选项 ID：取自 CDynamicMapMan[+0x40]，若房间选的是具体地图，此值与参数 1 mapId 相同。若房间选的是“随机地图”，则此处为该虚拟按钮 ID)
//     Encode1: isCustomMap （0 = 官方内置预置地图；1 = 自定义/外部下载地图）
//     Encode1: fileCheckType （地图文件完整性校验标志。1 = 跳过文件哈希校验（官方内置地图或随机地图）0 = 需比对文件哈希，此时封包体会在后面紧跟一个 Encode4(mapFileCrc32) 传入该地图文件的 CRC32 防作弊。）
//     Encode4: eventParam （活动 / 赛事参数）
//   ⚠️ CA.exe 0x00531A09 在 isCustomMap 之后仅当 sub_686233(CFxContext) != 0（即
//      CA.exe 0x0052725F 仅对 sessionType == 15 练习模式置 1）时才写 fileCheckType(+CRC32)；
//      激战模式 (16) 与普通房 (0) 不写该字段，body 为 16B (tst.pcap 练习房为 17B)。
// 伺服器回覆對局啟動序列:
//   [111 StartGameResult(0), 112 GameStartMapInfo, 100 SetPlayer(isStart=true), 136 GameStart].
//   op 111 是「開始遊戲」的結果碼 (E1, 0/1 = 成功, 2..24 = 拒絕原因, 取值表見
//   packet/room/StartGameResult.kt): 它不解鎖也不推進流程, 失敗碼才會彈提示; 練習房正常路徑回 0。
//   收尾的 op 136 (GameStart) 才是真正開局: 啟動對局時鐘 + 每個 bomber 的激活,
//   並附帶局次密鑰與 UDP 對端表 (真端 DoStartGame + OnUDPPeerInfo 兩包合一,
//   逐字段見 packet/battle/GameStart.kt)。它不含棋盤資料。
// 之後客戶端完成加載發送 149 Ready Ack, 伺服器啟動對局主循環 (Room.startGame).
val StartGameReq = PKTHandler { c ->
    val mapId = Decode4
    val themeId = Decode2
    val subType = Decode1            // 固定 0 (标准地图)
    val roomSelectedMapId = Decode4  // 房间原始选图按钮 ID (如随机池或练习按钮 172)
    val isCustomMap = Decode1        // 0=官方, 1=外部自定义
    // 只有剩余字节 > 4 (即带 fileCheckType [+ optional CRC32] + 4B eventParam) 才读 fileCheckType
    val fileCheckType = if (readableBytes() > 4) Decode1 else 1
    val mapCrc32 = if (fileCheckType == 0 && readableBytes() >= 8) Decode4 else 0
    val eventParam = if (readableBytes() >= 4) Decode4 else 0
    if (readableBytes() > 0) skipBytes(readableBytes())

    val room = Room.current ?: return@PKTHandler

    // 普通 PvP 房开局前置校验，实际上用不到，客户端也有校验
    val pvpRejectCode = room.validateNormalPvpStart()
    if (pvpRejectCode != null) {
        c.send(StartGameResult(code = pvpRejectCode))
        return@PKTHandler
    }

    // 怪物模式每次从房间开局都归位到所属 3 关组的第 1 小关（防止房间残留第 2/3 小关）
    var effectiveMapId = mapId
    var effectiveThemeId = themeId
    if (room.isMonsterMode) {
        val requestedName = MapCatalog.ref(mapId)?.name
        val firstBoard = requestedName?.let { MapCatalog.firstMonsterBoard(it) }
        if (firstBoard != null && firstBoard.mapId != mapId) {
            Logger.info("[StartGame] 怪物模式首关归位: $requestedName($mapId) -> ${firstBoard.name}(${firstBoard.mapId})")
            effectiveMapId = firstBoard.mapId
            effectiveThemeId = firstBoard.themeId
            room.mapId = effectiveMapId
            room.themeId = effectiveThemeId
        }
    }

    if (effectiveMapId != room.mapId || effectiveThemeId != room.themeId) {
        Logger.warn("[StartGame] mapId or themeId mismatch (req=$effectiveMapId/$effectiveThemeId, room=${room.mapId}/${room.themeId})")
    }

    val mapName = MapCatalog.ref(effectiveMapId)?.name ?: FALLBACK_MAP_NAME
    Logger.info("StartGame. mapId: $effectiveMapId, mapName: $mapName, mode=${room.mode}")

    val mapLimit = MapCatalog.maxPlayerOf(effectiveMapId)
    if (room.activeSlotCount > mapLimit) {
        // 应该不会发生，客户端有检查
        Logger.warn("[StartGame] mapId=$effectiveMapId 人数上限 $mapLimit, 房间人数超限")
    }

    val activeSlots = room.slots.indices.filter { i ->
        when (room.mode) {
            RoomMode.MONSTER -> room.slots[i].occupant is SlotOccupant.Human
            RoomMode.NORMAL_PVP, RoomMode.REVIVAL -> room.slots[i].isProtocolHuman
            RoomMode.PRACTICE, RoomMode.AI_BATTLE -> room.slots[i].isOccupied
        }
    }.ifEmpty { if (room.isMonsterMode) listOf(room.chiefSlotIndex()) else (0..7).toList() }

    val botCount = activeSlots.count { room.slots[it].occupant is SlotOccupant.ServerBot }
    val clientAiCount = activeSlots.count { room.slots[it].occupant is SlotOccupant.ClientAi }
    Logger.info("StartGame. activeSlots=$activeSlots (ServerBot=$botCount, ClientAI=$clientAiCount)")

    val slotTeams = activeSlots.associateWith { i ->
        val slot = room.slots.getOrNull(i)
        when (room.mode) {
            RoomMode.NORMAL_PVP, RoomMode.REVIVAL -> room.teamIdForSlot(i)
            RoomMode.PRACTICE, RoomMode.AI_BATTLE, RoomMode.MONSTER ->
                if (i == 0 || slot?.occupant is SlotOccupant.Human) 0 else 8
        }
    }
    val spawnPositions = assignSpawnPositions(effectiveMapId, activeSlots, slotTeams)
    val slotConfigs = activeSlots.map { i ->
        val slot = room.slots.getOrNull(i)
        val rawBomber = slot?.bomber?.toInt()
        val bomberId = when {
            rawBomber == RANDOM_CHARACTER_ID -> {
                val profile = slot.protocolProfile ?: if (i == 0) c.player else null
                CharacterRules.rollRandomBomber(profile = profile)
            }
            rawBomber != null -> rawBomber
            i == 0 -> CharacterType.Dao.value
            else -> CharacterType.Boz.value
        }
        val team = slotTeams.getValue(i)
        val spawn = if (i < spawnPositions.size) spawnPositions[i] else i
        GameStartSlotConfig(slotIdx = i, spawnPos = spawn, bomber = bomberId, team = team)
    }

    val gameOptions = when (room.mode) {
        RoomMode.MONSTER -> SESSION_TYPE_MONSTER
        RoomMode.AI_BATTLE -> SESSION_TYPE_BATTLE
        RoomMode.NORMAL_PVP -> SESSION_TYPE_NORMAL
        RoomMode.REVIVAL -> SESSION_TYPE_REVIVAL
        RoomMode.PRACTICE -> SESSION_TYPE_PRACTICE
    }
    val monsterStage = if (room.isMonsterMode) MapCatalog.monsterStageOf(effectiveMapId) else null
    val timerASec = when {
        monsterStage != null -> (monsterStage.playTimeMs / 1000L).toInt()
        room.isRevivalMode -> SurvivalBattleController.MATCH_DURATION_SEC
        else -> 180
    }

    val hasServerBots = botCount > 0
    // 注意：CA.exe sub_553AA0 (L288551) 会对 localEndpoint.ip 额外做 htonl，而对 peers[] 不做；
    // 单机版直连本地端口无需中继，localEndpoint 保持 NONE，避免客户端把 127.0.0.1 反转成 1.0.0.127。
    // 每个 Bot 槽位使用独立本地端口 (3840 + slotIdx)，避免多 Bot 在 sub_6E403E 同址合并丢包。
    val localUdpEndpoint = UdpEndpoint.NONE
    val peerTimeoutSec = if (hasServerBots) 10 else 1
    val hostOctets = BattleUdpBridge.configuredHostOctets()
    val peers = activeSlots.map { slotIdx ->
        val endpoints = if (room.slots[slotIdx].occupant is SlotOccupant.ServerBot) {
            val botEndpoint = UdpEndpoint.of(
                hostOctets[0],
                hostOctets[1],
                hostOctets[2],
                hostOctets[3],
                BattleUdpBridge.portForSlot(slotIdx),
            )
            listOf(botEndpoint, botEndpoint, botEndpoint)
        } else {
            emptyList()
        }
        GameStartPeer(slotId = slotIdx, endpoints = endpoints)
    }

    val mapTemplate = MapCatalog.of(effectiveMapId)
    val spawnPixels = buildMap {
        for (cfg in slotConfigs) {
            val pixel = mapTemplate?.spawnPixel(cfg.spawnPos)
            if (pixel != null) put(cfg.slotIdx, pixel)
        }
    }

    val randomSeed = Random.nextInt(0x7FFFFFFF)
    // op 136 clockBaseMs 与 op 172 timeMs 必须同源：客户端 0x00533DCC 做 `timeMs - clockBaseMs`
    // 反算 CGOItemBird 的启动时刻。两处各取一次时钟会让结果溢出成巨大无符号数，飞机永不起飞。
    val gameClockBaseMs = serverClockMs()
    val startPackets = mutableListOf<PKT>(
        StartGameResult(),
        GameStartMapInfo(
            randomSeed = randomSeed,
            mapId = effectiveMapId,
            themeId = effectiveThemeId,
            mapName = mapName,
            gameOptions = gameOptions,
            // 名冊唯一入口: 誰參戰 / 出生點 / 角色 / 隊伍全部在這裡定死 (見 GameStartSlotConfig)。
            // 出生點數量由地圖決定（4 人图只有 0..3），按参战槽顺序分配，见 assignSpawnPositions
            slotConfigs = slotConfigs,
        ),
    )

    if (room.isPvpRoom) {
        // PvP 房（普通 / Revival）为所有普通玩家槽（真人 + 服务端 Bot）下发开局版 SetPlayer(isStart=true)
        activeSlots.forEach { slotIdx ->
            val slot = room.slots[slotIdx]
            val profile = slot.protocolProfile ?: if (slotIdx == 0) c.player else null
            startPackets += SetPlayer(slotId = slotIdx, slot = slot, player = profile, isStart = true)
        }
    } else {
        // op 100 开局版 (77B): isStart=true 去掉 enterEffectId, 置 FLAG_READY。
        // slotId 恒 0 —— 真人恒在槽 0 (CreateSessionReq / Room.begin), 角色与颜色由上一发
        // op 112 的槽位名册决定。
        // ⚠️ 必须把 slot 传进去: meta[0] 的 bit1 局内是「地图脚本控制权」
        //    (客户端 sub_68848D 就读它决定谁发 C→S op 133 炮台炸弹), 不传 slot 就只剩
        //    FLAG_READY=0x04, 金银岛那 30 张图的炮台会全程哑火。见 docs/map-cannon-sprinkler.md。
        startPackets += SetPlayer(slotId = 0, slot = room.slots.getOrNull(0), player = c.player, isStart = true)
    }

    // op 136 開局令: 時鐘 + 局次密鑰 + UDP 對端表
    startPackets += GameStart(
        clockBaseMs = gameClockBaseMs,
        timerASec = timerASec,
        timerBSec = 0,
        localEndpoint = localUdpEndpoint,
        peerTimeoutSec = peerTimeoutSec,
        peers = peers,
    )

    // S→C op 175 飞机空投配置
    startPackets += DynamicItemTable(
        firstDropMs = mapTemplate?.header?.airplaneFirstDrop ?: 0,
        intervalMs = mapTemplate?.header?.airplaneInterval ?: 0,
        missionPercent = mapTemplate?.header?.missionType ?: 0,
        entries = AirplaneItemTable.airplaneDrops,
    )

    // S→C op 137 局内槽位就绪标志：将右侧玩家列表中所有参战槽位的名字由灰变白，
    // 同时停止客户端对本机槽位的每秒 UDP 探测 (CA.exe 0x005480C1 / 0x005686C5)
    activeSlots.forEach { slotIdx ->
        startPackets += SetSlotFlag(slotIdx)
    }

    if (room.uniqueClients.any()) {
        room.BC(*startPackets.toTypedArray())
    } else {
        c.send(*startPackets.toTypedArray())
    }

    // 啟動對局主循環
    val battle = room.startGame(
        loadedMapId = effectiveMapId,
        spawnPixels = spawnPixels,
        randomSeed = randomSeed,
        gameClockBaseMs = gameClockBaseMs,
    )

    // 怪物模式第 1 小关：GameStart (op 136) 已在 CGameStage 内完成建怪并注册进 CNetObjectMan，
    // 紧接着立即下发 S→C op 178 MonsterControl 授予房主初始怪控制权（绝不等待 C149 报错包）。
    val controlPackets = battle.monster?.grantInitialControlPackets().orEmpty()
    if (controlPackets.isNotEmpty()) {
        if (room.uniqueClients.any()) {
            room.BC(*controlPackets.toTypedArray())
        } else {
            c.send(*controlPackets.toTypedArray())
        }
    }
}
