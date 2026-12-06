package bnbemu.server.bot

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.domain.MAX_SESSION_SLOTS
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * [TacticalBotBrain] 可进化调优的战术参数组（零分配纯值对象，天然适配无头进化搜索与锦标赛调参）。
 */
data class TacticalParams(
    val replanIntervalMs: Long = 60L,
    /** 道具价值按步衰减（每步扣分）。 */
    val itemDecayPerStep: Int = 280,
    /** 敌方追击基础分（按空地/穿箱距离递减）。 */
    val enemyChaseBase: Int = 3400,
    val enemyChaseStepDecay: Int = 240,
    /** 敌方逃生咽喉/封口位加分。 */
    val interceptBonus: Int = 460,
    val chokepointBonus: Int = 260,
    /** 与敌方处于直线水柱射程内的压迫加分。 */
    val linePressureBonus: Int = 180,
    /** 前期发育期高效多箱点权重倍率（百分比，100 = 1.0x）。 */
    val boxFarmWeightPct: Int = 115,
    /** 放泡：彻底封死敌人（可达格归 0）奖励。 */
    val bombKillTrapScore: Int = 2600,
    /** 放泡：将敌人逃生空间压缩至 <= 2 格奖励（诱导二连泡封杀）。 */
    val bombCornerScore: Int = 650,
    /** 放泡：每压缩 1 格敌人可达空间的收益。 */
    val bombCompressPerCell: Int = 28,
    /** 放泡：水柱直接覆盖敌人收益。 */
    val bombDirectHitScore: Int = 140,
    /** 放泡：触发提前连锁并覆盖敌人的瞬爆收益。 */
    val bombChainSurpriseScore: Int = 380,
    /** 放泡：每炸毁 1 个新箱子的基础收益。 */
    val bombBoxBaseScore: Int = 260,
    /** 踩地面陷阱惩罚（非逃生绝境）。 */
    val obstaclePenalty: Int = 900,
    /** 延续上一步移动方向的防抖惯性加分。 */
    val dirInertiaBonus: Int = 16,
)

/**
 * 进阶战术泡泡堂 AI（id = `"tactical"`）：针对 `basic` 的核心短板全面强化，全路径零堆分配、多线程安全。
 *
 * 相比 [BasicBotBrain] 的六大升级：
 * 1. **属性感知的道具边际估值**：按自身属性与上限动态评估每类道具，前期猛抢核心发育道具，满配后不再为无用道具绕路；
 * 2. **多箱发育定位场**：直接按每个空地放泡能一炮炸毁的未爆箱数非线性打分，前期高效开图；
 * 3. **敌方逃生预测与咽喉封口（Intercept）**：计算敌人当前时空下的安全逃生域，主动包抄其逃生咽喉格；
 * 4. **连环封杀与连锁阴人**：放泡冷却紧贴 `obs.minBombCooldownMs`，强力加权“彻底封死 / 压至 ≤2 格 / 触发提前连锁命中”，
 *    能打出二连/三连泡封杀，且满配战斗期保留余泡防盲炸空箱；
 * 5. **精准受困决策**：读取 `slotTrappedRemainingMs`，可救则全力救队友、可补则第一时间冲刺补刀受困敌；
 * 6. **全 P0 观测利用**：主动避开地面陷阱（`obstacleTypeAt`）、感知多耐久方块（`tileHpAt`）、利用下马无敌与穿箱载具。
 */
class TacticalBotBrain(
    private val params: TacticalParams = TacticalParams(),
) : BotBrain {
    override val id: String = BRAIN_ID

    private val grid = BotSpaceTimeGrid()
    private val simGrid = BotSpaceTimeGrid()
    private val pushPlanner = BotBoxPushPlanner()
    private val activePlanner = BotActiveItemPlanner()

    // 每实例复用数组（零 GC）
    private var bufCells = 0
    private var itemField = IntArray(0)
    private var avoidOverwriteItem = BooleanArray(0)
    private var hasAvoidOverwriteItems = false
    private var preferWireBreakout = false
    private var boxField = IntArray(0)
    private var interceptField = IntArray(0)
    private var distToEnemy = IntArray(0)
    private var walkCost = IntArray(0)
    private var walkVisited = BooleanArray(0)
    private var safeDist = IntArray(0)
    private var cellStaticScore = IntArray(0)
    private var bfsQueue = IntArray(0)
    private var bfsInQueue = BooleanArray(0)
    private var enemyBfsDist = IntArray(0)
    private var stVisited = ByteArray(0)
    private var stQueue = IntArray(0)
    private var cellReached = BooleanArray(0)
    private var candDist = IntArray(0)
    private var candFirstDir = IntArray(0)
    private var candArriveMs = IntArray(0)
    private val topCandCells = IntArray(TOP_BOMB_CANDIDATES)
    private val topCandPriorities = IntArray(TOP_BOMB_CANDIDATES)

    // 敌友缓存
    private val enemyCells = IntArray(MAX_SESSION_SLOTS)
    private val enemyTrapped = BooleanArray(MAX_SESSION_SLOTS)
    private val enemyTrappedRemMs = LongArray(MAX_SESSION_SLOTS)
    private val enemySpeedPx = LongArray(MAX_SESSION_SLOTS)
    private val enemyReachBefore = IntArray(MAX_SESSION_SLOTS)
    private var enemyCount = 0

    private val allyCells = IntArray(MAX_SESSION_SLOTS)
    private val allyTrapped = BooleanArray(MAX_SESSION_SLOTS)
    private val allyTrappedRemMs = LongArray(MAX_SESSION_SLOTS)
    private var allyCount = 0

    // 决策节流与防卡死状态
    private var lastDirIdx: Int = -1
    private var plannedMove: BotMoveDirection = BotMoveDirection.NONE
    private var lastPlanAtMs: Long = Long.MIN_VALUE / 4
    private var lastBombCount: Int = -1
    private var lastSelfCell: Int = -1
    private var lastTrappedMask: Int = 0
    // 减少原地抽搐
    private var oscAnchorPosX: Int = Int.MIN_VALUE
    private var oscAnchorPosY: Int = Int.MIN_VALUE
    private var oscFlipCount: Int = 0
    private var oscLastFlipAtMs: Long = Long.MIN_VALUE / 4
    private var oscBlockedCell: Int = -1
    private var oscBlockedDir: Int = -1
    private var oscBlockedUntilMs: Long = 0L
    private var oscBlockedBombCount: Int = -1

    private var stallTrackPosX: Int = Int.MIN_VALUE
    private var stallTrackPosY: Int = Int.MIN_VALUE
    private var stallTrackSinceMs: Long = 0L
    private var stallTrackDir: Int = -1
    private var blockedCell: Int = -1
    private var blockedDir: Int = -1
    private var blockedUntilMs: Long = 0L

    // ScoreCells 输出槽
    private var scFound: Boolean = false
    private var scBestDir: Int = -1
    private var scFallbackDir: Int = -1
    private var scVisitedCells: Int = 0
    private var scBestScore: Int = Int.MIN_VALUE
    private var scBestEscapeDirs: Int = 0

    override fun reset() {
        lastDirIdx = -1
        plannedMove = BotMoveDirection.NONE
        lastPlanAtMs = Long.MIN_VALUE / 4
        lastBombCount = -1
        lastSelfCell = -1
        lastTrappedMask = 0
        oscAnchorPosX = Int.MIN_VALUE
        oscAnchorPosY = Int.MIN_VALUE
        oscFlipCount = 0
        oscLastFlipAtMs = Long.MIN_VALUE / 4
        oscBlockedCell = -1
        oscBlockedDir = -1
        oscBlockedUntilMs = 0L
        oscBlockedBombCount = -1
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

        updateStallDetector(obs, selfCell, nowMs)

        // 检查是否有受困状态突变或突发危险
        var trappedMask = 0
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (obs.slotHasSeat(s) && obs.slotIsAlive(s) && obs.slotIsTrapped(s)) {
                trappedMask = trappedMask or (1 shl s)
            }
        }
        val selfDangerHint = obs.dangerAt(selfRow, selfCol)
        val frontDangerImminent = if (plannedMove != BotMoveDirection.NONE) {
            val fr = selfRow + plannedMove.dy
            val fc = selfCol + plannedMove.dx
            obs.inBounds(fr, fc) && obs.dangerAt(fr, fc) in 0..900
        } else {
            false
        }
        val needReplan = nowMs - lastPlanAtMs >= params.replanIntervalMs ||
            selfCell != lastSelfCell ||
            obs.bombCount != lastBombCount ||
            trappedMask != lastTrappedMask ||
            selfDangerHint in 0..900 ||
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
        lastTrappedMask = trappedMask

        // 1) 收集实体与发育阶段指标
        collectEntities(obs, cols)
        val canPassBox = obs.selfCanPassBox
        val farmNeed = computeFarmNeed(obs) // 0.0 (满配猎杀) ~ 1.0 (开局急需发育)
        val stepMs = BotSpaceTimeGrid.stepTimeMs(obs.selfSpeedPxPerSec)
        val selfPosX = obs.selfPosX
        val selfPosY = obs.selfPosY
        val selfSpeedPx = obs.selfSpeedPxPerSec
        val invulnBuckets = (obs.selfInvulnRemainingMs.toInt() / BotSpaceTimeGrid.BUCKET_MS).coerceIn(0, 15)
        val selfDangerNow = grid.isUnsafeEver(selfCell)
        var blockMask = if (nowMs < blockedUntilMs && blockedCell == selfCell && blockedDir in 0..3) {
            1 shl blockedDir
        } else {
            0
        }
        if (!selfDangerNow && nowMs < oscBlockedUntilMs && oscBlockedCell == selfCell &&
            oscBlockedDir in 0..3 && obs.bombCount == oscBlockedBombCount
        ) {
            blockMask = blockMask or (1 shl oscBlockedDir)
        }

        // 2) 构建各类战术势场（先算敌方距离与穿箱 WalkCost，以便识别铁丝网隔断并提升弹簧鞋拾取权重与单口袋保护）
        computeEnemyDistBfs(cols, cellCount)
        computeWalkCostDijkstra(grid, cols, cellCount, allowBarbedWire = false)
        val separatedByBarrier = enemyCount > 0 && walkCost[selfCell] >= INF_WALK_COST
        val allowWireWalk = separatedByBarrier && obs.selfActiveItemKind == ActiveItemKind.SPRING && obs.selfActiveItemCount > 0
        preferWireBreakout = allowWireWalk
        if (allowWireWalk) {
            computeWalkCostDijkstra(grid, cols, cellCount, allowBarbedWire = true)
        }
        buildMarginalItemField(obs, cols, cellCount, stepMs, separatedByBarrier)
        computeSafeDistBfs(grid, cols, cellCount, canPassBox)
        buildBoxYieldField(obs, cols, cellCount, farmNeed, stepMs, canPassBox)
        buildEnemyInterceptField(cols, cellCount)

        // 3) 基准时空评分决策
        val canPlaceBomb = obs.selfCanPlaceBombNow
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
            avoidObstacles = !selfDangerNow,
            canPlaceBombFlag = canPlaceBomb,
            bombPower = obs.selfBombPower,
            farmNeed = farmNeed,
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
                avoidObstacles = !selfDangerNow,
                canPlaceBombFlag = canPlaceBomb,
                bombPower = obs.selfBombPower,
                farmNeed = farmNeed,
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
        // 绝境/脚下即爆护盾保命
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

        // 4) 紧急受困交互：优先安全救队友；其次在安全时冲刺补刀受困敌人（只要当前未着火且能安全绕行即可触发）
        var urgentAction = false
        if (baseFound && obs.flameRemainingMsAt(selfRow, selfCol) == 0) {
            val rescueDir = searchUrgentTrappedTarget(
                g = grid,
                startCell = selfCell,
                stepMs = stepMs,
                startPosX = selfPosX,
                startPosY = selfPosY,
                speedPx = selfSpeedPx,
                canPassBox = canPassBox,
                invulnBuckets = invulnBuckets,
                startBlockedMask = blockMask,
                targetAllies = true,
            )
            if (rescueDir >= -1) {
                chosenDir = rescueDir
                urgentAction = true
            } else {
                val finishDir = searchUrgentTrappedTarget(
                    g = grid,
                    startCell = selfCell,
                    stepMs = stepMs,
                    startPosX = selfPosX,
                    startPosY = selfPosY,
                    speedPx = selfSpeedPx,
                    canPassBox = canPassBox,
                    invulnBuckets = invulnBuckets,
                    startBlockedMask = blockMask,
                    targetAllies = false,
                )
                if (finishDir >= -1) {
                    chosenDir = finishDir
                    urgentAction = true
                }
            }
        }

        // 5) 放泡反事实前瞻（只在安全格放泡保证零送头；融合 1.8s 战术压迫窗 + 双泡连环封杀前瞻）
        val walkCostBefore = walkCost[selfCell]
        if (!urgentAction && !selfDangerNow && canPlaceBomb && grid.bombAtCell[selfCell] < 0) {
            val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
            val fullHorizonBucket = ((fuseMs + obs.flameWindowMs.toInt() + 99) / BotSpaceTimeGrid.BUCKET_MS + 1)
                .coerceAtMost(MAX_SEARCH_BUCKET)
            // 使用 1.8s 战术封锁视界衡量即时逃生压迫（3.4s 视界太长，敌人几乎总能跑出整张图）
            val tacticalHorizonBucket = min(fullHorizonBucket, 18)

            // 计算放泡前各敌人的逃生可达格数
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
                        minBucket = tacticalHorizonBucket,
                        maxBucket = tacticalHorizonBucket,
                        requireEscapeAtEnd = false,
                        scoringMode = false,
                        inDangerMode = false,
                        invulnBuckets = 0,
                        canPassBox = false,
                        avoidObstacles = false,
                        canPlaceBombFlag = false,
                        bombPower = 1,
                        farmNeed = 0f,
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

                // 5a) 严格护队友及关键地面弹簧鞋检查（被铁丝网隔离且未持弹簧鞋时绝不炸毁地面弹簧鞋）
                var hurtsAlly = wouldBurnCriticalGroundItem(obs, simGrid, cols, newBombIdx, separatedByBarrier)
                if (!hurtsAlly) for (i in 0 until allyCount) {
                    val aCell = allyCells[i]
                    if (!isAffectedByNewBomb(grid, simGrid, aCell, newBombIdx)) continue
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
                        minBucket = fullHorizonBucket,
                        maxBucket = MAX_SEARCH_BUCKET,
                        requireEscapeAtEnd = true,
                        scoringMode = false,
                        inDangerMode = true,
                        invulnBuckets = 0,
                        canPassBox = false,
                        avoidObstacles = false,
                        canPlaceBombFlag = false,
                        bombPower = 1,
                        farmNeed = 0f,
                        prevDirIdx = -1,
                        startBlockedMask = 0,
                    )
                    if (!allyOk) {
                        hurtsAlly = true
                        break
                    }
                }

                // 5b) 自身逃生验证（要求逃生终点至少有安全出路）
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
                        avoidObstacles = false,
                        canPlaceBombFlag = false,
                        bombPower = obs.selfBombPower,
                        farmNeed = farmNeed,
                        prevDirIdx = lastDirIdx,
                        startBlockedMask = blockMask,
                        avoidOverwrite = hasAvoidOverwriteItems,
                    )
                    if (selfCanEscape) {
                        val escapeDir = scBestDir
                        val escapeFreedom = scBestEscapeDirs

                        // 统计新炸毁箱数与多耐久箱受击数
                        var newBoxesDestroyed = 0
                        var chippedBoxes = 0
                        for (c in 0 until cellCount) {
                            if (simGrid.terrain[c] == BotSpaceTimeGrid.TERRAIN_BOX) {
                                if (simGrid.boxDestroyMs[c] < grid.boxDestroyMs[c]) {
                                    newBoxesDestroyed++
                                } else if (simGrid.simBoxHp[c] < grid.simBoxHp[c]) {
                                    chippedBoxes++
                                }
                            }
                        }

                        // 统计敌方空间压缩、封死、直击与连锁突袭
                        var killTraps = 0
                        var cornerTraps = 0
                        var compressCells = 0
                        var directHits = 0
                        var chainSurprises = 0
                        var minEnemyAfter = Int.MAX_VALUE
                        var closestEnemyIdx = -1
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
                                minBucket = tacticalHorizonBucket,
                                maxBucket = tacticalHorizonBucket,
                                requireEscapeAtEnd = false,
                                scoringMode = false,
                                inDangerMode = false,
                                invulnBuckets = 0,
                                canPassBox = false,
                                avoidObstacles = false,
                                canPlaceBombFlag = false,
                                bombPower = 1,
                                farmNeed = 0f,
                                prevDirIdx = -1,
                                startBlockedMask = 0,
                            )
                            val after = scVisitedCells
                            if (after < minEnemyAfter) {
                                minEnemyAfter = after
                                closestEnemyIdx = i
                            }
                            val before = enemyReachBefore[i]
                            val delta = (before - after).coerceAtLeast(0)
                            compressCells += delta
                            if (before > 0 && after == 0) {
                                killTraps++
                            } else if (delta > 0 && after <= 3) {
                                cornerTraps++
                            }
                            if (simGrid.isCellHitByBomb(eCell, newBombIdx)) {
                                directHits++
                            }
                            if (hasAcceleratedChainHit(grid, simGrid, eCell)) {
                                chainSurprises++
                            }
                        }

                        // 5c) 双泡连环封杀前瞻：手握 >=2 颗空余泡且单泡已将敌人压窄至 <= 8 格时，
                        //     检查逃生方向下一格补第 2 颗泡能否彻底锁死敌人
                        val spareBombsAfter = obs.selfBombCapacity - obs.selfActiveBombs - 1
                        var doubleTrapBonus = 0
                        if (spareBombsAfter >= 1 &&
                            killTraps == 0 &&
                            closestEnemyIdx >= 0 &&
                            minEnemyAfter in 1..8 &&
                            escapeDir in 0..3 &&
                            allyCount == 0
                        ) {
                            val nr = selfRow + BotSpaceTimeGrid.DIR_DR[escapeDir]
                            val nc = selfCol + BotSpaceTimeGrid.DIR_DC[escapeDir]
                            if (nr in 0 until rows && nc in 0 until cols) {
                                val followCell = nr * cols + nc
                                val followOk = simGrid.build(
                                    obs = obs,
                                    extraCell1 = selfCell,
                                    extraPower1 = obs.selfBombPower,
                                    extraFuseMs1 = fuseMs,
                                    extraOwner1 = obs.selfSlotId,
                                    extraCell2 = followCell,
                                    extraPower2 = obs.selfBombPower,
                                    extraFuseMs2 = fuseMs + stepMs,
                                    extraOwner2 = obs.selfSlotId,
                                )
                                if (followOk) {
                                    val eCell = enemyCells[closestEnemyIdx]
                                    val eStep = BotSpaceTimeGrid.stepTimeMs(enemySpeedPx[closestEnemyIdx])
                                    runScoreCells(
                                        g = simGrid,
                                        startCell = eCell,
                                        stepMs = eStep,
                                        startPosX = -1,
                                        startPosY = -1,
                                        speedPx = enemySpeedPx[closestEnemyIdx],
                                        minBucket = tacticalHorizonBucket,
                                        maxBucket = tacticalHorizonBucket,
                                        requireEscapeAtEnd = false,
                                        scoringMode = false,
                                        inDangerMode = false,
                                        invulnBuckets = 0,
                                        canPassBox = false,
                                        avoidObstacles = false,
                                        canPlaceBombFlag = false,
                                        bombPower = 1,
                                        farmNeed = 0f,
                                        prevDirIdx = -1,
                                        startBlockedMask = 0,
                                    )
                                    val afterTwo = scVisitedCells
                                    if (afterTwo == 0) {
                                        doubleTrapBonus = 950
                                    } else if (afterTwo < minEnemyAfter && afterTwo <= 2) {
                                        doubleTrapBonus = 420
                                    }
                                }
                            }
                        }

                        // 计算放泡后是否显著拉近通往敌人的 WalkCost
                        var walkCostSaved = 0
                        if (newBoxesDestroyed > 0 && walkCostBefore < INF_WALK_COST) {
                            computeWalkCostDijkstra(
                                simGrid,
                                cols,
                                cellCount,
                                allowBarbedWire = separatedByBarrier && obs.selfActiveItemKind == ActiveItemKind.SPRING,
                            )
                            walkCostSaved = (walkCostBefore - walkCost[selfCell]).coerceAtLeast(0)
                        }

                        val combatValue = killTraps * params.bombKillTrapScore +
                            cornerTraps * params.bombCornerScore +
                            compressCells * params.bombCompressPerCell +
                            directHits * params.bombDirectHitScore +
                            chainSurprises * params.bombChainSurpriseScore +
                            doubleTrapBonus

                        val enemyNearby = distToEnemy[selfCell] <= 5

                        // 若敌人就在身边且满配后只剩最后 1 颗泡，不要为了纯炸箱把最后一颗战斗泡用掉
                        val boxProgressHalfUnits = newBoxesDestroyed * 2 + chippedBoxes
                        val effectiveBoxHalfUnits = if (combatValue == 0 && enemyNearby && farmNeed < 0.25f && spareBombsAfter <= 0 && walkCostSaved == 0) {
                            0
                        } else if (combatValue == 0 && distToEnemy[selfCell] < INF_DIST && walkCostSaved == 0 && farmNeed < 0.15f) {
                            0
                        } else {
                            boxProgressHalfUnits
                        }

                        val boxValue = ((effectiveBoxHalfUnits * params.bombBoxBaseScore * (0.65f + 0.75f * farmNeed)) / 2f).toInt() +
                            walkCostSaved * 90

                        val totalBombScore = combatValue + boxValue
                        // 仅在近敌存在堵口风险且逃生终点只有 1 条出路时提高门槛；封路/无敌威胁期允许单箱开荒
                        val minThreshold = if (escapeFreedom <= 1 && distToEnemy[selfCell] <= LOCAL_THREAT_DIST) 420 else 120

                        if (totalBombScore >= minThreshold) {
                            shouldPlaceBomb = true
                            chosenDir = escapeDir
                        }
                    }
                }
            }
        }

        // 5.5) 移动-再放泡规划（Move-Then-Bomb）：破解“交叉口脚下放泡必死、合法放泡格在 1..6 步外”的互锁
        val sealedNeedBreakout = distToEnemy[selfCell] == INF_DIST &&
            obs.selfActiveBombs == 0 &&
            itemField[selfCell] == 0
        val allowBoxBreakout = distToEnemy[selfCell] == INF_DIST || farmNeed >= 0.15f
        if (!urgentAction && !selfDangerNow && canPlaceBomb && !shouldPlaceBomb && allowBoxBreakout &&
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
                farmNeed = farmNeed,
                blockMask = blockMask,
                walkCostBefore = walkCostBefore,
                allowBarbedWire = allowWireWalk,
                separatedByBarrier = separatedByBarrier,
            )
            if (moveToBombDir in 0..3) {
                chosenDir = moveToBombDir
            }
        }

        // 5.6) 主动推可移动箱子规划（仅在真正锁闭困局、受困目标破壁或无路兜底时触发，避免干扰正常战术走位）
        var pushingBox = false
        val hasOpenPathToEnemy = distToEnemy[selfCell] < INF_DIST
        if (!urgentAction && !selfDangerNow && !shouldPlaceBomb && !canPassBox && grid.movableBoxCount > 0) {
            var hasTrappedTarget = false
            for (a in 0 until allyCount) {
                if (allyTrapped[a]) {
                    hasTrappedTarget = true
                    break
                }
            }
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
                    pushingBox = pushPlanner.outIsMustBreakout || pushPlanner.outIsImmediatePush
                }
            }
        }

        // 5.7) 主动道具进攻与跨障规划（飞镖狙爆 + 弹簧鞋跨越 Camp 铁丝网/隔离障）
        var strategicSpringMove = false
        if (!selfDangerNow && !shouldUseActiveItem) {
            // 5.7a) 飞镖远程狙爆：不伤己不坑友且能提前瞬爆命中敌人时果断发射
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

            // 5.7b) 弹簧鞋战略跨网/越障：被铁丝网或封锁隔离时优先寻路起跳跨入敌方半场或直达受困目标
            //       若已被铁丝网隔离且存在现成跨网起跳点，优先直奔起跳点跨越（抢占纯炸箱发育泡），避免滞留半场反复刷箱
            if (!shouldUseActiveItem && !urgentAction && (!shouldPlaceBomb || separatedByBarrier) &&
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
                        strategicSpringMove = true
                    }
                }
            }
        }

        if (!urgentAction && !pushingBox && !strategicSpringMove && !shouldUseActiveItem && !selfDangerNow && !shouldPlaceBomb && chosenDir in 0..3 &&
            lastDirIdx in 0..3 && chosenDir == BotSpaceTimeGrid.oppositeDirIndex(lastDirIdx)
        ) {
            val anchorDist = if (oscAnchorPosX == Int.MIN_VALUE) {
                Int.MAX_VALUE
            } else {
                abs(selfPosX - oscAnchorPosX) + abs(selfPosY - oscAnchorPosY)
            }
            if (anchorDist <= OSC_ANCHOR_RADIUS_PX && nowMs - oscLastFlipAtMs <= OSC_FLIP_WINDOW_MS) {
                oscFlipCount++
            } else {
                oscFlipCount = 1
                oscAnchorPosX = selfPosX
                oscAnchorPosY = selfPosY
            }
            oscLastFlipAtMs = nowMs
            if (oscFlipCount >= 2) {
                oscBlockedCell = selfCell
                oscBlockedDir = chosenDir
                oscBlockedUntilMs = nowMs + OSC_BLOCK_MS
                oscBlockedBombCount = obs.bombCount
                chosenDir = -1
                lastDirIdx = -1
                oscFlipCount = 0
                lastPlanAtMs = nowMs - params.replanIntervalMs
            }
        } else if (chosenDir in 0..3 && oscAnchorPosX != Int.MIN_VALUE &&
            abs(selfPosX - oscAnchorPosX) + abs(selfPosY - oscAnchorPosY) >= OSC_CLEAR_DIST_PX
        ) {
            oscFlipCount = 0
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
        itemField = IntArray(cellCount)
        avoidOverwriteItem = BooleanArray(cellCount)
        boxField = IntArray(cellCount)
        interceptField = IntArray(cellCount)
        distToEnemy = IntArray(cellCount)
        walkCost = IntArray(cellCount)
        walkVisited = BooleanArray(cellCount)
        safeDist = IntArray(cellCount)
        cellStaticScore = IntArray(cellCount)
        bfsQueue = IntArray(cellCount)
        bfsInQueue = BooleanArray(cellCount)
        enemyBfsDist = IntArray(cellCount)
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
        var thresholdMs = ((40_000L / spd) + 120L).coerceIn(260L, 600L)
        if (pushPlanner.isActivePushInProgress(obs, obs.selfGridRow, obs.selfGridCol, curDir)) {
            thresholdMs = max(thresholdMs, obs.boxPushHoldMs + 500L)
        }
        if (nowMs - stallTrackSinceMs >= thresholdMs) {
            blockedCell = selfCell
            blockedDir = curDir
            blockedUntilMs = nowMs + 1_000L
            lastPlanAtMs = nowMs - params.replanIntervalMs
            stallTrackSinceMs = nowMs
        }
    }

    /** 发育需求度 `0f..1f`：开局低泡/低威力/低速时接近 1.0，成型后趋近 0.0。 */
    private fun computeFarmNeed(obs: BattleObservationView): Float {
        val bombRatio = (obs.selfBombCapacity.toFloat() / min(obs.selfMaxBombCapacity, 4).coerceAtLeast(1)).coerceIn(0f, 1f)
        val powerRatio = (obs.selfBombPower.toFloat() / min(obs.selfMaxBombPower, 4).coerceAtLeast(1)).coerceIn(0f, 1f)
        val speedGap = (obs.selfMaxSpeedLevel - obs.selfSpeedLevel).coerceAtLeast(0)
        val speedRatio = (1f - speedGap / 3f).coerceIn(0f, 1f)
        val progress = 0.45f * bombRatio + 0.30f * powerRatio + 0.25f * speedRatio
        return (1f - progress).coerceIn(0f, 1f)
    }

    /** 基于自身当前属性与上限计算单个地面道具的边际价值（0 表示无用/满配跳过，兼顾单口袋主动道具覆盖保护）。 */
    private fun marginalItemValue(
        obs: BattleObservationView,
        cat: BattleItemCategory,
        itemType: Int,
        separatedByBarrier: Boolean,
    ): Int {
        if (obs.selfCannotEatItem) return 0
        val heldKind = obs.selfActiveItemKind
        val heldCount = obs.selfActiveItemCount
        val groundKind = BattleAttrCatalog.activeItemKind(itemType)
        // 被铁丝网/墙体隔离且已手持弹簧鞋时，拒绝捡取其他主动道具或载具（骑乘会禁止起跳）以免破坏过河能力
        if (separatedByBarrier && heldKind == ActiveItemKind.SPRING && heldCount > 0 &&
            ((BattleAttrCatalog.isPocketActiveItem(itemType) && groundKind != ActiveItemKind.SPRING) ||
                cat == BattleItemCategory.VEHICLE)
        ) {
            return 0
        }
        // 已持有支持的四大主动道具时，不要主动捡取暂不支持的其他口袋消耗品以免被顶掉
        if (heldKind in SUPPORTED_ACTIVE_KINDS && heldCount > 0 && groundKind == ActiveItemKind.OTHER) {
            return 0
        }
        return when (cat) {
            BattleItemCategory.BOMB -> {
                val cur = obs.selfBombCapacity
                val max = obs.selfMaxBombCapacity
                if (cur >= max) 0
                else when (cur) {
                    1 -> 2500
                    2 -> 2000
                    3 -> 1500
                    4 -> 1000
                    else -> 600
                }
            }
            BattleItemCategory.SPEED -> {
                val gap = obs.selfMaxSpeedLevel - obs.selfSpeedLevel
                if (gap <= 0) 0
                else when {
                    gap >= 3 -> 2400
                    gap == 2 -> 1850
                    else -> 1300
                }
            }
            BattleItemCategory.MAX_SPEED -> if (obs.selfSpeedLevel < obs.selfMaxSpeedLevel) 2700 else 0
            BattleItemCategory.POWER -> {
                val cur = obs.selfBombPower
                val max = obs.selfMaxBombPower
                if (cur >= max) 0
                else when (cur) {
                    1 -> 2100
                    2 -> 1700
                    3 -> 1250
                    4 -> 850
                    else -> 450
                }
            }
            BattleItemCategory.MAX_POWER -> if (obs.selfBombPower < obs.selfMaxBombPower) 2550 else 0
            BattleItemCategory.SUPERMAN -> {
                if (obs.selfBombCapacity < obs.selfMaxBombCapacity ||
                    obs.selfBombPower < obs.selfMaxBombPower ||
                    obs.selfSpeedLevel < obs.selfMaxSpeedLevel
                ) 3200 else 0
            }
            BattleItemCategory.VEHICLE -> {
                if (obs.selfIsRiding) return 0
                val ship = BattleAttrCatalog.shipSpecForItem(itemType)
                if (ship == null) 1400
                else {
                    val shipPx = BattleAttrCatalog.speedLevelToPxPerSec(ship.speedLevel)
                    when {
                        ship.canPassBox -> 2500
                        shipPx >= obs.selfSpeedPxPerSec -> 2100
                        else -> 700 // 龟速载具虽然能挡一次伤害，但太慢不值得大绕路
                    }
                }
            }
            BattleItemCategory.SPRING -> when {
                separatedByBarrier && heldKind != ActiveItemKind.SPRING -> 4500
                separatedByBarrier && heldCount < 2 -> 2200
                heldKind == ActiveItemKind.NONE -> 1350
                heldKind == ActiveItemKind.SPRING && heldCount < 3 -> 550
                else -> 450
            }
            BattleItemCategory.SHIELD -> when {
                heldKind == ActiveItemKind.NONE -> 1450
                heldKind == ActiveItemKind.SHIELD && heldCount < 2 -> 600
                heldKind == ActiveItemKind.DART -> 700
                else -> 350
            }
            BattleItemCategory.NEEDLE -> when {
                heldKind == ActiveItemKind.NONE -> 1350
                heldKind == ActiveItemKind.NEEDLE -> 0
                heldKind == ActiveItemKind.DART -> 600
                else -> 300
            }
            BattleItemCategory.DART -> when {
                heldKind == ActiveItemKind.NONE -> 1200
                heldKind == ActiveItemKind.DART && heldCount < 3 -> 450
                else -> 250
            }
            BattleItemCategory.KICK -> if (!obs.selfCanKick) 1100 else 0
            BattleItemCategory.PUNCH -> if (!obs.selfCanPunch) 950 else 0
            BattleItemCategory.SPECIAL -> if (heldKind in SUPPORTED_ACTIVE_KINDS && heldCount > 0) 0 else 400
            BattleItemCategory.LUCCI,
            BattleItemCategory.OTHER -> 0
        }
    }

    private fun buildMarginalItemField(
        obs: BattleObservationView,
        cols: Int,
        cellCount: Int,
        stepMs: Int,
        separatedByBarrier: Boolean,
    ) {
        itemField.fill(0, 0, cellCount)
        avoidOverwriteItem.fill(false, 0, cellCount)
        hasAvoidOverwriteItems = false
        if (obs.selfCannotEatItem) return
        val heldKind = obs.selfActiveItemKind
        val heldCount = obs.selfActiveItemCount
        bfsInQueue.fill(false, 0, cellCount)
        var head = 0
        var tail = 0
        var qSize = 0
        val n = obs.groundItemCount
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
            val value = marginalItemValue(obs, cat, itemType, separatedByBarrier)
            if (value <= 0) continue
            // 若该道具很快就要被水柱烧毁，折减价值，避免白跑一趟
            val danger = obs.dangerAt(r, c)
            val adjValue = if (danger in 0..stepMs) value / 3 else value
            if (adjValue > itemField[cell]) {
                itemField[cell] = adjValue
                if (!bfsInQueue[cell]) {
                    bfsInQueue[cell] = true
                    bfsQueue[tail] = cell
                    tail = if (tail + 1 == cellCount) 0 else tail + 1
                    qSize++
                }
            }
        }
        val rows = grid.rows
        val decay = params.itemDecayPerStep
        while (qSize > 0) {
            val cur = bfsQueue[head]
            head = if (head + 1 == cellCount) 0 else head + 1
            qSize--
            bfsInQueue[cur] = false
            val nextVal = itemField[cur] - decay
            if (nextVal <= 0) continue
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (grid.terrain[nCell] == BotSpaceTimeGrid.TERRAIN_EMPTY &&
                    grid.bombAtCell[nCell] < 0 &&
                    nextVal > itemField[nCell]
                ) {
                    itemField[nCell] = nextVal
                    if (!bfsInQueue[nCell]) {
                        bfsInQueue[nCell] = true
                        bfsQueue[tail] = nCell
                        tail = if (tail + 1 == cellCount) 0 else tail + 1
                        qSize++
                    }
                }
            }
        }
    }

    /** 计算多箱发育价值场：仅对存在局域逃生通道的空地按“一泡能炸多少个未爆箱子”打分并向外扩散。 */
    private fun buildBoxYieldField(
        obs: BattleObservationView,
        cols: Int,
        cellCount: Int,
        farmNeed: Float,
        stepMs: Int,
        canPassBox: Boolean,
    ) {
        boxField.fill(0, 0, cellCount)
        if (obs.selfActiveBombs >= obs.selfBombCapacity) return
        bfsInQueue.fill(false, 0, cellCount)
        val power = obs.selfBombPower
        val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
        val maxEscapeSteps = ((fuseMs - 250) / stepMs.coerceAtLeast(100)).coerceIn(2, 10)
        val scale = (0.35f + 0.95f * farmNeed) * (params.boxFarmWeightPct / 100f)
        var head = 0
        var tail = 0
        var qSize = 0
        for (cell in 0 until cellCount) {
            if (grid.terrain[cell] != BotSpaceTimeGrid.TERRAIN_EMPTY || grid.bombAtCell[cell] >= 0) continue
            val hits = grid.countNewBoxesHitAt(cell, power)
            if (hits <= 0) continue
            // 过滤放泡后必死的口袋中心格，避免它与唯一安全放泡邻格抢分拉平
            if (!grid.hasLocalEscapeForBomb(cell, power, maxEscapeSteps, canPassBox, avoidObstacles = false)) continue
            val base = when (hits) {
                1 -> 460
                2 -> 960
                3 -> 1420
                else -> 1820
            }
            val score = (base * scale).toInt()
            if (score > boxField[cell]) {
                boxField[cell] = score
                if (!bfsInQueue[cell]) {
                    bfsInQueue[cell] = true
                    bfsQueue[tail] = cell
                    tail = if (tail + 1 == cellCount) 0 else tail + 1
                    qSize++
                }
            }
        }
        val rows = grid.rows
        while (qSize > 0) {
            val cur = bfsQueue[head]
            head = if (head + 1 == cellCount) 0 else head + 1
            qSize--
            bfsInQueue[cur] = false
            val nextVal = boxField[cur] - 180
            if (nextVal <= 0) continue
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (grid.terrain[nCell] == BotSpaceTimeGrid.TERRAIN_EMPTY &&
                    grid.bombAtCell[nCell] < 0 &&
                    nextVal > boxField[nCell]
                ) {
                    boxField[nCell] = nextVal
                    if (!bfsInQueue[nCell]) {
                        bfsInQueue[nCell] = true
                        bfsQueue[tail] = nCell
                        tail = if (tail + 1 == cellCount) 0 else tail + 1
                        qSize++
                    }
                }
            }
        }
    }

    /** 预测未受困敌方的短距安全逃生走廊，标出包抄咽喉格（Intercept Field）。 */
    private fun buildEnemyInterceptField(cols: Int, cellCount: Int) {
        interceptField.fill(0, 0, cellCount)
        val rows = grid.rows
        for (i in 0 until enemyCount) {
            if (enemyTrapped[i]) continue
            val ec = enemyCells[i]
            enemyBfsDist.fill(INF_DIST, 0, cellCount)
            enemyBfsDist[ec] = 0
            var head = 0
            var tail = 0
            bfsQueue[tail++] = ec
            while (head < tail) {
                val cur = bfsQueue[head++]
                val dist = enemyBfsDist[cur]
                if (dist >= 5) continue
                val r = cur / cols
                val c = cur % cols
                for (d in 0 until 4) {
                    val nr = r + BotSpaceTimeGrid.DIR_DR[d]
                    val nc = c + BotSpaceTimeGrid.DIR_DC[d]
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    val nCell = nr * cols + nc
                    if (enemyBfsDist[nCell] != INF_DIST) continue
                    if (grid.terrain[nCell] != BotSpaceTimeGrid.TERRAIN_EMPTY || grid.bombAtCell[nCell] >= 0) continue
                    enemyBfsDist[nCell] = dist + 1
                    bfsQueue[tail++] = nCell
                }
            }

            // 对敌人 1..4 步可达的逃生格打封口分：出路越少（咽喉/死角入口）封口价值越高
            for (k in 1 until tail) {
                val cell = bfsQueue[k]
                val d = enemyBfsDist[cell]
                if (d !in 1..4) continue
                val exits = grid.countEscapeDirs(cell, 0, canPassBox = false, avoidObstacles = false)
                var bonus = params.interceptBonus - d * 75
                if (exits in 1..2) {
                    bonus += params.chokepointBonus
                }
                if (bonus > interceptField[cell]) {
                    interceptField[cell] = bonus
                }
            }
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
                allyTrappedRemMs[allyCount] = obs.slotTrappedRemainingMs(slot)
                allyCount++
            } else {
                enemyCells[enemyCount] = cell
                enemyTrapped[enemyCount] = obs.slotIsTrapped(slot)
                enemyTrappedRemMs[enemyCount] = obs.slotTrappedRemainingMs(slot)
                enemySpeedPx[enemyCount] = obs.slotSpeedPxPerSec(slot)
                enemyCount++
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
                g.countEscapeDirs(c, 0, canPassBox, avoidObstacles = true) >= 3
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
                if (BotSpaceTimeGrid.blocksMove(g.terrain[nCell])) continue
                if (g.terrain[nCell] == BotSpaceTimeGrid.TERRAIN_BOX && !canPassBox) continue
                if (g.bombAtCell[nCell] >= 0) continue
                safeDist[nCell] = nd
                bfsQueue[tail++] = nCell
            }
        }
    }

    private fun buildStaticScores(g: BotSpaceTimeGrid, bombPower: Int, farmNeed: Float, canPlaceBomb: Boolean) {
        val rows = g.rows
        val cols = g.cols
        val cellCount = g.cellCount
        val centerR = rows / 2
        val centerC = cols / 2
        val chaseScale = 0.65f + 0.60f * (1f - farmNeed)
        val safeMargin = if (bombPower < 2) 2 else 1

        for (cell in 0 until cellCount) {
            val r = cell / cols
            val c = cell % cols

            var minEnemyManh = 1000
            var trappedBonus = 0
            var lineBonus = 0
            var lTrapBonus = 0

            for (i in 0 until enemyCount) {
                val ec = enemyCells[i]
                val er = ec / cols
                val ecol = ec % cols
                val drAbs = abs(r - er)
                val dcAbs = abs(c - ecol)
                val manh = drAbs + dcAbs
                if (manh < minEnemyManh) minEnemyManh = manh
                if (enemyTrapped[i]) {
                    val b = 4600 - 240 * manh
                    if (b > trappedBonus) trappedBonus = b
                } else {
                    if (manh in 1..bombPower && (r == er || c == ecol)) {
                        if (isClearLine(g, r, c, er, ecol)) {
                            lineBonus = params.linePressureBonus
                        }
                    } else if (drAbs in 1..2 && dcAbs in 1..2 && canPlaceBomb) {
                        val b = 150 - 25 * (drAbs + dcAbs)
                        if (b > lTrapBonus) lTrapBonus = b
                    }
                }
            }

            var score = 0
            if (minEnemyManh <= 999) {
                val d = if (distToEnemy[cell] < INF_DIST) distToEnemy[cell] else walkCost[cell]
                if (d < INF_WALK_COST) {
                    val effChaseScale = if (preferWireBreakout) max(chaseScale, 1.45f) else chaseScale
                    score += ((params.enemyChaseBase - params.enemyChaseStepDecay * d) * effChaseScale).toInt()
                }
            }

            // 控中逼角：偏向棋盘中心抢占制高点，把对手挤向边缘死角
            val centerDist = abs(r - centerR) + abs(c - centerC)
            score += ((14 - centerDist).coerceAtLeast(0) * 12)

            // 道具边际场 + 多箱发育场 + 敌方封口场（手持弹簧破网期压低边角刷箱吸引，直奔铁丝网）
            score += itemField[cell]
            score += if (preferWireBreakout) boxField[cell] / 3 else boxField[cell]
            score += (interceptField[cell] * chaseScale).toInt()

            if (trappedBonus > 0) {
                score += trappedBonus
            } else if (minEnemyManh < safeMargin) {
                score -= 220 * (safeMargin - minEnemyManh)
            }

            score += lineBonus + lTrapBonus

            // 地面陷阱罚分
            if (g.hasObstacle[cell]) {
                score -= params.obstaclePenalty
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
        avoidObstacles: Boolean,
        canPlaceBombFlag: Boolean,
        bombPower: Int,
        farmNeed: Float,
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
        scBestEscapeDirs = 0

        val cellCount = g.cellCount
        val cols = g.cols
        val rows = g.rows
        if (startCell !in 0 until cellCount) return false

        val cappedMaxBucket = maxBucket.coerceIn(0, MAX_SEARCH_BUCKET)
        val cappedStartBucket = startBucket.coerceIn(0, cappedMaxBucket)
        val stepBuckets = ((stepMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(1)
        val effectiveInvuln = if (scoringMode) invulnBuckets else 0

        if (scoringMode && !inDangerMode) {
            buildStaticScores(g, bombPower, farmNeed, canPlaceBomb = canPlaceBombFlag)
        }

        val stateLimit = cellCount * (cappedMaxBucket + 1)
        stVisited.fill(0, 0, stateLimit)
        cellReached.fill(false, 0, cellCount)

        if (effectiveInvuln <= cappedStartBucket && g.isUnsafeBucketRange(startCell, cappedStartBucket, cappedStartBucket)) {
            return false
        }

        // 预计算起点连续原地等待可安全维持到的最大桶号，防止 FIFO 队列中“走出再走回起点”的绕路抢占 WAIT_MARK 等待链
        var pureWaitMaxBucket = cappedStartBucket
        run {
            var wb = cappedStartBucket + 1
            while (wb <= cappedMaxBucket) {
                val cf = max(wb - 1, effectiveInvuln)
                if (cf <= wb && g.isUnsafeBucketRange(startCell, cf, wb)) break
                pureWaitMaxBucket = wb
                wb++
            }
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
            val firstDir = if (mark == START_MARK.toInt() || mark == WAIT_MARK.toInt()) -1 else (mark - 1)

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
                                score = escapeDirs * 180 - bucket * 65
                                if (escapeDirs < 2) score -= 450
                                val sd = safeDist[cell]
                                if (sd < INF_DIST) score -= 95 * min(sd, 12)
                                if (g.hasObstacle[cell]) score -= 220
                            } else {
                                // 仅在局部存在近敌或水泡威胁时保留全额死角/安全距离惩罚，避免无威胁封路期在安全中心死锁
                                val localThreat = distToEnemy[cell] <= LOCAL_THREAT_DIST || g.cellBombMask[cell] != 0L
                                if (localThreat) {
                                    score = cellStaticScore[cell] + escapeDirs * 70 - bucket * 3
                                    if (escapeDirs < 2) score -= 200
                                    val sd = safeDist[cell]
                                    if (sd < INF_DIST) score -= 45 * min(sd, 12)
                                } else {
                                    score = cellStaticScore[cell] + escapeDirs * 20 - bucket * 3
                                    if (escapeDirs < 2) score -= 25
                                    val sd = safeDist[cell]
                                    if (sd < INF_DIST) score -= 10 * min(sd, 12)
                                }
                            }
                            if (prevDirIdx in 0..3 && firstDir in 0..3) {
                                if (firstDir == prevDirIdx) score += params.dirInertiaBonus
                                else if (firstDir == BotSpaceTimeGrid.oppositeDirIndex(prevDirIdx)) score -= params.dirInertiaBonus
                            }
                            if (firstDir < 0) score -= 18
                        } else {
                            score = -bucket
                        }

                        if (!scFound || score > scBestScore) {
                            scFound = true
                            scBestScore = score
                            scBestDir = firstDir
                            scBestEscapeDirs = escapeDirs
                        }
                    }
                }
            }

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

            // 2) 四向移动（起始格按真实剩余像素距离算首步耗时）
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
                if (nCell == startCell && firstDir >= 0 && nextBucket <= pureWaitMaxBucket) continue
                if (avoidOverwrite && avoidOverwriteItem[nCell]) continue
                if (!g.isPassableAt(nCell, timeMs, canPassBox, avoidObstacles)) continue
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

    /** 紧急时空 BFS：精确按 `trappedRemainingMs` 判断能否在爆泡前安全赶到救队友或补刀敌人。 */
    private fun searchUrgentTrappedTarget(
        g: BotSpaceTimeGrid,
        startCell: Int,
        stepMs: Int,
        startPosX: Int,
        startPosY: Int,
        speedPx: Long,
        canPassBox: Boolean,
        invulnBuckets: Int,
        startBlockedMask: Int,
        targetAllies: Boolean,
    ): Int {
        var hasTarget = false
        if (targetAllies) {
            for (i in 0 until allyCount) if (allyTrapped[i]) { hasTarget = true; break }
        } else {
            for (i in 0 until enemyCount) if (enemyTrapped[i]) { hasTarget = true; break }
        }
        if (!hasTarget) return -2

        val cellCount = g.cellCount
        val cols = g.cols
        val rows = g.rows
        val maxUrgentBucket = 35 // 最长 3.5s 内可达才紧急冲刺
        val stepBuckets = ((stepMs + 99) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(1)

        if (invulnBuckets == 0 && g.isUnsafeBucketRange(startCell, 0, 0)) return -2
        stVisited.fill(0, 0, cellCount * (maxUrgentBucket + 1))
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
            val arrivalMs = bucket * BotSpaceTimeGrid.BUCKET_MS

            if (targetAllies) {
                for (i in 0 until allyCount) {
                    if (allyTrapped[i] && allyCells[i] == cell) {
                        val rem = allyTrappedRemMs[i]
                        if (rem <= 0L || arrivalMs + 250L < rem) {
                            val safeEnd = (bucket + 6).coerceAtMost(BotSpaceTimeGrid.MAX_BUCKET_INDEX)
                            val checkFrom = max(bucket, invulnBuckets)
                            if ((checkFrom > safeEnd || !g.isUnsafeBucketRange(cell, checkFrom, safeEnd)) &&
                                g.countEscapeDirs(cell, bucket, canPassBox, avoidObstacles = false) > 0 &&
                                bucket < bestBucket
                            ) {
                                bestBucket = bucket
                                bestDir = firstDir
                            }
                        }
                    }
                }
            } else {
                for (i in 0 until enemyCount) {
                    if (enemyTrapped[i] && enemyCells[i] == cell) {
                        val rem = enemyTrappedRemMs[i]
                        if (rem <= 0L || arrivalMs + 250L < rem) {
                            val safeEnd = (bucket + 6).coerceAtMost(BotSpaceTimeGrid.MAX_BUCKET_INDEX)
                            val checkFrom = max(bucket, invulnBuckets)
                            if ((checkFrom > safeEnd || !g.isUnsafeBucketRange(cell, checkFrom, safeEnd)) &&
                                g.countEscapeDirs(cell, bucket, canPassBox, avoidObstacles = false) > 0 &&
                                bucket < bestBucket
                            ) {
                                bestBucket = bucket
                                bestDir = firstDir
                            }
                        }
                    }
                }
            }

            if (bucket >= bestBucket) continue

            val isOriginStart = cell == startCell && firstDir < 0
            val checkFrom = max(bucket, invulnBuckets)
            val r = cell / cols
            val c = cell % cols

            val wb = bucket + 1
            if (wb <= maxUrgentBucket && (checkFrom > wb || !g.isUnsafeBucketRange(cell, checkFrom, wb))) {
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
                if (nb > maxUrgentBucket) continue
                val nCell = nr * cols + nc
                if (!g.isPassableAt(nCell, arrivalMs, canPassBox, avoidObstacles = true)) continue
                if (checkFrom <= nb &&
                    (g.isUnsafeBucketRange(cell, checkFrom, nb) || g.isUnsafeBucketRange(nCell, checkFrom, nb))
                ) {
                    continue
                }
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
        farmNeed: Float,
        blockMask: Int,
        walkCostBefore: Int,
        allowBarbedWire: Boolean,
        separatedByBarrier: Boolean,
    ): Int {
        val rows = grid.rows
        val cols = grid.cols
        val cellCount = grid.cellCount
        val power = obs.selfBombPower
        val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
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
                    val prio = hits * 280 - d * 150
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
                if (!grid.isPassableAt(nCell, curArrive, canPassBox, avoidObstacles = true)) continue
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
            val fullHorizonBucket = ((totalFuseMs + flameMs + 99) / BotSpaceTimeGrid.BUCKET_MS + 1)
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
                    minBucket = fullHorizonBucket,
                    maxBucket = MAX_SEARCH_BUCKET,
                    requireEscapeAtEnd = true,
                    scoringMode = false,
                    inDangerMode = true,
                    invulnBuckets = 0,
                    canPassBox = false,
                    avoidObstacles = false,
                    canPlaceBombFlag = false,
                    bombPower = 1,
                    farmNeed = 0f,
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
                avoidObstacles = false,
                canPlaceBombFlag = false,
                bombPower = power,
                farmNeed = farmNeed,
                prevDirIdx = -1,
                startBlockedMask = 0,
                startBucket = arriveBucket,
                avoidOverwrite = hasAvoidOverwriteItems,
            )
            if (!selfCanEscape) continue
            val escapeFreedom = scBestEscapeDirs

            var newBoxesDestroyed = 0
            var chippedBoxes = 0
            for (c in 0 until cellCount) {
                if (simGrid.terrain[c] == BotSpaceTimeGrid.TERRAIN_BOX) {
                    if (simGrid.boxDestroyMs[c] < grid.boxDestroyMs[c]) {
                        newBoxesDestroyed++
                    } else if (simGrid.simBoxHp[c] < grid.simBoxHp[c]) {
                        chippedBoxes++
                    }
                }
            }
            val boxProgressHalfUnits = newBoxesDestroyed * 2 + chippedBoxes
            if (boxProgressHalfUnits == 0) continue

            var walkSaved = 0
            if (newBoxesDestroyed > 0 && walkCostBefore < INF_WALK_COST) {
                computeWalkCostDijkstra(simGrid, cols, cellCount, allowBarbedWire = allowBarbedWire)
                walkSaved = (walkCostBefore - walkCost[selfCell]).coerceAtLeast(0)
            }
            val boxValue = ((boxProgressHalfUnits * params.bombBoxBaseScore * (0.65f + 0.75f * farmNeed)) / 2f).toInt() +
                walkSaved * 90
            val minThreshold = if (escapeFreedom <= 1 && distToEnemy[cand] <= LOCAL_THREAT_DIST) 420 else 120
            if (boxValue < minThreshold) continue

            val candScore = 1000 + boxValue - dist * 130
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
        return hasAcceleratedChainHit(base, sim, cell)
    }

    private fun hasAcceleratedChainHit(
        base: BotSpaceTimeGrid,
        sim: BotSpaceTimeGrid,
        cell: Int,
    ): Boolean {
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
        const val BRAIN_ID = "tactical"
        private const val MAX_SEARCH_BUCKET = 80
        private const val LOCAL_THREAT_DIST = 6
        private const val MAX_BOMB_SITE_DIST = 6
        private const val TOP_BOMB_CANDIDATES = 4
        private const val OSC_ANCHOR_RADIUS_PX = 16
        private const val OSC_CLEAR_DIST_PX = 18
        private const val OSC_FLIP_WINDOW_MS = 120L
        private const val OSC_BLOCK_MS = 320L
        private const val INF_DIST = 1000
        private const val INF_WALK_COST = 1000
        private const val START_MARK: Byte = 6
        private const val WAIT_MARK: Byte = 5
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
