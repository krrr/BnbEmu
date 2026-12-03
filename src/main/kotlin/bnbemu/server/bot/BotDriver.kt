package bnbemu.server.bot

import bnbemu.server.BattleActor
import bnbemu.server.BattleSession
import bnbemu.server.BattleSlotState
import bnbemu.server.SlotMatchState
import org.tinylog.kotlin.Logger
import kotlin.math.abs

/**
 * 服务端 PvP Bot 的局内运行时躯壳（Driver）：
 * - 负责将可替换的 [BotBrain] 决策意图转化为步进移动、UDP 位置同步、放泡、吃道具、受困/救援/死亡等协议行为；
 * - 所有地形、火焰、道具、陷阱与成长能力统一以 [BattleSession.world] 为权威数据源；
 * - 自身不包含任何 AI 策略逻辑，所有决策完全委托给注入的 [BotBrain]。
 */
class BotBattleRunner(
    private val battle: BattleSession,
    private val mapId: Int,
    private val spawnPixels: Map<Int, Pair<Int, Int>>,
    private val sendProbe: (slotId: Int) -> Unit,
    private val sendMove: (slotId: Int, userId: Int, posX: Int, posY: Int, action: Int, seq: Int) -> Unit,
    private val brainFactory: (String) -> BotBrain = BotBrainRegistry::create,
    private val introFallbackTimeoutMs: Long = DEFAULT_INTRO_FALLBACK_TIMEOUT_MS,
) {
    private data class BotRuntime(
        val slotId: Int,
        val userId: Int,
        val brain: BotBrain,
        var posX: Int,
        var posY: Int,
        var lastMoveDir: BotMoveDirection = BotMoveDirection.DOWN,
        var moveRemainderMilliPx: Long = 0L,
        var udpSeq: Int = 1,
        var lastProbeAtMs: Long = 0L,
        var lastBombAtMs: Long = 0L,
    )

    private val bots = linkedMapOf<Int, BotRuntime>()
    private var startedAtMs: Long = 0L
    private var activeStartedAtMs: Long = -1L

    @Volatile
    var isIntroUnlocked: Boolean = false
        private set

    val hasBots: Boolean get() = bots.isNotEmpty()

    fun init(nowMs: Long) {
        startedAtMs = nowMs
        activeStartedAtMs = -1L
        isIntroUnlocked = false
        bots.clear()
        val rows = battle.boardHeight
        val cols = battle.boardWidth

        // 先为所有有真实出生点的槽位写入开局坐标（真人玩家在收到首帧 UDP 前也能有准确出生坐标）
        battle.slotStates.forEach { state ->
            val spawn = spawnPixels[state.slotId] ?: return@forEach
            if (state.hasSeat && state.posX == 0 && state.posY == 0) {
                state.posX = spawn.first
                state.posY = spawn.second
                state.gridX = pixelToGridRow(spawn.second, rows)
                state.gridY = pixelToGridCol(spawn.first, cols)
            }
        }

        battle.slotStates.forEach { state ->
            val actor = state.actor as? BattleActor.ServerBot ?: return@forEach
            val (startX, startY) = spawnPixels[state.slotId] ?: defaultSpawnPixel(state.slotId)
            val brain = brainFactory(actor.brainId).also { it.reset() }
            state.posX = startX
            state.posY = startY
            state.gridX = pixelToGridRow(startY, rows)
            state.gridY = pixelToGridCol(startX, cols)
            bots[state.slotId] = BotRuntime(
                slotId = state.slotId,
                userId = actor.userId,
                brain = brain,
                posX = startX,
                posY = startY,
            )
        }
        if (bots.isNotEmpty()) {
            Logger.info(
                "[BotRunner] 已挂载 ${bots.size} 个服务端 Bot (board=${cols}x${rows}): " +
                    bots.values.map {
                        "slot=${it.slotId}(brain=${it.brain.id},pos=(${it.posX},${it.posY}),cell=(${pixelToGridRow(it.posY, rows)},${pixelToGridCol(it.posX, cols)}))"
                    }
            )
        }
    }

    /**
     * 解除开局出场动画 (CA.exe action=24) 锁定，允许服务端 Bot 开始决策、发 UDP Move 与放泡。
     * 幂等：多次触发（例如客户端同帧为多名角色连续上报 op 172）仅首次生效。
     */
    fun unlockIntro(reason: String): Boolean {
        if (isIntroUnlocked) return false
        isIntroUnlocked = true
        Logger.info("[BotRunner] 解锁 Bot 开局行动 (reason=$reason)")
        return true
    }

    /** 收到真人 UDP 探测包时，为全部活跃 Bot 回发 Peer 保活包，立即建立双向通道。 */
    fun respondProbes(nowMs: Long) {
        bots.values.forEach { bot ->
            bot.lastProbeAtMs = nowMs
            sendProbe(bot.slotId)
        }
    }

    /** 每帧（默认 30ms）推进所有服务端 Bot 的感知、决策、位移、放泡与受困/生死状态。 */
    fun tick(nowMs: Long, dtMs: Long) {
        if (bots.isEmpty()) return
        battle.world.pruneExpiredFlames(nowMs)

        if (!isIntroUnlocked) {
            // 开局出场动画期 (CA.exe action=24)：仅维持 UDP Probe 保活，
            // 绝不发 UDP Move / 不放泡，避免 sub_4618B1 覆盖客户端 action=24 导致 Bot 抢跑。
            for (bot in bots.values) {
                val state = battle.slotState(bot.slotId) ?: continue
                if (state.matchState != SlotMatchState.ALIVE) continue
                if (nowMs - bot.lastProbeAtMs >= UDP_KEEPALIVE_INTERVAL_MS) {
                    bot.lastProbeAtMs = nowMs
                    sendProbe(bot.slotId)
                }
            }
            if (introFallbackTimeoutMs >= 0L && nowMs - startedAtMs >= introFallbackTimeoutMs) {
                unlockIntro("fallback_timeout_${introFallbackTimeoutMs}ms")
            } else {
                return
            }
        }

        if (activeStartedAtMs < 0L) {
            activeStartedAtMs = nowMs
        }
        val elapsedMs = (nowMs - activeStartedAtMs).coerceAtLeast(0L)
        val clampedDt = dtMs.coerceIn(1L, 200L)

        // 先检查受困态 Bot 的救援 / 补刀 / 超时死亡，以及带墙体截断的精确水柱命中判定
        for (bot in bots.values) {
            val state = battle.slotState(bot.slotId) ?: continue
            if (state.matchState != SlotMatchState.ALIVE) continue

            if (state.isTrapped) {
                handleTrappedBot(bot, state, nowMs)
                continue
            }

            if (battle.world.isCellOnFlame(state.gridX, state.gridY, nowMs)) {
                battle.trapBotSlot(bot.slotId, bot.posX, bot.posY, nowMs)
                continue
            }
        }

        val sharedSlots = battle.slotStates
            .filter { it.hasSeat }
            .map { s ->
                val stats = battle.world.stats(s.slotId)
                ObservedSlot(
                    slotId = s.slotId,
                    teamId = s.teamId,
                    isSelf = false,
                    isAlive = s.isAlive,
                    isTrapped = s.isTrapped,
                    posX = s.posX,
                    posY = s.posY,
                    gridRow = s.gridX,
                    gridCol = s.gridY,
                    bombCapacity = stats.bombCapacity,
                    activeBombs = battle.activeBombCountForSlot(s.slotId),
                    bombPower = stats.bombPower,
                    speedPxPerSec = stats.speedPxPerSec,
                )
            }
        val sharedBombs = battle.snapshotBombs(nowMs)
        val sharedTiles = battle.snapshotTiles()
        val sharedItems = battle.snapshotGroundItems()
        val sharedDanger = battle.snapshotDangerMap(nowMs)
        val boardRows = battle.boardHeight
        val boardCols = battle.boardWidth

        for (bot in bots.values) {
            val state = battle.slotState(bot.slotId) ?: continue
            if (state.matchState != SlotMatchState.ALIVE) continue

            if (nowMs - bot.lastProbeAtMs >= UDP_KEEPALIVE_INTERVAL_MS) {
                bot.lastProbeAtMs = nowMs
                sendProbe(bot.slotId)
            }

            if (state.isTrapped) continue

            val obs = BotBattleObservation(
                nowMs = nowMs,
                elapsedMs = elapsedMs,
                mapId = mapId,
                selfSlotId = bot.slotId,
                selfTeamId = state.teamId,
                slots = sharedSlots.map { if (it.slotId == bot.slotId) it.copy(isSelf = true) else it },
                bombs = sharedBombs,
                boardRows = boardRows,
                boardCols = boardCols,
                tiles = sharedTiles,
                groundItems = sharedItems,
                dangerTimeMs = sharedDanger,
            )

            val intent = runCatching { bot.brain.decideBattle(obs) }.getOrElse { e ->
                Logger.warn("[BotRunner] slot=${bot.slotId} brain='${bot.brain.id}' 决策异常: ${e.message}")
                BotBattleIntent()
            }

            val stats = battle.world.stats(bot.slotId)
            val stepPx = if (intent.move == BotMoveDirection.NONE) {
                bot.moveRemainderMilliPx = 0L
                0
            } else {
                val totalMilliPx = bot.moveRemainderMilliPx + stats.speedPxPerSec * clampedDt
                bot.moveRemainderMilliPx = totalMilliPx % 1000L
                (totalMilliPx / 1000L).toInt()
            }
            applyMovement(bot, state, intent.move, stepPx)

            // 步进后执行服务端局部交互仿真：吃道具、踩陷阱、碰触受困目标（救队友/补刀敌人）
            handleGroundInteractions(bot, state)
            handleTouchTrappedTargets(bot, state)

            if (intent.placeBomb) {
                tryPlaceBomb(bot, state, nowMs)
            }
        }
    }

    private fun applyMovement(
        bot: BotRuntime,
        state: BattleSlotState,
        dir: BotMoveDirection,
        stepPx: Int,
    ) {
        val boardRows = battle.boardHeight
        val boardCols = battle.boardWidth
        val maxPosX = (boardCols - 1) * CELL_PX
        val maxPosY = (boardRows - 1) * CELL_PX + (CELL_PX - 1)

        var moved = false
        var actualDir = dir
        if (dir != BotMoveDirection.NONE && stepPx > 0) {
            bot.lastMoveDir = dir
            var remaining = stepPx
            while (remaining > 0) {
                val chunk = remaining.coerceAtMost(MAX_SUBSTEP_PX)
                remaining -= chunk
                val curX = bot.posX
                val curY = bot.posY
                val candX = (curX + dir.dx * chunk).coerceIn(MIN_POS_X, maxPosX)
                val candY = (curY + dir.dy * chunk).coerceIn(MIN_POS_Y, maxPosY)

                if ((candX != curX || candY != curY) && canOccupy(curX, curY, candX, candY)) {
                    bot.posX = candX
                    bot.posY = candY
                    actualDir = dir
                    moved = true
                } else {
                    // 贴边对齐与拐角辅助（类似客户端 CBomber 滑动避角，避免在 40px 格边轻微错位时卡死）
                    val nudged = tryAlignOrNudge(curX, curY, dir, chunk, maxPosX, maxPosY)
                    if (nudged != null) {
                        val (nx, ny) = nudged
                        bot.posX = nx
                        bot.posY = ny
                        actualDir = when {
                            nx < curX -> BotMoveDirection.LEFT
                            nx > curX -> BotMoveDirection.RIGHT
                            ny < curY -> BotMoveDirection.UP
                            ny > curY -> BotMoveDirection.DOWN
                            else -> dir
                        }
                        moved = true
                    } else {
                        break
                    }
                }
            }
            if (moved) {
                bot.lastMoveDir = actualDir
            } else {
                bot.moveRemainderMilliPx = 0L
            }
        }

        val action = if (moved) actualDir.moveAction else bot.lastMoveDir.idleAction
        state.posX = bot.posX
        state.posY = bot.posY
        state.dir = action
        state.gridX = pixelToGridRow(bot.posY, boardRows)
        state.gridY = pixelToGridCol(bot.posX, boardCols)

        val seq = bot.udpSeq
        bot.udpSeq = (bot.udpSeq + 1) and 0xFF
        sendMove(bot.slotId, bot.userId, bot.posX, bot.posY, action, seq)
    }

    /** 检查目标包围盒 `[nextX..nextX+39] × [nextY-39..nextY]` 是否可通行（草丛允许）且未新踏入水泡格。 */
    private fun canOccupy(curX: Int, curY: Int, nextX: Int, nextY: Int): Boolean {
        val curMinCol = curX / CELL_PX
        val curMaxCol = (curX + CELL_PX - 1) / CELL_PX
        val curMinRow = (curY - (CELL_PX - 1)) / CELL_PX
        val curMaxRow = curY / CELL_PX

        val nextMinCol = nextX / CELL_PX
        val nextMaxCol = (nextX + CELL_PX - 1) / CELL_PX
        val nextMinRow = (nextY - (CELL_PX - 1)) / CELL_PX
        val nextMaxRow = nextY / CELL_PX

        for (r in nextMinRow..nextMaxRow) {
            for (c in nextMinCol..nextMaxCol) {
                if (!battle.world.isWalkable(r, c)) return false
                val alreadyInCell = r in curMinRow..curMaxRow && c in curMinCol..curMaxCol
                if (!alreadyInCell && battle.hasActiveBombAt(r, c)) return false
            }
        }
        return true
    }

    /** 尝试按步长紧贴障碍边缘，或沿垂直轴微调对齐通道入口。 */
    private fun tryAlignOrNudge(
        curX: Int,
        curY: Int,
        dir: BotMoveDirection,
        stepPx: Int,
        maxPosX: Int,
        maxPosY: Int,
    ): Pair<Int, Int>? {
        // 1) 缩短步长紧贴墙边（防止离墙还差 1..stepPx-1 像素时停不齐）
        for (d in stepPx - 1 downTo 1) {
            val nx = (curX + dir.dx * d).coerceIn(MIN_POS_X, maxPosX)
            val ny = (curY + dir.dy * d).coerceIn(MIN_POS_Y, maxPosY)
            if ((nx != curX || ny != curY) && canOccupy(curX, curY, nx, ny)) {
                return nx to ny
            }
        }
        // 2) 拐角辅助：跨两格时，若其中一格的前方通畅，则先向该格中心滑齐
        if (dir.dx != 0) {
            val topY = curY - (CELL_PX - 1)
            val rem = topY % CELL_PX
            if (rem != 0) {
                val r0 = topY / CELL_PX
                val r1 = curY / CELL_PX
                val targetCol = (curX / CELL_PX) + dir.dx
                val r0Open = battle.world.isWalkable(r0, targetCol) && !battle.hasActiveBombAt(r0, targetCol)
                val r1Open = battle.world.isWalkable(r1, targetCol) && !battle.hasActiveBombAt(r1, targetCol)
                val targetY = when {
                    r0Open && !r1Open -> r0 * CELL_PX + (CELL_PX - 1)
                    r1Open && !r0Open -> r1 * CELL_PX + (CELL_PX - 1)
                    else -> null
                }
                if (targetY != null) {
                    val delta = (targetY - curY).coerceIn(-stepPx, stepPx)
                    val ny = (curY + delta).coerceIn(MIN_POS_Y, maxPosY)
                    if (ny != curY && canOccupy(curX, curY, curX, ny)) return curX to ny
                }
            }
        } else if (dir.dy != 0) {
            val rem = curX % CELL_PX
            if (rem != 0) {
                val c0 = curX / CELL_PX
                val c1 = (curX + CELL_PX - 1) / CELL_PX
                val targetRow = ((curY - (CELL_PX - 1)) / CELL_PX) + dir.dy
                val c0Open = battle.world.isWalkable(targetRow, c0) && !battle.hasActiveBombAt(targetRow, c0)
                val c1Open = battle.world.isWalkable(targetRow, c1) && !battle.hasActiveBombAt(targetRow, c1)
                val targetX = when {
                    c0Open && !c1Open -> c0 * CELL_PX
                    c1Open && !c0Open -> c1 * CELL_PX
                    else -> null
                }
                if (targetX != null) {
                    val delta = (targetX - curX).coerceIn(-stepPx, stepPx)
                    val nx = (curX + delta).coerceIn(MIN_POS_X, maxPosX)
                    if (nx != curX && canOccupy(curX, curY, nx, curY)) return nx to curY
                }
            }
        }
        return null
    }

    /** Bot 踏入含地面道具或地面障碍物的格子时，执行拾取/触发并广播 S→C op 143 / op 144。 */
    private fun handleGroundInteractions(bot: BotRuntime, state: BattleSlotState) {
        val item = battle.world.groundItemAt(state.gridX, state.gridY)
        if (item != null) {
            battle.eatGroundItem(
                slotId = bot.slotId,
                row = item.row,
                col = item.col,
                itemSeq = item.itemSeq,
                itemType = item.itemType,
            )
        }
        val obstacle = battle.world.obstacleAt(state.gridX, state.gridY)
        if (obstacle != null) {
            battle.consumeObstacle(bot.slotId, obstacle.row, obstacle.col)
        }
    }

    /** 存活 Bot 碰触任何受困角色（真人或其他 Bot）：同队救起（op 146 state=3），敌队破泡击杀（op 159 + op 146 state=5）。 */
    private fun handleTouchTrappedTargets(bot: BotRuntime, state: BattleSlotState) {
        for (target in battle.slotStates) {
            if (target.slotId == bot.slotId || !target.hasSeat || !target.isAlive || !target.isTrapped) continue
            if (target.posX == 0 && target.posY == 0) continue
            val distX = abs(target.posX - bot.posX)
            val distY = abs(target.posY - bot.posY)
            if (distX <= TOUCH_RADIUS_PX && distY <= TOUCH_RADIUS_PX) {
                if (target.teamId == state.teamId) {
                    battle.rescueBotSlot(target.slotId, saverSlot = bot.slotId, x = target.posX, y = target.posY)
                } else {
                    battle.onBomberDie(target.slotId)
                }
            }
        }
    }

    private fun tryPlaceBomb(bot: BotRuntime, state: BattleSlotState, nowMs: Long) {
        if (nowMs - bot.lastBombAtMs < MIN_BOMB_COOLDOWN_MS) return
        val stats = battle.world.stats(bot.slotId)
        val activeOwnBombs = battle.activeBombCountForSlot(bot.slotId)
        if (activeOwnBombs >= stats.bombCapacity) return
        if (battle.placeBotBomb(bot.slotId, state.gridX, state.gridY, stats.bombPower) >= 0) {
            bot.lastBombAtMs = nowMs
        }
    }

    private fun handleTrappedBot(
        bot: BotRuntime,
        state: BattleSlotState,
        nowMs: Long,
    ) {
        // 1) 检查是否有其他存活玩家碰触（友方救起 / 敌方击杀）
        for (other in battle.slotStates) {
            if (other.slotId == bot.slotId || !other.hasSeat || !other.isAlive || other.isTrapped) continue
            if (other.posX == 0 && other.posY == 0) continue
            val distX = abs(other.posX - bot.posX)
            val distY = abs(other.posY - bot.posY)
            if (distX <= TOUCH_RADIUS_PX && distY <= TOUCH_RADIUS_PX) {
                if (other.teamId == state.teamId) {
                    battle.rescueBotSlot(bot.slotId, saverSlot = other.slotId, x = bot.posX, y = bot.posY)
                } else {
                    battle.onBomberDie(bot.slotId)
                }
                return
            }
        }
        // 2) 受困超时自动阵亡
        if (state.trappedUntilMs in 1..nowMs) {
            battle.onBomberDie(bot.slotId)
        }
    }

    fun destroy() {
        isIntroUnlocked = false
        activeStartedAtMs = -1L
        bots.clear()
    }

    companion object {
        const val CELL_PX = 40
        const val BOARD_ROWS = 13
        const val BOARD_COLS = 15
        /** 开局锁定兜底超时（毫秒）：正常对局由客户端 C→S op 172 (BomberActionAckReq) 精确解锁。 */
        const val DEFAULT_INTRO_FALLBACK_TIMEOUT_MS = 5_000L
        private const val MIN_POS_X = 0
        private const val MIN_POS_Y = CELL_PX - 1
        private const val MAX_SUBSTEP_PX = 16

        fun pixelToGridCol(posX: Int, cols: Int = BOARD_COLS): Int =
            ((posX + CELL_PX / 2) / CELL_PX).coerceIn(0, cols - 1)

        fun pixelToGridRow(posY: Int, rows: Int = BOARD_ROWS): Int =
            ((posY - (CELL_PX / 2 - 1)) / CELL_PX).coerceIn(0, rows - 1)

        /** 被困超时自动阵亡时长（毫秒）。 */
        const val TRAPPED_TIMEOUT_MS = 5_000L

        private const val TOUCH_RADIUS_PX = 32
        private const val UDP_KEEPALIVE_INTERVAL_MS = 800L
        private const val MIN_BOMB_COOLDOWN_MS = 350L

        /** 地图模板缺失时的兜底格对齐像素坐标（对应 CA.exe `(40 * col, 40 * row + 39)`）。 */
        fun defaultSpawnPixel(slotId: Int): Pair<Int, Int> {
            val cell = when (slotId and 7) {
                0 -> 1 to 1
                1 -> 1 to 13
                2 -> 11 to 1
                3 -> 11 to 13
                4 -> 1 to 7
                5 -> 11 to 7
                6 -> 6 to 1
                else -> 6 to 13
            }
            return (cell.second * CELL_PX) to (cell.first * CELL_PX + CELL_PX - 1)
        }
    }
}
