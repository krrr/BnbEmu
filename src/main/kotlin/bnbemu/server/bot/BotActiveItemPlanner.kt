package bnbemu.server.bot

import bnbemu.data.ActiveItemKind
import bnbemu.domain.MAX_SESSION_SLOTS
import kotlin.math.abs
import kotlin.math.max

/**
 * 零堆分配、线程隔离的主动道具战术规划器（每个 [BasicBotBrain] / [TacticalBotBrain] 实例独享）。
 *
 * 首期覆盖四大主动道具的完整决策闭环：
 * 1. **针（Needle）**：受困时在脚下火焰熄灭后立刻自救脱困（近敌补刀/爆泡临界时立即抢救；安全且队友紧贴时省针）；
 * 2. **盾牌（Shield）**：时空逃生无解或脚下即爆无法撤离时精准开盾抗伤，避免闲逛期浪费；
 * 3. **弹簧鞋（Spring）**：
 *    - 绝境逃生：常规逃生无解时跳过紧邻水泡/箱子/铁丝网/墙体落入安全格；
 *    - 跨铁丝网/障碍破局（Camp 等分隔图核心路径）：全连通域安全寻路至最优起跳格，跨越铁丝网切入敌方半场或直达不可达受困目标；
 * 4. **飞镖（Dart）**：沿四向射线追踪可穿透铁丝网的首个活跃水泡，经 [BotSpaceTimeGrid] 反事实模拟确认不伤己不坑友且能提前瞬爆命中敌人时果断发射。
 */
internal class BotActiveItemPlanner {

    private var bufCells = 0
    private var reachDist = IntArray(0)
    private var reachFirstDir = IntArray(0)
    private var reachArriveMs = IntArray(0)
    private var baseReachable = BooleanArray(0)
    private var enemySideVisited = BooleanArray(0)
    private var enemyOpenVisited = BooleanArray(0)
    private var bfsQueue = IntArray(0)

    /** 战略弹簧规划零装箱输出槽。 */
    var outImmediateSpring: Boolean = false
        private set
    var outDir: Int = -1
        private set
    var outScore: Int = Int.MIN_VALUE
        private set

    fun reset() {
        clearOutput()
    }

    private fun clearOutput() {
        outImmediateSpring = false
        outDir = -1
        outScore = Int.MIN_VALUE
    }

    private fun ensureBuffers(cellCount: Int) {
        if (bufCells >= cellCount) return
        bufCells = cellCount
        reachDist = IntArray(cellCount)
        reachFirstDir = IntArray(cellCount)
        reachArriveMs = IntArray(cellCount)
        baseReachable = BooleanArray(cellCount)
        enemySideVisited = BooleanArray(cellCount)
        enemyOpenVisited = BooleanArray(cellCount)
        bfsQueue = IntArray(cellCount)
    }

    // ========================================================================
    // 1. 自救针（Needle）
    // ========================================================================

    fun shouldUseNeedle(obs: BattleObservationView): Boolean {
        if (!obs.selfCanUseNeedleNow) return false
        val selfSlot = obs.selfSlotId
        val selfTeam = obs.selfTeamId
        val sr = obs.selfGridRow
        val sc = obs.selfGridCol
        val remTrappedMs = obs.selfTrappedRemainingMs

        var minEnemyManh = Int.MAX_VALUE
        var minAllyManh = Int.MAX_VALUE
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (s == selfSlot || !obs.slotHasSeat(s) || !obs.slotIsAlive(s) || obs.slotIsTrapped(s)) continue
            val manh = abs(obs.slotGridRow(s) - sr) + abs(obs.slotGridCol(s) - sc)
            if (obs.slotTeamId(s) == selfTeam) {
                if (manh < minAllyManh) minAllyManh = manh
            } else {
                if (manh < minEnemyManh) minEnemyManh = manh
            }
        }

        // 敌人在近身补刀距离内，或爆泡倒计时临界：立刻扎针抢活
        if (minEnemyManh <= 2 || (remTrappedMs in 1L..NEEDLE_PANIC_MS)) {
            return true
        }
        // 若脚下火焰仍在燃烧，等火焰熄灭再脱泡，避免同帧二次进泡白交针
        if (obs.flameRemainingMsAt(sr, sc) > 0) {
            return false
        }
        // 周围安全且紧邻队友 1 格内可救、且时间充裕时暂缓省针
        if (minAllyManh <= 1 && minEnemyManh > 3 && (remTrappedMs == 0L || remTrappedMs > NEEDLE_ALLY_WAIT_MS)) {
            return false
        }
        return true
    }

    // ========================================================================
    // 2. 盾牌（Shield）
    // ========================================================================

    fun shouldActivateShield(
        obs: BattleObservationView,
        grid: BotSpaceTimeGrid,
        selfCell: Int,
        selfDangerNow: Boolean,
        baseFound: Boolean,
        chosenDir: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfSpeedPx: Long,
    ): Boolean {
        if (!obs.selfCanUseShieldNow) return false
        if (!selfDangerNow) return false
        if (obs.selfInvulnRemainingMs >= SHIELD_EXISTING_INVULN_SKIP_MS) return false

        val rows = grid.rows
        val cols = grid.cols
        val r = selfCell / cols
        val c = selfCell % cols
        val dangerHere = obs.dangerAt(r, c)
        if (dangerHere < 0) return false

        // 1) 脚下已着火或 0..400ms 即爆且常规逃生无解 / 来不及跨出本格
        if (!baseFound && dangerHere <= SHIELD_NO_ESCAPE_TRIGGER_MS) {
            return true
        }
        if (dangerHere <= SHIELD_IMMINENT_TRIGGER_MS) {
            if (chosenDir !in 0..3) return true
            val nr = r + BotSpaceTimeGrid.DIR_DR[chosenDir]
            val nc = c + BotSpaceTimeGrid.DIR_DC[chosenDir]
            if (nr !in 0 until rows || nc !in 0 until cols) return true
            val stepMs = BotSpaceTimeGrid.firstStepTimeMs(selfPosX, selfPosY, nr, nc, selfSpeedPx)
            val nextDanger = obs.dangerAt(nr, nc)
            if (stepMs + 40 > dangerHere || nextDanger in 0..SHIELD_IMMINENT_TRIGGER_MS) {
                return true
            }
        }
        return false
    }

    // ========================================================================
    // 3. 弹簧鞋（Spring）—— 绝境跳逃 + 跨铁丝网/障碍战略突破
    // ========================================================================

    /**
     * 绝境弹簧逃生：常规时空逃生无解时，检查四向能否立刻跳过水泡/箱子/铁丝网/墙体落入安全格。
     * @return 建议起跳方向 `0..3`，无解返回 `-1`。
     */
    fun planEmergencySpringDir(
        obs: BattleObservationView,
        grid: BotSpaceTimeGrid,
        selfCell: Int,
        invulnBuckets: Int,
    ): Int {
        if (obs.selfActiveItemKind != ActiveItemKind.SPRING || obs.selfActiveItemCount <= 0) return -1
        if (obs.selfIsRiding || obs.selfIsTrapped || obs.selfIsSpringJumping || obs.selfRideAnimLockRemainingMs > 0L) {
            return -1
        }
        val rows = grid.rows
        val cols = grid.cols
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val latestBucket = ((grid.latestEventMs + 99) / BotSpaceTimeGrid.BUCKET_MS)
            .coerceAtMost(BotSpaceTimeGrid.MAX_BUCKET_INDEX)

        var bestDir = -1
        var bestScore = Int.MIN_VALUE
        for (d in 0 until 4) {
            val dirEnum = BotSpaceTimeGrid.DIR_ENUMS[d]
            val jc = obs.selfCanSpringJump(dirEnum)
            if (jc <= 0) continue
            val dstR = selfR + BotSpaceTimeGrid.DIR_DR[d] * (jc + 1)
            val dstC = selfC + BotSpaceTimeGrid.DIR_DC[d] * (jc + 1)
            if (dstR !in 0 until rows || dstC !in 0 until cols) continue
            val landCell = dstR * cols + dstC

            val jumpMs = estimateJumpDurationMs(obs.selfPosX, obs.selfPosY, dstR, dstC, d)
            val landBucket = ((jumpMs + 99) / BotSpaceTimeGrid.BUCKET_MS)
                .coerceIn(0, BotSpaceTimeGrid.MAX_BUCKET_INDEX)
            val checkFrom = max(landBucket, invulnBuckets)
            val checkEnd = max(latestBucket, landBucket).coerceAtMost(BotSpaceTimeGrid.MAX_BUCKET_INDEX)
            // 落地瞬间脚下不能直接着火
            if (checkFrom <= landBucket && grid.isUnsafeBucketRange(landCell, checkFrom, landBucket)) continue

            val safeForever = checkFrom > checkEnd || !grid.isUnsafeBucketRange(landCell, checkFrom, checkEnd)
            val escapeDirs = grid.countEscapeDirs(landCell, landBucket, canPassBox = false, avoidObstacles = false)
            if (!safeForever && escapeDirs == 0) continue

            val score = (if (safeForever) 10_000 else 5_000) + escapeDirs * 180 - jc * 200
            if (score > bestScore) {
                bestScore = score
                bestDir = d
            }
        }
        return bestDir
    }

    /**
     * 战略弹簧鞋跨越规划（核心解决 Camp 铁丝网隔断两队及封闭隔离区突破）：
     * - 当当前区域无法通敌（尤其是被铁丝网/墙体隔断）或存在不可达受困队友/敌人时，
     *   在当前安全连通域内搜索所有合法起跳点，选择最能切入敌方半场或直达目标的跳跃计划。
     */
    fun planStrategicSpringCrossing(
        obs: BattleObservationView,
        grid: BotSpaceTimeGrid,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfSpeedPx: Long,
        stepMs: Int,
        blockMask: Int,
        enemyCells: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
        allyCells: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
        avoidCells: BooleanArray? = null,
    ): Boolean {
        clearOutput()
        if (obs.selfActiveItemKind != ActiveItemKind.SPRING || obs.selfActiveItemCount <= 0) return false
        if (obs.selfIsRiding || obs.selfIsTrapped || obs.selfIsSpringJumping || obs.selfRideAnimLockRemainingMs > 0L) {
            return false
        }
        val rows = grid.rows
        val cols = grid.cols
        val cellCount = grid.cellCount
        if (selfCell !in 0 until cellCount) return false
        ensureBuffers(cellCount)

        // 1) 从敌方出发做两次 BFS：
        //    - enemySideVisited：穿透空地与可炸箱子（不穿墙与铁丝网），标出“敌方所在物理半场”；
        //    - enemyOpenVisited：仅穿空地，标出“当前开阔直达敌人的连通域”。
        enemySideVisited.fill(false, 0, cellCount)
        enemyOpenVisited.fill(false, 0, cellCount)
        var head = 0
        var tail = 0
        for (e in 0 until enemyCount) {
            val ec = enemyCells[e]
            if (ec in 0 until cellCount && !enemySideVisited[ec]) {
                enemySideVisited[ec] = true
                bfsQueue[tail++] = ec
            }
        }
        while (head < tail) {
            val cur = bfsQueue[head++]
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (enemySideVisited[nCell]) continue
                if (BotSpaceTimeGrid.blocksMove(grid.terrain[nCell])) continue
                enemySideVisited[nCell] = true
                bfsQueue[tail++] = nCell
            }
        }

        head = 0
        tail = 0
        for (e in 0 until enemyCount) {
            val ec = enemyCells[e]
            if (ec in 0 until cellCount && !enemyOpenVisited[ec]) {
                enemyOpenVisited[ec] = true
                bfsQueue[tail++] = ec
            }
        }
        while (head < tail) {
            val cur = bfsQueue[head++]
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (enemyOpenVisited[nCell]) continue
                if (grid.terrain[nCell] != BotSpaceTimeGrid.TERRAIN_EMPTY) continue
                enemyOpenVisited[nCell] = true
                bfsQueue[tail++] = nCell
            }
        }

        // 2) 从自身出发做完整当前连通域 BFS，并记录全程安全起跳站位
        baseReachable.fill(false, 0, cellCount)
        reachDist.fill(-1, 0, cellCount)
        reachFirstDir.fill(-1, 0, cellCount)
        reachArriveMs.fill(0, 0, cellCount)

        baseReachable[selfCell] = true
        reachDist[selfCell] = 0
        head = 0
        tail = 0
        bfsQueue[tail++] = selfCell
        while (head < tail) {
            val cur = bfsQueue[head++]
            val d = reachDist[cur]
            val curArrive = reachArriveMs[cur]
            val r = cur / cols
            val c = cur % cols
            for (dir in 0 until 4) {
                if (d == 0 && (blockMask and (1 shl dir)) != 0) continue
                val nr = r + BotSpaceTimeGrid.DIR_DR[dir]
                val nc = c + BotSpaceTimeGrid.DIR_DC[dir]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (baseReachable[nCell]) continue
                if (!grid.isPassableAt(nCell, curArrive, canPassBox = false, avoidObstacles = false)) continue
                baseReachable[nCell] = true
                if (!grid.isUnsafeEver(nCell) && (avoidCells == null || !avoidCells[nCell])) {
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
        }

        val separatedByBarrier = enemyCount > 0 && !enemySideVisited[selfCell]
        val openPathBlocked = enemyCount > 0 && !enemyOpenVisited[selfCell]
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

        // 仅在被铁丝网/墙体隔离、或开阔通道受阻、或需要越障救队友/补刀时触发战略跳跃
        if (!separatedByBarrier && !openPathBlocked && !hasUnreachableTrappedAlly && !hasUnreachableTrappedEnemy) {
            return false
        }

        val charges = obs.selfActiveItemCount
        var bestScore = Int.MIN_VALUE
        var bestStandCell = -1
        var bestJumpDir = -1

        for (qIdx in 0 until tail) {
            val standCell = bfsQueue[qIdx]
            val dist = reachDist[standCell]
            if (dist < 0 || grid.isUnsafeEver(standCell)) continue
            val standR = standCell / cols
            val standC = standCell % cols

            for (d in 0 until 4) {
                val dirEnum = BotSpaceTimeGrid.DIR_ENUMS[d]
                val jc = obs.computeSpringJumpCount(standR, standC, dirEnum, charges)
                if (jc <= 0) continue

                val dr = BotSpaceTimeGrid.DIR_DR[d]
                val dc = BotSpaceTimeGrid.DIR_DC[d]
                val landR = standR + dr * (jc + 1)
                val landC = standC + dc * (jc + 1)
                if (landR !in 0 until rows || landC !in 0 until cols) continue
                val landCell = landR * cols + landC

                // 落点必须全程安全且无活跃火焰
                if (grid.isUnsafeEver(landCell) || grid.cellFlameRemMs[landCell] > 0) continue
                // 不要跳进一个 0 出路的死坑（除非能立刻救队友或补刀）
                val landEscapes = grid.countEscapeDirs(landCell, 0, canPassBox = false, avoidObstacles = false)

                var crossedBarbedWire = false
                for (step in 1..jc) {
                    val midCell = (standR + dr * step) * cols + (standC + dc * step)
                    if (grid.terrain[midCell] == BotSpaceTimeGrid.TERRAIN_BARBED_WIRE) {
                        crossedBarbedWire = true
                        break
                    }
                }

                // 检查落点是否直接贴近不可达的受困队友/敌人
                var rescuesTrappedAlly = false
                for (a in 0 until allyCount) {
                    if (allyTrapped[a] && !baseReachable[allyCells[a]]) {
                        val ar = allyCells[a] / cols
                        val ac = allyCells[a] % cols
                        if (abs(ar - landR) + abs(ac - landC) <= 2) {
                            rescuesTrappedAlly = true
                            break
                        }
                    }
                }
                var reachesTrappedEnemy = false
                for (e in 0 until enemyCount) {
                    if (enemyTrapped[e] && !baseReachable[enemyCells[e]]) {
                        val er = enemyCells[e] / cols
                        val ec = enemyCells[e] % cols
                        if (abs(er - landR) + abs(ec - landC) <= 2) {
                            reachesTrappedEnemy = true
                            break
                        }
                    }
                }

                val entersEnemySide = separatedByBarrier && enemySideVisited[landCell]
                val entersEnemyOpen = openPathBlocked && enemyOpenVisited[landCell]
                val entersNewComponent = !baseReachable[landCell]

                if (!entersEnemySide && !entersEnemyOpen && !rescuesTrappedAlly && !reachesTrappedEnemy &&
                    !(crossedBarbedWire && entersNewComponent)
                ) {
                    continue
                }
                if (landEscapes == 0 && !rescuesTrappedAlly && !reachesTrappedEnemy && !entersEnemySide) {
                    continue
                }

                var minEnemyManh = 30
                for (e in 0 until enemyCount) {
                    val er = enemyCells[e] / cols
                    val ec = enemyCells[e] % cols
                    val m = abs(er - landR) + abs(ec - landC)
                    if (m < minEnemyManh) minEnemyManh = m
                }

                var score = 0
                if (entersEnemySide) score += 6_000
                if (entersEnemyOpen) score += 2_200
                if (rescuesTrappedAlly) score += 5_500
                if (reachesTrappedEnemy) score += 4_200
                if (crossedBarbedWire && entersNewComponent) score += 3_600
                score += landEscapes * 120
                score -= dist * 130
                score -= jc * 180
                score -= minEnemyManh * 35

                if (score > bestScore) {
                    bestScore = score
                    bestStandCell = standCell
                    bestJumpDir = d
                }
            }
        }

        if (bestStandCell < 0 || bestJumpDir !in 0..3) return false

        if (bestStandCell == selfCell) {
            outImmediateSpring = true
            outDir = bestJumpDir
            outScore = bestScore
            return true
        }
        val firstDir = reachFirstDir[bestStandCell]
        if (firstDir !in 0..3) return false
        outImmediateSpring = false
        outDir = firstDir
        outScore = bestScore
        return true
    }

    // ========================================================================
    // 4. 飞镖（Dart）—— 远程狙爆敌人 / 精准反事实连锁校验
    // ========================================================================

    /**
     * 扫描当前格四向射线上的首个活跃水泡，经 `simGrid` 反事实模拟验证：
     * - 不伤及自身且不坑队友；
     * - 飞镖提前引爆（含连锁）能覆盖至少一名未受困敌人当前所在格（且较自然引爆显著提速，形成突袭瞬爆）。
     *
     * @return 建议发射方向 `0..3`，无可射目标返回 `-1`。
     */
    fun planDartShotDir(
        obs: BattleObservationView,
        grid: BotSpaceTimeGrid,
        simGrid: BotSpaceTimeGrid,
        selfCell: Int,
        invulnBuckets: Int,
        enemyCells: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
        allyCells: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
    ): Int {
        if (!obs.selfCanUseDartNow || obs.bombCount <= 0 || enemyCount <= 0) return -1
        val rows = grid.rows
        val cols = grid.cols
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val flameMs = obs.flameWindowMs.toInt().coerceIn(100, 1_500)
        val invulnMs = invulnBuckets * BotSpaceTimeGrid.BUCKET_MS

        var bestDir = -1
        var bestScore = Int.MIN_VALUE

        for (d in 0 until 4) {
            val dr = BotSpaceTimeGrid.DIR_DR[d]
            val dc = BotSpaceTimeGrid.DIR_DC[d]
            var r = selfR
            var c = selfC
            var steps = 0
            var hitBombGridIdx = -1

            while (true) {
                r += dr
                c += dc
                steps++
                if (r !in 0 until rows || c !in 0 until cols) break
                val cell = r * cols + c
                val bIdx = grid.bombAtCell[cell]
                if (bIdx >= 0) {
                    hitBombGridIdx = bIdx
                    break
                }
                val t = grid.terrain[cell]
                // 墙与箱子挡住飞镖；铁丝网 (TERRAIN_BARBED_WIRE) 允许飞镖穿透
                if (t == BotSpaceTimeGrid.TERRAIN_WALL || t == BotSpaceTimeGrid.TERRAIN_BOX) break
            }
            if (hitBombGridIdx < 0) continue

            // 从 obs 查出该水泡的真实 bombId 与剩余引信
            val targetCell = grid.bombCell[hitBombGridIdx]
            val targetRow = targetCell / cols
            val targetCol = targetCell % cols
            var targetBombId = -1
            var origRemMs = Int.MAX_VALUE
            for (bi in 0 until obs.bombCount) {
                if (obs.bombRowAt(bi) == targetRow && obs.bombColAt(bi) == targetCol) {
                    targetBombId = obs.bombIdAt(bi)
                    origRemMs = obs.bombRemainingMsAt(bi).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    break
                }
            }
            if (targetBombId < 0) continue

            val rangePx = steps * 40
            val delayMs = (1200 * rangePx / 1000).coerceAtLeast(0)
            // 水泡原本就要立刻自爆时无需浪费飞镖
            if (origRemMs <= delayMs + DART_MIN_ADVANCE_MS) continue

            if (!simGrid.build(obs, detonateBombId = targetBombId, detonateAtMs = delayMs)) continue

            // 1) 严格自身安全护栏：引爆后不能炸到自己
            val checkEndMs = delayMs + flameMs
            if (invulnMs <= checkEndMs && simGrid.isUnsafeMsRange(selfCell, max(0, invulnMs), checkEndMs)) {
                continue
            }

            // 2) 严格队友安全护栏：不能把队友拖入提前火焰
            var hurtsAlly = false
            for (a in 0 until allyCount) {
                val aCell = allyCells[a]
                if (simGrid.isUnsafeMsRange(aCell, delayMs, checkEndMs)) {
                    if (allyTrapped[a] || !grid.isUnsafeMsRange(aCell, delayMs, checkEndMs)) {
                        hurtsAlly = true
                        break
                    }
                }
            }
            if (hurtsAlly) continue

            // 3) 评估对未受困敌人的瞬爆命中收益
            var hitEnemies = 0
            var bonus = 0
            for (e in 0 until enemyCount) {
                if (enemyTrapped[e]) continue
                val eCell = enemyCells[e]
                // 命中窗口覆盖敌人当前格（水柱在 delayMs 爆发，持续 flameMs）
                if (simGrid.isUnsafeMsRange(eCell, delayMs, delayMs + 150)) {
                    hitEnemies++
                    val eEscapes = simGrid.countEscapeDirs(eCell, delayMs / BotSpaceTimeGrid.BUCKET_MS, false, false)
                    if (eEscapes <= 2) bonus += 500
                    if (delayMs <= 350) bonus += 400
                }
            }
            if (hitEnemies == 0) continue

            val score = hitEnemies * 2_000 + bonus - delayMs
            if (score > bestScore) {
                bestScore = score
                bestDir = d
            }
        }
        return bestDir
    }

    private fun estimateJumpDurationMs(fromX: Int, fromY: Int, dstRow: Int, dstCol: Int, dirIdx: Int): Int {
        val dstX = dstCol * 40
        val dstY = dstRow * 40 + 39
        val distPx = max(abs(dstX - fromX), abs(dstY - fromY))
        val baseTicks = ((distPx + 6) / 7).coerceAtLeast(1)
        val totalTicks = if (dirIdx == 1) baseTicks + 2 else baseTicks
        return totalTicks * 30
    }

    companion object {
        private const val NEEDLE_PANIC_MS = 1_500L
        private const val NEEDLE_ALLY_WAIT_MS = 2_500L
        private const val SHIELD_NO_ESCAPE_TRIGGER_MS = 700
        private const val SHIELD_IMMINENT_TRIGGER_MS = 350
        private const val SHIELD_EXISTING_INVULN_SKIP_MS = 450L
        private const val DART_MIN_ADVANCE_MS = 300
    }
}
