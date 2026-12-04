package bnbemu.handler.lobby

import bnbemu.netty.Decode1
import bnbemu.netty.Decode4
import bnbemu.netty.DecodeCipherStr
import bnbemu.netty.NettyServer
import bnbemu.netty.PKTHandler
import bnbemu.packet.ClientStage
import bnbemu.server.Room
import bnbemu.server.RoomMode
import bnbemu.server.sendRoomEntryChain
import bnbemu.service.player
import org.tinylog.kotlin.Logger

val CreateSessionReq = PKTHandler { c ->
    val roomName = DecodeCipherStr
    val password = DecodeCipherStr
    val mode = Decode1                          // a4: 0 练习 / AI 房, 1 普通房
    val playerCount = Decode1.coerceIn(0, 8)
    val bombers = List(playerCount) { Decode1 } // 每个本地玩家一个, 不能固定读 1 个
    val sessionType = Decode1                   // a5: 15 练习房, 0 普通房, 14 怪物, 16 激战
    val ruleId = Decode4

    val roomLoop = runCatching { c.ch.eventLoop() }.getOrElse { NettyServer.workerGroup.next() }
    val room = Room.enter(Room(executor = roomLoop)).apply {
        sessionMode = mode
        this.sessionType = sessionType
        this.ruleId = ruleId
        name = roomName
        this.password = password
        localBombers = bombers
        themeId = 0
        mapId = 253
    }

    Logger.info(
        "[CreateSession] mode=$mode (${room.mode}) type=$sessionType rule=$ruleId " +
            "name='$roomName' pw=${password.isNotEmpty()} players=$playerCount bombers=$bombers"
    )

    val player = c.player
    when (room.mode) {
        RoomMode.MONSTER -> {
            Room.defaultMonsterMap()?.let { defaultMap ->
                room.mapId = defaultMap.mapId
                room.activeMapId = defaultMap.mapId
                room.themeId = defaultMap.themeId
            }
            room.setupMonsterSlots(player, c, bombers)
        }
        RoomMode.AI_BATTLE -> room.setupAiBattleSlots(player, c, bombers)
        RoomMode.NORMAL_PVP -> room.setupNormalPvpSlots(player, c, bombers)
        RoomMode.PRACTICE -> room.setupPracticeSlots(player, c, bombers)
    }

    sendRoomEntryChain(c, room)
    c.stage = ClientStage.Room.value
}
