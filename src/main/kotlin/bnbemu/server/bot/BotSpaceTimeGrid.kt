package bnbemu.server.bot

import bnbemu.data.TileKind
import kotlin.math.min

/**
 * 零堆分配、线程隔离的泡泡堂时空危险图引擎（每 Bot 实例独享复用数组）。
 *
 * - 支持任意 `rows × cols` 棋盘尺寸；
 * - 支持多耐久箱子（`tileHpAt`）、滑行水泡续命引信（`bombIsMovingAt` / `bombLandingFuseMsAt`）、
 *   精确火焰剩余窗口（`flameRemainingMsAt`）与真实 `flameWindowMs`；
 * - 支持按需注入 1~2 颗假想水泡做反事实前瞻（单泡验证 / 二连泡封杀验证）；
 * - 使用 64-bit 位掩码与安全格 fast-path 构建 82 桶前缀和，单次区间安全查询 O(1)。
 */
internal class BotSpaceTimeGrid {

    var rows: Int = 0
        private set
    var cols: Int = 0
        private set
    var cellCount: Int = 0
        private set

    /** 本轮模拟中实际参与计算的活跃泡总数（含假想泡）。 */
    var bombCount: Int = 0
        private set

    /** 本轮模拟中全场最晚火焰熄灭时刻（ms）。 */
    var latestEventMs: Int = 0
        private set

    /** 每格静态地形分类（0=空/草丛, 1=墙, 2=箱子, 3=挡人不挡火的铁丝网）。 */
    var terrain = ByteArray(0)
        private set

    /** 每格是否为可移动箱子（[TileKind.MOVABLE_BOX]）。 */
    var isMovableBox = BooleanArray(0)
        private set

    /** 本轮观测中棋盘上存活的可移动箱总数（为 0 时推箱规划 O(1) 短路）。 */
    var movableBoxCount: Int = 0
        private set

    /** 每格是否有地面陷阱/障碍物。 */
    var hasObstacle = BooleanArray(0)
        private set

    /** 每格地面是否为固定钉子/地刺（放泡/落泡其上立即引爆）。 */
    var isPinTile = BooleanArray(0)
        private set

    /** 每格当前活跃火焰剩余时间（ms）。 */
    var cellFlameRemMs = IntArray(0)
        private set

    /** 每格箱子在本次模拟中被彻底炸毁的时刻（ms；未炸毁为 [INF_TIME]）。 */
    var boxDestroyMs = IntArray(0)
        private set

    /** 每格是否已有活跃泡（存放 bombIdx，无泡为 `-1`）。 */
    var bombAtCell = IntArray(0)
        private set

    /** 每格被哪些泡的水柱覆盖（64-bit 掩码）。 */
    var cellBombMask = LongArray(0)
        private set

    /** 100ms 时间桶危险前缀和：`dangerPrefix[cell * BUCKETS + b]`，b in 0..81。 */
    var dangerPrefix = ByteArray(0)
        private set

    /** 每颗泡的位置、威力与模拟后的真实引爆/火焰结束时刻。 */
    val bombCell = IntArray(MAX_BOMBS)
    val bombPower = IntArray(MAX_BOMBS)
    val bombOwner = IntArray(MAX_BOMBS)
    val bombExplodeMs = IntArray(MAX_BOMBS)
    val bombFlameEndMs = IntArray(MAX_BOMBS)
    private val bombProcessed = BooleanArray(MAX_BOMBS)
    /** 本次模拟结束后各格箱子的剩余耐久（可用于感知多耐久箱受击进展）。 */
    var simBoxHp = IntArray(0)
        private set

    fun ensureSize(rows: Int, cols: Int) {
        val count = rows * cols
        this.rows = rows
        this.cols = cols
        this.cellCount = count
        if (terrain.size < count) {
            terrain = ByteArray(count)
            isMovableBox = BooleanArray(count)
            hasObstacle = BooleanArray(count)
            isPinTile = BooleanArray(count)
            cellFlameRemMs = IntArray(count)
            boxDestroyMs = IntArray(count)
            bombAtCell = IntArray(count)
            cellBombMask = LongArray(count)
            dangerPrefix = ByteArray(count * BUCKETS)
            simBoxHp = IntArray(count)
        }
    }

    fun cellIndex(row: Int, col: Int): Int = row * cols + col
    fun rowOf(cell: Int): Int = cell / cols
    fun colOf(cell: Int): Int = cell % cols

    /**
     * 基于当前观测构建时空危险图；可选追加 1~2 颗假想水泡或 1 次假想推箱位移（`pushFromCell -> pushToCell`）用于反事实前瞻。
     *
     * @return 若假想泡或假想推箱位置非法，返回 `false`。
     */
    fun build(
        obs: BattleObservationView,
        extraCell1: Int = -1,
        extraPower1: Int = 1,
        extraFuseMs1: Int = 0,
        extraOwner1: Int = -1,
        extraCell2: Int = -1,
        extraPower2: Int = 1,
        extraFuseMs2: Int = 0,
        extraOwner2: Int = -1,
        pushFromCell: Int = -1,
        pushToCell: Int = -1,
        detonateBombId: Int = -1,
        detonateAtMs: Int = 0,
    ): Boolean {
        val rCount = obs.boardRows
        val cCount = obs.boardCols
        if (rCount <= 0 || cCount <= 0) return false
        ensureSize(rCount, cCount)

        var maxEvent = 0
        var mBoxCount = 0
        var idx = 0
        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                val kind = obs.tileKindAt(r, c)
                terrain[idx] = when {
                    kind == TileKind.WALL -> TERRAIN_WALL
                    kind == TileKind.BARBED_WIRE -> TERRAIN_BARBED_WIRE
                    kind.destructible -> TERRAIN_BOX
                    else -> TERRAIN_EMPTY
                }
                val movable = kind == TileKind.MOVABLE_BOX
                isMovableBox[idx] = movable
                if (movable) mBoxCount++
                simBoxHp[idx] = if (kind.destructible) obs.tileHpAt(r, c).coerceAtLeast(1) else 0
                hasObstacle[idx] = obs.hasObstacleAt(r, c)
                isPinTile[idx] = obs.isPinTileAt(r, c)
                val fRem = obs.flameRemainingMsAt(r, c).coerceIn(0, MAX_HORIZON_MS)
                cellFlameRemMs[idx] = fRem
                if (fRem > maxEvent) maxEvent = fRem
                boxDestroyMs[idx] = INF_TIME
                bombAtCell[idx] = -1
                cellBombMask[idx] = 0L
                idx++
            }
        }
        movableBoxCount = mBoxCount

        // 0) 可选假想推箱位移（在水柱传播之前生效，自动反映箱子位移对火焰阻断与通路的影响）
        if (pushFromCell >= 0 || pushToCell >= 0) {
            if (pushFromCell !in 0 until cellCount || pushToCell !in 0 until cellCount || pushFromCell == pushToCell) {
                return false
            }
            if (!isMovableBox[pushFromCell] || terrain[pushToCell] != TERRAIN_EMPTY) {
                return false
            }
            val movedHp = simBoxHp[pushFromCell].coerceAtLeast(1)
            terrain[pushFromCell] = TERRAIN_EMPTY
            isMovableBox[pushFromCell] = false
            simBoxHp[pushFromCell] = 0
            terrain[pushToCell] = TERRAIN_BOX
            isMovableBox[pushToCell] = true
            simBoxHp[pushToCell] = movedHp
        }

        // 1) 装载场上真实活跃水泡
        var n = 0
        val realBombs = obs.bombCount
        for (i in 0 until realBombs) {
            if (n >= MAX_BOMBS) break
            val br = obs.bombRowAt(i)
            val bc = obs.bombColAt(i)
            if (br !in 0 until rCount || bc !in 0 until cCount) continue
            val cell = br * cCount + bc
            if (bombAtCell[cell] >= 0) continue

            val rawRem = obs.bombRemainingMsAt(i)
            var effectiveRem = when {
                cellFlameRemMs[cell] > 0 -> 0L
                !obs.bombIsMovingAt(i) && isPinTile[cell] -> 0L
                obs.bombIsMovingAt(i) -> rawRem + if (isPinTile[cell]) 0L else obs.bombLandingFuseMsAt(i)
                obs.bombIsRemoteAt(i) -> min(rawRem, REMOTE_ASSUMED_MS)
                else -> rawRem
            }.coerceIn(0L, MAX_HORIZON_MS.toLong()).toInt()
            if (detonateBombId >= 0 && obs.bombIdAt(i) == detonateBombId) {
                val forced = detonateAtMs.coerceIn(0, MAX_HORIZON_MS)
                if (forced < effectiveRem) effectiveRem = forced
            }

            bombCell[n] = cell
            bombPower[n] = obs.bombPowerAt(i).coerceIn(1, 15)
            bombOwner[n] = obs.bombOwnerAt(i)
            bombExplodeMs[n] = effectiveRem
            bombProcessed[n] = false
            bombAtCell[cell] = n
            n++
        }

        // 2) 装载可选假想泡 #1 / #2
        if (extraCell1 >= 0) {
            if (n >= MAX_BOMBS || extraCell1 >= cellCount) return false
            if (bombAtCell[extraCell1] >= 0 || terrain[extraCell1] != TERRAIN_EMPTY) return false
            bombCell[n] = extraCell1
            bombPower[n] = extraPower1.coerceIn(1, 15)
            bombOwner[n] = extraOwner1
            bombExplodeMs[n] = if (cellFlameRemMs[extraCell1] > 0 || isPinTile[extraCell1]) 0 else extraFuseMs1.coerceIn(0, MAX_HORIZON_MS)
            bombProcessed[n] = false
            bombAtCell[extraCell1] = n
            n++
        }
        if (extraCell2 >= 0) {
            if (n >= MAX_BOMBS || extraCell2 >= cellCount) return false
            if (bombAtCell[extraCell2] >= 0 || terrain[extraCell2] != TERRAIN_EMPTY) return false
            bombCell[n] = extraCell2
            bombPower[n] = extraPower2.coerceIn(1, 15)
            bombOwner[n] = extraOwner2
            bombExplodeMs[n] = if (cellFlameRemMs[extraCell2] > 0 || isPinTile[extraCell2]) 0 else extraFuseMs2.coerceIn(0, MAX_HORIZON_MS)
            bombProcessed[n] = false
            bombAtCell[extraCell2] = n
            n++
        }

        bombCount = n
        val flameMs = obs.flameWindowMs.toInt().coerceIn(100, 3_000)

        // 3) 按最早引爆时刻贪心展开水柱与连锁引爆
        for (step in 0 until n) {
            var bestIdx = -1
            var bestTime = INF_TIME
            for (i in 0 until n) {
                if (!bombProcessed[i] && bombExplodeMs[i] < bestTime) {
                    bestTime = bombExplodeMs[i]
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            bombProcessed[bestIdx] = true

            val center = bombCell[bestIdx]
            val power = bombPower[bestIdx]
            val bit = 1L shl bestIdx
            cellBombMask[center] = cellBombMask[center] or bit

            val cr = center / cCount
            val cc = center % cCount

            for (d in 0 until 4) {
                val dr = DIR_DR[d]
                val dc = DIR_DC[d]
                for (dist in 1..power) {
                    val nr = cr + dr * dist
                    val nc = cc + dc * dist
                    if (nr !in 0 until rCount || nc !in 0 until cCount) break
                    val ncIdx = nr * cCount + nc
                    val t = terrain[ncIdx]
                    // 只有墙截断水柱；铁丝网（TERRAIN_BARBED_WIRE）挡人不挡火，射线照常穿过。
                    if (t == TERRAIN_WALL) break

                    if (t == TERRAIN_BOX && simBoxHp[ncIdx] > 0) {
                        cellBombMask[ncIdx] = cellBombMask[ncIdx] or bit
                        simBoxHp[ncIdx]--
                        if (simBoxHp[ncIdx] == 0 && bestTime < boxDestroyMs[ncIdx]) {
                            boxDestroyMs[ncIdx] = bestTime
                        }
                        break
                    }

                    cellBombMask[ncIdx] = cellBombMask[ncIdx] or bit
                    val other = bombAtCell[ncIdx]
                    if (other >= 0 && other != bestIdx && !bombProcessed[other] && bombExplodeMs[other] > bestTime) {
                        bombExplodeMs[other] = bestTime
                    }
                }
            }
        }

        for (i in 0 until n) {
            val endMs = (bombExplodeMs[i] + flameMs).coerceAtMost(MAX_HORIZON_MS)
            bombFlameEndMs[i] = endMs
            if (endMs > maxEvent) maxEvent = endMs
        }
        latestEventMs = maxEvent

        // 4) 构建每格 82 桶危险前缀和（安全格走 fast-path）
        for (cell in 0 until cellCount) {
            val base = cell * BUCKETS
            val mask = cellBombMask[cell]
            val fRem = cellFlameRemMs[cell]
            if (mask == 0L && fRem == 0) {
                dangerPrefix.fill(0, base, base + BUCKETS)
                continue
            }
            dangerPrefix[base] = 0
            var acc = 0
            for (b in 0 until MAX_BUCKET_INDEX + 1) {
                val tStart = b * BUCKET_MS
                val tEnd = tStart + BUCKET_MS
                var unsafe = tStart < fRem
                if (!unsafe && mask != 0L) {
                    var remMask = mask
                    while (remMask != 0L) {
                        val bIdx = remMask.countTrailingZeroBits()
                        remMask = remMask and (remMask - 1L)
                        if (bombExplodeMs[bIdx] < tEnd && bombFlameEndMs[bIdx] > tStart) {
                            unsafe = true
                            break
                        }
                    }
                }
                if (unsafe) acc++
                dangerPrefix[base + b + 1] = acc.toByte()
            }
        }

        return true
    }

    /** O(1) 查询桶区间 `[b0, b1]`（闭区间，每桶 100ms）内该格是否存在任意火焰危险。 */
    fun isUnsafeBucketRange(cell: Int, b0: Int, b1: Int): Boolean {
        if (cell !in 0 until cellCount) return true
        if (b0 > b1) return false
        val start = b0.coerceIn(0, MAX_BUCKET_INDEX)
        val end = b1.coerceIn(0, MAX_BUCKET_INDEX)
        val base = cell * BUCKETS
        return dangerPrefix[base + end + 1] != dangerPrefix[base + start]
    }

    /** O(1) 查询时间区间 `[t0Ms, t1Ms]` 内该格是否存在任意火焰危险。 */
    fun isUnsafeMsRange(cell: Int, t0Ms: Int, t1Ms: Int): Boolean {
        if (cell !in 0 until cellCount || t1Ms < t0Ms) return cell !in 0 until cellCount
        val b0 = (t0Ms.coerceAtLeast(0) / BUCKET_MS).coerceAtMost(MAX_BUCKET_INDEX)
        val b1 = (t1Ms.coerceAtLeast(0) / BUCKET_MS).coerceAtMost(MAX_BUCKET_INDEX)
        return isUnsafeBucketRange(cell, b0, b1)
    }

    /** 某格在全时间轴（0..latestEventMs）内是否会被波及。 */
    fun isUnsafeEver(cell: Int): Boolean {
        if (latestEventMs <= 0) return false
        val endBucket = (latestEventMs / BUCKET_MS).coerceAtMost(MAX_BUCKET_INDEX)
        return isUnsafeBucketRange(cell, 0, endBucket)
    }

    /** 某格在 `timeMs` 时刻是否允许角色进入（考虑穿箱载具、即将被炸开的箱子与水泡）。 */
    fun isPassableAt(cell: Int, timeMs: Int, canPassBox: Boolean, avoidObstacles: Boolean): Boolean {
        if (cell !in 0 until cellCount) return false
        val t = terrain[cell]
        if (blocksMove(t)) return false
        if (t == TERRAIN_BOX && !canPassBox && boxDestroyMs[cell] >= timeMs) return false
        val bIdx = bombAtCell[cell]
        if (bIdx >= 0 && bombExplodeMs[bIdx] >= timeMs) return false
        if (avoidObstacles && hasObstacle[cell]) return false
        return true
    }

    /** 计算某格在 `bucket` 时刻四向可安全进入的逃生方向数（0..4）。 */
    fun countEscapeDirs(
        cell: Int,
        bucket: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean,
        blockedMask: Int = 0,
    ): Int {
        if (cell !in 0 until cellCount) return 0
        val r = cell / cols
        val c = cell % cols
        val timeMs = bucket * BUCKET_MS
        var count = 0
        for (d in 0 until 4) {
            if ((blockedMask and (1 shl d)) != 0) continue
            val nr = r + DIR_DR[d]
            val nc = c + DIR_DC[d]
            if (nr !in 0 until rows || nc !in 0 until cols) continue
            val nCell = nr * cols + nc
            if (!isPassableAt(nCell, timeMs, canPassBox, avoidObstacles)) continue
            if (!isUnsafeBucketRange(nCell, bucket, bucket)) {
                count++
            }
        }
        return count
    }

    /** 判断某格是否被指定下标的水泡覆盖。 */
    fun isCellHitByBomb(cell: Int, bombIdx: Int): Boolean {
        if (cell !in 0 until cellCount || bombIdx !in 0 until MAX_BOMBS) return false
        return (cellBombMask[cell] and (1L shl bombIdx)) != 0L
    }

    /**
     * O(power) 零分配局域逃生快检：判断在 `cell` 放置威力 `power` 的水泡后，
     * 是否存在至少一条在 `maxEscapeSteps` 步内拐出十字水柱或走出射程外的安全脱身通道。
     */
    fun hasLocalEscapeForBomb(
        cell: Int,
        power: Int,
        maxEscapeSteps: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean = false,
    ): Boolean {
        if (cell !in 0 until cellCount) return false
        if (terrain[cell] != TERRAIN_EMPTY || bombAtCell[cell] >= 0) return false
        val maxSteps = maxEscapeSteps.coerceAtLeast(1)
        val effPower = power.coerceIn(1, 15)
        val scanLimit = min(effPower + 1, maxSteps)
        val r = cell / cols
        val c = cell % cols
        for (d in 0 until 4) {
            val dr = DIR_DR[d]
            val dc = DIR_DC[d]
            for (step in 1..scanLimit) {
                val nr = r + dr * step
                val nc = c + dc * step
                if (nr !in 0 until rows || nc !in 0 until cols) break
                val nCell = nr * cols + nc
                if (!isPassableAt(nCell, 0, canPassBox, avoidObstacles)) break
                if (isUnsafeBucketRange(nCell, 0, 2)) break
                if (step > effPower) return true
                if (step + 1 <= maxSteps) {
                    val pr1 = nr + dc
                    val pc1 = nc + dr
                    if (pr1 in 0 until rows && pc1 in 0 until cols) {
                        val pCell1 = pr1 * cols + pc1
                        if (isPassableAt(pCell1, 0, canPassBox, avoidObstacles) &&
                            !isUnsafeBucketRange(pCell1, 0, 2)
                        ) {
                            return true
                        }
                    }
                    val pr2 = nr - dc
                    val pc2 = nc - dr
                    if (pr2 in 0 until rows && pc2 in 0 until cols) {
                        val pCell2 = pr2 * cols + pc2
                        if (isPassableAt(pCell2, 0, canPassBox, avoidObstacles) &&
                            !isUnsafeBucketRange(pCell2, 0, 2)
                        ) {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    /** 计算如果在 `cell` 放一颗威力为 `power` 的泡，能直接击中多少个当前尚未安排被炸毁的箱子。 */
    fun countNewBoxesHitAt(cell: Int, power: Int): Int {
        if (cell !in 0 until cellCount || terrain[cell] != TERRAIN_EMPTY) return 0
        val r = cell / cols
        val c = cell % cols
        var hits = 0
        for (d in 0 until 4) {
            val dr = DIR_DR[d]
            val dc = DIR_DC[d]
            for (step in 1..power) {
                val nr = r + dr * step
                val nc = c + dc * step
                if (nr !in 0 until rows || nc !in 0 until cols) break
                val nCell = nr * cols + nc
                val t = terrain[nCell]
                if (t == TERRAIN_WALL) break
                if (t == TERRAIN_BOX) {
                    if (boxDestroyMs[nCell] == INF_TIME) hits++
                    break
                }
            }
        }
        return hits
    }

    companion object {
        const val BUCKET_MS = 100
        const val MAX_BUCKET_INDEX = 80
        const val BUCKETS = MAX_BUCKET_INDEX + 2 // 82
        const val MAX_HORIZON_MS = MAX_BUCKET_INDEX * BUCKET_MS // 8000ms
        const val MAX_BOMBS = 64
        const val INF_TIME = 0x3FFFFFFF
        const val REMOTE_ASSUMED_MS = 500L

        const val TERRAIN_EMPTY: Byte = 0
        const val TERRAIN_WALL: Byte = 1
        const val TERRAIN_BOX: Byte = 2
        const val TERRAIN_BARBED_WIRE: Byte = 3

        /** 该地形是否阻挡角色移动（墙与铁丝网；箱子另按耐久/穿箱能力单独判定）。 */
        fun blocksMove(t: Byte): Boolean = t == TERRAIN_WALL || t == TERRAIN_BARBED_WIRE

        /** 方向顺序与 [BotMoveDirection] 对齐：0=LEFT, 1=UP, 2=RIGHT, 3=DOWN。 */
        val DIR_DR = intArrayOf(0, -1, 0, 1)
        val DIR_DC = intArrayOf(-1, 0, 1, 0)
        val DIR_ENUMS = arrayOf(
            BotMoveDirection.LEFT,
            BotMoveDirection.UP,
            BotMoveDirection.RIGHT,
            BotMoveDirection.DOWN,
        )

        fun oppositeDirIndex(dirIdx: Int): Int = (dirIdx + 2) and 3

        fun dirToIndex(dir: BotMoveDirection): Int = when (dir) {
            BotMoveDirection.LEFT -> 0
            BotMoveDirection.UP -> 1
            BotMoveDirection.RIGHT -> 2
            BotMoveDirection.DOWN -> 3
            BotMoveDirection.NONE -> -1
        }

        /** 估算角色走过一整格（40px）所需的真实毫秒数（5 档 167px/s ≈ 240ms -> 3 桶）。 */
        fun stepTimeMs(speedPxPerSec: Long): Int {
            val spd = speedPxPerSec.coerceAtLeast(60L)
            return ((40_000L + spd - 1L) / spd).toInt().coerceIn(100, 700)
        }

        /**
         * 计算从当前像素 `(posX, posY)` 走到相邻目标格 `(targetRow, targetCol)` 格心的真实毫秒数。
         *
         * 不把“朝目标方向已走过的偏移”也当惩罚相加，本方法按真实剩余曼哈顿像素计算，
         * 避免角色刚走出半格就因耗时虚增而误判逃生无解。
         */
        fun firstStepTimeMs(posX: Int, posY: Int, targetRow: Int, targetCol: Int, speedPxPerSec: Long): Int {
            val spd = speedPxPerSec.coerceAtLeast(60L)
            val tx = targetCol * 40
            val ty = targetRow * 40 + 39
            val distPx = kotlin.math.abs(tx - posX) + kotlin.math.abs(ty - posY)
            return ((distPx * 1000L + spd - 1L) / spd).toInt().coerceIn(60, 800)
        }
    }
}
