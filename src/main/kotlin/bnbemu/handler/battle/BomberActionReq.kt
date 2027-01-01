package bnbemu.handler.battle

import bnbemu.data.BattleAttrCatalog
import bnbemu.utils.debugMode
import bnbemu.netty.Decode1
import bnbemu.netty.Decode2
import bnbemu.netty.Decode4
import bnbemu.netty.PKTHandler
import bnbemu.server.Room
import org.tinylog.kotlin.Logger

/** 一格 = 40px（客户端 `SetPos` 按 40 换算：x = 40*col，y = 40*row+39） */
private const val CELL_PX = 40

/** 棋盘像素上限（列 0..14 / 行 0..12 的右下角） */
private const val BOARD_MAX_PX_X = CELL_PX * 14 + 39
private const val BOARD_MAX_PX_Y = CELL_PX * 12 + 39

// 局内角色操作/碰撞交互请求 (C→S op 112 / 0x70)
// 逆向定位:
//   CA.exe 0x0054C8B3 / 0x0054D1F6 / 0x0054EAE2 / 0x00650065 / 0x0054A812
//   客户端在角色移动、使用道具 (Action 0x20)、触碰/踢水泡 (Action 0x40)、
//   以及"只剩一支队伍存活" (Action 0x60) 时发送。
// 基础结构:
//   Decode1(actionSlot): 高 4 位为 action (0x40 碰/踢水泡, 0x20 道具, 0x60 只剩一队, 0x30/0x70/0x80/0xB0/0xD0 移动与动作)
//                        低 4 位为 slotId
//   Decode2(posX): 角色像素 X 坐标
//   Decode2(posY): 角色像素 Y 坐标
// 扩展字段 (Action 0x40 交互实体列表):
//   Decode1(param) + Decode1(count) + count * [Decode1(gridY) + Decode1(gridX) + Decode2(bombId)]
//
// ⚠️ Action 0x60 = **对局结束信号**（不是普通动作），详见 bnbemu.server.BattleSession.onLastTeamStanding:
//   客户端帧更新 0x54B380~0x54B450 每帧统计 9 个队伍桶 (bomber+0x84),
//   非空队伍数 == 1 时对每个存活 bomber 发 E1(0x60|slot)+E2(x)+E2(y)，
//   然后**每帧重发**直到服务端下发 op160/169/150 —— 实测杀光 AI 后客户端会连发数百条，
//   且其它局内包全部停摆。所以这里是"玩家赢"的唯一可达信号。
val BomberActionReq = PKTHandler { c ->
    if (readableBytes() < 5) {
        skipBytes(readableBytes())
        return@PKTHandler
    }
    val actionSlot = Decode1
    val slotId = actionSlot and 0x0F
    val action = actionSlot and 0xF0
    val posX = Decode2
    val posY = Decode2

    if (debugMode) Logger.debug("[op112] slot=$slotId action=0x${action.toString(16)} x=$posX y=$posY 剩余=${readableBytes()}B")

    // 记下「角色最新格子位置」：`!trap` / `!ride` 这类按位置作业的调试命令没有别的来源
    // （客户端不为移动单独发包，只有动作类 op112 才带像素坐标；另一处是放泡 op106）。
    // 全 0 的像素坐标不可信（部分变体会带空坐标），跳过，免得把角色当成站在左上角。
    if (posX in 0..BOARD_MAX_PX_X && posY in 0..BOARD_MAX_PX_Y && (posX or posY) != 0) {
        Room.current?.battle?.updateSlotGrid(slotId, posY / CELL_PX, posX / CELL_PX)
    }

    when (action) {
        // 主动道具消耗上报 (CA.exe 0x00461479):
        // E1(slot|0x00) E2(x) E2(y) E1(pocketUsed) E1(itemType) E1(bagUsed) [E4(bagItemSeq) if bagUsed > 0]
        0x00 -> if (readableBytes() >= 3) {
            val pocketUsed = Decode1
            val itemType = Decode1
            val bagUsed = Decode1
            val spec = BattleAttrCatalog.itemSpec(itemType)
            if (spec != null && (pocketUsed > 0 || bagUsed > 0)) {
                when (spec.action) {
                    23, 46 -> Room.current?.battle?.onHumanSelfNeedle(slotId)
                    29 -> Room.current?.battle?.onHumanShieldActivated(slotId, itemType)
                }
            }
            if (debugMode) Logger.debug("[op112] slot=$slotId action=0x00 itemType=$itemType pocketUsed=$pocketUsed bagUsed=$bagUsed")
        }

        // 骑乘受击下马 (CA.exe 0x0054BE12 -> sub_460A4A): E1(slot|0x10) E2(x) E2(y) ...
        0x10 -> Room.current?.battle?.onHumanDismount(slotId, posX, posY)

        // 弹簧鞋跳跃落点上报 (CA.exe 0x004660E6): E1(slot|0x80) E2(x) E2(y) E1(dstRow) E1(dstCol) E1((count<<4)|dir)
        0x80 -> if (readableBytes() >= 3) {
            val dstRow = Decode1
            val dstCol = Decode1
            val packed = Decode1
            Room.current?.battle?.updateSlotGrid(slotId, dstRow, dstCol)
            if (debugMode) {
                Logger.debug(
                    "[op112] slot=$slotId action=0x80 spring dst=($dstRow,$dstCol) " +
                        "count=${packed ushr 4} dir=${packed and 0x0F}"
                )
            }
        }

        // 护盾受击缩减/闪烁上报 (CA.exe 0x0054C8B3): E1(slot|0xA0) E2(x) E2(y)
        0xA0 -> Room.current?.battle?.onHumanShieldBroken(slotId)

        // "只剩一支队伍" 上报 → 结算。slotId 是存活方, 决定玩家胜还是 AI 胜。
        // 客户端每帧重发, BattleSession 内部用 gameOverSent 去重。
        0x60 -> Room.current?.battle?.onLastTeamStanding(slotId)

        // 角色死亡上报 (CA.exe 0x0054E4EC CGameStage_CheckBomberBubbleAndTouch / 0x0054D1CC):
        // E1(0x40 | slotId) + E2(posX) + E2(posY) + E1(killerSlot, 0xFF=-1 自爆/超时)
        //   + E1(count) + count × [E1(row), E1(col), E2(itemSeq)]
        // 真人与练习模式本地 AI 阵亡时均由原版客户端直接发送，服务端据此执行死亡流程并广播 op 159 + op 146 触发 0x2A 死亡音。
        0x40 -> if (readableBytes() >= 2) {
            val killerRaw = Decode1
            val killerSlot = if (killerRaw == 0xFF) -1 else killerRaw
            val count = Decode1
            val drops = mutableListOf<String>()
            repeat(count.coerceIn(0, 255)) {
                if (readableBytes() < 4) return@repeat
                val dropRow = Decode1
                val dropCol = Decode1
                val itemSeq = Decode2
                drops += "seq#$itemSeq@($dropRow,$dropCol)"
            }
            if (debugMode) {
                Logger.debug(
                    "[op112] slot=$slotId action=0x40 死亡上报 killer=$killerSlot count=$count ${drops.joinToString(" ")}"
                )
            }
            Room.current?.battle?.onBomberDie(slotId, killerSlot)
        }

        // 角色被水泡困住上报 (CA.exe 0x0054C8B3 CGameStage_CheckFlameHitBomber / 0x0054E4EC):
        // E1(0x20 | slotId) + E2(posX) + E2(posY) + E4(flameTimeMs) + E4(gameClockMs)
        0x20 -> if (readableBytes() >= 8) {
            val flameTimeMs = Decode4
            val gameClockMs = Decode4
            if (debugMode) {
                Logger.debug("[op112] slot=$slotId action=0x20 受困上报 flameTimeMs=$flameTimeMs gameClockMs=$gameClockMs")
            }
            Room.current?.battle?.onHumanTrappedReport(slotId)
        }

        // 角色脱困/被队友救起上报 (CA.exe 0x0054E449 / 0x0054E4EC):
        // E1(0x30 | slotId) + E2(posX) + E2(posY) + E1(saverSlot, 0xFF=-1 自救) + E1(isItemRescue)
        // 道具自救 (isItemRescue != 0) 会紧跟着再发一条 action=0x00 消耗包，由 onHumanSelfNeedle 统一清状态、
        // 赋予 990ms 脱困无敌并广播 S→C op 146 state=12，因此此处仅在非道具救援（队友碰触救起）时清受困态。
        0x30 -> if (readableBytes() >= 2) {
            val saverRaw = Decode1
            val saverSlot = if (saverRaw == 0xFF) -1 else saverRaw
            val isItemRescue = Decode1 != 0
            if (debugMode) {
                Logger.debug("[op112] slot=$slotId action=0x30 脱困上报 saver=$saverSlot isItemRescue=$isItemRescue")
            }
            if (!isItemRescue) {
                Room.current?.battle?.onHumanRescuedReport(slotId, saverSlot = saverSlot)
            }
        }

        // 情侣针（action 45 / CA.exe 0x46271B）：E1(slot|0xB0) E2(targetX) E2(targetY) E1(targetSlot) E2(itemSeq)
        0xB0 -> if (readableBytes() >= 3) {
            val targetSlot = Decode1
            val itemSeq = Decode2
            val battle = Room.current?.battle
            if (battle != null) {
                battle.rescueBotSlot(targetSlot, saverSlot = slotId, x = posX, y = posY, grantInvuln = true)
            }
            if (debugMode) Logger.debug("[op112] slot=$slotId action=0xB0 couple-needle target=$targetSlot itemSeq=$itemSeq")
        }
    }
    // 消费所有剩余字节，防止未预期的扩展导致越界
    if (readableBytes() > 0) {
        skipBytes(readableBytes())
    }
}
