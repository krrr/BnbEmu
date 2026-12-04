package bnbemu.server.bot

/**
 * 第一阶段协议冒烟用极简脚本大脑：
 * - 房间阶段：自动准备；
 * - 对局阶段：按固定节拍在原地小范围来回踱步，并每隔一段间隔放一颗水泡。
 *
 * 仅依赖 [BattleObservationView] / [BotBattleIntent]，完全不接触协议与网络层，
 * 走零堆分配路径，可直接用于在线对战、高速无头压测与进化基线对照。
 */
class DummyBotBrain(
    private val stepPeriodMs: Long = 1_200L,
    private val bombIntervalMs: Long = 4_500L,
) : BotBrain {
    override val id: String = BotBrainRegistry.DEFAULT_BRAIN_ID

    private var lastBombAtMs: Long = -1L
    private var activeDir: BotMoveDirection = BotMoveDirection.NONE
    private var targetRow: Int = -1
    private var targetCol: Int = -1
    private var lastPosX: Int = Int.MIN_VALUE
    private var lastPosY: Int = Int.MIN_VALUE
    private var stalledTicks: Int = 0

    override fun reset() {
        lastBombAtMs = -1L
        activeDir = BotMoveDirection.NONE
        targetRow = -1
        targetCol = -1
        lastPosX = Int.MIN_VALUE
        lastPosY = Int.MIN_VALUE
        stalledTicks = 0
    }

    override fun decideRoom(obs: BotRoomObservation): BotRoomIntent =
        if (!obs.selfReady) BotRoomIntent(ready = true) else BotRoomIntent()

    override fun decideBattle(obs: BattleObservationView): BotBattleIntent {
        if (!obs.selfHasSeat || !obs.selfIsAlive || obs.selfIsTrapped) {
            clearMoveTarget()
            return IDLE_INTENT
        }

        val selfPosX = obs.selfPosX
        val selfPosY = obs.selfPosY
        val selfRow = obs.selfGridRow
        val selfCol = obs.selfGridCol

        if (activeDir != BotMoveDirection.NONE && targetRow >= 0 && targetCol >= 0) {
            val targetX = targetCol * CELL_PX
            val targetY = targetRow * CELL_PX + CELL_OFFSET_Y
            val reachedTarget = when (activeDir) {
                BotMoveDirection.RIGHT -> selfPosX >= targetX
                BotMoveDirection.LEFT -> selfPosX <= targetX
                BotMoveDirection.DOWN -> selfPosY >= targetY
                BotMoveDirection.UP -> selfPosY <= targetY
                BotMoveDirection.NONE -> true
            }
            val notYetInTargetCell = selfRow != targetRow || selfCol != targetCol
            val targetBlockedBeforeEntry = notYetInTargetCell && !obs.isWalkableCell(targetRow, targetCol)
            if (selfPosX == lastPosX && selfPosY == lastPosY) {
                stalledTicks++
            } else {
                stalledTicks = 0
            }
            if (reachedTarget || targetBlockedBeforeEntry || stalledTicks >= MAX_STALLED_TICKS) {
                clearMoveTarget()
            }
        }

        if (activeDir == BotMoveDirection.NONE) {
            val cycle = ((obs.elapsedMs / stepPeriodMs.coerceAtLeast(100L)) % 4L).toInt()
            // 优先走当前节拍方向，若前方有墙/方块/水泡则顺延选一个可通行邻格并锁定走完一整格
            var chosen = BotMoveDirection.NONE
            for (offset in 0 until 4) {
                val d = ORDERED_DIRS[(cycle + offset) and 3]
                if (obs.isWalkableCell(selfRow + d.dy, selfCol + d.dx)) {
                    chosen = d
                    break
                }
            }
            if (chosen != BotMoveDirection.NONE) {
                activeDir = chosen
                targetRow = selfRow + chosen.dy
                targetCol = selfCol + chosen.dx
                stalledTicks = 0
            }
        }

        lastPosX = selfPosX
        lastPosY = selfPosY
        val dir = activeDir

        val canPlaceHere = !obs.isCellBlocked(selfRow, selfCol) && !obs.hasBombAt(selfRow, selfCol)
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

        return cachedIntent(dir, shouldBomb)
    }

    private fun clearMoveTarget() {
        activeDir = BotMoveDirection.NONE
        targetRow = -1
        targetCol = -1
        stalledTicks = 0
    }

    private companion object {
        const val CELL_PX = 40
        const val CELL_OFFSET_Y = CELL_PX - 1
        const val MAX_STALLED_TICKS = 2
        val ORDERED_DIRS = arrayOf(
            BotMoveDirection.RIGHT,
            BotMoveDirection.DOWN,
            BotMoveDirection.LEFT,
            BotMoveDirection.UP,
        )
        val IDLE_INTENT = BotBattleIntent(BotMoveDirection.NONE, false)
        val INTENTS_NO_BOMB = Array(5) { BotBattleIntent(BotMoveDirection.entries[it], false) }
        val INTENTS_WITH_BOMB = Array(5) { BotBattleIntent(BotMoveDirection.entries[it], true) }

        fun cachedIntent(dir: BotMoveDirection, placeBomb: Boolean): BotBattleIntent =
            if (placeBomb) INTENTS_WITH_BOMB[dir.ordinal] else INTENTS_NO_BOMB[dir.ordinal]
    }
}
