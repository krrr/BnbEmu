package bnbemu.netty

import bnbemu.codec.CRC8
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.Room
import bnbemu.utils.ServerConfig
import bnbemu.utils.debugMode
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.socket.DatagramPacket
import org.tinylog.kotlin.Logger
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局内 UDP Peer 协议编解码器（对应 CA.exe `CUDPPeerMan::Recv` `sub_6E3D27` 与
 * `CGameStage::OnUDPPacket` `sub_54C3E8` / `CSendPacketUDP` degree=0）。
 *
 * 帧分层：
 * 1. 外层 MTUDP：`[u8 totalLen][payload][u8 crc8]`（`totalLen = payload.size + 1`，全帧 CRC8 余数为 0）；
 * 2. Peer 头 2B：`[0x00, slot]` 为保活探测，`[0x01, senderSlot]` 后跟内层局内数据包；
 * 3. 内层明文包（degree=0）：
 *    - `u16 BE type == 0`（8B）：`[u16 0][u8 check][u32 LE packed][u8 seq]`
 *    - `u16 BE type == 3`（26B）：`[u16 3][u8 check][u32 LE packed][16B vel][u8 s1][u8 s2][u8 seq]`
 *    其中：
 *    - `check  = (sessionKey & 0xFF) ^ (userId & 0xFF)`
 *    - `packed = (slot & 0xF) | ((posX & 0x3FF) << 4) | ((posY & 0x3FF) << 14) | ((action & 0xFF) << 24)`
 */
object BattleUdpCodec {
    const val PEER_TYPE_PROBE = 0
    const val PEER_TYPE_DATA = 1

    const val INNER_TYPE_MOVE = 0
    const val INNER_TYPE_MOVE_VEL = 3

    const val MOVE_PACKET_LEN = 8
    const val MOVE_VEL_PACKET_LEN = 26

    sealed interface DecodedPeerFrame {
        data class Probe(val slotId: Int) : DecodedPeerFrame
        data class Move(
            val senderSlot: Int,
            val innerType: Int,
            val check: Int,
            val slotId: Int,
            val posX: Int,
            val posY: Int,
            val action: Int,
            val seq: Int,
        ) : DecodedPeerFrame
        data class OtherData(val senderSlot: Int, val innerType: Int) : DecodedPeerFrame
    }

    fun computeCheckByte(sessionKey: Int, userId: Int): Int =
        (sessionKey xor userId) and 0xFF

    fun packPositionWord(slotId: Int, posX: Int, posY: Int, action: Int): Int =
        (slotId and 0xF) or
            ((posX and 0x3FF) shl 4) or
            ((posY and 0x3FF) shl 14) or
            ((action and 0xFF) shl 24)

    fun wrapMtudpFrame(payload: ByteArray): ByteArray {
        require(payload.size in 1..254) { "MTUDP payload size out of range: ${payload.size}" }
        val totalLen = payload.size + 1
        val out = ByteArray(payload.size + 2)
        out[0] = totalLen.toByte()
        payload.copyInto(out, destinationOffset = 1)
        val buf = Unpooled.wrappedBuffer(out, 0, payload.size + 1)
        val crc = CRC8.UpdateCRC(dwCrcKey = 0, buf, Size = payload.size + 1)
        out[payload.size + 1] = crc.toByte()
        return out
    }

    fun encodeProbeFrame(slotId: Int): ByteArray =
        wrapMtudpFrame(byteArrayOf(PEER_TYPE_PROBE.toByte(), (slotId and 0xFF).toByte()))

    fun encodeMoveFrame(
        slotId: Int,
        userId: Int,
        posX: Int,
        posY: Int,
        action: Int,
        seq: Int,
        sessionKey: Int = 0,
    ): ByteArray {
        val packed = packPositionWord(slotId, posX, posY, action)
        val payload = ByteArray(2 + MOVE_PACKET_LEN)
        payload[0] = PEER_TYPE_DATA.toByte()
        payload[1] = (slotId and 0xFF).toByte()
        // u16 BE innerType = 0
        payload[2] = 0
        payload[3] = 0
        // u8 check
        payload[4] = computeCheckByte(sessionKey, userId).toByte()
        // u32 LE packed (sub_78D140 memcpy / sub_78F1C0 read)
        payload[5] = (packed and 0xFF).toByte()
        payload[6] = ((packed ushr 8) and 0xFF).toByte()
        payload[7] = ((packed ushr 16) and 0xFF).toByte()
        payload[8] = ((packed ushr 24) and 0xFF).toByte()
        // u8 seq
        payload[9] = (seq and 0xFF).toByte()
        return wrapMtudpFrame(payload)
    }

    /** 解析一个 UDP datagram 中包含的所有合法 MTUDP 帧（遵循客户端 CRC 失败即丢弃余部的约定）。 */
    fun decodeDatagram(raw: ByteArray): List<DecodedPeerFrame> {
        val results = mutableListOf<DecodedPeerFrame>()
        var offset = 0
        while (offset < raw.size) {
            if (raw.size - offset < 2) break
            val totalLen = raw[offset].toInt() and 0xFF
            val frameLen = totalLen + 1
            if (totalLen < 2 || offset + frameLen > raw.size) break

            val frameBuf = Unpooled.wrappedBuffer(raw, offset, frameLen)
            if (CRC8.UpdateCRC(dwCrcKey = 0, frameBuf, Size = frameLen) != 0) break

            val payloadLen = totalLen - 1
            decodePeerPayload(raw, offset + 1, payloadLen)?.let { results += it }
            offset += frameLen
        }
        return results
    }

    private fun decodePeerPayload(raw: ByteArray, start: Int, len: Int): DecodedPeerFrame? {
        if (len < 2) return null
        val peerType = raw[start].toInt() and 0xFF
        val peerSlot = raw[start + 1].toInt() and 0xFF
        return when (peerType) {
            PEER_TYPE_PROBE -> DecodedPeerFrame.Probe(slotId = peerSlot)
            PEER_TYPE_DATA -> {
                val innerStart = start + 2
                val innerLen = len - 2
                if (innerLen < 2) return null
                val innerType = ((raw[innerStart].toInt() and 0xFF) shl 8) or (raw[innerStart + 1].toInt() and 0xFF)
                when {
                    innerType == INNER_TYPE_MOVE && innerLen == MOVE_PACKET_LEN -> {
                        val check = raw[innerStart + 2].toInt() and 0xFF
                        val packed = readIntLE(raw, innerStart + 3)
                        val seq = raw[innerStart + 7].toInt() and 0xFF
                        DecodedPeerFrame.Move(
                            senderSlot = peerSlot,
                            innerType = innerType,
                            check = check,
                            slotId = packed and 0xF,
                            posX = (packed ushr 4) and 0x3FF,
                            posY = (packed ushr 14) and 0x3FF,
                            action = (packed ushr 24) and 0xFF,
                            seq = seq,
                        )
                    }
                    innerType == INNER_TYPE_MOVE_VEL && innerLen == MOVE_VEL_PACKET_LEN -> {
                        val check = raw[innerStart + 2].toInt() and 0xFF
                        val packed = readIntLE(raw, innerStart + 3)
                        val seq = raw[innerStart + 25].toInt() and 0xFF
                        DecodedPeerFrame.Move(
                            senderSlot = peerSlot,
                            innerType = innerType,
                            check = check,
                            slotId = packed and 0xF,
                            posX = (packed ushr 4) and 0x3FF,
                            posY = (packed ushr 14) and 0x3FF,
                            action = (packed ushr 24) and 0xFF,
                            seq = seq,
                        )
                    }
                    else -> DecodedPeerFrame.OtherData(senderSlot = peerSlot, innerType = innerType)
                }
            }
            else -> null
        }
    }

    private fun readIntLE(raw: ByteArray, offset: Int): Int =
        (raw[offset].toInt() and 0xFF) or
            ((raw[offset + 1].toInt() and 0xFF) shl 8) or
            ((raw[offset + 2].toInt() and 0xFF) shl 16) or
            ((raw[offset + 3].toInt() and 0xFF) shl 24)
}

/**
 * 单机版局内 UDP 通道桥接器：
 * - 为每个槽位 `0..7` 绑定独立本地 UDP 端口（`3840 + slotId`），避免多 Bot 共用同一 `IP:port` 时
 *   触发客户端 `CUDPPeerMan::AddPeer` (`sub_6E403E`) 同址合并逻辑导致后续 Bot 槽被静默丢包；
 * - 既可从端口 `3839` 的登录/开局 UDP 注册包提前学习真人客户端 UDP 端口，也可从 `3840..3847`
 *   收到真人 Probe / Move 包时自动刷新并实时回写位置到 [bnbemu.server.BattleSession]；
 * - 为服务端 Bot 提供从对应槽位源端口发送 Probe 保活与 Move 位置包给真人客户端的统一出口。
 */
@ChannelHandler.Sharable
object BattleUdpBridge : SimpleChannelInboundHandler<DatagramPacket>() {
    const val DEFAULT_BATTLE_UDP_PORT = 3840

    val basePort: Int
        get() = ServerConfig.current.network.battleUdpBasePort

    /** 所有局内 Bot 槽位监听的本地 UDP 端口（默认 3840..3847，可由 Config.yaml network.battleUdpBasePort 配置）。 */
    val BATTLE_UDP_PORTS: List<Int>
        get() = (0 until MAX_SESSION_SLOTS).map { basePort + it }

    fun portForSlot(slotId: Int): Int = basePort + (slotId and 7)

    /** 局内 Bot UDP 宿主机 IPv4 四元组（默认 127.0.0.1，可由 Config.yaml network.battleUdpHost 配置）。 */
    fun configuredHostOctets(): IntArray {
        val raw = ServerConfig.current.network.battleUdpHost.trim()
        val parts = raw.split('.')
        if (parts.size == 4) {
            val octets = parts.mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..255 } }
            if (octets.size == 4) return octets.toIntArray()
        }
        return intArrayOf(127, 0, 0, 1)
    }

    private val channelsByPort = ConcurrentHashMap<Int, Channel>()

    @Volatile
    private var defaultChannel: Channel? = null

    @Volatile
    var humanEndpoint: InetSocketAddress? = null
        private set

    private val loggedFirstRecv = AtomicBoolean(false)
    private val loggedFirstSend = AtomicBoolean(false)

    override fun channelActive(ctx: ChannelHandlerContext) {
        val ch = ctx.channel()
        defaultChannel = ch
        val localPort = (ch.localAddress() as? InetSocketAddress)?.port
        if (localPort != null) {
            channelsByPort[localPort] = ch
        }
        super.channelActive(ctx)
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        val ch = ctx.channel()
        val localPort = (ch.localAddress() as? InetSocketAddress)?.port
        if (localPort != null) {
            channelsByPort.remove(localPort, ch)
        }
        if (defaultChannel === ch) defaultChannel = channelsByPort.values.firstOrNull()
        super.channelInactive(ctx)
    }

    fun resetSessionEndpoints() {
        humanEndpoint = null
        resetBattleLogFlags()
    }

    fun resetBattleLogFlags() {
        loggedFirstRecv.set(false)
        loggedFirstSend.set(false)
    }

    /** 记录或更新真人客户端的局内 UDP 地址（可由 3839 握手包或 3840+ 局内包触发）。 */
    fun learnHumanEndpoint(sender: InetSocketAddress, source: String) {
        val prev = humanEndpoint
        humanEndpoint = sender
        if (prev != sender) {
            Logger.info("[BattleUDP] 学习真人 UDP 端点: $sender (source=$source)")
        }
    }

    private fun channelForSlot(slotId: Int): Channel? =
        channelsByPort[portForSlot(slotId)]?.takeIf { it.isActive }
            ?: defaultChannel?.takeIf { it.isActive }

    override fun channelRead0(ctx: ChannelHandlerContext, packet: DatagramPacket) {
        val ch = ctx.channel()
        val localPort = (ch.localAddress() as? InetSocketAddress)?.port
        if (localPort != null) {
            channelsByPort[localPort] = ch
        }
        defaultChannel = ch

        val sender = packet.sender()
        val buf: ByteBuf = packet.content()
        val len = buf.readableBytes()
        if (len < 2) return
        val raw = ByteArray(len)
        buf.readBytes(raw)

        val frames = BattleUdpCodec.decodeDatagram(raw)
        if (frames.isEmpty()) {
            if (debugMode) {
                Logger.debug("[BattleUDP] 丢弃非法 MTUDP 帧 from=$sender port=$localPort len=$len")
            }
            return
        }

        learnHumanEndpoint(sender, "udp${localPort ?: DEFAULT_BATTLE_UDP_PORT}")
        if (loggedFirstRecv.compareAndSet(false, true)) {
            Logger.info("[BattleUDP] 收到首帧真人局内 UDP: from=$sender localPort=$localPort frames=${frames.size} first=${frames.first()}")
        }
        val room = Room.current ?: return
        room.post {
            val battle = room.battle ?: return@post
            for (frame in frames) {
                when (frame) {
                    is BattleUdpCodec.DecodedPeerFrame.Probe -> {
                        // 客户端发起 Peer 探测，立刻替所有服务端 Bot 回保活探测，建立对端连通态
                        battle.onHumanUdpProbe(sender)
                    }
                    is BattleUdpCodec.DecodedPeerFrame.Move -> {
                        battle.onHumanUdpMove(
                            slotId = frame.slotId,
                            posX = frame.posX,
                            posY = frame.posY,
                            action = frame.action,
                        )
                    }
                    is BattleUdpCodec.DecodedPeerFrame.OtherData -> {
                        if (debugMode) {
                            Logger.debug("[BattleUDP] 忽略非移动局内包 slot=${frame.senderSlot} innerType=${frame.innerType}")
                        }
                    }
                }
            }
        }
    }

    fun sendProbe(slotId: Int, target: InetSocketAddress? = humanEndpoint): Boolean {
        val ch = channelForSlot(slotId) ?: return false
        val addr = target ?: return false
        val bytes = BattleUdpCodec.encodeProbeFrame(slotId)
        ch.writeAndFlush(DatagramPacket(Unpooled.wrappedBuffer(bytes), addr))
        return true
    }

    fun sendBotMove(
        slotId: Int,
        userId: Int,
        posX: Int,
        posY: Int,
        action: Int,
        seq: Int,
        sessionKey: Int = 0,
        target: InetSocketAddress? = humanEndpoint,
    ): Boolean {
        val ch = channelForSlot(slotId) ?: return false
        val addr = target ?: return false
        val bytes = BattleUdpCodec.encodeMoveFrame(
            slotId = slotId,
            userId = userId,
            posX = posX,
            posY = posY,
            action = action,
            seq = seq,
            sessionKey = sessionKey,
        )
        if (loggedFirstSend.compareAndSet(false, true)) {
            val fromPort = (ch.localAddress() as? InetSocketAddress)?.port
            Logger.info("[BattleUDP] 发出首帧 Bot Move: slot=$slotId fromPort=$fromPort -> $addr pos=($posX,$posY) action=$action seq=$seq")
        }
        ch.writeAndFlush(DatagramPacket(Unpooled.wrappedBuffer(bytes), addr))
        return true
    }
}
