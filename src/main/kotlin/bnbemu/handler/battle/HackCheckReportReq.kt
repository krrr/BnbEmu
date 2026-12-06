package bnbemu.handler.battle

import bnbemu.netty.Decode2
import bnbemu.netty.PKTHandler
import io.netty.buffer.ByteBufUtil
import org.tinylog.kotlin.Logger

/**
 * C→S op 157 (0x9D): 客户端本地反作弊自检上报 (CA.exe `VCPeerPlayerHackCheck`)
 *
 * 逆向依据 (`reference/CA.exe.c`):
 * - 全客户端只有两个 op 157 发包点, 都在 `VCPeerPlayerHackCheck` 类里 (vftable 见 0x535C44 / 0x53686A):
 *   - `sub_5341BA` (0x005341BA, 发包在 0x005341…) type = 0: 火焰中长时间未死
 *     逐 tick 遍历 8 个槽位 → `CGameContext_CheckBomberInFlame(ctx, bomber, &v10, 1.0)` 命中则累加,
 *     连续 >= 12 tick 记 `timer = timeGetTime()`, 之后 `Time - timer > 0x2710` (10s) 仍未死 →
 *     发 op157(E2(0), E2(本机 playerMan+376 变量), E2(slot)), 然后清零计时。
 *   - `sub_5368D6` (0x005368D6, 发包在 0x005368…) type = 1: 站在不可行走格 (穿墙/瞬移)
 *     用 `sub_56086B / sub_56099E / sub_561316` 三查当前格 (路面/阻挡/物件), 命中就把 (x,y) 记进轨迹表,
 *     同样 10s 阈值到了再发: E2(1) + E2(本机变量) + E2(slot) + E2(count) + count * (E2(x) + E2(y))。
 * - 三个基本字段都是 `Packet_Write_v72` = E2 (2B), 已用 op126 (3×E1 + 1×E2 = 5B) 交叉验证宽度。
 *
 * 实测样例: body `A5 69 A5 69 A5 68` → E2 解出 (0, 0, 1) = type0 + reporter0 + slot1。
 *
 * 这是纯通知: 真实服务器不回应, 客户端也不等待。服务端只需记账/观察, 不回包。
 * 出现本包通常说明「火焰/死亡状态」或「地图阻挡」在客户端与服务端之间不同步, 而不是真有人作弊。
 */
private const val HACK_TYPE_FLAME_INVINCIBLE = 0
private const val HACK_TYPE_BLOCKED_MOVE = 1

val HackCheckReportReq = PKTHandler { _ ->
    if (readableBytes() < 6) {
        Logger.debug("[op157] 反作弊上报字段不足 (剩余 ${readableBytes()}B), 直接丢弃")
        skipBytes(readableBytes())
        return@PKTHandler
    }

    val type = Decode2
    // 取 CA.exe `sub_687CA5(playerMan, 0)` → playerMan+376 的变量值 (本机方, 实战观测为 0), 仅供诊断。
    val reporterId = Decode2
    val slot = Decode2

    when (type) {
        HACK_TYPE_FLAME_INVINCIBLE ->
            Logger.debug("[op157] 反作弊上报: 槽位 $slot 在火焰中超过 10s 仍未死亡 (type=0 疑似无敌) reporter=$reporterId")

        HACK_TYPE_BLOCKED_MOVE -> {
            val count = if (readableBytes() >= 2) Decode2 else 0
            val points = ArrayList<String>(minOf(count, 64))
            for (i in 0 until count.coerceIn(0, 64)) {
                if (readableBytes() < 4) break
                val x = Decode2
                val y = Decode2
                points += "($x,$y)"
            }
            Logger.debug(
                "[op157] 反作弊上报: 槽位 $slot 疑似穿墙/瞬移 (type=1) reporter=$reporterId " +
                    "轨迹点=${points.size} ${points.joinToString(" ")}"
            )
        }

        else -> {
            // 未知变体: 打出剩余原始字节便于后续逆向, 不抛异常 (避免畸形包断线)。
            val hex = if (readableBytes() > 0)
                ByteBufUtil.hexDump(this, readerIndex(), readableBytes()).chunked(2).joinToString(" ")
            else ""
            Logger.debug("[op157] 反作弊上报: 未知 type=$type reporter=$reporterId slot=$slot 剩余=${readableBytes()}B $hex")
        }
    }

    // 防御式消费: 未来客户端追加字段时不影响下一包解析。
    if (readableBytes() > 0) {
        skipBytes(readableBytes())
    }
}
