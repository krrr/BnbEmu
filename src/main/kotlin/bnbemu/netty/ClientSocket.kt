package bnbemu.netty

import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufUtil
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.SimpleChannelInboundHandler
import bnbemu.utils.debugMode
import bnbemu.packet.ClientStage
import bnbemu.server.Channel as GameChannel
import bnbemu.server.Room
import org.tinylog.kotlin.Logger
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

const val MAX_DUMP_LEN = 99

fun ByteBuf.hexDumpTruncated(maxLen: Int = MAX_DUMP_LEN): String {
    val remaining = readableBytes()
    if (remaining <= 0) return ""
    val dumpLen = minOf(remaining, maxLen)
    val hex = ByteBufUtil.hexDump(this, readerIndex(), dumpLen)
        .uppercase()
        .chunked(2)
        .joinToString(" ")
    return if (remaining > maxLen) "$hex ..." else hex
}

val handlerArray = arrayOfNulls<PKTHandler>(1000)
class ClientSocket : SimpleChannelInboundHandler<ByteBuf>() {
    lateinit var ctx: ChannelHandlerContext
    lateinit var ch: Channel

    /** 当前连线绑定的玩家 ID（仅会话引用，档案本体由 PlayerService / PlayerRepository 统一管理）。 */
    @Volatile
    var playerId: Int? = null

    /**
     * 客户端当前所处的舞台 id (CMainSystem::SetStage 的参数, 见 packet/ChangeStage.kt)。
     * 服务端主动下发 ChangeStage 或客户端上报舞台状态时同步维护。
     */
    var stage: Int = ClientStage.Lobby.value

    /**
     * 进入商城前的舞台。「点返回」时按它决定回大厅(11)还是回房间(12),
     * 由 handler/shop/EnterShopReq.kt 在收到 C→S op 315 时记录。
     */
    var shopReturnStage: Int = ClientStage.Lobby.value

    val isConnected: Boolean
        get() = ::ctx.isInitialized && ::ch.isInitialized && ch.isActive

    override fun handlerAdded(ctx: ChannelHandlerContext) {
        this.ctx = ctx
        this.ch = ctx.channel()
        activeSockets += this
    }

    override fun handlerRemoved(ctx: ChannelHandlerContext) {
        activeSockets -= this
        super.handlerRemoved(ctx)
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        activeSockets -= this
        Room.leaveIfMember(this)
        GameChannel.current.square.leave(this)
        GameChannel.current.leaveUser(this)
        super.channelInactive(ctx)
    }

    override fun channelRead0(ctx: ChannelHandlerContext, buf: ByteBuf) {
        val opcode = buf.Decode2

        val handler = handlerArray.getOrNull(opcode)
        val opName = OpcodeManager.getRecvOpName(opcode)
        if (debugMode || opName == null || handler == null) {
            logPacket(opcode, opName, handler, buf)
        }

        if (handler == null) {
            return
        }

        try {
            handler.run {
                buf.handle(this@ClientSocket)
            }
        } catch (e: Throwable) {
            // 必須保留原始例外 (cause): 只轉發 e.message 會丟掉型別與堆疊 ——
            // 例如 NoSuchMethodError (JDK 9+ 訊息形如 '傳回型別 包.類別.函式()') 只看訊息
            // 完全定位不到出錯的呼叫點; 帶上 cause 後 exceptionCaught 的 printStackTrace
            // 會印出完整 Caused by 鏈
            throw IllegalStateException(
                "業務邏輯錯誤 [$opName] | ${e::class.simpleName}: ${e.message}",
                e
            )
        }
    }

    private fun logPacket(opcode: Int, opName: String?, handler: PKTHandler?, pkt: ByteBuf) {
        val status = if (handler != null) "接收" else "找不到 Handler"

        Logger.debug("[${opName ?: "UNKNOWN"}] $opcode | $status | ${ch.remoteAddress()}")

        val hexDump = pkt.hexDumpTruncated()
        if (hexDump.isNotEmpty()) {
            Logger.debug(hexDump)
        }
    }

    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        if (debugMode) {
            if (cause is IOException) {
                Logger.warn("[ClientSocket] 連線異常 (${ch.remoteAddress()}): ${cause.message}")
            } else {
                Logger.error(cause) { cause.message ?: "未預期連線異常" }
            }
        }
        ctx.close()
    }

    fun send(vararg packets: PKT) {
        packets.forEach(ctx::write)
        ctx.flush()
    }

    infix fun send(packet: PKT) {
        ctx.writeAndFlush(packet)
    }

    fun close() {
        ctx.close()
    }

    companion object {
        private val activeSockets = ConcurrentHashMap.newKeySet<ClientSocket>()

        /** 当前处于大厅舞台且已绑定玩家档案的活跃连线（供大厅聊天广播）。 */
        fun lobbyClients(): List<ClientSocket> =
            activeSockets.filter {
                it.isConnected && it.playerId != null && it.stage == ClientStage.Lobby.value
            }
    }
}