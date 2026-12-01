package bnbemu.server.bot

/**
 * 第一阶段协议冒烟用极简脚本大脑：
 * - 房间阶段：自动准备；
 * - 对局阶段：按固定节拍在原地小范围来回踱步，并每隔一段间隔放一颗水泡。
 *
 * 仅依赖 [BotBattleObservation] / [BotBattleIntent]，完全不接触协议与网络层，
 * 验证“躯壳与大脑解耦”的模块化替换契约。
 */
class DummyBotBrain(
    private val stepPeriodMs: Long = 1_200L,
    private val bombIntervalMs: Long = 4_500L,
) : BotBrain {
    override val id: String = BotBrainRegistry.DEFAULT_BRAIN_ID

    private var lastBombAtMs: Long = -1L

    override fun reset() {
        lastBombAtMs = -1L
    }

    override fun decideRoom(obs: BotRoomObservation): BotRoomIntent =
        if (!obs.selfReady) BotRoomIntent(ready = true) else BotRoomIntent()

    override fun decideBattle(obs: BotBattleObservation): BotBattleIntent {
        val self = obs.self ?: return BotBattleIntent()
        if (!self.isAlive || self.isTrapped) return BotBattleIntent()

        val cycle = ((obs.elapsedMs / stepPeriodMs.coerceAtLeast(100L)) % 4L).toInt()
        val orderedDirs = listOf(
            BotMoveDirection.RIGHT,
            BotMoveDirection.DOWN,
            BotMoveDirection.LEFT,
            BotMoveDirection.UP,
        )
        // 优先走当前节拍方向，若前方有墙/方块/水泡则顺延选一个可通行邻格
        val dir = (0 until 4)
            .map { orderedDirs[(cycle + it) % 4] }
            .firstOrNull { d -> obs.isWalkableCell(self.gridRow + d.dy, self.gridCol + d.dx) }
            ?: BotMoveDirection.NONE

        val canPlaceHere = !obs.isCellBlocked(self.gridRow, self.gridCol) &&
            !obs.hasBombAt(self.gridRow, self.gridCol)
        val shouldBomb = if (bombIntervalMs > 0L && canPlaceHere) {
            if (lastBombAtMs < 0L) {
                if (obs.elapsedMs >= 1_500L) {
                    lastBombAtMs = obs.nowMs
                    true
                } else {
                    false
                }
            } else if (obs.nowMs - lastBombAtMs >= bombIntervalMs) {
                lastBombAtMs = obs.nowMs
                true
            } else {
                false
            }
        } else {
            false
        }

        return BotBattleIntent(move = dir, placeBomb = shouldBomb)
    }
}
