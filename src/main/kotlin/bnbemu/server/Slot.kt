package bnbemu.server

import bnbemu.server.bot.BotBrainRegistry
import bnbemu.codec.ssdEncode
import bnbemu.domain.PlayerProfile
import bnbemu.netty.ClientSocket
import bnbemu.netty.SendPacketBase

const val FLAG_CLOSED = 0x1
const val FLAG_CHIEF = 0x2
const val FLAG_READY = 0x4

/** 观察者/隐身位：`((meta[0] >> 2) & 7) == 7`，对应位掩码 0x1C (CA.exe sub_51FB37/sub_524A22) */
const val FLAG_OBSERVER = 0x1C

const val SLOT_BOMBER_MASK = 0x3F
const val SLOT_COLOR_MASK = 0x1F

const val DEFAULT_AI_LEVEL = 2

/**
 * 房间槽位的唯一占用者模型（代数数据类型，编译期杜绝“既是真人又是 AI”等非法组合态）。
 */
sealed interface SlotOccupant {
    /** 空槽（开放还是封闭由 [Slot.state] 的 [FLAG_CLOSED] 决定） */
    data object Empty : SlotOccupant

    /** 远端真人玩家：绑定持久化账号 ID 与可选 TCP 连接 */
    data class Human(
        val userId: Int,
        val client: ClientSocket? = null,
    ) : SlotOccupant

    /** 服务端 PvP 机器人：协议上等价于普通玩家（op 100 / op 150 Human 槽），由服务端驱动，不落盘 */
    data class ServerBot(
        val profile: PlayerProfile,
        val brainId: String = BotBrainRegistry.DEFAULT_BRAIN_ID,
    ) : SlotOccupant

    /** 客户端本地 AI（练习房 / 激战模式，由客户端 CAIPlayer 驱动，走 op 103） */
    data class ClientAi(
        val level: Int = DEFAULT_AI_LEVEL,
    ) : SlotOccupant
}

class Slot(
    @Volatile
    var occupant: SlotOccupant = SlotOccupant.Empty,
    val meta: ByteArray = ByteArray(3), // [0]:状态, [1]:角色, [2]:颜色
) {
    /** 练习/激战模式关闭客户端 AI 槽位后再重开时沿用的难度档记忆值（不影响 [occupant] 状态真相）。 */
    var rememberedAiLevel: Int = DEFAULT_AI_LEVEL
        private set

    /** 槽位是否有任何参战者入座（真人 / 服务端 Bot / 客户端本地 AI）。 */
    val isOccupied: Boolean
        get() = occupant !is SlotOccupant.Empty

    /**
     * 协议层是否按“普通玩家”呈现给客户端（发 `op 100 SetPlayer` / `op 150 slotType=1`，不发 `op 103`）。
     * 包括远端真人和服务端 PvP Bot。
     */
    val isProtocolHuman: Boolean
        get() = occupant is SlotOccupant.Human || occupant is SlotOccupant.ServerBot

    val humanOccupant: SlotOccupant.Human?
        get() = occupant as? SlotOccupant.Human

    val botOccupant: SlotOccupant.ServerBot?
        get() = occupant as? SlotOccupant.ServerBot

    val clientAiOccupant: SlotOccupant.ClientAi?
        get() = occupant as? SlotOccupant.ClientAi

    val humanClient: ClientSocket?
        get() = humanOccupant?.client

    val humanUserId: Int?
        get() = humanOccupant?.userId

    fun assignHuman(userId: Int, socket: ClientSocket? = null) {
        occupant = SlotOccupant.Human(userId = userId, client = socket)
    }

    fun assignServerBot(
        profile: PlayerProfile,
        brainId: String = BotBrainRegistry.DEFAULT_BRAIN_ID,
    ) {
        occupant = SlotOccupant.ServerBot(profile = profile, brainId = brainId)
    }

    fun assignClientAi(level: Int = rememberedAiLevel) {
        val clamped = level.coerceIn(0, 4)
        rememberedAiLevel = clamped
        occupant = SlotOccupant.ClientAi(level = clamped)
    }

    fun clear() {
        occupant = SlotOccupant.Empty
    }
}

var Slot.state: Number
    get() = meta[0]
    set(value) { meta[0] = value.toByte() }

var Slot.bomber: Number
    get() = meta[1]
    set(value) { meta[1] = value.toByte() }

var Slot.color: Number
    get() = meta[2]
    set(value) { meta[2] = value.toByte() }

fun Slot.Encode(sendPacket: SendPacketBase) {
    sendPacket.EncodeBuffer(meta)
}

/**
 * 按客户端 `sub_78E290 → sub_75DAF0` 规则编码 3 字节房间槽位元数据：
 * - `state`  -> `meta[0]`：bit0=`FLAG_CLOSED(0x01)` 封闭，bit1=`FLAG_CHIEF(0x02)` 房主，
 *   bit2..4=`(state >> 2) & 7`（`0`=等待、`1`=`FLAG_READY(0x04)` 已准备/对局中、`7`=`FLAG_OBSERVER(0x1C)` 观察者）
 * - `bomber` -> `meta[1]`：低 6 位（`& 0x3F`）角色 ID 0..63（13=随机）
 * - `color`  -> `meta[2]`：低 5 位（`& 0x1F`）颜色/队伍 ID 0..31
 */
fun SendPacketBase.EncodeSlotMeta(
    state: Int = 0,
    bomber: Int = 0,
    color: Int = 0,
) {
    EncodeBuffer(
        ssdEncode(
            byteArrayOf(
                (state and 0xFF).toByte(),
                (bomber and SLOT_BOMBER_MASK).toByte(),
                (color and SLOT_COLOR_MASK).toByte(),
            )
        )
    )
}

fun SendPacketBase.EncodeSlotMeta(slot: Slot) {
    EncodeSlotMeta(
        state = slot.state.toInt(),
        bomber = slot.bomber.toInt(),
        color = slot.color.toInt(),
    )
}
