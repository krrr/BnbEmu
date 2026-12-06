package bnbemu.server.bot

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.domain.MAX_SESSION_SLOTS
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 基础核心战斗算法的干净零分配实现。
 *
 * 核心决策骨架：
 * 1. [BotSpaceTimeGrid] 82 桶（100ms/桶）连锁 + 火焰前缀和危险图；
 * 2. 多源 BFS 计算到地面良性道具距离（`distToItem`）、到敌方空地距离（`distToEnemy`）、
 *    穿箱加权 Dijkstra（`walkCost`：空地=1、未炸箱=4、将炸箱=1）与安全距离场（`safeDist`）；
 * 3. 时空 BFS 评分（逃生模式 vs 正常模式，权重常数与方向惯性）；
 * 4. 3 秒内安全救受困队友专项时空 BFS；
 * 5. 脚下放泡反事实前瞻（保护队友 + 自身逃生验证 + `200*新炸箱 + 12*敌人压缩格(+40封死) + 40*直击敌` 收益公式）；
 * 6. 像素防卡死方向临时屏蔽（1200ms 黑名单）。
 *
 * - 支持任意棋盘尺寸（不再写死 13×15）
 * - 按 `teamId != selfTeamId` 区分敌友
 * - 全部状态每实例私有、基于虚拟时钟 `obs.nowMs`，完全线程安全、适配高速无头并发评测。
 */
class BasicBotBrain(
    private val replanIntervalMs: Long = 100L,
    private val bombCooldownMs: Long = 500L,
) : BotBrain {
    override val id: String = BRAIN_ID

    private val grid = BotSpaceTimeGrid()
    private val simGrid = BotSpaceTimeGrid()
    private val pushPlanner = BotBoxPushPlanner()
    private val activePlanner = BotActiveItemPlanner()

    // 每实例复用缓冲区（运行期零堆分配）
    private var bufCells = 0
    private var hasGoodItem = BooleanArray(0)
    private var avoidOverwriteItem = BooleanArray(0)
    private var hasAvoidOverwriteItems = false
    private var distToItem = IntArray(0)
    private var distToEnemy = IntArray(0)
    private var walkCost = IntArray(0)
    private var walkVisited = BooleanArray(0)
    private var safeDist = IntArray(0)
    private var cellStaticScore = IntArray(0)
    private var bfsQueue = IntArray(0)
    private var stVisited = ByteArray(0) // cell + cellCount * bucket -> firstDir+1 (6=start)
    private var stQueue = IntArray(0)
    private var cellReached = BooleanArray(0)
    private var candDist = IntArray(0)
    private var candFirstDir = IntArray(0)
    private var candArriveMs = IntArray(0)
    private val topCandCells = IntArray(TOP_BOMB_CANDIDATES)
    private val topCandPriorities = IntArray(TOP_BOMB_CANDIDATES)

    // 敌人 / 队友缓存（上限 8 槽）
    private val enemyCells = IntArray(MAX_SESSION_SLOTS)
    private val enemyTrapped = BooleanArray(MAX_SESSION_SLOTS)
    private val enemySpeedPx = LongArray(MAX_SESSION_SLOTS)
    private val enemyReachBefore = IntArray(MAX_SESSION_SLOTS)
    private var enemyCount = 0

    private val allyCells = IntArray(MAX_SESSION_SLOTS)
    private val allyTrapped = BooleanArray(MAX_SESSION_SLOTS)
    private var allyCount = 0

    // 上一轮决策与节流/防卡死状态
    private var lastDirIdx: Int = -1
    private var plannedMove: BotMoveDirection = BotMoveDirection.NONE
    private var lastPlanAtMs: Long = Long.MIN_VALUE / 4
    private var lastBombAtMs: Long = Long.MIN_VALUE / 4
    private var lastBombCount: Int = -1
    private var lastSelfCell: Int = -1

    // 防卡死检测（对齐 AI_Think 4012..4078）
    private var stallTrackPosX: Int = Int.MIN_VALUE
    private var stallTrackPosY: Int = Int.MIN_VALUE
    private var stallTrackSinceMs: Long = 0L
    private var stallTrackDir: Int = -1
    private var blockedCell: Int = -1
    private var blockedDir: Int = -1
    private var blockedUntilMs: Long = 0L

    // ScoreCells 返回槽（零装箱）
    private var scFound: Boolean = false
    private var scBestDir: Int = -1 // -1=原地, 0..3=方向
    private var scFallbackDir: Int = -1
    private var scVisitedCells: Int = 0
    private var scBestScore: Int = Int.MIN_VALUE

    override fun reset() {
        lastDirIdx = -1
        plannedMove = BotMoveDirection.NONE
        lastPlanAtMs = Long.MIN_VALUE / 4
        lastBombAtMs = Long.MIN_VALUE / 4
        lastBombCount = -1
        lastSelfCell = -1
        stallTrackPosX = Int.MIN_VALUE
        stallTrackPosY = Int.MIN_VALUE
        stallTrackSinceMs = 0L
        stallTrackDir = -1
        blockedCell = -1
        blockedDir = -1
        blockedUntilMs = 0L
        pushPlanner.reset()
        activePlanner.reset()
    }

    override fun decideRoom(obs: BotRoomObservation): BotRoomIntent =
        if (!obs.selfReady) BotRoomIntent(ready = true) else BotRoomIntent()

    override fun decideBattle(obs: BattleObservationView): BotBattleIntent {
        if (!obs.selfHasSeat || !obs.selfIsAlive) {
            plannedMove = BotMoveDirection.NONE
            return IDLE_INTENT
        }
        if (obs.selfIsTrapped) {
            plannedMove = BotMoveDirection.NONE
            if (activePlanner.shouldUseNeedle(obs)) {
                lastPlanAtMs = Long.MIN_VALUE / 4
                return USE_ITEM_NO_MOVE_INTENT
            }
            return IDLE_INTENT
        }
        if (obs.selfIsSpringJumping) {
            plannedMove = BotMoveDirection.NONE
            return IDLE_INTENT
        }

        val rows = obs.boardRows
        val cols = obs.boardCols
        val cellCount = rows * cols
        if (cellCount <= 0) return IDLE_INTENT
        ensureBuffers(cellCount)

        val selfRow = obs.selfGridRow
        val selfCol = obs.selfGridCol
        if (!obs.inBounds(selfRow, selfCol)) return IDLE_INTENT
        val selfCell = selfRow * cols + selfCol
        val nowMs = obs.nowMs

        // 防卡死检测
        updateStallDetector(obs, selfCell, nowMs)

        // 节流：若未满 replanIntervalMs 且世界未明显变化（格子未变、泡数未变、脚下与前方无突发危险），沿用上轮移动方向
        val frontDangerImminent = if (plannedMove != BotMoveDirection.NONE) {
            val fr = selfRow + plannedMove.dy
            val fc = selfCol + plannedMove.dx
            obs.inBounds(fr, fc) && obs.dangerAt(fr, fc) in 0..900
        } else {
            false
        }
        val needReplan = nowMs - lastPlanAtMs >= replanIntervalMs ||
            selfCell != lastSelfCell ||
            obs.bombCount != lastBombCount ||
            obs.dangerAt(selfRow, selfCol) in 0..800 ||
            frontDangerImminent

        if (!needReplan) {
            return cachedIntent(plannedMove, placeBomb = false)
        }

        if (!grid.build(obs)) {
            return IDLE_INTENT
        }

        lastPlanAtMs = nowMs
        lastSelfCell = selfCell
        lastBombCount = obs.bombCount

        // 1) 收集敌方 / 队友，先算穿箱 WalkCost 以便识别铁丝网隔断并保护弹簧鞋单口袋
        collectEntities(obs, cols)
        computeEnemyDistBfs(cols, cellCount)
        computeWalkCostDijkstra(grid, cols, cellCount, allowBarbedWire = false)
        val separatedByBarrier = enemyCount > 0 && walkCost[selfCell] >= INF_WALK_COST
        val allowWireWalk = separatedByBarrier && obs.selfActiveItemKind == ActiveItemKind.SPRING && obs.selfActiveItemCount > 0
        if (allowWireWalk) {
            // 持有弹簧鞋且被铁丝网隔离时，允许 WalkCost 穿透铁丝网引导 Bot 直奔铁丝网边炸开阻挡箱并起跳
            computeWalkCostDijkstra(grid, cols, cellCount, allowBarbedWire = true)
        }
        collectGoodItems(obs, cols, cellCount, separatedByBarrier)

        // 2) 多源 BFS：道具距离、安全距离场
        val canPassBox = obs.selfCanPassBox
        computeItemDistBfs(cols, cellCount)
        computeSafeDistBfs(grid, cols, cellCount, canPassBox)

        // 3) 基准时空评分
        val selfDangerNow = grid.isUnsafeEver(selfCell)
        val stepMs = BotSpaceTimeGrid.stepTimeMs(obs.selfSpeedPxPerSec)
        val selfPosX = obs.selfPosX
        val selfPosY = obs.selfPosY
        val selfSpeedPx = obs.selfSpeedPxPerSec
        val invulnBuckets = (obs.selfInvulnRemainingMs.toInt() / BotSpaceTimeGrid.BUCKET_MS).coerceIn(0, 15)
        val canPlaceBomb = obs.selfCanPlaceBombNow && (nowMs - lastBombAtMs >= bombCooldownMs)
        val blockMask = if (nowMs < blockedUntilMs && blockedCell == selfCell && blockedDir in 0..3) {
            1 shl blockedDir
        } else {
            0
        }

        var baseFound = runScoreCells(
            g = grid,
            startCell = selfCell,
            stepMs = stepMs,
            startPosX = selfPosX,
            startPosY = selfPosY,
            speedPx = selfSpeedPx,
            minBucket = 0,
            maxBucket = MAX_SEARCH_BUCKET,
            requireEscapeAtEnd = false,
            scoringMode = true,
            inDangerMode = selfDangerNow,
            invulnBuckets = invulnBuckets,
            canPassBox = canPassBox,
            canPlaceBombFlag = canPlaceBomb,
            bombPower = obs.selfBombPower,
            prevDirIdx = lastDirIdx,
            startBlockedMask = blockMask,
            avoidOverwrite = hasAvoidOverwriteItems,
        )
        if (!baseFound && hasAvoidOverwriteItems) {
            baseFound = runScoreCells(
                g = grid,
                startCell = selfCell,
                stepMs = stepMs,
                startPosX = selfPosX,
                startPosY = selfPosY,
                speedPx = selfSpeedPx,
                minBucket = 0,
                maxBucket = MAX_SEARCH_BUCKET,
                requireEscapeAtEnd = false,
                scoringMode = true,
                inDangerMode = selfDangerNow,
                invulnBuckets = invulnBuckets,
                canPassBox = canPassBox,
                canPlaceBombFlag = canPlaceBomb,
                bombPower = obs.selfBombPower,
                prevDirIdx = lastDirIdx,
                startBlockedMask = blockMask,
                avoidOverwrite = false,
            )
        }
        var chosenDir = if (baseFound) scBestDir else scFallbackDir
        var shouldUseActiveItem = false
        var activeItemDirIdx = -1

        if (!baseFound && selfDangerNow) {
            val immediateSafeEmerg = pickEmergencyEscapeDir(
                g = grid,
                selfCell = selfCell,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfSpeedPx = selfSpeedPx,
                canPassBox = canPassBox,
                blockMask = blockMask,
                onlyImmediateSafe = true,
            )
            if (immediateSafeEmerg in 0..3) {
                chosenDir = immediateSafeEmerg
            } else {
                val springEscapeDir = activePlanner.planEmergencySpringDir(
                    obs = obs,
                    grid = grid,
                    selfCell = selfCell,
                    invulnBuckets = invulnBuckets,
                )
                if (springEscapeDir in 0..3) {
                    shouldUseActiveItem = true
                    activeItemDirIdx = springEscapeDir
                    chosenDir = -1
                } else {
                    val pushEscape = pushPlanner.planEmergencyPushDir(
                        obs = obs,
                        grid = grid,
                        simGrid = simGrid,
                        selfCell = selfCell,
                        selfPosX = selfPosX,
                        selfPosY = selfPosY,
                        selfSpeedPx = selfSpeedPx,
                        stepMs = stepMs,
                        invulnBuckets = invulnBuckets,
                        blockMask = blockMask,
                    )
                    if (pushEscape in 0..3) {
                        chosenDir = pushEscape
                    } else if (chosenDir < 0) {
                        val emerg = pickEmergencyEscapeDir(
                            g = grid,
                            selfCell = selfCell,
                            selfPosX = selfPosX,
                            selfPosY = selfPosY,
                            selfSpeedPx = selfSpeedPx,
                            canPassBox = canPassBox,
                            blockMask = blockMask,
                            onlyImmediateSafe = false,
                        )
                        if (emerg in 0..3) {
                            chosenDir = emerg
                        }
                    }
                }
            }
        }
        if (!shouldUseActiveItem && activePlanner.shouldActivateShield(
                obs = obs,
                grid = grid,
                selfCell = selfCell,
                selfDangerNow = selfDangerNow,
                baseFound = baseFound,
                chosenDir = chosenDir,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfSpeedPx = selfSpeedPx,
            )
        ) {
            shouldUseActiveItem = true
            activeItemDirIdx = -1
        }
        var shouldPlaceBomb = false

        // 4) 若当前安全且有受困队友，优先尝试 3 秒内安全救人专项 BFS
        var rescuing = false
        if (!selfDangerNow && baseFound && hasTrappedAlly()) {
            val rescueDir = searchRescueAllyDir(
                g = grid,
                startCell = selfCell,
                stepMs = stepMs,
                startPosX = selfPosX,
                startPosY = selfPosY,
                speedPx = selfSpeedPx,
                canPassBox = canPassBox,
                startBlockedMask = blockMask,
            )
            if (rescueDir >= -1) {
                chosenDir = rescueDir
                rescuing = true
            }
        }

        // 5) 放泡反事实前瞻（修补封路避险槽与多耐久箱剪枝）
        val walkCostBefore = walkCost[selfCell]
        val hasOpenPathToEnemy = distToEnemy[selfCell] < INF_DIST && hasUntrappedEnemy()
        val grabbingNearbySpring = separatedByBarrier && obs.selfActiveItemKind != ActiveItemKind.SPRING &&
            distToItem[selfCell] in 1..4
        if (!rescuing && !selfDangerNow && !grabbingNearbySpring && canPlaceBomb && grid.bombAtCell[selfCell] < 0) {
            val fuseMs = (obs.bombFuseMs.toInt() - 200).coerceAtLeast(400)
            val horizonBucket = ((fuseMs + obs.flameWindowMs.toInt() + 99) / BotSpaceTimeGrid.BUCKET_MS + 1)
                .coerceAtMost(MAX_SEARCH_BUCKET)

            // 记录放泡前各敌人的可达格数（用于计算压缩量）
            for (i in 0 until enemyCount) {
                if (!enemyTrapped[i]) {
                    val eStep = BotSpaceTimeGrid.stepTimeMs(enemySpeedPx[i])
                    runScoreCells(
                        g = grid,
                        startCell = enemyCells[i],
                        stepMs = eStep,
                        startPosX = -1,
                        startPosY = -1,
                        speedPx = enemySpeedPx[i],
                        minBucket = horizonBucket,
                        maxBucket = horizonBucket,
                        requireEscapeAtEnd = false,
                        scoringMode = false,
                        inDangerMode = false,
                        invulnBuckets = 0,
                        canPassBox = false,
                        canPlaceBombFlag = false,
                        bombPower = 1,
                        prevDirIdx = -1,
                        startBlockedMask = 0,
                    )
                    enemyReachBefore[i] = scVisitedCells
                } else {
                    enemyReachBefore[i] = 0
                }
            }

            val simOk = simGrid.build(
                obs = obs,
                extraCell1 = selfCell,
                extraPower1 = obs.selfBombPower,
                extraFuseMs1 = fuseMs,
                extraOwner1 = obs.selfSlotId,
            )
            if (simOk) {
                val newBombIdx = simGrid.bombCount - 1
                computeSafeDistBfs(simGrid, cols, cellCount, canPassBox)

                // 5a) 保护队友及关键地面弹簧鞋：若新泡会烧毁过河所需的地面弹簧鞋或坑杀队友则放弃
                var hurtsAlly = wouldBurnCriticalGroundItem(obs, simGrid, cols, newBombIdx, separatedByBarrier)
                if (!hurtsAlly) for (i in 0 until allyCount) {
                    val aCell = allyCells[i]
                    val hitByNew = isAffectedByNewBomb(grid, simGrid, aCell, newBombIdx)
                    if (!hitByNew) continue
                    if (allyTrapped[i]) {
                        hurtsAlly = true
                        break
                    }
                    val allyOk = runScoreCells(
                        g = simGrid,
                        startCell = aCell,
                        stepMs = max(stepMs, 300),
                        startPosX = -1,
                        startPosY = -1,
                        speedPx = DEFAULT_ALLY_SPEED_PX_PER_SEC,
                        minBucket = horizonBucket,
                        maxBucket = MAX_SEARCH_BUCKET,
                        requireEscapeAtEnd = true,
                        scoringMode = false,
                        inDangerMode = true,
                        invulnBuckets = 0,
                        canPassBox = false,
                        canPlaceBombFlag = false,
                        bombPower = 1,
                        prevDirIdx = -1,
                        startBlockedMask = 0,
                    )
                    if (!allyOk) {
                        hurtsAlly = true
                        break
                    }
                }

                // 5b) 自身逃生验证
                if (!hurtsAlly) {
                    val selfCanEscape = runScoreCells(
                        g = simGrid,
                        startCell = selfCell,
                        stepMs = stepMs,
                        startPosX = selfPosX,
                        startPosY = selfPosY,
                        speedPx = selfSpeedPx,
                        minBucket = 0,
                        maxBucket = MAX_SEARCH_BUCKET,
                        requireEscapeAtEnd = true,
                        scoringMode = true,
                        inDangerMode = true,
                        invulnBuckets = invulnBuckets,
                        canPassBox = canPassBox,
                        canPlaceBombFlag = false,
                        bombPower = obs.selfBombPower,
                        prevDirIdx = lastDirIdx,
                        startBlockedMask = blockMask,
                        avoidOverwrite = hasAvoidOverwriteItems,
                    )
                    if (selfCanEscape) {
                        val escapeDir = scBestDir

                        // 统计新炸毁箱数与多耐久箱受击数
                        var newBoxes = 0
                        var chippedBoxes = 0
                        for (c in 0 until cellCount) {
                            if (simGrid.terrain[c] == BotSpaceTimeGrid.TERRAIN_BOX) {
                                if (simGrid.boxDestroyMs[c] < grid.boxDestroyMs[c]) {
                                    newBoxes++
                                } else if (simGrid.simBoxHp[c] < grid.simBoxHp[c]) {
                                    chippedBoxes++
                                }
                            }
                        }
                        val boxHits = newBoxes + chippedBoxes

                        // 统计敌人可达格压缩量与直接覆盖数
                        var enemyCompress = 0
                        var directHits = 0
                        for (i in 0 until enemyCount) {
                            if (enemyTrapped[i]) continue
                            val eCell = enemyCells[i]
                            val eStep = BotSpaceTimeGrid.stepTimeMs(enemySpeedPx[i])
                            runScoreCells(
                                g = simGrid,
                                startCell = eCell,
                                stepMs = eStep,
                                startPosX = -1,
                                startPosY = -1,
                                speedPx = enemySpeedPx[i],
                                minBucket = horizonBucket,
                                maxBucket = horizonBucket,
                                requireEscapeAtEnd = false,
                                scoringMode = false,
                                inDangerMode = false,
                                invulnBuckets = 0,
                                canPassBox = false,
                                canPlaceBombFlag = false,
                                bombPower = 1,
                                prevDirIdx = -1,
                                startBlockedMask = 0,
                            )
                            val after = scVisitedCells
                            val before = enemyReachBefore[i]
                            val delta = (before - after).coerceAtLeast(0)
                            enemyCompress += delta
                            if (before > 0 && after == 0) {
                                enemyCompress += 40
                            }
                            if (simGrid.isCellHitByBomb(eCell, newBombIdx)) {
                                directHits++
                            }
                        }

                        // 剪枝：若已有通敌路径且无战斗压迫则不盲炸箱；
                        // 若仍处于封路状态且炸的是侧边避险箱/多耐久箱（未直接降低 walkCost），降权放行而非清零，防止口袋死锁
                        var effBoxes = newBoxes
                        var sideAlcoveBoxes = chippedBoxes
                        if (boxHits > 0 && enemyCompress == 0 && directHits == 0) {
                            var reducesWalkCost = newBoxes > 0
                            if (reducesWalkCost && walkCostBefore < INF_WALK_COST) {
                                computeWalkCostDijkstra(
                                    simGrid,
                                    cols,
                                    cellCount,
                                    allowBarbedWire = allowWireWalk,
                                )
                                if (walkCost[selfCell] >= walkCostBefore) {
                                    reducesWalkCost = false
                                }
                            }
                            if (hasOpenPathToEnemy) {
                                effBoxes = 0
                                sideAlcoveBoxes = 0
                            } else if (!reducesWalkCost) {
                                effBoxes = 0
                                sideAlcoveBoxes = boxHits
                            }
                        }

                        val bombScore = 200 * effBoxes + 60 * sideAlcoveBoxes + 12 * enemyCompress + 40 * directHits
                        if (bombScore > 0) {
                            shouldPlaceBomb = true
                            chosenDir = escapeDir
                            lastBombAtMs = nowMs
                        }
                    }
                }
            }
        }

        // 5.5) 移动-再放泡规划（Move-Then-Bomb）：破解“安全中心格放泡必死、唯一合法放泡格在 1..6 步外”的互锁
        val sealedNeedBreakout = !hasOpenPathToEnemy && obs.selfActiveBombs == 0 && distToItem[selfCell] == INF_DIST
        if (!rescuing && !selfDangerNow && canPlaceBomb && !shouldPlaceBomb && !hasOpenPathToEnemy &&
            (chosenDir < 0 || sealedNeedBreakout)
        ) {
            val moveToBombDir = planMoveToBombSite(
                obs = obs,
                selfCell = selfCell,
                stepMs = stepMs,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfSpeedPx = selfSpeedPx,
                canPassBox = canPassBox,
                invulnBuckets = invulnBuckets,
                blockMask = blockMask,
                walkCostBefore = walkCostBefore,
                allowBarbedWire = allowWireWalk,
                separatedByBarrier = separatedByBarrier,
            )
            if (moveToBombDir in 0..3) {
                chosenDir = moveToBombDir
            }
        }

        // 5.6) 主动推可移动箱子规划（仅在真正锁闭困局、受困目标破壁或无路兜底时触发，避免干扰正常走位）
        if (!rescuing && !selfDangerNow && !shouldPlaceBomb && !canPassBox && grid.movableBoxCount > 0) {
            var hasTrappedTarget = hasTrappedAlly()
            if (!hasTrappedTarget) {
                for (e in 0 until enemyCount) {
                    if (enemyTrapped[e]) {
                        hasTrappedTarget = true
                        break
                    }
                }
            }
            if (chosenDir < 0 || !hasOpenPathToEnemy || hasTrappedTarget) {
                val pushFound = pushPlanner.planPushBox(
                    obs = obs,
                    grid = grid,
                    simGrid = simGrid,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    selfSpeedPx = selfSpeedPx,
                    stepMs = stepMs,
                    blockMask = blockMask,
                    hasOpenPathToEnemy = hasOpenPathToEnemy,
                    enemyCells = enemyCells,
                    enemyTrapped = enemyTrapped,
                    enemyCount = enemyCount,
                    allyCells = allyCells,
                    allyTrapped = allyTrapped,
                    allyCount = allyCount,
                    walkCostBefore = walkCostBefore,
                    hasChosenMove = chosenDir >= 0,
                )
                if (pushFound) {
                    chosenDir = pushPlanner.outFirstDir
                }
            }
        }

        // 5.7) 主动道具进攻与跨障规划（飞镖狙爆 + 弹簧鞋跨越 Camp 铁丝网/隔离障）
        if (!selfDangerNow && !shouldUseActiveItem) {
            if (obs.selfCanUseDartNow && obs.bombCount > 0) {
                val dartDir = activePlanner.planDartShotDir(
                    obs = obs,
                    grid = grid,
                    simGrid = simGrid,
                    selfCell = selfCell,
                    invulnBuckets = invulnBuckets,
                    enemyCells = enemyCells,
                    enemyTrapped = enemyTrapped,
                    enemyCount = enemyCount,
                    allyCells = allyCells,
                    allyTrapped = allyTrapped,
                    allyCount = allyCount,
                )
                if (dartDir in 0..3) {
                    shouldUseActiveItem = true
                    activeItemDirIdx = dartDir
                }
            }

            if (!shouldUseActiveItem && !rescuing && (!shouldPlaceBomb || separatedByBarrier) &&
                obs.selfActiveItemKind == ActiveItemKind.SPRING && obs.selfActiveItemCount > 0
            ) {
                val springFound = activePlanner.planStrategicSpringCrossing(
                    obs = obs,
                    grid = grid,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    selfSpeedPx = selfSpeedPx,
                    stepMs = stepMs,
                    blockMask = blockMask,
                    enemyCells = enemyCells,
                    enemyTrapped = enemyTrapped,
                    enemyCount = enemyCount,
                    allyCells = allyCells,
                    allyTrapped = allyTrapped,
                    allyCount = allyCount,
                    avoidCells = if (hasAvoidOverwriteItems) avoidOverwriteItem else null,
                )
                if (springFound) {
                    if (activePlanner.outImmediateSpring) {
                        shouldPlaceBomb = false
                        shouldUseActiveItem = true
                        activeItemDirIdx = activePlanner.outDir
                        chosenDir = -1
                    } else if (separatedByBarrier || (!shouldPlaceBomb && activePlanner.outScore >= 3_500)) {
                        shouldPlaceBomb = false
                        chosenDir = activePlanner.outDir
                    }
                }
            }
        }

        if (chosenDir in 0..3) {
            lastDirIdx = chosenDir
            plannedMove = BotSpaceTimeGrid.DIR_ENUMS[chosenDir]
        } else {
            plannedMove = BotMoveDirection.NONE
        }

        if (shouldUseActiveItem) {
            lastPlanAtMs = Long.MIN_VALUE / 4
            val itemDir = if (activeItemDirIdx in 0..3) BotSpaceTimeGrid.DIR_ENUMS[activeItemDirIdx] else BotMoveDirection.NONE
            return cachedActiveIntent(plannedMove, shouldPlaceBomb, itemDir)
        }
        return cachedIntent(plannedMove, shouldPlaceBomb)
    }

    private fun ensureBuffers(cellCount: Int) {
        if (bufCells >= cellCount) return
        bufCells = cellCount
        hasGoodItem = BooleanArray(cellCount)
        avoidOverwriteItem = BooleanArray(cellCount)
        distToItem = IntArray(cellCount)
        distToEnemy = IntArray(cellCount)
        walkCost = IntArray(cellCount)
        walkVisited = BooleanArray(cellCount)
        safeDist = IntArray(cellCount)
        cellStaticScore = IntArray(cellCount)
        bfsQueue = IntArray(cellCount)
        cellReached = BooleanArray(cellCount)
        candDist = IntArray(cellCount)
        candFirstDir = IntArray(cellCount)
        candArriveMs = IntArray(cellCount)
        val stSize = cellCount * (MAX_SEARCH_BUCKET + 1)
        stVisited = ByteArray(stSize)
        stQueue = IntArray(stSize)
    }

    private fun updateStallDetector(obs: BattleObservationView, selfCell: Int, nowMs: Long) {
        val curDir = BotSpaceTimeGrid.dirToIndex(plannedMove)
        if (curDir < 0) {
            stallTrackDir = -1
            stallTrackPosX = obs.selfPosX
            stallTrackPosY = obs.selfPosY
            stallTrackSinceMs = nowMs
            return
        }
        val movedPx = abs(obs.selfPosX - stallTrackPosX) + abs(obs.selfPosY - stallTrackPosY)
        if (curDir != stallTrackDir || movedPx >= 2) {
            stallTrackDir = curDir
            stallTrackPosX = obs.selfPosX
            stallTrackPosY = obs.selfPosY
            stallTrackSinceMs = nowMs
            return
        }
        val spd = obs.selfSpeedPxPerSec.coerceAtLeast(60L)
        var thresholdMs = ((40_000L / spd) + 150L).coerceIn(300L, 700L)
        if (pushPlanner.isActivePushInProgress(obs, obs.selfGridRow, obs.selfGridCol, curDir)) {
            thresholdMs = max(thresholdMs, obs.boxPushHoldMs + 500L)
        }
        if (nowMs - stallTrackSinceMs >= thresholdMs) {
            blockedCell = selfCell
            blockedDir = curDir
            blockedUntilMs = nowMs + 1_200L
            lastPlanAtMs = nowMs - replanIntervalMs
            stallTrackSinceMs = nowMs
        }
    }

    private fun collectEntities(obs: BattleObservationView, cols: Int) {
        enemyCount = 0
        allyCount = 0
        val selfSlot = obs.selfSlotId
        val selfTeam = obs.selfTeamId
        for (slot in 0 until MAX_SESSION_SLOTS) {
            if (slot == selfSlot || !obs.slotHasSeat(slot) || !obs.slotIsAlive(slot)) continue
            val r = obs.slotGridRow(slot)
            val c = obs.slotGridCol(slot)
            if (!obs.inBounds(r, c)) continue
            val cell = r * cols + c
            if (obs.slotTeamId(slot) == selfTeam) {
                allyCells[allyCount] = cell
                allyTrapped[allyCount] = obs.slotIsTrapped(slot)
                allyCount++
            } else {
                enemyCells[enemyCount] = cell
                enemyTrapped[enemyCount] = obs.slotIsTrapped(slot)
                enemySpeedPx[enemyCount] = obs.slotSpeedPxPerSec(slot)
                enemyCount++
            }
        }
    }

    private fun collectGoodItems(
        obs: BattleObservationView,
        cols: Int,
        cellCount: Int,
        separatedByBarrier: Boolean,
    ) {
        hasGoodItem.fill(false, 0, cellCount)
        avoidOverwriteItem.fill(false, 0, cellCount)
        hasAvoidOverwriteItems = false
        if (obs.selfCannotEatItem) return
        val heldKind = obs.selfActiveItemKind
        val heldCount = obs.selfActiveItemCount
        val n = obs.groundItemCount

        // 若被铁丝网隔离且尚未持有弹簧鞋、场上已有地面弹簧鞋，则优先锁定弹簧鞋直奔过河
        var preferOnlySpring = false
        if (separatedByBarrier && heldKind != ActiveItemKind.SPRING) {
            for (i in 0 until n) {
                if (obs.groundItemCategoryAt(i) == BattleItemCategory.SPRING) {
                    val r = obs.groundItemRowAt(i)
                    val c = obs.groundItemColAt(i)
                    if (obs.inBounds(r, c) && grid.terrain[r * cols + c] == BotSpaceTimeGrid.TERRAIN_EMPTY) {
                        preferOnlySpring = true
                        break
                    }
                }
            }
        }

        for (i in 0 until n) {
            val r = obs.groundItemRowAt(i)
            val c = obs.groundItemColAt(i)
            if (!obs.inBounds(r, c)) continue
            val cell = r * cols + c
            if (grid.terrain[cell] != BotSpaceTimeGrid.TERRAIN_EMPTY) continue

            val cat = obs.groundItemCategoryAt(i)
            val itemType = obs.groundItemTypeAt(i)
            val groundKind = BattleAttrCatalog.activeItemKind(itemType)
            val overwritesCriticalSpring = separatedByBarrier && heldKind == ActiveItemKind.SPRING && heldCount > 0 &&
                ((BattleAttrCatalog.isPocketActiveItem(itemType) && groundKind != ActiveItemKind.SPRING) ||
                    cat == BattleItemCategory.VEHICLE)
            val overwritesWithUnsupported = heldKind in SUPPORTED_ACTIVE_KINDS && heldCount > 0 &&
                groundKind == ActiveItemKind.OTHER
            if (overwritesCriticalSpring || overwritesWithUnsupported) {
                avoidOverwriteItem[cell] = true
                hasAvoidOverwriteItems = true
                continue
            }
            if (cat == BattleItemCategory.OTHER || cat == BattleItemCategory.LUCCI) continue
            if (preferOnlySpring && cat != BattleItemCategory.SPRING) continue
            hasGoodItem[cell] = true
        }
    }

    private fun hasTrappedAlly(): Boolean {
        for (i in 0 until allyCount) if (allyTrapped[i]) return true
        return false
    }

    private fun hasUntrappedEnemy(): Boolean {
        for (i in 0 until enemyCount) if (!enemyTrapped[i]) return true
        return false
    }

    private fun computeItemDistBfs(cols: Int, cellCount: Int) {
        distToItem.fill(INF_DIST, 0, cellCount)
        var head = 0
        var tail = 0
        for (c in 0 until cellCount) {
            if (hasGoodItem[c] && grid.terrain[c] == BotSpaceTimeGrid.TERRAIN_EMPTY) {
                distToItem[c] = 0
                bfsQueue[tail++] = c
            }
        }
        val rows = grid.rows
        while (head < tail) {
            val cur = bfsQueue[head++]
            val nd = distToItem[cur] + 1
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (grid.terrain[nCell] == BotSpaceTimeGrid.TERRAIN_EMPTY && distToItem[nCell] == INF_DIST) {
                    distToItem[nCell] = nd
                    bfsQueue[tail++] = nCell
                }
            }
        }
    }

    private fun computeEnemyDistBfs(cols: Int, cellCount: Int) {
        distToEnemy.fill(INF_DIST, 0, cellCount)
        var head = 0
        var tail = 0
        for (i in 0 until enemyCount) {
            val ec = enemyCells[i]
            if (distToEnemy[ec] != 0) {
                distToEnemy[ec] = 0
                bfsQueue[tail++] = ec
            }
        }
        val rows = grid.rows
        while (head < tail) {
            val cur = bfsQueue[head++]
            val nd = distToEnemy[cur] + 1
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (grid.terrain[nCell] == BotSpaceTimeGrid.TERRAIN_EMPTY && distToEnemy[nCell] == INF_DIST) {
                    distToEnemy[nCell] = nd
                    bfsQueue[tail++] = nCell
                }
            }
        }
    }

    private fun computeWalkCostDijkstra(
        g: BotSpaceTimeGrid,
        cols: Int,
        cellCount: Int,
        allowBarbedWire: Boolean = false,
    ) {
        walkCost.fill(INF_WALK_COST, 0, cellCount)
        walkVisited.fill(false, 0, cellCount)
        for (i in 0 until enemyCount) {
            walkCost[enemyCells[i]] = 0
        }
        val rows = g.rows
        for (iter in 0 until cellCount) {
            var u = -1
            var best = INF_WALK_COST
            for (c in 0 until cellCount) {
                if (!walkVisited[c] && walkCost[c] < best) {
                    best = walkCost[c]
                    u = c
                }
            }
            if (u < 0) break
            walkVisited[u] = true
            val stepCost = when {
                g.terrain[u] == BotSpaceTimeGrid.TERRAIN_BARBED_WIRE -> 6
                g.terrain[u] == BotSpaceTimeGrid.TERRAIN_BOX && g.boxDestroyMs[u] == BotSpaceTimeGrid.INF_TIME -> 4
                else -> 1
            }
            val r = u / cols
            val c = u % cols
            val cand = best + stepCost
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val v = nr * cols + nc
                val tv = g.terrain[v]
                val blocked = if (allowBarbedWire) tv == BotSpaceTimeGrid.TERRAIN_WALL else BotSpaceTimeGrid.blocksMove(tv)
                if (!blocked && cand < walkCost[v]) {
                    walkCost[v] = cand
                }
            }
        }
    }

    private fun computeSafeDistBfs(g: BotSpaceTimeGrid, cols: Int, cellCount: Int, canPassBox: Boolean) {
        safeDist.fill(INF_DIST, 0, cellCount)
        var head = 0
        var tail = 0
        for (c in 0 until cellCount) {
            if (g.terrain[c] == BotSpaceTimeGrid.TERRAIN_EMPTY &&
                !g.isUnsafeBucketRange(c, 0, 2) &&
                g.countEscapeDirs(c, 0, canPassBox, avoidObstacles = false) >= 3
            ) {
                safeDist[c] = 0
                bfsQueue[tail++] = c
            }
        }
        val rows = g.rows
        while (head < tail) {
            val cur = bfsQueue[head++]
            val nd = safeDist[cur] + 1
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (safeDist[nCell] != INF_DIST) continue
                if (g.terrain[nCell] != BotSpaceTimeGrid.TERRAIN_EMPTY && !canPassBox) continue
                if (BotSpaceTimeGrid.blocksMove(g.terrain[nCell])) continue
                if (g.bombAtCell[nCell] >= 0) continue
                safeDist[nCell] = nd
                bfsQueue[tail++] = nCell
            }
        }
    }

    private fun buildStaticScores(g: BotSpaceTimeGrid, canPlaceBombFlag: Boolean, bombPower: Int) {
        val rows = g.rows
        val cols = g.cols
        val cellCount = g.cellCount
        val safeMargin = if (bombPower < 2) 2 else 1

        for (cell in 0 until cellCount) {
            val r = cell / cols
            val c = cell % cols

            var minEnemyManh = 1000
            var trappedChaseBonus = 0
            var lineAimBonus = 0

            for (i in 0 until enemyCount) {
                val ec = enemyCells[i]
                val er = ec / cols
                val ecol = ec % cols
                val manh = abs(r - er) + abs(c - ecol)
                if (manh < minEnemyManh) minEnemyManh = manh
                if (enemyTrapped[i]) {
                    val bonus = 3000 - 180 * manh
                    if (bonus > trappedChaseBonus) trappedChaseBonus = bonus
                } else if (manh in 2..bombPower && (r == er || c == ecol)) {
                    // 直线无阻挡瞄准加成（+90）
                    if (isClearLine(g, r, c, er, ecol)) {
                        lineAimBonus = 90
                    }
                }
            }

            var minBoxManh = 1000
            if (canPlaceBombFlag) {
                for (bc in 0 until cellCount) {
                    if (g.terrain[bc] == BotSpaceTimeGrid.TERRAIN_BOX && g.boxDestroyMs[bc] == BotSpaceTimeGrid.INF_TIME) {
                        val manh = abs(r - bc / cols) + abs(c - bc % cols)
                        if (manh < minBoxManh) minBoxManh = manh
                    }
                }
            }

            var score = 0
            if (minEnemyManh <= 999) {
                val d = if (distToEnemy[cell] < INF_DIST) distToEnemy[cell] else walkCost[cell]
                if (d < INF_WALK_COST) {
                    score += 4000 - 300 * d
                }
            }

            val itemD = distToItem[cell]
            if (itemD < INF_DIST) {
                var itemBonus = 2600 - 300 * itemD
                if ((itemD == 4 || itemD == 5) && minEnemyManh < 1000) {
                    itemBonus = 900
                }
                score += itemBonus
            }

            if (trappedChaseBonus > 0) {
                score += trappedChaseBonus
            } else if (minEnemyManh < safeMargin) {
                score -= 220 * (safeMargin - minEnemyManh)
            }

            score += lineAimBonus
            if (canPlaceBombFlag && minBoxManh <= 999) {
                score += 500 - 30 * minBoxManh
            }
            cellStaticScore[cell] = score
        }
    }

    private fun isClearLine(g: BotSpaceTimeGrid, r0: Int, c0: Int, r1: Int, c1: Int): Boolean {
        val dr = (r1 - r0).coerceIn(-1, 1)
        val dc = (c1 - c0).coerceIn(-1, 1)
        var r = r0 + dr
        var c = c0 + dc
        while (r != r1 || c != c1) {
            val idx = r * g.cols + c
            if (g.terrain[idx] != BotSpaceTimeGrid.TERRAIN_EMPTY) return false
            r += dr
            c += dc
        }
        return true
    }

    /**
     * 核心时空 BFS `AI_ScoreCells`（零分配）。
     * 状态压缩为 `state = cell + cellCount * bucket`。
     */
    private fun runScoreCells(
        g: BotSpaceTimeGrid,
        startCell: Int,
        stepMs: Int,
        startPosX: Int,
        startPosY: Int,
        speedPx: Long,
        minBucket: Int,
        maxBucket: Int,
        requireEscapeAtEnd: Boolean,
        scoringMode: Boolean,
        inDangerMode: Boolean,
        invulnBuckets: Int,
        canPassBox: Boolean,
        canPlaceBombFlag: Boolean,
        bombPower: Int,
        prevDirIdx: Int,
        startBlockedMask: Int,
        startBucket: Int = 0,
        avoidOverwrite: Boolean = false,
    ): Boolean {
        scFound = false
        scBestDir = -1
        scFallbackDir = -1
        scVisitedCells = 0
        scBestScore = Int.MIN_VALUE

        val cellCount = g.cellCount
        val cols = g.cols
        val rows = g.rows
        if (startCell !in 0 until cellCount) return false

        val cappedMaxBucket = maxBucket.coerceIn(0, MAX_SEARCH_BUCKET)
        val cappedStartBucket = startBucket.coerceIn(0, cappedMaxBucket)
        val stepBuckets = ((stepMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(1)
        val effectiveInvuln = if (scoringMode) invulnBuckets else 0

        if (scoringMode && !inDangerMode) {
            buildStaticScores(g, canPlaceBombFlag, bombPower)
        }

        val stateLimit = cellCount * (cappedMaxBucket + 1)
        stVisited.fill(0, 0, stateLimit)
        cellReached.fill(false, 0, cellCount)

        if (effectiveInvuln <= cappedStartBucket && g.isUnsafeBucketRange(startCell, cappedStartBucket, cappedStartBucket)) {
            return false
        }

        val startState = startCell + cappedStartBucket * cellCount
        stVisited[startState] = START_MARK
        var head = 0
        var tail = 0
        stQueue[tail++] = startState

        var maxSeenBucket = -1
        val latestBucket = ((g.latestEventMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtMost(cappedMaxBucket)

        while (head < tail) {
            val state = stQueue[head++]
            val bucket = state / cellCount
            val cell = state - bucket * cellCount
            val mark = stVisited[state].toInt()
            val firstDir = if (mark == START_MARK.toInt() || mark == WAIT_MARK.toInt()) -1 else (mark - 1) // -1=原地, 0..3=方向

            if (bucket > maxSeenBucket) {
                maxSeenBucket = bucket
                scFallbackDir = firstDir
            }

            val endCheckBucket = max(latestBucket, bucket).coerceAtMost(cappedMaxBucket)
            if (bucket >= minBucket) {
                val escapeDirs = g.countEscapeDirs(cell, bucket, canPassBox, avoidObstacles = false)
                val escapeOk = !requireEscapeAtEnd || escapeDirs > 0
                if (escapeOk) {
                    var validGoal = true
                    if (scoringMode) {
                        val checkStart = max(bucket, effectiveInvuln)
                        if (checkStart <= endCheckBucket && g.isUnsafeBucketRange(cell, checkStart, endCheckBucket)) {
                            validGoal = false
                        }
                    }

                    if (validGoal) {
                        if (!cellReached[cell]) {
                            cellReached[cell] = true
                            scVisitedCells++
                        }

                        var score: Int
                        if (scoringMode) {
                            if (inDangerMode) {
                                score = escapeDirs * 160 - bucket * 60
                                if (escapeDirs < 2) score -= 400
                                val sd = safeDist[cell]
                                if (sd < INF_DIST) score -= 90 * min(sd, 12)
                            } else {
                                // 仅在局部存在近敌或水泡威胁时保留全额死角/安全距离惩罚，避免无威胁封路期在交叉口死锁
                                val localThreat = distToEnemy[cell] <= LOCAL_THREAT_DIST || g.cellBombMask[cell] != 0L
                                if (localThreat) {
                                    score = cellStaticScore[cell] + escapeDirs * 65 - bucket * 2
                                    if (escapeDirs < 2) score -= 180
                                    val sd = safeDist[cell]
                                    if (sd < INF_DIST) score -= 45 * min(sd, 12)
                                } else {
                                    score = cellStaticScore[cell] + escapeDirs * 20 - bucket * 2
                                    if (escapeDirs < 2) score -= 25
                                    val sd = safeDist[cell]
                                    if (sd < INF_DIST) score -= 10 * min(sd, 12)
                                }
                            }
                            if (prevDirIdx in 0..3 && firstDir in 0..3) {
                                if (firstDir == prevDirIdx) score += 6
                                else if (firstDir == BotSpaceTimeGrid.oppositeDirIndex(prevDirIdx)) score -= 6
                            }
                            if (firstDir < 0) score -= 12
                        } else {
                            score = -bucket
                        }

                        if (!scFound || score > scBestScore) {
                            scFound = true
                            scBestScore = score
                            scBestDir = firstDir
                        }
                    }
                }
            }

            // 展开 5 个动作：原地等待 (d = -1) + 4 个方向 (d = 0..3)
            // 只要尚未离开起始格（firstDir < 0），不论已等待几桶，迈出第一步都必须计入 alignBuckets 与 startBlockedMask
            val isOriginStart = cell == startCell && firstDir < 0
            val checkFrom = max(bucket, effectiveInvuln)
            val r = cell / cols
            val c = cell % cols
            val timeMs = bucket * BotSpaceTimeGrid.BUCKET_MS

            // 1) 原地等待 1 桶
            val waitBucket = bucket + 1
            if (waitBucket <= cappedMaxBucket) {
                val safeStay = checkFrom > waitBucket || !g.isUnsafeBucketRange(cell, checkFrom, waitBucket)
                if (safeStay) {
                    val nextState = cell + waitBucket * cellCount
                    if (stVisited[nextState].toInt() == 0) {
                        stVisited[nextState] = if (mark == START_MARK.toInt()) WAIT_MARK else mark.toByte()
                        stQueue[tail++] = nextState
                    }
                }
            }

            // 2) 四向移动（起始格按真实像素距离算首步耗时）
            for (d in 0 until 4) {
                if (isOriginStart && (startBlockedMask and (1 shl d)) != 0) continue
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val moveBuckets = if (isOriginStart && startPosX >= 0) {
                    val fMs = BotSpaceTimeGrid.firstStepTimeMs(startPosX, startPosY, nr, nc, speedPx)
                    ((fMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(1)
                } else {
                    stepBuckets
                }
                val nextBucket = bucket + moveBuckets
                if (nextBucket > cappedMaxBucket) continue
                val nCell = nr * cols + nc
                if (avoidOverwrite && avoidOverwriteItem[nCell]) continue
                if (!g.isPassableAt(nCell, timeMs, canPassBox, avoidObstacles = false)) continue
                if (checkFrom <= nextBucket) {
                    if (g.isUnsafeBucketRange(cell, checkFrom, nextBucket)) continue
                    val entryMargin = if (scoringMode && !inDangerMode && g.cellBombMask[nCell] != 0L) 4 else 0
                    val nCheckEnd = (nextBucket + entryMargin).coerceAtMost(cappedMaxBucket)
                    if (g.isUnsafeBucketRange(nCell, checkFrom, nCheckEnd)) continue
                }
                val nextState = nCell + nextBucket * cellCount
                if (stVisited[nextState].toInt() == 0) {
                    stVisited[nextState] = if (mark == START_MARK.toInt()) (d + 1).toByte() else mark.toByte()
                    stQueue[tail++] = nextState
                }
            }
        }

        return scFound
    }

    /**
     * 紧贴爆点且量化 BFS 无解时的像素级兜底逃生：优先跨入最近的安全邻格，
     * 避免因 100ms 桶向上取整悲观估计而在距安全格仅数像素处原地等死。
     */
    private fun pickEmergencyEscapeDir(
        g: BotSpaceTimeGrid,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfSpeedPx: Long,
        canPassBox: Boolean,
        blockMask: Int,
        onlyImmediateSafe: Boolean,
    ): Int {
        val rows = g.rows
        val cols = g.cols
        val r = selfCell / cols
        val c = selfCell % cols
        var bestDir = -1
        var bestScore = Int.MIN_VALUE
        for (d in 0 until 4) {
            if ((blockMask and (1 shl d)) != 0) continue
            val nr = r + BotSpaceTimeGrid.DIR_DR[d]
            val nc = c + BotSpaceTimeGrid.DIR_DC[d]
            if (nr !in 0 until rows || nc !in 0 until cols) continue
            val nCell = nr * cols + nc
            if (!g.isPassableAt(nCell, 0, canPassBox, avoidObstacles = false)) continue
            if (g.cellFlameRemMs[nCell] > 0) continue
            val moveMs = BotSpaceTimeGrid.firstStepTimeMs(selfPosX, selfPosY, nr, nc, selfSpeedPx)
            val safeEver = !g.isUnsafeEver(nCell)
            if (onlyImmediateSafe && !safeEver) continue
            val score = when {
                safeEver -> 10_000 - moveMs
                !g.isUnsafeMsRange(nCell, 0, moveMs) -> 5_000 - moveMs
                else -> 1_000 - moveMs
            }
            if (score > bestScore) {
                bestScore = score
                bestDir = d
            }
        }
        return bestDir
    }

    /** 3 秒内安全奔向受困队友的专项时空 BFS（返回 -2 表示无解，-1 表示原地，0..3 表示方向）。 */
    private fun searchRescueAllyDir(
        g: BotSpaceTimeGrid,
        startCell: Int,
        stepMs: Int,
        startPosX: Int,
        startPosY: Int,
        speedPx: Long,
        canPassBox: Boolean,
        startBlockedMask: Int,
    ): Int {
        val cellCount = g.cellCount
        val cols = g.cols
        val rows = g.rows
        val maxRescueBucket = 30
        val stepBuckets = ((stepMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(1)

        if (g.isUnsafeBucketRange(startCell, 0, 0)) return -2
        stVisited.fill(0, 0, cellCount * (maxRescueBucket + 1))
        stVisited[startCell] = START_MARK
        var head = 0
        var tail = 0
        stQueue[tail++] = startCell

        var bestDir = -2
        var bestBucket = Int.MAX_VALUE

        while (head < tail) {
            val state = stQueue[head++]
            val bucket = state / cellCount
            val cell = state - bucket * cellCount
            val mark = stVisited[state].toInt()
            val firstDir = if (mark == START_MARK.toInt() || mark == WAIT_MARK.toInt()) -1 else (mark - 1)

            for (i in 0 until allyCount) {
                if (allyTrapped[i] && allyCells[i] == cell) {
                    val safeEnd = (bucket + 8).coerceAtMost(BotSpaceTimeGrid.MAX_BUCKET_INDEX)
                    if (!g.isUnsafeBucketRange(cell, bucket, safeEnd) &&
                        g.countEscapeDirs(cell, bucket, canPassBox, avoidObstacles = false) > 0 &&
                        bucket < bestBucket
                    ) {
                        bestBucket = bucket
                        bestDir = firstDir
                    }
                }
            }

            val isOriginStart = cell == startCell && firstDir < 0
            val r = cell / cols
            val c = cell % cols
            val timeMs = bucket * BotSpaceTimeGrid.BUCKET_MS

            val wb = bucket + 1
            if (wb <= maxRescueBucket && !g.isUnsafeBucketRange(cell, bucket, wb)) {
                val ns = cell + wb * cellCount
                if (stVisited[ns].toInt() == 0) {
                    stVisited[ns] = if (mark == START_MARK.toInt()) WAIT_MARK else mark.toByte()
                    stQueue[tail++] = ns
                }
            }

            for (d in 0 until 4) {
                if (isOriginStart && (startBlockedMask and (1 shl d)) != 0) continue
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val moveBuckets = if (isOriginStart && startPosX >= 0) {
                    val fMs = BotSpaceTimeGrid.firstStepTimeMs(startPosX, startPosY, nr, nc, speedPx)
                    ((fMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(1)
                } else {
                    stepBuckets
                }
                val nb = bucket + moveBuckets
                if (nb > maxRescueBucket) continue
                val nCell = nr * cols + nc
                if (!g.isPassableAt(nCell, timeMs, canPassBox, avoidObstacles = false)) continue
                if (g.isUnsafeBucketRange(cell, bucket, nb) || g.isUnsafeBucketRange(nCell, bucket, nb)) continue
                val ns = nCell + nb * cellCount
                if (stVisited[ns].toInt() == 0) {
                    stVisited[ns] = if (mark == START_MARK.toInt()) (d + 1).toByte() else mark.toByte()
                    stQueue[tail++] = ns
                }
            }
        }
        return bestDir
    }

    /**
     * 零分配“移动-再放泡”规划器：搜索 1..[MAX_BOMB_SITE_DIST] 步内的安全可达炸箱点，
     * 对 Top-[TOP_BOMB_CANDIDATES] 候选格做精确反事实模拟，验证不坑队友且自身可安全撤离后返回首步方向。
     */
    private fun planMoveToBombSite(
        obs: BattleObservationView,
        selfCell: Int,
        stepMs: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfSpeedPx: Long,
        canPassBox: Boolean,
        invulnBuckets: Int,
        blockMask: Int,
        walkCostBefore: Int,
        allowBarbedWire: Boolean,
        separatedByBarrier: Boolean,
    ): Int {
        val rows = grid.rows
        val cols = grid.cols
        val cellCount = grid.cellCount
        val power = obs.selfBombPower
        val fuseMs = (obs.bombFuseMs.toInt() - 200).coerceAtLeast(400)
        val maxEscapeSteps = ((fuseMs - 250) / stepMs.coerceAtLeast(100)).coerceIn(2, 10)

        candDist.fill(-1, 0, cellCount)
        candFirstDir.fill(-1, 0, cellCount)
        candArriveMs.fill(0, 0, cellCount)
        candDist[selfCell] = 0

        var head = 0
        var tail = 0
        bfsQueue[tail++] = selfCell

        var candCount = 0
        while (head < tail) {
            val cur = bfsQueue[head++]
            val d = candDist[cur]
            val curArrive = candArriveMs[cur]

            if (d > 0 && grid.bombAtCell[cur] < 0 && !grid.isUnsafeEver(cur)) {
                val hits = grid.countNewBoxesHitAt(cur, power)
                if (hits > 0 && grid.hasLocalEscapeForBomb(cur, power, maxEscapeSteps, canPassBox, avoidObstacles = false)) {
                    val prio = hits * 240 - d * 150
                    if (candCount < TOP_BOMB_CANDIDATES) {
                        var pos = candCount
                        while (pos > 0 && prio > topCandPriorities[pos - 1]) {
                            topCandPriorities[pos] = topCandPriorities[pos - 1]
                            topCandCells[pos] = topCandCells[pos - 1]
                            pos--
                        }
                        topCandPriorities[pos] = prio
                        topCandCells[pos] = cur
                        candCount++
                    } else if (prio > topCandPriorities[TOP_BOMB_CANDIDATES - 1]) {
                        var pos = TOP_BOMB_CANDIDATES - 1
                        while (pos > 0 && prio > topCandPriorities[pos - 1]) {
                            topCandPriorities[pos] = topCandPriorities[pos - 1]
                            topCandCells[pos] = topCandCells[pos - 1]
                            pos--
                        }
                        topCandPriorities[pos] = prio
                        topCandCells[pos] = cur
                    }
                }
            }

            if (d >= MAX_BOMB_SITE_DIST) continue
            val r = cur / cols
            val c = cur % cols
            val curBucket = curArrive / BotSpaceTimeGrid.BUCKET_MS
            for (dir in 0 until 4) {
                if (d == 0 && (blockMask and (1 shl dir)) != 0) continue
                val nr = r + BotSpaceTimeGrid.DIR_DR[dir]
                val nc = c + BotSpaceTimeGrid.DIR_DC[dir]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (candDist[nCell] >= 0) continue
                if (hasAvoidOverwriteItems && avoidOverwriteItem[nCell]) continue
                if (!grid.isPassableAt(nCell, curArrive, canPassBox, avoidObstacles = false)) continue
                val moveMs = if (d == 0) {
                    BotSpaceTimeGrid.firstStepTimeMs(selfPosX, selfPosY, nr, nc, selfSpeedPx)
                } else {
                    stepMs
                }
                val nextArrive = curArrive + moveMs
                val nextBucket = ((nextArrive + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtMost(MAX_SEARCH_BUCKET)
                if (grid.isUnsafeBucketRange(cur, curBucket, nextBucket)) continue
                if (grid.isUnsafeBucketRange(nCell, curBucket, nextBucket)) continue
                candDist[nCell] = d + 1
                candFirstDir[nCell] = if (d == 0) dir else candFirstDir[cur]
                candArriveMs[nCell] = nextArrive
                bfsQueue[tail++] = nCell
            }
        }

        if (candCount == 0) return -1

        var bestDir = -1
        var bestScore = Int.MIN_VALUE
        val flameMs = obs.flameWindowMs.toInt()
        for (i in 0 until candCount) {
            val cand = topCandCells[i]
            val dist = candDist[cand]
            val arriveMs = candArriveMs[cand]
            val arriveBucket = ((arriveMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtMost(MAX_SEARCH_BUCKET - 10)
            val totalFuseMs = (arriveMs + fuseMs).coerceAtMost(BotSpaceTimeGrid.MAX_HORIZON_MS - flameMs)
            val horizonBucket = ((totalFuseMs + flameMs + 99) / BotSpaceTimeGrid.BUCKET_MS + 1)
                .coerceAtMost(MAX_SEARCH_BUCKET)

            val simOk = simGrid.build(
                obs = obs,
                extraCell1 = cand,
                extraPower1 = power,
                extraFuseMs1 = totalFuseMs,
                extraOwner1 = obs.selfSlotId,
            )
            if (!simOk) continue
            val newBombIdx = simGrid.bombCount - 1
            computeSafeDistBfs(simGrid, cols, cellCount, canPassBox)

            var hurtsAlly = wouldBurnCriticalGroundItem(obs, simGrid, cols, newBombIdx, separatedByBarrier)
            if (!hurtsAlly) for (a in 0 until allyCount) {
                val aCell = allyCells[a]
                if (!isAffectedByNewBomb(grid, simGrid, aCell, newBombIdx)) continue
                if (allyTrapped[a]) {
                    hurtsAlly = true
                    break
                }
                val allyOk = runScoreCells(
                    g = simGrid,
                    startCell = aCell,
                    stepMs = max(stepMs, 300),
                    startPosX = -1,
                    startPosY = -1,
                    speedPx = DEFAULT_ALLY_SPEED_PX_PER_SEC,
                    minBucket = horizonBucket,
                    maxBucket = MAX_SEARCH_BUCKET,
                    requireEscapeAtEnd = true,
                    scoringMode = false,
                    inDangerMode = true,
                    invulnBuckets = 0,
                    canPassBox = false,
                    canPlaceBombFlag = false,
                    bombPower = 1,
                    prevDirIdx = -1,
                    startBlockedMask = 0,
                )
                if (!allyOk) {
                    hurtsAlly = true
                    break
                }
            }
            if (hurtsAlly) continue

            val selfCanEscape = runScoreCells(
                g = simGrid,
                startCell = cand,
                stepMs = stepMs,
                startPosX = -1,
                startPosY = -1,
                speedPx = selfSpeedPx,
                minBucket = arriveBucket,
                maxBucket = MAX_SEARCH_BUCKET,
                requireEscapeAtEnd = true,
                scoringMode = true,
                inDangerMode = true,
                invulnBuckets = invulnBuckets,
                canPassBox = canPassBox,
                canPlaceBombFlag = false,
                bombPower = power,
                prevDirIdx = -1,
                startBlockedMask = 0,
                startBucket = arriveBucket,
                avoidOverwrite = hasAvoidOverwriteItems,
            )
            if (!selfCanEscape) continue

            var newBoxes = 0
            var chippedBoxes = 0
            for (c in 0 until cellCount) {
                if (simGrid.terrain[c] == BotSpaceTimeGrid.TERRAIN_BOX) {
                    if (simGrid.boxDestroyMs[c] < grid.boxDestroyMs[c]) {
                        newBoxes++
                    } else if (simGrid.simBoxHp[c] < grid.simBoxHp[c]) {
                        chippedBoxes++
                    }
                }
            }
            if (newBoxes == 0 && chippedBoxes == 0) continue

            var walkSaved = 0
            if (newBoxes > 0 && walkCostBefore < INF_WALK_COST) {
                computeWalkCostDijkstra(simGrid, cols, cellCount, allowBarbedWire = allowBarbedWire)
                walkSaved = (walkCostBefore - walkCost[selfCell]).coerceAtLeast(0)
            }
            val primaryBoxes = if (walkSaved > 0 || walkCostBefore >= INF_WALK_COST) newBoxes else 0
            val sideBoxes = if (primaryBoxes > 0) chippedBoxes else (newBoxes + chippedBoxes)
            val candScore = 1000 + 220 * primaryBoxes + 70 * sideBoxes + walkSaved * 90 - dist * 120
            if (candScore > bestScore) {
                bestScore = candScore
                bestDir = candFirstDir[cand]
            }
        }
        return bestDir
    }

    private fun wouldBurnCriticalGroundItem(
        obs: BattleObservationView,
        sim: BotSpaceTimeGrid,
        cols: Int,
        newBombIdx: Int,
        separatedByBarrier: Boolean,
    ): Boolean {
        if (!separatedByBarrier || (obs.selfActiveItemKind == ActiveItemKind.SPRING && obs.selfActiveItemCount > 0)) {
            return false
        }
        val n = obs.groundItemCount
        for (i in 0 until n) {
            if (obs.groundItemCategoryAt(i) != BattleItemCategory.SPRING) continue
            val r = obs.groundItemRowAt(i)
            val c = obs.groundItemColAt(i)
            if (!obs.inBounds(r, c)) continue
            if (isAffectedByNewBomb(grid, sim, r * cols + c, newBombIdx)) {
                return true
            }
        }
        return false
    }

    private fun isAffectedByNewBomb(
        base: BotSpaceTimeGrid,
        sim: BotSpaceTimeGrid,
        cell: Int,
        newBombIdx: Int,
    ): Boolean {
        if (sim.isCellHitByBomb(cell, newBombIdx)) return true
        val mask = sim.cellBombMask[cell]
        if (mask == 0L) return false
        var rem = mask
        while (rem != 0L) {
            val idx = rem.countTrailingZeroBits()
            rem = rem and (rem - 1L)
            if (idx < base.bombCount && sim.bombExplodeMs[idx] < base.bombExplodeMs[idx]) {
                return true
            }
        }
        return false
    }

    companion object {
        const val BRAIN_ID = "basic"
        private const val MAX_SEARCH_BUCKET = 80
        private const val LOCAL_THREAT_DIST = 6
        private const val MAX_BOMB_SITE_DIST = 6
        private const val TOP_BOMB_CANDIDATES = 4
        private const val INF_DIST = 1000
        private const val INF_WALK_COST = 1000
        private const val START_MARK: Byte = 6
        private const val WAIT_MARK: Byte = 5 // mark-1 = 4 -> 非 0..3，视为原地
        private val DEFAULT_ALLY_SPEED_PX_PER_SEC = BattleAttrCatalog.speedLevelToPxPerSec(5)

        private val SUPPORTED_ACTIVE_KINDS = setOf(
            ActiveItemKind.DART,
            ActiveItemKind.NEEDLE,
            ActiveItemKind.SPRING,
            ActiveItemKind.SHIELD,
        )

        private val IDLE_INTENT = BotBattleIntent(BotMoveDirection.NONE, false)
        private val USE_ITEM_NO_MOVE_INTENT = BotBattleIntent(BotMoveDirection.NONE, false, useActiveItem = true)
        private val INTENTS_NO_BOMB = Array(5) { BotBattleIntent(BotMoveDirection.entries[it], false) }
        private val INTENTS_WITH_BOMB = Array(5) { BotBattleIntent(BotMoveDirection.entries[it], true) }
        private val INTENTS_USE_ITEM_NO_BOMB = Array(25) { idx ->
            BotBattleIntent(
                move = BotMoveDirection.entries[idx / 5],
                placeBomb = false,
                useActiveItem = true,
                activeItemDir = BotMoveDirection.entries[idx % 5],
            )
        }
        private val INTENTS_USE_ITEM_WITH_BOMB = Array(25) { idx ->
            BotBattleIntent(
                move = BotMoveDirection.entries[idx / 5],
                placeBomb = true,
                useActiveItem = true,
                activeItemDir = BotMoveDirection.entries[idx % 5],
            )
        }

        private fun cachedIntent(dir: BotMoveDirection, placeBomb: Boolean): BotBattleIntent =
            if (placeBomb) INTENTS_WITH_BOMB[dir.ordinal] else INTENTS_NO_BOMB[dir.ordinal]

        private fun cachedActiveIntent(
            dir: BotMoveDirection,
            placeBomb: Boolean,
            itemDir: BotMoveDirection,
        ): BotBattleIntent {
            val idx = dir.ordinal * 5 + itemDir.ordinal
            return if (placeBomb) INTENTS_USE_ITEM_WITH_BOMB[idx] else INTENTS_USE_ITEM_NO_BOMB[idx]
        }
    }
}
