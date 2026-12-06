package bnbemu.server.bot

import bnbemu.data.BattleItemCategory
import bnbemu.domain.MAX_SESSION_SLOTS
import kotlin.math.abs
import kotlin.math.max

/**
 * 零堆分配、线程隔离的可移动箱子推动规划器（每个 [BasicBotBrain] / [TacticalBotBrain] 实例独享）。
 *
 * 覆盖三大高收益推箱场景（并避免在常规开荒/战斗期抢夺战术走位）：
 * 1. **绝境推箱逃生**（[planEmergencyPushDir]）：常规时空逃生无解时，顶开紧邻可移动箱子钻入安全格（含箱体位移对水柱遮挡的精确反事实模拟）；
 * 2. **真正锁闭困局破局**（`isBoxedIn`）：无通敌通路、全连通域无安全放泡位、自身无活跃泡且连通域边界无即将炸开的箱子
 *    （典型如 Patrit14 `(7,4)` / `(7,10)` 等 1×1 锁闭点、高威力直廊与窄道连续多推），允许先步行 1..[MAX_PUSH_STAND_DIST] 步到位再推箱；
 * 3. **受困目标破壁与无路兜底**：推箱直通当前不可达的受困队友（救人）或近距受困敌人（补刀），以及封路期无合法移动方向时的兜底开路。
 *
 * 内置防抖与安全护栏：
 * - 站在推箱格但垂直轴有像素偏移时先归位至本格中心，避免触发 `tryAlignOrNudgeInPlace` 把角色拐角滑回邻格导致高频抽搐；
 * - 非绝境破局时拒绝压毁目标格上的良性地面道具；
 * - 记录最近一次推箱 `(from -> dst)`，[ANTI_UNDO_MS] 窗口内禁止反向推回原位，杜绝来回推箱死循环；
 * - 验证推箱不会使自身或队友陷入水柱/零出路绝境。
 */
internal class BotBoxPushPlanner {

    private var bufCells = 0
    private var reachDist = IntArray(0)
    private var reachFirstDir = IntArray(0)
    private var reachArriveMs = IntArray(0)
    private var bfsQueue = IntArray(0)
    private var simVisited = BooleanArray(0)
    private var simDist = IntArray(0)
    private var simQueue = IntArray(0)
    private var simWalkCost = IntArray(0)
    private var simWalkVisited = BooleanArray(0)
    private var baseReachable = BooleanArray(0)

    // Top-K 候选缓存（零装箱）
    private val candStand = IntArray(TOP_PUSH_CANDIDATES)
    private val candDir = IntArray(TOP_PUSH_CANDIDATES)
    private val candBox = IntArray(TOP_PUSH_CANDIDATES)
    private val candDst = IntArray(TOP_PUSH_CANDIDATES)
    private val candPrio = IntArray(TOP_PUSH_CANDIDATES)
    private val candCrushesItem = BooleanArray(TOP_PUSH_CANDIDATES)

    // 防反向推回历史
    private var lastPushFromCell: Int = -1
    private var lastPushDstCell: Int = -1
    private var lastPushAtMs: Long = Long.MIN_VALUE / 4

    // 零装箱结果输出槽
    var outFirstDir: Int = -1
        private set
    var outScore: Int = Int.MIN_VALUE
        private set
    var outIsMustBreakout: Boolean = false
        private set
    var outIsImmediatePush: Boolean = false
        private set

    fun reset() {
        lastPushFromCell = -1
        lastPushDstCell = -1
        lastPushAtMs = Long.MIN_VALUE / 4
        clearOutput()
    }

    private fun clearOutput() {
        outFirstDir = -1
        outScore = Int.MIN_VALUE
        outIsMustBreakout = false
        outIsImmediatePush = false
    }

    private fun ensureBuffers(cellCount: Int) {
        if (bufCells >= cellCount) return
        bufCells = cellCount
        reachDist = IntArray(cellCount)
        reachFirstDir = IntArray(cellCount)
        reachArriveMs = IntArray(cellCount)
        bfsQueue = IntArray(cellCount)
        simVisited = BooleanArray(cellCount)
        simDist = IntArray(cellCount)
        simQueue = IntArray(cellCount)
        simWalkCost = IntArray(cellCount)
        simWalkVisited = BooleanArray(cellCount)
        baseReachable = BooleanArray(cellCount)
    }

    /**
     * 判断角色当前沿 `dirIdx` 是否正在顶住一个可推动（或刚推完正在滑行）的可移动箱子。
     * 用于避免大脑的防卡死检测在 180ms 蓄力 / 300ms 滑行窗口内误把推箱方向拉黑。
     */
    fun isActivePushInProgress(obs: BattleObservationView, selfRow: Int, selfCol: Int, dirIdx: Int): Boolean {
        if (dirIdx !in 0..3 || obs.selfCanPassBox) return false
        val boxR = selfRow + BotSpaceTimeGrid.DIR_DR[dirIdx]
        val boxC = selfCol + BotSpaceTimeGrid.DIR_DC[dirIdx]
        if (!obs.inBounds(boxR, boxC) || !obs.isMovableBox(boxR, boxC)) return false
        val dirEnum = BotSpaceTimeGrid.DIR_ENUMS[dirIdx]
        if (obs.selfCanPushMovableBox(boxR, boxC, dirEnum)) return true
        return obs.boxSlideRemainingMsAt(boxR, boxC) > 0 && canTargetAcceptSlidingBox(obs, boxR, boxC, dirEnum)
    }

    /**
     * 危险期常规时空逃生无解时的兜底推箱逃生：检查紧邻四向是否有可推箱子，
     * 推开后能否在引爆前钻入空出的箱位（或经其逃往相邻安全格）。
     */
    fun planEmergencyPushDir(
        obs: BattleObservationView,
        grid: BotSpaceTimeGrid,
        simGrid: BotSpaceTimeGrid,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfSpeedPx: Long,
        stepMs: Int,
        invulnBuckets: Int,
        blockMask: Int,
    ): Int {
        if (obs.selfCanPassBox || grid.movableBoxCount == 0) return -1
        val rows = grid.rows
        val cols = grid.cols
        if (selfCell !in 0 until grid.cellCount) return -1
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val spd = selfSpeedPx.coerceAtLeast(60L)
        val alignPx = abs(selfPosX - selfC * 40) + abs(selfPosY - (selfR * 40 + 39))
        val alignMs = if (alignPx == 0) 0 else ((alignPx * 1000L + spd - 1L) / spd).toInt()
        val pushHoldMs = obs.boxPushHoldMs.toInt().coerceAtLeast(0)
        val invulnMs = invulnBuckets * BotSpaceTimeGrid.BUCKET_MS

        var bestDir = -1
        var bestScore = Int.MIN_VALUE

        for (d in 0 until 4) {
            if ((blockMask and (1 shl d)) != 0) continue
            val dr = BotSpaceTimeGrid.DIR_DR[d]
            val dc = BotSpaceTimeGrid.DIR_DC[d]
            val boxR = selfR + dr
            val boxC = selfC + dc
            if (boxR !in 0 until rows || boxC !in 0 until cols) continue
            val boxCell = boxR * cols + boxC
            if (!grid.isMovableBox[boxCell]) continue
            val dirEnum = BotSpaceTimeGrid.DIR_ENUMS[d]
            if (!obs.selfCanPushMovableBox(boxR, boxC, dirEnum)) continue
            val dstR = boxR + dr
            val dstC = boxC + dc
            if (dstR !in 0 until rows || dstC !in 0 until cols) continue
            val dstCell = dstR * cols + dstC

            val pushDoneMs = alignMs + pushHoldMs
            val enterMs = pushDoneMs + stepMs
            // 推箱完成前脚下必须不被烧死
            if (invulnMs <= enterMs && grid.isUnsafeMsRange(selfCell, max(0, invulnMs), enterMs)) continue

            if (!simGrid.build(obs, pushFromCell = boxCell, pushToCell = dstCell)) continue

            val checkFrom = max(pushDoneMs, invulnMs)
            val endHorizon = max(enterMs, simGrid.latestEventMs)
            // 1) 空出的箱位本身在进入后全程安全
            if (!simGrid.isUnsafeMsRange(boxCell, checkFrom, endHorizon)) {
                val score = 10_000 - enterMs
                if (score > bestScore) {
                    bestScore = score
                    bestDir = d
                }
                continue
            }
            // 2) 空出的箱位在进入瞬间安全，且能继续迈出一步抵达全程安全的邻格
            if (!simGrid.isUnsafeMsRange(boxCell, checkFrom, enterMs)) {
                val step2End = max(enterMs + stepMs, simGrid.latestEventMs)
                for (d2 in 0 until 4) {
                    val nr = boxR + BotSpaceTimeGrid.DIR_DR[d2]
                    val nc = boxC + BotSpaceTimeGrid.DIR_DC[d2]
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    val nCell = nr * cols + nc
                    if (nCell == selfCell) continue
                    if (!simGrid.isPassableAt(nCell, enterMs, canPassBox = false, avoidObstacles = false)) continue
                    if (!simGrid.isUnsafeMsRange(nCell, max(enterMs, invulnMs), step2End)) {
                        val score = 6_000 - enterMs
                        if (score > bestScore) {
                            bestScore = score
                            bestDir = d
                        }
                        break
                    }
                }
            }
        }
        if (bestDir in 0..3) {
            val centerX = selfC * 40
            val centerY = selfR * 40 + 39
            if (BotSpaceTimeGrid.DIR_DC[bestDir] != 0 && selfPosY != centerY) {
                return if (selfPosY < centerY) 3 else 1
            } else if (BotSpaceTimeGrid.DIR_DR[bestDir] != 0 && selfPosX != centerX) {
                return if (selfPosX < centerX) 2 else 0
            }
        }
        return bestDir
    }

    /**
     * 主动推箱规划（非危险期调用）：搜索 0..[MAX_PUSH_STAND_DIST] 步内的安全站位并筛选 Top-K 推箱候选，
     * 借助 `simGrid` 做精确反事实评估，返回是否存在值得执行的推箱计划。
     */
    fun planPushBox(
        obs: BattleObservationView,
        grid: BotSpaceTimeGrid,
        simGrid: BotSpaceTimeGrid,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfSpeedPx: Long,
        stepMs: Int,
        blockMask: Int,
        hasOpenPathToEnemy: Boolean,
        enemyCells: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
        allyCells: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
        walkCostBefore: Int,
        hasChosenMove: Boolean,
    ): Boolean {
        clearOutput()
        if (obs.selfCanPassBox || grid.movableBoxCount == 0) return false
        val rows = grid.rows
        val cols = grid.cols
        val cellCount = grid.cellCount
        if (selfCell !in 0 until cellCount) return false
        ensureBuffers(cellCount)

        val power = obs.selfBombPower
        val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
        val maxEscapeSteps = ((fuseMs - 250) / stepMs.coerceAtLeast(100)).coerceIn(2, 10)

        // 1) 全连通域 BFS（统计当前可达空地数、是否已有安全放泡位、以及边界是否有正在被炸毁的箱子）
        baseReachable.fill(false, 0, cellCount)
        reachDist.fill(-1, 0, cellCount)
        reachFirstDir.fill(-1, 0, cellCount)
        reachArriveMs.fill(0, 0, cellCount)

        baseReachable[selfCell] = true
        reachDist[selfCell] = 0
        var head = 0
        var tail = 0
        bfsQueue[tail++] = selfCell

        // 1a) 完整空地连通域 BFS（全连通域扫描安全放泡位，避免大开阔半场在 d>6 处误判锁闭）
        var reachBefore = 0
        var hasBombSiteBefore = false
        var hasIncomingBoxBreak = false
        while (head < tail) {
            val cur = bfsQueue[head++]
            reachBefore++
            val d = reachDist[cur]
            if (!hasBombSiteBefore && grid.bombAtCell[cur] < 0 && !grid.isUnsafeEver(cur)) {
                if (grid.countNewBoxesHitAt(cur, power) > 0 &&
                    grid.hasLocalEscapeForBomb(cur, power, maxEscapeSteps, canPassBox = false, avoidObstacles = false)
                ) {
                    hasBombSiteBefore = true
                }
            }
            val r = cur / cols
            val c = cur % cols
            for (dir in 0 until 4) {
                if (d == 0 && (blockMask and (1 shl dir)) != 0) continue
                val nr = r + BotSpaceTimeGrid.DIR_DR[dir]
                val nc = c + BotSpaceTimeGrid.DIR_DC[dir]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (baseReachable[nCell]) continue
                if (!grid.isPassableAt(nCell, 0, canPassBox = false, avoidObstacles = false)) {
                    if (grid.terrain[nCell] == BotSpaceTimeGrid.TERRAIN_BOX &&
                        grid.boxDestroyMs[nCell] < BotSpaceTimeGrid.INF_TIME
                    ) {
                        hasIncomingBoxBreak = true
                    }
                    continue
                }
                baseReachable[nCell] = true
                reachDist[nCell] = d + 1
                bfsQueue[tail++] = nCell
            }
        }

        var hasUnreachableTrappedAlly = false
        for (a in 0 until allyCount) {
            if (allyTrapped[a] && !baseReachable[allyCells[a]]) {
                hasUnreachableTrappedAlly = true
                break
            }
        }
        var hasUnreachableTrappedEnemy = false
        for (e in 0 until enemyCount) {
            if (enemyTrapped[e] && !baseReachable[enemyCells[e]]) {
                hasUnreachableTrappedEnemy = true
                break
            }
        }

        // 真正处于锁闭困局：无通敌通路、连通域内无安全放泡点、自身无活跃泡、且连通域边界没有正在被炸开的箱子
        val isBoxedIn = !hasOpenPathToEnemy && !hasBombSiteBefore && obs.selfActiveBombs == 0 && !hasIncomingBoxBreak
        val canFallbackBreakout = !hasChosenMove && !hasOpenPathToEnemy && obs.selfActiveBombs == 0 && !hasIncomingBoxBreak

        if (!isBoxedIn && !hasUnreachableTrappedAlly && !hasUnreachableTrappedEnemy && !canFallbackBreakout) {
            return false
        }

        val maxStandDist = when {
            isBoxedIn -> MAX_PUSH_STAND_DIST
            canFallbackBreakout -> 4
            hasUnreachableTrappedAlly -> 3
            else -> 2
        }

        // 1b) 严格全程安全站位 BFS（绝不为了非紧急推箱而跨入炸弹水柱危险格，杜绝安全边界来回抽搐）
        reachDist.fill(-1, 0, cellCount)
        reachFirstDir.fill(-1, 0, cellCount)
        reachArriveMs.fill(0, 0, cellCount)
        reachDist[selfCell] = 0
        head = 0
        tail = 0
        bfsQueue[tail++] = selfCell
        while (head < tail) {
            val cur = bfsQueue[head++]
            val d = reachDist[cur]
            if (d >= maxStandDist) continue
            val r = cur / cols
            val c = cur % cols
            val curArrive = reachArriveMs[cur]
            for (dir in 0 until 4) {
                if (d == 0 && (blockMask and (1 shl dir)) != 0) continue
                val nr = r + BotSpaceTimeGrid.DIR_DR[dir]
                val nc = c + BotSpaceTimeGrid.DIR_DC[dir]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (reachDist[nCell] >= 0) continue
                if (!grid.isPassableAt(nCell, curArrive, canPassBox = false, avoidObstacles = false)) continue
                if (grid.isUnsafeEver(nCell)) continue
                val moveMs = if (d == 0) {
                    BotSpaceTimeGrid.firstStepTimeMs(selfPosX, selfPosY, nr, nc, selfSpeedPx)
                } else {
                    stepMs
                }
                reachDist[nCell] = d + 1
                reachFirstDir[nCell] = if (d == 0) dir else reachFirstDir[cur]
                reachArriveMs[nCell] = curArrive + moveMs
                bfsQueue[tail++] = nCell
            }
        }

        // 2) 枚举安全站位旁的可推箱候选，按轻量启发保留 Top-K
        var candCount = 0
        for (qIdx in 0 until tail) {
            val standCell = bfsQueue[qIdx]
            val dist = reachDist[standCell]
            if (dist > maxStandDist) continue
            if (grid.isUnsafeEver(standCell)) continue
            val standR = standCell / cols
            val standC = standCell % cols

            for (dir in 0 until 4) {
                if (dist == 0 && (blockMask and (1 shl dir)) != 0) continue
                val dr = BotSpaceTimeGrid.DIR_DR[dir]
                val dc = BotSpaceTimeGrid.DIR_DC[dir]
                val boxR = standR + dr
                val boxC = standC + dc
                if (boxR !in 0 until rows || boxC !in 0 until cols) continue
                val boxCell = boxR * cols + boxC
                if (!grid.isMovableBox[boxCell]) continue

                val dirEnum = BotSpaceTimeGrid.DIR_ENUMS[dir]
                val canPushNow = obs.selfCanPushMovableBox(boxR, boxC, dirEnum)
                val canPushAfterSlide = !canPushNow &&
                    obs.boxSlideRemainingMsAt(boxR, boxC) > 0 &&
                    canTargetAcceptSlidingBox(obs, boxR, boxC, dirEnum)
                if (!canPushNow && !canPushAfterSlide) continue

                val dstR = boxR + dr
                val dstC = boxC + dc
                if (dstR !in 0 until rows || dstC !in 0 until cols) continue
                val dstCell = dstR * cols + dstC

                // 防反向推回死循环
                if (!isBoxedIn && isRecentReversePush(boxCell, dstCell, obs.nowMs)) continue

                // 避免随手压毁目标格上的良性地面道具（仅绝境破局允许）
                val crushesGood = isGoodGroundItemAt(obs, dstR, dstC)
                if (crushesGood && !isBoxedIn) continue

                // 轻量启发优先级：倾向打开新连通支路 / 把箱子推入当前未连通区 / 靠近自身
                var sideOpen = 0
                for (sd in 0 until 4) {
                    val sr = boxR + BotSpaceTimeGrid.DIR_DR[sd]
                    val sc = boxC + BotSpaceTimeGrid.DIR_DC[sd]
                    if (sr !in 0 until rows || sc !in 0 until cols) continue
                    val sCell = sr * cols + sc
                    if (sCell == standCell || sCell == dstCell) continue
                    if (grid.terrain[sCell] == BotSpaceTimeGrid.TERRAIN_EMPTY) sideOpen++
                }
                var prio = sideOpen * 260 - dist * 95
                if (!baseReachable[dstCell]) prio += 320
                if (canPushAfterSlide) prio -= 120
                if (crushesGood) prio -= 800

                if (candCount < TOP_PUSH_CANDIDATES) {
                    var pos = candCount
                    while (pos > 0 && prio > candPrio[pos - 1]) {
                        candPrio[pos] = candPrio[pos - 1]
                        candStand[pos] = candStand[pos - 1]
                        candDir[pos] = candDir[pos - 1]
                        candBox[pos] = candBox[pos - 1]
                        candDst[pos] = candDst[pos - 1]
                        candCrushesItem[pos] = candCrushesItem[pos - 1]
                        pos--
                    }
                    candPrio[pos] = prio
                    candStand[pos] = standCell
                    candDir[pos] = dir
                    candBox[pos] = boxCell
                    candDst[pos] = dstCell
                    candCrushesItem[pos] = crushesGood
                    candCount++
                } else if (prio > candPrio[TOP_PUSH_CANDIDATES - 1]) {
                    var pos = TOP_PUSH_CANDIDATES - 1
                    while (pos > 0 && prio > candPrio[pos - 1]) {
                        candPrio[pos] = candPrio[pos - 1]
                        candStand[pos] = candStand[pos - 1]
                        candDir[pos] = candDir[pos - 1]
                        candBox[pos] = candBox[pos - 1]
                        candDst[pos] = candDst[pos - 1]
                        candCrushesItem[pos] = candCrushesItem[pos - 1]
                        pos--
                    }
                    candPrio[pos] = prio
                    candStand[pos] = standCell
                    candDir[pos] = dir
                    candBox[pos] = boxCell
                    candDst[pos] = dstCell
                    candCrushesItem[pos] = crushesGood
                }
            }
        }

        if (candCount == 0) return false

        // 3) 对 Top-K 推箱候选做精确反事实模拟
        var bestScore = Int.MIN_VALUE
        var bestFirstDir = -1
        var bestStandCell = -1
        var bestBoxCell = -1
        var bestDstCell = -1

        val pushHoldMs = obs.boxPushHoldMs.toInt().coerceAtLeast(0)
        for (i in 0 until candCount) {
            val standCell = candStand[i]
            val pushDir = candDir[i]
            val boxCell = candBox[i]
            val dstCell = candDst[i]
            val dist = reachDist[standCell]
            val arriveMs = reachArriveMs[standCell]
            val pushDoneMs = arriveMs + pushHoldMs

            if (!simGrid.build(obs, pushFromCell = boxCell, pushToCell = dstCell)) continue

            // 自身安全护栏：推完不得让站位暴露给活跃炸弹，非锁闭困局下也不得把箱子推开后露出带火/待爆的箱位
            if (simGrid.isUnsafeMsRange(standCell, arriveMs, pushDoneMs)) continue
            if (simGrid.isUnsafeEver(standCell)) continue
            if (!isBoxedIn && simGrid.isUnsafeEver(boxCell)) continue

            // 队友安全护栏：不得把队友封死或直接暴露给原本被箱子挡住的炸弹
            var hurtsAlly = false
            for (a in 0 until allyCount) {
                val aCell = allyCells[a]
                if (!grid.isUnsafeEver(aCell) && simGrid.isUnsafeEver(aCell)) {
                    if (allyTrapped[a] || simGrid.countEscapeDirs(aCell, 0, canPassBox = false, avoidObstacles = false) == 0) {
                        hurtsAlly = true
                        break
                    }
                }
                if (!allyTrapped[a] &&
                    grid.countEscapeDirs(aCell, 0, canPassBox = false, avoidObstacles = false) > 0 &&
                    simGrid.countEscapeDirs(aCell, 0, canPassBox = false, avoidObstacles = false) == 0
                ) {
                    hurtsAlly = true
                    break
                }
            }
            if (hurtsAlly) continue

            // 推箱后的连通域 BFS（单盘 <=195 格，<2us，零分配）
            simVisited.fill(false, 0, cellCount)
            simDist.fill(-1, 0, cellCount)
            simVisited[standCell] = true
            simDist[standCell] = 0
            var sHead = 0
            var sTail = 0
            simQueue[sTail++] = standCell

            var reachAfter = 0
            var hasBombSiteAfter = false
            while (sHead < sTail) {
                val cur = simQueue[sHead++]
                reachAfter++
                val sd = simDist[cur]
                if (!hasBombSiteAfter && sd <= MAX_PUSH_STAND_DIST && simGrid.bombAtCell[cur] < 0 && !simGrid.isUnsafeEver(cur)) {
                    if (simGrid.countNewBoxesHitAt(cur, power) > 0 &&
                        simGrid.hasLocalEscapeForBomb(cur, power, maxEscapeSteps, canPassBox = false, avoidObstacles = false)
                    ) {
                        hasBombSiteAfter = true
                    }
                }
                val r = cur / cols
                val c = cur % cols
                for (d in 0 until 4) {
                    val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                    val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    val nCell = nr * cols + nc
                    if (simVisited[nCell]) continue
                    if (!simGrid.isPassableAt(nCell, pushDoneMs, canPassBox = false, avoidObstacles = false)) continue
                    simVisited[nCell] = true
                    simDist[nCell] = sd + 1
                    simQueue[sTail++] = nCell
                }
            }

            var reachesEnemyAfter = false
            var openedTrappedEnemy = false
            for (e in 0 until enemyCount) {
                val eCell = enemyCells[e]
                if (simVisited[eCell]) {
                    reachesEnemyAfter = true
                    if (enemyTrapped[e] && !baseReachable[eCell]) {
                        openedTrappedEnemy = true
                    }
                }
            }
            var openedTrappedAlly = false
            for (a in 0 until allyCount) {
                if (allyTrapped[a] && !baseReachable[allyCells[a]] && simVisited[allyCells[a]]) {
                    openedTrappedAlly = true
                    break
                }
            }

            val reachGain = reachAfter - reachBefore
            val unlockedBombSite = !hasBombSiteBefore && hasBombSiteAfter
            val openedEnemyPath = !hasOpenPathToEnemy && reachesEnemyAfter

            // 仅在真正锁闭破局时计算穿箱 WalkCost 节省量作为破局方向偏置
            var walkSaved = 0
            if (isBoxedIn && enemyCount > 0 && walkCostBefore < INF_WALK_COST) {
                val afterCost = computeWalkCostAt(simGrid, cols, cellCount, enemyCells, enemyCount, selfCell)
                walkSaved = (walkCostBefore - afterCost).coerceAtLeast(0)
            }

            // 分层准入：严格拒绝常规开荒与战斗期的闲逛推箱，不抢夺正常战术走位
            var score = Int.MIN_VALUE
            when {
                isBoxedIn && (unlockedBombSite || reachGain > 0 || openedEnemyPath || openedTrappedAlly || openedTrappedEnemy) -> {
                    score = 3_000 +
                        (if (unlockedBombSite) 2_000 else 0) +
                        (if (openedEnemyPath) 1_500 else 0) +
                        (if (openedTrappedAlly) 1_200 else 0) +
                        (if (openedTrappedEnemy) 1_000 else 0) +
                        reachGain * 260 +
                        walkSaved * 140 -
                        dist * 120
                }
                openedTrappedAlly -> {
                    score = 2_400 + reachGain * 140 - dist * 140
                }
                openedTrappedEnemy && dist <= 2 -> {
                    score = 2_100 + reachGain * 100 - dist * 140
                }
                canFallbackBreakout && (unlockedBombSite || reachGain > 0 || openedEnemyPath) -> {
                    score = 1_500 +
                        (if (unlockedBombSite) 1_000 else 0) +
                        (if (openedEnemyPath) 800 else 0) +
                        reachGain * 160 -
                        dist * 140
                }
            }
            if (score == Int.MIN_VALUE) continue
            if (candCrushesItem[i]) score -= 1_500

            val firstDir = if (standCell == selfCell) pushDir else reachFirstDir[standCell]
            if (firstDir !in 0..3) continue
            if (score > bestScore) {
                bestScore = score
                bestFirstDir = firstDir
                bestStandCell = standCell
                bestBoxCell = boxCell
                bestDstCell = dstCell
            }
        }

        if (bestFirstDir !in 0..3) return false

        // 若站位已在当前格但垂直于推箱方向存在像素偏移，先向本格中心对齐再推箱：
        // 否则在相邻行/列可通行时，BattleSimulation.tryAlignOrNudgeInPlace 会把角色拐角滑回邻格导致高频抽搐。
        var finalFirstDir = bestFirstDir
        if (bestStandCell == selfCell) {
            val selfR = selfCell / cols
            val selfC = selfCell % cols
            val centerX = selfC * 40
            val centerY = selfR * 40 + 39
            if (BotSpaceTimeGrid.DIR_DC[bestFirstDir] != 0 && selfPosY != centerY) {
                finalFirstDir = if (selfPosY < centerY) 3 else 1 // DOWN / UP 回到本格中心
            } else if (BotSpaceTimeGrid.DIR_DR[bestFirstDir] != 0 && selfPosX != centerX) {
                finalFirstDir = if (selfPosX < centerX) 2 else 0 // RIGHT / LEFT 回到本格中心
            }
        }

        outFirstDir = finalFirstDir
        outScore = bestScore
        outIsMustBreakout = isBoxedIn
        outIsImmediatePush = bestStandCell == selfCell && finalFirstDir == bestFirstDir
        if (outIsImmediatePush) {
            lastPushFromCell = bestBoxCell
            lastPushDstCell = bestDstCell
            lastPushAtMs = obs.nowMs
        }
        return true
    }

    private fun isRecentReversePush(boxCell: Int, dstCell: Int, nowMs: Long): Boolean {
        if (lastPushFromCell < 0 || lastPushDstCell < 0) return false
        if (nowMs - lastPushAtMs > ANTI_UNDO_MS) return false
        return boxCell == lastPushDstCell && dstCell == lastPushFromCell
    }

    private fun isGoodGroundItemAt(obs: BattleObservationView, row: Int, col: Int): Boolean {
        if (obs.selfCannotEatItem || !obs.hasItemAt(row, col)) return false
        val cat = obs.itemCategoryAt(row, col) ?: return false
        return cat != BattleItemCategory.OTHER && cat != BattleItemCategory.LUCCI
    }

    private fun canTargetAcceptSlidingBox(
        obs: BattleObservationView,
        boxRow: Int,
        boxCol: Int,
        dir: BotMoveDirection,
    ): Boolean {
        val toRow = boxRow + dir.dy
        val toCol = boxCol + dir.dx
        if (!obs.inBounds(toRow, toCol) || !obs.tileKindAt(toRow, toCol).walkable) return false
        if (obs.hasBombAt(toRow, toCol) || obs.hasObstacleAt(toRow, toCol)) return false
        val itemType = obs.itemTypeAt(toRow, toCol)
        if (itemType == 138 || itemType == 139) return false
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (!obs.slotHasSeat(s) || !obs.slotIsAlive(s)) continue
            if (obs.slotGridRow(s) == toRow && obs.slotGridCol(s) == toCol) return false
        }
        return true
    }

    private fun computeWalkCostAt(
        g: BotSpaceTimeGrid,
        cols: Int,
        cellCount: Int,
        enemyCells: IntArray,
        enemyCount: Int,
        targetCell: Int,
    ): Int {
        simWalkCost.fill(INF_WALK_COST, 0, cellCount)
        simWalkVisited.fill(false, 0, cellCount)
        for (i in 0 until enemyCount) {
            simWalkCost[enemyCells[i]] = 0
        }
        val rows = g.rows
        for (iter in 0 until cellCount) {
            var u = -1
            var best = INF_WALK_COST
            for (c in 0 until cellCount) {
                if (!simWalkVisited[c] && simWalkCost[c] < best) {
                    best = simWalkCost[c]
                    u = c
                }
            }
            if (u < 0) break
            if (u == targetCell) return best
            simWalkVisited[u] = true
            val stepCost = if (g.terrain[u] == BotSpaceTimeGrid.TERRAIN_BOX &&
                g.boxDestroyMs[u] == BotSpaceTimeGrid.INF_TIME
            ) {
                4
            } else {
                1
            }
            val r = u / cols
            val c = u % cols
            val cand = best + stepCost
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val v = nr * cols + nc
                if (g.terrain[v] != BotSpaceTimeGrid.TERRAIN_WALL && cand < simWalkCost[v]) {
                    simWalkCost[v] = cand
                }
            }
        }
        return simWalkCost[targetCell]
    }

    companion object {
        private const val MAX_PUSH_STAND_DIST = 6
        private const val TOP_PUSH_CANDIDATES = 6
        private const val ANTI_UNDO_MS = 3_000L
        private const val INF_WALK_COST = 1000
    }
}
