package bnbemu.server.sim

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.InitialCellTile
import bnbemu.data.MapTemplate
import bnbemu.data.TileKind
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.MapItemGenerator
import bnbemu.server.PrecomputedMapItems
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotMoveDirection
import kotlin.math.abs
import kotlin.math.max

/**
 * 纯确定性、零 Netty / 零锁 / 虚拟时钟驱动的泡泡堂核心战斗仿真引擎。
 *
 * 设计要点：
 * - 单线程无锁、全原语数组索引：单核可稳定跑出数万 tick/s，多局并行直接按局分配到不同线程线性扩展；
 * - 统一收口地形、火焰、服务端连锁引爆、像素碰撞与拐角滑动、拾取道具、受困/救援/补刀/超时死亡与阵营胜负判定；
 * - 零分配 [observationView] 供高性能 AI / 进化评测 / RL 特征提取直接读取，危险时间图按帧懒计算；
 * - 所有副作用通过零装箱 [BattleEventSink] 回调输出（无头模式传 `null` 实现零额外开销，在线模式挂 Netty 适配层）。
 */
class BattleSimulation(
    val width: Int = SimConfig.DEFAULT_BOARD_COLS,
    val height: Int = SimConfig.DEFAULT_BOARD_ROWS,
    var mapId: Int = 0,
    var config: SimConfig = SimConfig(),
) {
    val board: SimBoard = SimBoard(width = width, height = height, flameWindowMs = config.flameWindowMs)

    val slots: Array<SimSlotState> = Array(MAX_SESSION_SLOTS) { SimSlotState(it) }

    // 紧凑水泡池（默认 128 槽运行期零分配，极端场景按需倍增至 MAX_ACTIVE_BOMBS）
    private var bombPool: Array<SimBomb> = Array(DEFAULT_BOMB_CAPACITY) { SimBomb() }
    var activeBombCount: Int = 0
        private set

    /** `cellIndex -> bombPool` 下标（`-1` 表示该格无活跃水泡），实现 O(1) 碰撞与连锁查询。 */
    private val bombIndexAtCell: IntArray = IntArray(width * height) { -1 }
    private val activeBombsBySlot: IntArray = IntArray(MAX_SESSION_SLOTS)

    /** 玩家与 Bot 共用的服务端单调递增水泡 ID 计数器（`1000..0x5FFF`）。 */
    private var nextBombId: Int = SimConfig.SERVER_BOMB_ID_FIRST

    // 连锁引爆队列工作区（存 bombPool 内待引爆的水泡的 id / 坐标 / 威力，零分配）
    private var chainRows = IntArray(DEFAULT_BOMB_CAPACITY)
    private var chainCols = IntArray(DEFAULT_BOMB_CAPACITY)
    private var chainPowers = IntArray(DEFAULT_BOMB_CAPACITY)
    private var chainOwners = IntArray(DEFAULT_BOMB_CAPACITY)
    private var chainIds = IntArray(DEFAULT_BOMB_CAPACITY)

    // 飞镖延时引爆固定池（零分配，按 nowMs >= pendingDartAtMs 在 advanceBombs 中引爆目标水泡）
    private val pendingDartBombId = IntArray(MAX_PENDING_DARTS)
    private val pendingDartRow = IntArray(MAX_PENDING_DARTS)
    private val pendingDartCol = IntArray(MAX_PENDING_DARTS)
    private val pendingDartAtMs = LongArray(MAX_PENDING_DARTS)
    var pendingDartCount: Int = 0
        private set

    // 阵亡爆落空地候选工作区（零分配复用）
    private val dropCandidateRows = IntArray(width * height)
    private val dropCandidateCols = IntArray(width * height)
    private var dropRngState: Int = 0

    val hasPendingDartDetonations: Boolean get() = pendingDartCount > 0

    var nowMs: Long = 0L
        private set
    var elapsedMs: Long = 0L
        private set
    var tickCount: Int = 0
        private set

    var phase: SimPhase = SimPhase.RUNNING
        private set
    var outcome: SimMatchOutcome? = null
        private set
    var pendingOutcome: SimMatchOutcome? = null
        private set
    private var resultDispatchAtMs: Long = Long.MAX_VALUE
    private var outcomeFromDeathReport: Boolean = false

    private var stateVersion: Long = 0L
    private var dangerComputedVersion: Long = -1L

    private var cachedTemplate: MapTemplate? = null
    private var cachedTemplateTiles: Array<InitialCellTile>? = null
    private var cachedEmptyTiles: Array<InitialCellTile>? = null

    /** 复用只读观测视图（单局每帧 0 堆分配）。 */
    private val reusableView = SimObservationView()

    val isFinished: Boolean get() = phase == SimPhase.FINISHED

    fun slot(slotId: Int): SimSlotState? = slots.getOrNull(slotId)

    fun activeSlotCount(): Int {
        var count = 0
        for (s in slots) if (s.hasSeat) count++
        return count
    }

    fun hasActiveBombAt(row: Int, col: Int): Boolean {
        if (!board.inBounds(row, col)) return false
        return bombIndexAtCell[board.cellIndex(row, col)] >= 0
    }

    fun activeBombCountForSlot(slotId: Int): Int =
        if (slotId in 0 until MAX_SESSION_SLOTS) activeBombsBySlot[slotId] else 0

    fun activeBombAt(index: Int): SimBomb = bombPool[index]

    fun findBombById(bombId: Int): SimBomb? {
        for (i in 0 until activeBombCount) {
            val b = bombPool[i]
            if (b.active && b.id == bombId) return b
        }
        return null
    }

    fun copyActiveBombs(): List<SimBomb> = ArrayList<SimBomb>(activeBombCount).apply {
        for (i in 0 until activeBombCount) {
            val b = bombPool[i]
            if (b.active) add(b.copy())
        }
    }

    /** 重置整局状态（复用全部内部数组，适合 RL `reset()` 与批量评测高频复用）。 */
    fun reset(
        initialTiles: Array<InitialCellTile>,
        precomputedItems: PrecomputedMapItems = PrecomputedMapItems.EMPTY,
        slotSpecs: List<SimSlotSpec>,
        mapId: Int = this.mapId,
        config: SimConfig = this.config,
        startNowMs: Long = 0L,
    ) {
        this.mapId = mapId
        this.config = config
        board.flameWindowMs = config.flameWindowMs
        board.reset(initialTiles, precomputedItems)
        clearBombs()
        nextBombId = SimConfig.SERVER_BOMB_ID_FIRST

        for (s in slots) s.resetEmpty()
        for (spec in slotSpecs) {
            val s = slots.getOrNull(spec.slotId) ?: continue
            s.hasSeat = true
            s.isSimulated = spec.isSimulated
            s.teamId = spec.teamId
            s.bomberId = spec.bomberId
            s.isAlive = true
            s.isTrapped = false
            s.trappedUntilMs = 0L
            s.dismountInvulnUntilMs = 0L
            s.rideAnimLockUntilMs = 0L
            s.clearShield()
            s.clearSpringJump()
            s.lastDartAtMs = startNowMs - config.dartCooldownMs
            s.stats = ActorBattleStats.fromBase(BattleAttrCatalog.bomberStats(spec.bomberId))
            val (px, py) = if (spec.spawnPosX >= 0 && spec.spawnPosY >= 0) {
                spec.spawnPosX to spec.spawnPosY
            } else {
                SimConfig.defaultSpawnPixel(spec.slotId)
            }
            s.posX = px
            s.posY = py
            s.gridRow = SimConfig.pixelToGridRow(py, height)
            s.gridCol = SimConfig.pixelToGridCol(px, width)
            s.action = BotMoveDirection.DOWN.idleAction
            s.lastMoveDir = BotMoveDirection.DOWN
            s.moveRemainderSubPx = 0L
            s.pushTargetCell = -1
            s.pushDir = BotMoveDirection.NONE
            s.pushHoldMs = 0L
            s.lastBombAtMs = startNowMs - config.minBombCooldownMs
            s.intentMove = BotMoveDirection.NONE
            s.intentPlaceBomb = false
            s.intentUseActiveItem = false
            s.intentActiveItemDir = BotMoveDirection.NONE
        }

        nowMs = startNowMs
        elapsedMs = 0L
        tickCount = 0
        phase = SimPhase.RUNNING
        outcome = null
        pendingOutcome = null
        resultDispatchAtMs = Long.MAX_VALUE
        outcomeFromDeathReport = false
        invalidateDangerCache()
    }

    /**
     * 从地图模板与随机种子重置整局仿真状态（统一收口初始地形缓存、确定性道具预计算与缺省出生点补全）：
     * - 同一 [MapTemplate] 实例高频复用时（如 RL `reset()` / 批量无头评测），直接复用缓存的初始地形数组，避免重复拷贝；
     * - 未显式指定坐标（`spawnPosX < 0 || spawnPosY < 0`）的槽位优先按 `template.spawnCell(idx)` 填充，
     *   缺失模板或越界时回退 [SimConfig.defaultSpawnPixel]。
     */
    fun resetFromMapTemplate(
        template: MapTemplate?,
        slotSpecs: List<SimSlotSpec>,
        randomSeed: Int = 0,
        mapId: Int = this.mapId,
        config: SimConfig = this.config,
        channelGrade: Int = 0,
        isPracticeMode: Boolean = false,
        startNowMs: Long = 0L,
    ) {
        if (template != null) {
            require(template.width == width && template.height == height) {
                "MapTemplate size (${template.width}x${template.height}) does not match BattleSimulation (${width}x${height})"
            }
        }
        val tiles = if (template != null) {
            if (cachedTemplate === template) {
                cachedTemplateTiles!!
            } else {
                template.copyInitialTileGrid().also {
                    cachedTemplate = template
                    cachedTemplateTiles = it
                }
            }
        } else {
            cachedEmptyTiles ?: Array(width * height) { InitialCellTile.EMPTY }.also { cachedEmptyTiles = it }
        }
        val precomputed = template?.let { tpl ->
            MapItemGenerator.generate(
                template = tpl,
                randomSeed = randomSeed,
                channelGrade = channelGrade,
                isPracticeMode = isPracticeMode,
                activePlayerCount = slotSpecs.size.coerceAtLeast(1),
            )
        } ?: PrecomputedMapItems.EMPTY

        dropRngState = randomSeed
        reset(
            initialTiles = tiles,
            precomputedItems = precomputed,
            slotSpecs = resolveSlotSpawns(template, slotSpecs),
            mapId = mapId,
            config = config,
            startNowMs = startNowMs,
        )
    }

    /** 对齐虚拟时钟（在线适配层或单元测试需要自定义起点时间时调用）。 */
    fun syncClock(newNowMs: Long, resetElapsed: Boolean = false) {
        nowMs = newNowMs
        if (resetElapsed) elapsedMs = 0L
        invalidateDangerCache()
    }

    /** 显式设置已过活跃对局时长（在线开局出场动画解锁后从 0 起算时使用）。 */
    fun setElapsedMs(newElapsedMs: Long) {
        elapsedMs = newElapsedMs.coerceAtLeast(0L)
    }

    fun clearBombs() {
        for (i in 0 until activeBombCount) {
            bombPool[i].clear()
        }
        activeBombCount = 0
        pendingDartCount = 0
        bombIndexAtCell.fill(-1)
        activeBombsBySlot.fill(0)
        invalidateDangerCache()
    }

    fun clearDynamicState() {
        clearBombs()
        nextBombId = SimConfig.SERVER_BOMB_ID_FIRST
        board.clearDynamicState()
        for (s in slots) {
            s.clearEatenItems()
            s.clearDeathDrops()
        }
        invalidateDangerCache()
    }

    /**
     * 从 `1000..0x5FFF` 单调递增分配全局水泡 ID（供玩家与 Bot 共用）。
     * 与 `bombToken` 完全解耦，且避开 `600..999` 炮台区间与 `0x6000..0x7FFF` 怪物区间。
     */
    fun allocateBombId(): Int {
        val span = SimConfig.SERVER_BOMB_ID_LAST - SimConfig.SERVER_BOMB_ID_FIRST + 1
        repeat(span) {
            val candidate = nextBombId
            nextBombId = if (candidate >= SimConfig.SERVER_BOMB_ID_LAST) {
                SimConfig.SERVER_BOMB_ID_FIRST
            } else {
                candidate + 1
            }
            if (findBombById(candidate) == null) return candidate
        }
        return -1
    }

    fun invalidateDangerCache() {
        stateVersion++
    }

    // ========================================================================
    // 零分配观测视图 & 意图注入
    // ========================================================================

    /**
     * 获取指定槽位的零分配只读观测视图（复用内部视图对象）。
     */
    fun observationView(slotId: Int): BattleObservationView {
        reusableView.selfSlotId = slotId
        reusableView.selfTeamId = slots.getOrNull(slotId)?.teamId ?: 0
        return reusableView
    }

    fun ensureDangerMapComputed(): IntArray {
        if (dangerComputedVersion != stateVersion) {
            board.computeDangerMapInto(bombPool, activeBombCount, nowMs)
            dangerComputedVersion = stateVersion
        }
        return board.dangerBuf
    }

    fun setIntent(
        slotId: Int,
        move: BotMoveDirection,
        placeBomb: Boolean,
        useActiveItem: Boolean = false,
        activeItemDir: BotMoveDirection = BotMoveDirection.NONE,
    ) {
        val s = slots.getOrNull(slotId) ?: return
        s.intentMove = move
        s.intentPlaceBomb = placeBomb
        s.intentUseActiveItem = useActiveItem
        s.intentActiveItemDir = activeItemDir
    }

    fun setIntent(slotId: Int, intent: BotBattleIntent) {
        val s = slots.getOrNull(slotId) ?: return
        s.intentMove = intent.move
        s.intentPlaceBomb = intent.placeBomb
        s.intentUseActiveItem = intent.useActiveItem
        s.intentActiveItemDir = intent.activeItemDir
    }

    fun clearIntents() {
        for (s in slots) {
            s.intentMove = BotMoveDirection.NONE
            s.intentPlaceBomb = false
            s.intentUseActiveItem = false
            s.intentActiveItemDir = BotMoveDirection.NONE
        }
    }

    // ========================================================================
    // 单步确定性仿真推进（无头高速主入口）
    // ========================================================================

    /**
     * 同步推进一帧确定性仿真（虚拟时钟 `nowMs += dtMs`）：
     * 1. 炸弹倒计时推进与服务端 BFS 连锁引爆（含火焰窗口、烧毁旧道具、炸箱揭晓隐藏道具）；
     * 2. 对局超时与延迟结算派发；
     * 3. 受困角色救援/补刀/超时死亡 + 踩火受困判定；
     * 4. 全部受控角色物理移动（像素步进 + 拐角滑动）、吃道具/踩陷阱、碰触受困目标、放泡；
     * 5. 阵营胜负判定（含缓冲期双灭升级平局）。
     *
     * @return 是否已进入 [SimPhase.FINISHED]。
     */
    fun step(dtMs: Long = SimConfig.DEFAULT_TICK_MS, sink: BattleEventSink? = null): Boolean {
        if (phase == SimPhase.FINISHED) return true
        val clampedDt = dtMs.coerceIn(1L, 200L)
        nowMs += clampedDt
        elapsedMs += clampedDt
        tickCount++
        invalidateDangerCache()

        // 1. 炸弹推进与服务端连锁引爆
        advanceBombs(sink)

        // 2. 结算延迟到期或对局超时检查
        if (checkPendingResultOrTimeout(sink)) return true

        // 3 & 4. 受困/踩火与受控角色物理、交互、放泡
        if (phase == SimPhase.RUNNING || phase == SimPhase.PENDING_RESULT) {
            stepActorsInternal(clampedDt, sink)
        }

        // 5. 自动阵营胜负判定
        if (config.enableAutoOutcome) {
            evaluateMatchOutcome(sink)
            if (phase == SimPhase.PENDING_RESULT && nowMs >= resultDispatchAtMs) {
                finalizeMatch(sink)
            }
        }
        return phase == SimPhase.FINISHED
    }

    /**
     * 仅推进角色受困/踩火/物理移动/拾取/放泡步进（用于在线适配层与单步手动测试，不自动推进炸弹时钟）。
     */
    fun stepActorsAt(nowMs: Long, dtMs: Long, sink: BattleEventSink? = null) {
        val clampedDt = dtMs.coerceIn(1L, 200L)
        this.nowMs = nowMs
        this.elapsedMs += clampedDt
        this.tickCount++
        invalidateDangerCache()
        stepActorsInternal(clampedDt, sink)
        if (config.enableAutoOutcome) {
            evaluateMatchOutcome(sink)
            if (phase == SimPhase.PENDING_RESULT && this.nowMs >= resultDispatchAtMs) {
                finalizeMatch(sink)
            }
        }
    }

    /** 仅推进炸弹倒计时与连锁引爆（供在线层在 intro 锁定期间独立驱动炸弹）。 */
    fun advanceBombsAt(nowMs: Long, sink: BattleEventSink? = null) {
        this.nowMs = nowMs
        invalidateDangerCache()
        advanceBombs(sink)
    }

    private fun shouldChainBomb(bomb: SimBomb, mode: SimChainDetonationMode): Boolean = when (mode) {
        SimChainDetonationMode.ALL -> true
        SimChainDetonationMode.NONE -> false
        SimChainDetonationMode.SERVER_OWNED_ONLY -> {
            val owner = bomb.ownerSlotId
            if (owner !in 0 until MAX_SESSION_SLOTS) {
                true
            } else {
                val slot = slots[owner]
                slot.hasSeat && slot.isSimulated
            }
        }
    }

    private fun enqueueBombForDetonation(poolIdx: Int, chainTail: Int): Int {
        var nextTail = chainTail
        if (nextTail < chainIds.size) {
            val b = bombPool[poolIdx]
            chainIds[nextTail] = b.id
            chainOwners[nextTail] = b.ownerSlotId
            chainRows[nextTail] = b.gridRow
            chainCols[nextTail] = b.gridCol
            chainPowers[nextTail] = b.power
            nextTail++
        }
        removeBombAtPoolIndex(poolIdx)
        return nextTail
    }

    private fun enqueueChainedBombsFromFlame(
        flameCount: Int,
        initialTail: Int,
        mode: SimChainDetonationMode,
    ): Int {
        var tail = initialTail
        for (f in 0 until flameCount) {
            val cell = board.flameScratch[f]
            val hitIdx = bombIndexAtCell[cell]
            if (hitIdx >= 0 && tail < chainIds.size && shouldChainBomb(bombPool[hitIdx], mode)) {
                tail = enqueueBombForDetonation(hitIdx, tail)
            }
        }
        return tail
    }

    private fun drainChainDetonationQueue(
        initialTail: Int,
        explodeNowMs: Long,
        sink: BattleEventSink?,
    ) {
        val chainMode = config.chainDetonationMode
        var chainHead = 0
        var chainTail = initialTail
        // BFS 连锁引爆（无递归、零堆分配）
        while (chainHead < chainTail) {
            val bombId = chainIds[chainHead]
            val ownerSlot = chainOwners[chainHead]
            val row = chainRows[chainHead]
            val col = chainCols[chainHead]
            val power = chainPowers[chainHead]
            chainHead++

            sink?.onBombStateChanged(bombId, ownerSlot, 0)
            sink?.onBombExploded(bombId, ownerSlot, row, col, power)
            val flameCount = board.explodeAt(
                centerRow = row,
                centerCol = col,
                power = power,
                nowMs = explodeNowMs,
                ownerSlotId = ownerSlot,
                sink = sink,
            )

            if (chainMode != SimChainDetonationMode.NONE && activeBombCount > 0) {
                chainTail = enqueueChainedBombsFromFlame(flameCount, chainTail, chainMode)
            }
        }
    }

    private fun advanceBombs(sink: BattleEventSink?) {
        if (activeBombCount <= 0 && pendingDartCount <= 0) return

        var chainTail = 0

        // 0) 到期的飞镖延时引爆（优先入队，若目标泡已被早爆/移除则安全跳过）
        var dIdx = 0
        while (dIdx < pendingDartCount) {
            if (nowMs < pendingDartAtMs[dIdx]) {
                dIdx++
                continue
            }
            val targetId = pendingDartBombId[dIdx]
            val targetRow = pendingDartRow[dIdx]
            val targetCol = pendingDartCol[dIdx]
            val lastD = --pendingDartCount
            if (dIdx < lastD) {
                pendingDartBombId[dIdx] = pendingDartBombId[lastD]
                pendingDartRow[dIdx] = pendingDartRow[lastD]
                pendingDartCol[dIdx] = pendingDartCol[lastD]
                pendingDartAtMs[dIdx] = pendingDartAtMs[lastD]
            }
            var poolIdx = -1
            if (targetId != 0xFFFF) {
                for (k in 0 until activeBombCount) {
                    if (bombPool[k].active && bombPool[k].id == targetId && bombPool[k].state != 0) {
                        poolIdx = k
                        break
                    }
                }
            }
            if (poolIdx < 0 && board.inBounds(targetRow, targetCol)) {
                val cellIdx = bombIndexAtCell[board.cellIndex(targetRow, targetCol)]
                if (cellIdx >= 0 && bombPool[cellIdx].active && bombPool[cellIdx].state != 0) {
                    poolIdx = cellIdx
                }
            }
            if (poolIdx >= 0) {
                chainTail = enqueueBombForDetonation(poolIdx, chainTail)
            }
        }

        var i = 0
        while (i < activeBombCount) {
            val b = bombPool[i]
            if (!b.active) {
                removeBombAtPoolIndex(i)
                continue
            }
            if (nowMs < b.expireAtMs) {
                i++
                continue
            }
            if (b.isMoving) {
                b.isMoving = false
                b.state = 1
                b.expireAtMs = nowMs + b.landingFuseMs
                val hitPin = board.isPinTileAt(b.gridRow, b.gridCol)
                // 命中固定钉子格截停引爆的泡在客户端走本地钉子触发（+192 自动补偿激活），
                // 不能向客户端发 state=1（sub_534B18 会把水泡瞬移回未截断的远端墙前落点再引爆）。
                if (!hitPin) {
                    sink?.onBombStateChanged(b.id, b.ownerSlotId, 1)
                }
                // 冲击即爆飞行泡（landingFuseMs == 0）或落地在固定钉子格：同帧紧接引爆
                if (b.landingFuseMs == 0L || hitPin) {
                    chainTail = enqueueBombForDetonation(i, chainTail)
                    continue
                }
                i++
            } else {
                chainTail = enqueueBombForDetonation(i, chainTail)
            }
        }

        if (chainTail > 0) {
            drainChainDetonationQueue(chainTail, nowMs, sink)
            invalidateDangerCache()
        }
    }

    private fun checkPendingResultOrTimeout(sink: BattleEventSink?): Boolean {
        if (phase == SimPhase.PENDING_RESULT) {
            if (nowMs >= resultDispatchAtMs) {
                finalizeMatch(sink)
                return true
            }
            return false
        }
        if (phase == SimPhase.RUNNING && config.matchTimeoutMs > 0L && elapsedMs >= config.matchTimeoutMs) {
            triggerMatchOutcome(
                outcome = SimMatchOutcome.Draw,
                winnerSlotId = -1,
                fromDeathReport = false,
                sink = sink,
            )
            if (phase == SimPhase.PENDING_RESULT && nowMs >= resultDispatchAtMs) {
                finalizeMatch(sink)
                return true
            }
        }
        return phase == SimPhase.FINISHED
    }

    private fun stepActorsInternal(dtMs: Long, sink: BattleEventSink?) {
        stepTrappedAndFlamePhase(sink)
        for (slot in slots) {
            if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive) continue
            stepSingleActorIntent(slot.slotId, dtMs, sink)
        }
    }

    /** 推进弹簧鞋滞空落地（到期时将位置精确归位到目标格中心并触发落地拾取/碰触）。 */
    private fun completeSpringJumpIfDue(slot: SimSlotState, sink: BattleEventSink?): Boolean {
        if (!slot.hasPendingSpringLanding() || nowMs < slot.springJumpUntilMs) return false
        val dstRow = slot.springDstRow
        val dstCol = slot.springDstCol
        val dir = if (slot.springDir != BotMoveDirection.NONE) slot.springDir else slot.lastMoveDir
        slot.clearSpringJump()
        if (board.inBounds(dstRow, dstCol)) {
            slot.posX = dstCol * SimConfig.CELL_PX
            slot.posY = dstRow * SimConfig.CELL_PX + (SimConfig.CELL_PX - 1)
            slot.gridRow = dstRow
            slot.gridCol = dstCol
        }
        slot.lastMoveDir = dir
        slot.action = dir.idleActionFor(riding = slot.isRiding)
        slot.moveRemainderSubPx = 0L
        resetPushState(slot)
        handleGroundInteractions(slot, sink)
        handleTouchTrappedTargets(slot, sink)
        return true
    }

    /** 检查所有受控角色的弹簧落地、受困态推进（救援/补刀/超时死亡）与水柱命中（护盾优先于下马优先于进泡）。 */
    fun stepTrappedAndFlamePhase(sink: BattleEventSink? = null) {
        for (slot in slots) {
            if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive) continue
            if (slot.hasPendingSpringLanding()) {
                if (nowMs < slot.springJumpUntilMs) {
                    // 弹簧鞋滞空期：对齐 CA.exe sub_46040D / sub_54E4EC，免疫火焰与碰触判定
                    continue
                }
                completeSpringJumpIfDue(slot, sink)
            }
            if (slot.isTrapped) {
                handleTrappedActor(slot, sink)
                continue
            }
            if (board.isCellOnFlame(slot.gridRow, slot.gridCol, nowMs)) {
                if (slot.isShieldActive(nowMs)) {
                    // 对齐 CA.exe CGameStage_CheckFlameHitBomber (0x54C8B3) -> sub_45E998：
                    // 护盾优先级高于骑乘下马；首次挡火后将剩余时长收缩至 shieldFlashMs (1000ms) 并广播破盾闪烁。
                    val rem = slot.shieldUntilMs - nowMs
                    if (!slot.shieldHitTriggered) {
                        slot.shieldHitTriggered = true
                        val newRem = rem.coerceAtMost(slot.shieldFlashMs)
                        slot.shieldUntilMs = nowMs + newRem
                        sink?.onActorShieldBroken(slot.slotId, newRem)
                    }
                    continue
                }
                if (nowMs < slot.dismountInvulnUntilMs) continue
                if (slot.isRiding) {
                    dismountActor(slot.slotId, slot.posX, slot.posY, sink = sink)
                    continue
                }
                val attacker = board.flameOwnerAt(slot.gridRow, slot.gridCol, nowMs)
                trapActor(slot.slotId, slot.posX, slot.posY, attackerSlotId = attacker, sink = sink)
            }
        }
    }

    /** 按当前已注入的意图推进单个受控角色的主动道具、放泡、移动、地面交互与碰触受困目标（先在观测格落泡再移动，避免贴边跨格错放）。 */
    fun stepSingleActorIntent(slotId: Int, dtMs: Long, sink: BattleEventSink? = null) {
        val slot = slots.getOrNull(slotId) ?: return
        if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive) return
        if (slot.hasPendingSpringLanding()) {
            if (nowMs < slot.springJumpUntilMs) {
                slot.moveRemainderSubPx = 0L
                resetPushState(slot)
                return
            }
            completeSpringJumpIfDue(slot, sink)
        }
        if (slot.isTrapped) {
            if (slot.intentUseActiveItem && slot.stats.activeItemKind == ActiveItemKind.NEEDLE) {
                tryUseNeedle(slot.slotId, sink)
            }
            return
        }
        if (slot.isRideAnimLocked(nowMs)) {
            slot.moveRemainderSubPx = 0L
            resetPushState(slot)
            return
        }
        if (slot.intentUseActiveItem) {
            val itemDir = when {
                slot.intentActiveItemDir != BotMoveDirection.NONE -> slot.intentActiveItemDir
                slot.intentMove != BotMoveDirection.NONE -> slot.intentMove
                else -> slot.lastMoveDir
            }
            when (slot.stats.activeItemKind) {
                ActiveItemKind.SHIELD -> tryUseShield(slot.slotId, sink)
                ActiveItemKind.SPRING -> {
                    if (tryUseSpring(slot.slotId, itemDir, sink) > 0) {
                        // 起跳瞬间客户端立即由 op 146 state=8 驱动抛物线，本帧不得继续移动或发 UDP Move
                        return
                    }
                }
                ActiveItemKind.DART -> tryUseDart(slot.slotId, itemDir, sink)
                else -> Unit
            }
        }
        if (slot.intentPlaceBomb) {
            tryPlaceBotBomb(slot.slotId, sink)
        }
        val clampedDt = dtMs.coerceIn(1L, 200L)
        val dir = slot.intentMove
        val stepPx = if (dir == BotMoveDirection.NONE) {
            slot.moveRemainderSubPx = 0L
            0
        } else {
            // 对齐 CA.exe CGameStage_Update (30ms/tick) + sub_464545 (每 tick 移动 speedLevel px)，避免 px/s 整数舍入漂移
            val pxPerClientTick = slot.stats.effectiveSpeedLevel.coerceIn(1, 12).toLong()
            val totalSubPx = slot.moveRemainderSubPx + pxPerClientTick * clampedDt
            slot.moveRemainderSubPx = totalSubPx % SimConfig.CLIENT_TICK_MS
            (totalSubPx / SimConfig.CLIENT_TICK_MS).toInt()
        }
        applyMovement(slot, dir, stepPx, clampedDt, sink)
        handleGroundInteractions(slot, sink)
        handleTouchTrappedTargets(slot, sink)
    }

    private fun resetPushState(slot: SimSlotState) {
        slot.pushTargetCell = -1
        slot.pushDir = BotMoveDirection.NONE
        slot.pushHoldMs = 0L
    }

    private fun applyMovement(
        slot: SimSlotState,
        dir: BotMoveDirection,
        stepPx: Int,
        dtMs: Long,
        sink: BattleEventSink?,
    ) {
        val maxPosX = (width - 1) * SimConfig.CELL_PX
        val maxPosY = (height - 1) * SimConfig.CELL_PX + (SimConfig.CELL_PX - 1)
        val canPassBox = slot.stats.canPassBox

        var moved = false
        var pushing = false
        var actualDir = dir
        if (dir != BotMoveDirection.NONE) {
            slot.lastMoveDir = dir
            var remaining = stepPx
            while (remaining > 0) {
                val chunk = if (remaining > SimConfig.MAX_SUBSTEP_PX) SimConfig.MAX_SUBSTEP_PX else remaining
                remaining -= chunk
                val curX = slot.posX
                val curY = slot.posY
                val candX = (curX + dir.dx * chunk).coerceIn(SimConfig.MIN_POS_X, maxPosX)
                val candY = (curY + dir.dy * chunk).coerceIn(SimConfig.MIN_POS_Y, maxPosY)

                if ((candX != curX || candY != curY) && canOccupy(curX, curY, candX, candY, canPassBox)) {
                    slot.posX = candX
                    slot.posY = candY
                    actualDir = dir
                    moved = true
                } else {
                    val nudgedDir = tryAlignOrNudgeInPlace(slot, dir, chunk, maxPosX, maxPosY, canPassBox)
                        ?: if (!canPassBox) {
                            tryAlignTowardMovableBoxInPlace(slot, dir, chunk, maxPosX, maxPosY)
                        } else {
                            null
                        }
                    if (nudgedDir != null) {
                        actualDir = nudgedDir
                        moved = true
                    } else {
                        break
                    }
                }
            }
            if (moved) {
                slot.lastMoveDir = actualDir
                resetPushState(slot)
            } else {
                slot.moveRemainderSubPx = 0L
                pushing = tryPushMovableBox(slot, dir, dtMs, sink)
            }
        } else {
            resetPushState(slot)
        }

        val riding = slot.isRiding
        val action = when {
            moved -> actualDir.moveActionFor(riding)
            pushing -> dir.moveActionFor(riding)
            else -> slot.lastMoveDir.idleActionFor(riding)
        }
        slot.action = action
        slot.gridRow = SimConfig.pixelToGridRow(slot.posY, height)
        slot.gridCol = SimConfig.pixelToGridCol(slot.posX, width)
        sink?.onActorMoved(slot.slotId, slot.posX, slot.posY, action)
    }

    /**
     * 角色试图沿 `dir` 推动前方可移动箱子但垂直轴略有偏移时，将角色向该箱子所在行/列滑齐，
     * 避免因几像素错位被邻格墙体卡住而无法触发推箱。
     */
    private fun tryAlignTowardMovableBoxInPlace(
        slot: SimSlotState,
        dir: BotMoveDirection,
        stepPx: Int,
        maxPosX: Int,
        maxPosY: Int,
    ): BotMoveDirection? {
        val cell = SimConfig.CELL_PX
        val curX = slot.posX
        val curY = slot.posY
        val curRow = SimConfig.pixelToGridRow(curY, height)
        val curCol = SimConfig.pixelToGridCol(curX, width)
        val boxRow = curRow + dir.dy
        val boxCol = curCol + dir.dx
        if (!canPushMovableBox(slot.slotId, boxRow, boxCol, dir) &&
            !(board.isMovableBoxSliding(boxRow, boxCol, nowMs) && canPushMovableBoxTarget(boxRow, boxCol, dir))
        ) {
            return null
        }
        if (dir.dx != 0) {
            val targetY = boxRow * cell + (cell - 1)
            if (curY != targetY) {
                val delta = (targetY - curY).coerceIn(-stepPx, stepPx)
                val ny = (curY + delta).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
                if (ny != curY && canOccupy(curX, curY, curX, ny, canPassBox = false)) {
                    slot.posY = ny
                    return if (ny < curY) BotMoveDirection.UP else BotMoveDirection.DOWN
                }
            }
        } else if (dir.dy != 0) {
            val targetX = boxCol * cell
            if (curX != targetX) {
                val delta = (targetX - curX).coerceIn(-stepPx, stepPx)
                val nx = (curX + delta).coerceIn(SimConfig.MIN_POS_X, maxPosX)
                if (nx != curX && canOccupy(curX, curY, nx, curY, canPassBox = false)) {
                    slot.posX = nx
                    return if (nx < curX) BotMoveDirection.LEFT else BotMoveDirection.RIGHT
                }
            }
        }
        return null
    }

    /**
     * 角色顶住前方可移动箱子时累计蓄力，达 [SimConfig.boxPushHoldMs] 后执行单格推箱位移并触发 [BattleEventSink.onBoxPushed]。
     *
     * @return 是否处于有效推箱蓄力/等待滑行状态（true 时对外保持该方向的步行推箱动画）。
     */
    private fun tryPushMovableBox(
        slot: SimSlotState,
        dir: BotMoveDirection,
        dtMs: Long,
        sink: BattleEventSink?,
    ): Boolean {
        if (slot.stats.canPassBox) {
            resetPushState(slot)
            return false
        }
        val cell = SimConfig.CELL_PX
        val curRow = SimConfig.pixelToGridRow(slot.posY, height)
        val curCol = SimConfig.pixelToGridCol(slot.posX, width)
        // 必须紧贴且对齐本格，确保角色确实顶在箱子正面上
        if (slot.posX != curCol * cell || slot.posY != curRow * cell + (cell - 1)) {
            resetPushState(slot)
            return false
        }
        val boxRow = curRow + dir.dy
        val boxCol = curCol + dir.dx
        if (!board.inBounds(boxRow, boxCol) || board.tileKindAt(boxRow, boxCol) != TileKind.MOVABLE_BOX) {
            resetPushState(slot)
            return false
        }
        // 箱子仍在上一推的滑行动画中：保持推箱姿态但不提前发二次推箱，对齐 CA.exe sub_54CABA 像素归位校验
        if (board.isMovableBoxSliding(boxRow, boxCol, nowMs)) {
            resetPushState(slot)
            return canPushMovableBoxTarget(boxRow, boxCol, dir)
        }
        if (!canPushMovableBox(slot.slotId, boxRow, boxCol, dir)) {
            resetPushState(slot)
            return false
        }

        val boxCell = board.cellIndex(boxRow, boxCol)
        if (slot.pushTargetCell == boxCell && slot.pushDir == dir) {
            slot.pushHoldMs += dtMs
        } else {
            slot.pushTargetCell = boxCell
            slot.pushDir = dir
            slot.pushHoldMs = dtMs
        }

        if (slot.pushHoldMs >= config.boxPushHoldMs) {
            val boxSeq = board.movableBoxSeqAt(boxRow, boxCol)
            val toRow = boxRow + dir.dy
            val toCol = boxCol + dir.dx
            val slideUntil = if (config.boxSlideMs > 0L) nowMs + config.boxSlideMs else 0L
            board.onBoxMoved(
                fromRow = boxRow,
                fromCol = boxCol,
                toRow = toRow,
                toCol = toCol,
                slideUntilMs = slideUntil,
            )
            invalidateDangerCache()
            resetPushState(slot)
            sink?.onBoxPushed(slot.slotId, boxSeq, boxRow, boxCol, toRow, toCol)
        }
        return true
    }

    /**
     * 判定指定槽位此刻能否将 `(boxRow, boxCol)` 处的可移动箱子沿 `dir` 推入下一格
     * （严格对齐 CA.exe `sub_54CABA` + `sub_565CE0`）。
     */
    fun canPushMovableBox(slotId: Int, boxRow: Int, boxCol: Int, dir: BotMoveDirection): Boolean {
        if (dir == BotMoveDirection.NONE) return false
        val actor = slots.getOrNull(slotId) ?: return false
        if (!actor.hasSeat || !actor.isAlive || actor.isTrapped || actor.stats.canPassBox) return false
        return canPushMovableBoxFrom(boxRow, boxCol, dir)
    }

    /** 判定 `(boxRow, boxCol)` 处的可移动箱子此刻能否沿 `dir` 推入下一格（含未滑行、目标格可入、无泡、无角色占位）。 */
    fun canPushMovableBoxFrom(boxRow: Int, boxCol: Int, dir: BotMoveDirection): Boolean {
        if (dir == BotMoveDirection.NONE) return false
        if (!board.inBounds(boxRow, boxCol)) return false
        if (board.tileKindAt(boxRow, boxCol) != TileKind.MOVABLE_BOX) return false
        if (board.movableBoxSeqAt(boxRow, boxCol) < 0) return false
        if (board.isMovableBoxSliding(boxRow, boxCol, nowMs)) return false
        return canPushMovableBoxTarget(boxRow, boxCol, dir)
    }

    private fun canPushMovableBoxTarget(boxRow: Int, boxCol: Int, dir: BotMoveDirection): Boolean {
        val toRow = boxRow + dir.dy
        val toCol = boxCol + dir.dx
        if (!board.canMovableBoxEnterCell(toRow, toCol)) return false
        if (hasActiveBombAt(toRow, toCol)) return false
        if (hasActorOccupyingBoxTarget(toRow, toCol, boxRow, boxCol)) return false
        return true
    }

    /** 对齐 CA.exe `sub_55E32C`：检查是否有任意存活角色的 40×40 包围盒与推箱目标格重叠（且未与源格重叠）。 */
    private fun hasActorOccupyingBoxTarget(toRow: Int, toCol: Int, fromRow: Int, fromCol: Int): Boolean {
        val cell = SimConfig.CELL_PX
        val dstLeft = toCol * cell
        val dstRight = dstLeft + cell
        val dstTop = toRow * cell
        val dstBottom = dstTop + cell

        val srcLeft = fromCol * cell
        val srcRight = srcLeft + cell
        val srcTop = fromRow * cell
        val srcBottom = srcTop + cell

        for (other in slots) {
            if (!other.hasSeat || !other.isAlive) continue
            if (!other.isSimulated && other.posX == 0 && other.posY == 0) {
                if ((other.gridRow != 0 || other.gridCol != 0) && other.gridRow == toRow && other.gridCol == toCol) {
                    return true
                }
                continue
            }
            val ox = other.posX
            val oyTop = other.posY - (cell - 1)
            val overlapsSrc = ox < srcRight && ox + cell > srcLeft && oyTop < srcBottom && oyTop + cell > srcTop
            if (overlapsSrc) continue
            val overlapsDst = ox < dstRight && ox + cell > dstLeft && oyTop < dstBottom && oyTop + cell > dstTop
            if (overlapsDst) return true
        }
        return false
    }

    private fun isPassableCell(row: Int, col: Int, canPassBox: Boolean): Boolean =
        board.isWalkable(row, col) || (canPassBox && board.isDestructible(row, col))

    /** 检查目标包围盒 `[nextX..nextX+39] × [nextY-39..nextY]` 是否可通行且未新踏入水泡格（全 O(1) 无锁）。 */
    private fun canOccupy(curX: Int, curY: Int, nextX: Int, nextY: Int, canPassBox: Boolean): Boolean {
        val cell = SimConfig.CELL_PX
        val curMinCol = curX / cell
        val curMaxCol = (curX + cell - 1) / cell
        val curMinRow = (curY - (cell - 1)) / cell
        val curMaxRow = curY / cell

        val nextMinCol = nextX / cell
        val nextMaxCol = (nextX + cell - 1) / cell
        val nextMinRow = (nextY - (cell - 1)) / cell
        val nextMaxRow = nextY / cell

        for (r in nextMinRow..nextMaxRow) {
            for (c in nextMinCol..nextMaxCol) {
                val alreadyInCell = r in curMinRow..curMaxRow && c in curMinCol..curMaxCol
                if (!isPassableCell(r, c, canPassBox) && !(alreadyInCell && board.isDestructible(r, c))) {
                    return false
                }
                if (!alreadyInCell && hasActiveBombAt(r, c)) return false
            }
        }
        return true
    }

    /** 零分配贴边对齐与拐角辅助（直接写入 `slot.posX / posY` 并返回实际滑动方向，失败返回 null）。 */
    private fun tryAlignOrNudgeInPlace(
        slot: SimSlotState,
        dir: BotMoveDirection,
        stepPx: Int,
        maxPosX: Int,
        maxPosY: Int,
        canPassBox: Boolean,
    ): BotMoveDirection? {
        val curX = slot.posX
        val curY = slot.posY
        val cell = SimConfig.CELL_PX

        // 1) 缩短步长紧贴墙边
        for (d in stepPx - 1 downTo 1) {
            val nx = (curX + dir.dx * d).coerceIn(SimConfig.MIN_POS_X, maxPosX)
            val ny = (curY + dir.dy * d).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
            if ((nx != curX || ny != curY) && canOccupy(curX, curY, nx, ny, canPassBox)) {
                slot.posX = nx
                slot.posY = ny
                return dir
            }
        }

        // 2) 拐角辅助：跨两格时，若其中一格前方通畅则向该格中心滑齐
        if (dir.dx != 0) {
            val topY = curY - (cell - 1)
            val rem = topY % cell
            if (rem != 0) {
                val r0 = topY / cell
                val r1 = curY / cell
                val targetCol = (curX / cell) + dir.dx
                val r0Open = isPassableCell(r0, targetCol, canPassBox) && !hasActiveBombAt(r0, targetCol)
                val r1Open = isPassableCell(r1, targetCol, canPassBox) && !hasActiveBombAt(r1, targetCol)
                val targetY = when {
                    r0Open && !r1Open -> r0 * cell + (cell - 1)
                    r1Open && !r0Open -> r1 * cell + (cell - 1)
                    else -> -1
                }
                if (targetY >= 0) {
                    val delta = (targetY - curY).coerceIn(-stepPx, stepPx)
                    val ny = (curY + delta).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
                    if (ny != curY && canOccupy(curX, curY, curX, ny, canPassBox)) {
                        slot.posY = ny
                        return if (ny < curY) BotMoveDirection.UP else BotMoveDirection.DOWN
                    }
                }
            }
        } else if (dir.dy != 0) {
            val rem = curX % cell
            if (rem != 0) {
                val c0 = curX / cell
                val c1 = (curX + cell - 1) / cell
                val targetRow = ((curY - (cell - 1)) / cell) + dir.dy
                val c0Open = isPassableCell(targetRow, c0, canPassBox) && !hasActiveBombAt(targetRow, c0)
                val c1Open = isPassableCell(targetRow, c1, canPassBox) && !hasActiveBombAt(targetRow, c1)
                val targetX = when {
                    c0Open && !c1Open -> c0 * cell
                    c1Open && !c0Open -> c1 * cell
                    else -> -1
                }
                if (targetX >= 0) {
                    val delta = (targetX - curX).coerceIn(-stepPx, stepPx)
                    val nx = (curX + delta).coerceIn(SimConfig.MIN_POS_X, maxPosX)
                    if (nx != curX && canOccupy(curX, curY, nx, curY, canPassBox)) {
                        slot.posX = nx
                        return if (nx < curX) BotMoveDirection.LEFT else BotMoveDirection.RIGHT
                    }
                }
            }
        }
        return null
    }

    private fun handleGroundInteractions(slot: SimSlotState, sink: BattleEventSink?) {
        val r = slot.gridRow
        val c = slot.gridCol
        if (!slot.stats.cannotEatItem) {
            val itemSeq = board.itemSeqAt(r, c)
            if (itemSeq >= 0) {
                val itemType = board.itemTypeAt(r, c)
                val blockedByVehicleState = itemType >= 0 &&
                    BattleAttrCatalog.isVehicleItem(itemType) &&
                    (slot.isRiding || nowMs < slot.dismountInvulnUntilMs)
                if (!blockedByVehicleState) {
                    eatGroundItem(slot.slotId, r, c, itemSeq, itemType, sink)
                }
            }
        }
        if (!slot.stats.canPassBox && board.obstacleTypeAt(r, c) >= 0) {
            consumeObstacle(slot.slotId, r, c, sink)
        }
    }

    private fun handleTouchTrappedTargets(actor: SimSlotState, sink: BattleEventSink?) {
        for (target in slots) {
            if (target.slotId == actor.slotId || !target.hasSeat || !target.isAlive || !target.isTrapped) continue
            if (target.posX == 0 && target.posY == 0) continue
            if (abs(target.posX - actor.posX) <= SimConfig.TOUCH_RADIUS_PX &&
                abs(target.posY - actor.posY) <= SimConfig.TOUCH_RADIUS_PX
            ) {
                if (target.teamId == actor.teamId) {
                    rescueActor(target.slotId, saverSlotId = actor.slotId, x = target.posX, y = target.posY, sink = sink)
                } else {
                    killActor(target.slotId, killerSlotId = actor.slotId, sink = sink)
                }
            }
        }
    }

    private fun handleTrappedActor(actor: SimSlotState, sink: BattleEventSink?) {
        for (other in slots) {
            if (other.slotId == actor.slotId || !other.hasSeat || !other.isAlive || other.isTrapped) continue
            if (other.posX == 0 && other.posY == 0) continue
            if (abs(other.posX - actor.posX) <= SimConfig.TOUCH_RADIUS_PX &&
                abs(other.posY - actor.posY) <= SimConfig.TOUCH_RADIUS_PX
            ) {
                if (other.teamId == actor.teamId) {
                    rescueActor(actor.slotId, saverSlotId = other.slotId, x = actor.posX, y = actor.posY, sink = sink)
                } else {
                    killActor(actor.slotId, killerSlotId = other.slotId, sink = sink)
                }
                return
            }
        }
        if (actor.trappedUntilMs in 1..nowMs) {
            killActor(actor.slotId, killerSlotId = -1, sink = sink)
        }
    }

    // ========================================================================
    // 权威状态操作接口（供内部逻辑与在线协议适配器共用）
    // ========================================================================

    fun onBoxDestroyed(row: Int, col: Int) {
        board.onBoxDestroyed(row, col)
        invalidateDangerCache()
    }

    fun onBoxMoved(
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        slideUntilMs: Long = 0L,
        explicitBoxSeq: Int = -1,
    ) {
        board.onBoxMoved(fromRow, fromCol, toRow, toCol, slideUntilMs = slideUntilMs, explicitBoxSeq = explicitBoxSeq)
        invalidateDangerCache()
    }

    fun onDrill(
        row: Int,
        col: Int,
        nowMs: Long = this.nowMs,
        ownerSlotId: Int = -1,
        sink: BattleEventSink? = null,
    ) {
        board.onDrill(row, col, nowMs, sink, ownerSlotId)
        invalidateDangerCache()
    }

    fun explodeAt(
        centerRow: Int,
        centerCol: Int,
        power: Int,
        nowMs: Long = this.nowMs,
        ownerSlotId: Int = -1,
        sink: BattleEventSink? = null,
        applyChain: Boolean = false,
    ): Int {
        val count = board.explodeAt(centerRow, centerCol, power, nowMs, ownerSlotId, sink)
        val chainMode = config.chainDetonationMode
        if (applyChain && chainMode != SimChainDetonationMode.NONE && activeBombCount > 0) {
            val chainTail = enqueueChainedBombsFromFlame(count, initialTail = 0, mode = chainMode)
            if (chainTail > 0) {
                drainChainDetonationQueue(chainTail, nowMs, sink)
            }
        }
        invalidateDangerCache()
        return count
    }

    fun syncExternalPose(slotId: Int, posX: Int, posY: Int, action: Int) {
        val s = slots.getOrNull(slotId) ?: return
        s.posX = posX
        s.posY = posY
        s.action = action
        s.gridRow = SimConfig.pixelToGridRow(posY, height)
        s.gridCol = SimConfig.pixelToGridCol(posX, width)
    }

    fun syncExternalGrid(slotId: Int, row: Int, col: Int) {
        val s = slots.getOrNull(slotId) ?: return
        s.gridRow = row
        s.gridCol = col
    }

    fun initSlotStats(slotId: Int, bomberId: Int) {
        val s = slots.getOrNull(slotId) ?: return
        s.bomberId = bomberId
        s.dismountInvulnUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearSpringJump()
        s.stats = ActorBattleStats.fromBase(BattleAttrCatalog.bomberStats(bomberId))
    }

    fun isRiding(slotId: Int): Boolean = slots.getOrNull(slotId)?.isRiding ?: false

    fun isRideAnimLocked(slotId: Int): Boolean = slots.getOrNull(slotId)?.isRideAnimLocked(nowMs) ?: false

    fun isSpringJumping(slotId: Int): Boolean = slots.getOrNull(slotId)?.isSpringJumping(nowMs) ?: false

    fun isShieldActive(slotId: Int): Boolean = slots.getOrNull(slotId)?.isShieldActive(nowMs) ?: false

    fun vehicleItemType(slotId: Int): Int = slots.getOrNull(slotId)?.vehicleItemType ?: -1

    /** 同步外部槽位（真人客户端）开启护盾，供服务端 Bot 感知其无敌保护窗。 */
    fun activateExternalShield(slotId: Int, itemType: Int = -1) {
        val s = slots.getOrNull(slotId) ?: return
        if (!s.hasSeat || !s.isAlive || s.isTrapped) return
        val (durationMs, flashMs) = BattleAttrCatalog.shieldDurationsMs(itemType)
        s.shieldUntilMs = nowMs + durationMs
        s.shieldFlashMs = flashMs
        s.shieldHitTriggered = false
    }

    /** 同步外部槽位（真人客户端）护盾受击缩减至闪烁窗。 */
    fun breakExternalShield(slotId: Int) {
        val s = slots.getOrNull(slotId) ?: return
        if (!s.isShieldActive(nowMs)) return
        val rem = s.shieldUntilMs - nowMs
        s.shieldHitTriggered = true
        s.shieldUntilMs = nowMs + rem.coerceAtMost(s.shieldFlashMs)
    }

    // ========================================================================
    // 主动道具执行：针 (Needle)、盾牌 (Shield)、弹簧鞋 (Spring)、飞镖 (Dart)
    // ========================================================================

    /** 受困角色使用自救针脱困（消耗 1 次口袋计数，清受困态并回调 [BattleEventSink.onActorUsedNeedle]）。 */
    fun tryUseNeedle(slotId: Int, sink: BattleEventSink? = null): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || !s.isTrapped) return false
        if (s.stats.activeItemKind != ActiveItemKind.NEEDLE) return false
        if (!s.stats.consumeActiveItem(1)) return false
        s.isTrapped = false
        s.trappedUntilMs = 0L
        s.action = s.lastMoveDir.idleActionFor(riding = false)
        resetPushState(s)
        sink?.onActorUsedNeedle(slotId, s.posX, s.posY)
        return true
    }

    /** 激活护盾（消耗 1 次口袋计数，开启 2000ms 无敌与 1000ms 受击闪烁窗，对齐 CA.exe `sub_45E923`）。 */
    fun tryUseShield(slotId: Int, sink: BattleEventSink? = null): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || s.isTrapped) return false
        if (s.isRideAnimLocked(nowMs) || s.isSpringJumping(nowMs) || s.isShieldActive(nowMs)) return false
        if (s.stats.activeItemKind != ActiveItemKind.SHIELD) return false
        val itemType = s.stats.activeItemType
        if (!s.stats.consumeActiveItem(1)) return false
        val (durationMs, flashMs) = BattleAttrCatalog.shieldDurationsMs(itemType)
        s.shieldUntilMs = nowMs + durationMs
        s.shieldFlashMs = flashMs
        s.shieldHitTriggered = false
        sink?.onActorShieldActivated(slotId, durationMs)
        return true
    }

    /**
     * 计算从 `(fromRow, fromCol)` 沿 `dir` 使用弹簧鞋可跨越的障碍格数（`1..3`，`0` 表示不可跳跃）。
     * 严格对齐 CA.exe `sub_4660E6`：跳过连续 `1..min(3, maxCharges)` 个障碍格
     * （墙/箱/铁丝网/活跃水泡/地面陷阱），落在紧随其后的首个界内空地（walkable、无泡、无陷阱）。
     */
    fun computeSpringJumpCount(fromRow: Int, fromCol: Int, dir: BotMoveDirection, maxCharges: Int): Int {
        if (dir == BotMoveDirection.NONE || maxCharges <= 0) return 0
        if (!board.inBounds(fromRow, fromCol)) return 0
        val limit = maxCharges.coerceAtMost(3)
        for (step in 1..(limit + 1)) {
            val r = fromRow + dir.dy * step
            val c = fromCol + dir.dx * step
            if (!board.inBounds(r, c)) return 0
            val isObstacle = !board.isWalkable(r, c) || hasActiveBombAt(r, c) || board.obstacleTypeAt(r, c) >= 0
            if (!isObstacle) {
                return step - 1
            }
            if (step > limit) return 0
        }
        return 0
    }

    /**
     * 触发弹簧鞋跳跃（消耗 `jumpCount` 次口袋计数，进入与 CA.exe `sub_45D572`/`sub_45D1D9` 等价的抛物线滞空态）。
     *
     * @return 跨越的障碍格数（`1..3`），失败返回 `0`。
     */
    fun tryUseSpring(slotId: Int, dir: BotMoveDirection, sink: BattleEventSink? = null): Int {
        if (phase == SimPhase.FINISHED || dir == BotMoveDirection.NONE) return 0
        val s = slots.getOrNull(slotId) ?: return 0
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || s.isTrapped) return 0
        if (s.isRiding || s.isRideAnimLocked(nowMs) || s.isSpringJumping(nowMs)) return 0
        if (s.stats.activeItemKind != ActiveItemKind.SPRING || s.stats.activeItemCount <= 0) return 0
        val jumpCount = computeSpringJumpCount(s.gridRow, s.gridCol, dir, s.stats.activeItemCount)
        if (jumpCount <= 0) return 0
        val dstRow = s.gridRow + dir.dy * (jumpCount + 1)
        val dstCol = s.gridCol + dir.dx * (jumpCount + 1)
        if (!s.stats.consumeActiveItem(jumpCount)) return 0

        val fromX = s.posX
        val fromY = s.posY
        val dstX = dstCol * SimConfig.CELL_PX
        val dstY = dstRow * SimConfig.CELL_PX + (SimConfig.CELL_PX - 1)
        val distPx = max(abs(dstX - fromX), abs(dstY - fromY))
        // 对齐 CA.exe sub_45D1D9 (每 30ms 推进 7px) 与 sub_45D572 (UP 方向额外 2 帧弧度补偿)
        val baseTicks = ((distPx + 6) / 7).coerceAtLeast(1)
        val totalTicks = if (dir == BotMoveDirection.UP) baseTicks + 2 else baseTicks
        val durationMs = totalTicks * SimConfig.CLIENT_TICK_MS

        s.lastMoveDir = dir
        s.action = SPRING_ACTION_BASE + dir.dirIndex
        s.springDstRow = dstRow
        s.springDstCol = dstCol
        s.springDir = dir
        s.springJumpUntilMs = nowMs + durationMs
        s.moveRemainderSubPx = 0L
        resetPushState(s)

        sink?.onActorSpringJumped(slotId, fromX, fromY, dstRow, dstCol, jumpCount, dir.dirIndex)
        return jumpCount
    }

    /**
     * 发射飞镖（消耗 1 次口袋计数，沿 `dir` 逐格扫描至首个活跃水泡或阻挡墙/箱，对齐 CA.exe `sub_465EC8`）。
     * - 飞镖穿过空地、草丛与铁丝网（`BARBED_WIRE`）；遇 `WALL`/`BOX`/`MOVABLE_BOX` 截断；
     * - 命中活跃水泡时按 `delayMs = 1200 * rangePx / 1000` 排程引爆；
     * - 触发 [BattleEventSink.onActorThrewDart] 供在线层广播 S→C op 147 飞行动画。
     *
     * @return 是否成功发射。
     */
    fun tryUseDart(slotId: Int, dir: BotMoveDirection, sink: BattleEventSink? = null): Boolean {
        if (phase == SimPhase.FINISHED || dir == BotMoveDirection.NONE) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || s.isTrapped) return false
        if (s.isRideAnimLocked(nowMs) || s.isSpringJumping(nowMs)) return false
        if (nowMs - s.lastDartAtMs < config.dartCooldownMs) return false
        if (s.stats.activeItemKind != ActiveItemKind.DART) return false
        if (!s.stats.consumeActiveItem(1)) return false

        val startRow = s.gridRow
        val startCol = s.gridCol
        val startX = startCol * SimConfig.CELL_PX
        val startY = (startRow + 1) * SimConfig.CELL_PX
        var rangePx = SimConfig.CELL_PX
        var hitBombId = -1
        var hitRow = -1
        var hitCol = -1

        var r = startRow
        var c = startCol
        while (true) {
            r += dir.dy
            c += dir.dx
            if (!board.inBounds(r, c)) break
            val bIdx = bombIndexAtCell[board.cellIndex(r, c)]
            if (bIdx >= 0) {
                val b = bombPool[bIdx]
                if (b.active && b.state != 0) {
                    hitBombId = b.id
                    hitRow = r
                    hitCol = c
                    break
                }
            }
            // 对齐 CA.exe sub_560803：墙与箱子挡住飞镖；铁丝网 (BARBED_WIRE) 与草丛允许飞镖穿透
            val kind = board.tileKindAt(r, c)
            if (kind.blocksFlame) break
            rangePx += SimConfig.CELL_PX
        }

        val delayMs = if (hitBombId >= 0) (1200 * rangePx / 1000).coerceAtLeast(0) else 0
        if (hitBombId >= 0 && pendingDartCount < MAX_PENDING_DARTS) {
            val idx = pendingDartCount++
            pendingDartBombId[idx] = hitBombId
            pendingDartRow[idx] = hitRow
            pendingDartCol[idx] = hitCol
            pendingDartAtMs[idx] = nowMs + delayMs
        }
        s.lastDartAtMs = nowMs
        s.lastMoveDir = dir
        sink?.onActorThrewDart(slotId, startX, startY, dir.dirIndex, rangePx, hitBombId, delayMs)
        return true
    }

    fun applyItemToSlot(slotId: Int, itemType: Int): ActorBattleStats? {
        val s = slots.getOrNull(slotId) ?: return null
        if (itemType >= 0) {
            s.stats.applyItem(itemType)
        }
        return s.stats.copy()
    }

    fun setRiding(slotId: Int, riding: Boolean, vehicleItemType: Int = -1) {
        val s = slots.getOrNull(slotId) ?: return
        s.stats.vehicleItemType = if (riding) vehicleItemType else -1
        if (!riding) {
            s.dismountInvulnUntilMs = 0L
            s.rideAnimLockUntilMs = 0L
        }
    }

    fun dismountActor(
        slotId: Int,
        x: Int = -1,
        y: Int = -1,
        invulnMs: Long = config.dismountInvulnMs,
        lockMs: Long = config.dismountLockMs,
        sink: BattleEventSink? = null,
    ): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isAlive || !s.isRiding) return false
        s.stats.vehicleItemType = -1
        s.dismountInvulnUntilMs = if (invulnMs > 0L) nowMs + invulnMs else 0L
        s.rideAnimLockUntilMs = if (lockMs > 0L) nowMs + lockMs else 0L
        s.moveRemainderSubPx = 0L
        resetPushState(s)
        s.action = s.lastMoveDir.idleActionFor(riding = false)
        val dx = if (x >= 0) x else s.posX
        val dy = if (y >= 0) y else s.posY
        sink?.onActorDismounted(slotId, dx, dy)
        return true
    }

    fun tryPlaceBotBomb(slotId: Int, sink: BattleEventSink? = null): Int {
        val s = slots.getOrNull(slotId) ?: return -1
        if (phase == SimPhase.FINISHED || !s.hasSeat || !s.isAlive || s.isTrapped) return -1
        if (s.isRideAnimLocked(nowMs)) return -1
        if (nowMs - s.lastBombAtMs < config.minBombCooldownMs) return -1
        if (activeBombsBySlot[slotId] >= s.stats.bombCapacity) return -1
        val token = placeBotBomb(slotId, s.gridRow, s.gridCol, s.stats.bombPower, sink)
        if (token >= 0) {
            s.lastBombAtMs = nowMs
        }
        return token
    }

    fun placeBotBomb(
        slotId: Int,
        row: Int,
        col: Int,
        power: Int = 1,
        sink: BattleEventSink? = null,
    ): Int {
        if (phase == SimPhase.FINISHED) return -1
        val s = slots.getOrNull(slotId) ?: return -1
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || s.isTrapped) return -1
        if (s.isRideAnimLocked(nowMs)) return -1
        if (!board.inBounds(row, col) || !board.isWalkable(row, col)) return -1
        if (hasActiveBombAt(row, col)) return -1
        if (activeBombCount >= bombPool.size && !ensureBombCapacity()) return -1

        val effPower = power.coerceIn(1, 15)
        val bombId = allocateBombId()
        if (bombId < 0) return -1
        addBombInternal(
            bombId = bombId,
            ownerSlotId = slotId,
            row = row,
            col = col,
            power = effPower,
            expireAtMs = nowMs + config.bombFuseMs,
            landingFuseMs = config.defaultLandingFuseMs,
            isMoving = false,
            isRemote = false,
            isSpecial = false,
        )
        sink?.onBombPlaced(slotId, bombId, row, col, effPower)
        return bombId
    }

    /**
     * 登记发射型水泡（如坦克炮泡 / `C→S op 106 bombFlags & 0x20`）：
     * - 沿 `origin -> landing` 检查首个固定钉子格（[SimBoard.findFirstPinTileOnRay]）：
     *   - 命中钉子格：落点截断至 `(pinRow, pinCol)`，登记为 `isMoving = true`、`landingFuseMs = 0L`，
     *     飞行耗时为 [estimateClientLaunchedBombPinHitMs] + `pinFallbackMarginMs`，到点由 [advanceBombs]
     *     直接引爆（跳过 `state=1` 避免客户端瞬移回远端墙前落点）；
     *   - 未命中钉子格：落点为 `(landingRow, landingCol)`；
     *     - `deferLandingActivationToCaller == false`（默认，供纯仿真与服务端 Bot 使用）：
     *       登记为 `isMoving = true`，飞行 `activationDelayMs` 后由 [advanceBombs] 触发
     *       `onBombStateChanged(id, owner, 1)` 落地激活，并续命 `(totalFuseMs - activationDelayMs).coerceAtLeast(0L)`
     *       保证总引信仍为 `totalFuseMs`；
     *     - `deferLandingActivationToCaller == true`（在线真人客户端路径，沿用独立 `op 138 state=1` 排程）：
     *       按 `isMoving = false`、`isSpecial = true` 登记，总引信 `totalFuseMs`，由调用方自行排程落地激活。
     */
    fun registerLaunchedBomb(
        bombId: Int,
        ownerSlotId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        power: Int = 1,
        totalFuseMs: Long = config.bombFuseMs,
        activationDelayMs: Long = config.launchedBombActivationDelayMs,
        pinFallbackMarginMs: Long = 0L,
        deferLandingActivationToCaller: Boolean = false,
    ): SimBomb? {
        val effPower = power.coerceAtLeast(1)
        val effTotalFuseMs = totalFuseMs.coerceAtLeast(0L)
        val hitPacked = board.findFirstPinTileOnRay(originRow, originCol, landingRow, landingCol)
        if (hitPacked < 0) {
            // 真实客户端的情况，等它自己上报
            if (deferLandingActivationToCaller) {
                return registerBomb(
                    bombId = bombId,
                    ownerSlotId = ownerSlotId,
                    row = landingRow,
                    col = landingCol,
                    power = effPower,
                    fuseMs = effTotalFuseMs,
                    isMoving = false,
                    isRemote = false,
                    isSpecial = true,
                )
            }
            val flightMs = activationDelayMs.coerceAtLeast(0L)
            val remainingLandingFuseMs = (effTotalFuseMs - flightMs).coerceAtLeast(0L)
            return registerBomb(
                bombId = bombId,
                ownerSlotId = ownerSlotId,
                row = landingRow,
                col = landingCol,
                power = effPower,
                fuseMs = flightMs,
                landingFuseMs = remainingLandingFuseMs,
                isMoving = true,
                isRemote = false,
                isSpecial = true,
            )
        }

        val pinRow = hitPacked ushr 16
        val pinCol = hitPacked and 0xFFFF
        val clientHitMs = estimateClientLaunchedBombPinHitMs(
            originRow = originRow,
            originCol = originCol,
            landingRow = landingRow,
            landingCol = landingCol,
            pinRow = pinRow,
            pinCol = pinCol,
        )
        val travelMs = clientHitMs + pinFallbackMarginMs.coerceAtLeast(0L)
        return registerBomb(
            bombId = bombId,
            ownerSlotId = ownerSlotId,
            row = pinRow,
            col = pinCol,
            power = effPower,
            fuseMs = travelMs,
            landingFuseMs = 0L,
            isMoving = true,
            isRemote = false,
            isSpecial = true,
        )
    }

    /** 通用放泡登记（供在线真人/脚本/怪物水泡共用）。 */
    fun registerBomb(
        bombId: Int,
        ownerSlotId: Int,
        row: Int,
        col: Int,
        power: Int = 1,
        fuseMs: Long = config.bombFuseMs,
        landingFuseMs: Long = config.defaultLandingFuseMs,
        isMoving: Boolean = false,
        isRemote: Boolean = false,
        isSpecial: Boolean = false,
        expireAtOverrideMs: Long = -1L,
    ): SimBomb? {
        // 移除同 ID 旧泡防止重复
        for (i in 0 until activeBombCount) {
            if (bombPool[i].id == bombId) {
                removeBombAtPoolIndex(i)
                break
            }
        }
        if (activeBombCount >= bombPool.size && !ensureBombCapacity()) return null
        val expireAt = if (expireAtOverrideMs >= 0L) expireAtOverrideMs else nowMs + fuseMs.coerceAtLeast(0L)
        return addBombInternal(
            bombId = bombId,
            ownerSlotId = ownerSlotId,
            row = row,
            col = col,
            power = power.coerceAtLeast(1),
            expireAtMs = expireAt,
            landingFuseMs = landingFuseMs,
            isMoving = isMoving,
            isRemote = isRemote,
            isSpecial = isSpecial,
        )
    }

    private fun ensureBombCapacity(): Boolean {
        val current = bombPool.size
        if (current >= MAX_ACTIVE_BOMBS) return false
        val newCap = (current * 2).coerceAtMost(MAX_ACTIVE_BOMBS)
        bombPool = Array(newCap) { idx -> if (idx < current) bombPool[idx] else SimBomb() }
        chainRows = IntArray(newCap)
        chainCols = IntArray(newCap)
        chainPowers = IntArray(newCap)
        chainOwners = IntArray(newCap)
        chainIds = IntArray(newCap)
        return true
    }

    private fun addBombInternal(
        bombId: Int,
        ownerSlotId: Int,
        row: Int,
        col: Int,
        power: Int,
        expireAtMs: Long,
        landingFuseMs: Long,
        isMoving: Boolean,
        isRemote: Boolean,
        isSpecial: Boolean,
    ): SimBomb {
        val idx = activeBombCount++
        val b = bombPool[idx]
        b.active = true
        b.id = bombId
        b.ownerSlotId = ownerSlotId
        b.gridRow = row
        b.gridCol = col
        b.power = power
        b.expireAtMs = if (!isMoving && !isSpecial && board.isPinTileAt(row, col)) nowMs else expireAtMs
        b.landingFuseMs = landingFuseMs
        b.isMoving = isMoving
        b.isRemote = isRemote
        b.isSpecial = isSpecial
        b.state = -1
        if (board.inBounds(row, col)) {
            bombIndexAtCell[board.cellIndex(row, col)] = idx
        }
        if (ownerSlotId in 0 until MAX_SESSION_SLOTS) {
            activeBombsBySlot[ownerSlotId]++
        }
        invalidateDangerCache()
        return b
    }

    fun removeBombByIdOrCell(bombId: Int, row: Int, col: Int): SimBomb? {
        var foundIdx = -1
        if (bombId != 0xFFFF) {
            for (i in 0 until activeBombCount) {
                if (bombPool[i].active && bombPool[i].id == bombId && bombPool[i].state != 0) {
                    foundIdx = i
                    break
                }
            }
        }
        if (foundIdx < 0 && board.inBounds(row, col)) {
            val cellIdx = bombIndexAtCell[board.cellIndex(row, col)]
            if (cellIdx >= 0 && bombPool[cellIdx].active && bombPool[cellIdx].state != 0) {
                foundIdx = cellIdx
            }
        }
        if (foundIdx < 0) return null
        val copy = bombPool[foundIdx].copy().apply {
            active = false
            state = 0
        }
        removeBombAtPoolIndex(foundIdx)
        return copy
    }

    fun moveBomb(
        bombId: Int,
        toRow: Int,
        toCol: Int,
        moveDurationMs: Long,
        nowMs: Long = this.nowMs,
    ): Boolean {
        for (i in 0 until activeBombCount) {
            val b = bombPool[i]
            if (b.active && b.id == bombId) {
                val oldRow = b.gridRow
                val oldCol = b.gridCol
                if (board.inBounds(oldRow, oldCol)) {
                    val oldCell = board.cellIndex(oldRow, oldCol)
                    if (bombIndexAtCell[oldCell] == i) {
                        bombIndexAtCell[oldCell] = findRemainingBombAtCell(oldRow, oldCol, excludeIdx = i)
                    }
                }
                b.gridRow = toRow
                b.gridCol = toCol
                b.isMoving = true
                b.expireAtMs = nowMs + moveDurationMs.coerceIn(0L, 10_000L)
                if (board.inBounds(toRow, toCol)) {
                    bombIndexAtCell[board.cellIndex(toRow, toCol)] = i
                }
                invalidateDangerCache()
                return true
            }
        }
        return false
    }

    private fun removeBombAtPoolIndex(idx: Int) {
        val removed = bombPool[idx]
        val removedRow = removed.gridRow
        val removedCol = removed.gridCol
        val removedOwner = removed.ownerSlotId
        removed.clear()

        val lastIdx = --activeBombCount
        if (idx < lastIdx) {
            val swapped = bombPool[lastIdx]
            bombPool[lastIdx] = removed
            bombPool[idx] = swapped
            if (board.inBounds(swapped.gridRow, swapped.gridCol)) {
                val swappedCell = board.cellIndex(swapped.gridRow, swapped.gridCol)
                if (bombIndexAtCell[swappedCell] == lastIdx) {
                    bombIndexAtCell[swappedCell] = idx
                }
            }
        }

        if (board.inBounds(removedRow, removedCol)) {
            val cell = board.cellIndex(removedRow, removedCol)
            if (bombIndexAtCell[cell] == idx || bombIndexAtCell[cell] == lastIdx) {
                bombIndexAtCell[cell] = findRemainingBombAtCell(removedRow, removedCol, excludeIdx = -1)
            }
        }
        if (removedOwner in 0 until MAX_SESSION_SLOTS && activeBombsBySlot[removedOwner] > 0) {
            activeBombsBySlot[removedOwner]--
        }
        invalidateDangerCache()
    }

    private fun findRemainingBombAtCell(row: Int, col: Int, excludeIdx: Int): Int {
        for (k in 0 until activeBombCount) {
            if (k == excludeIdx) continue
            val b = bombPool[k]
            if (b.active && b.gridRow == row && b.gridCol == col) return k
        }
        return -1
    }

    fun eatGroundItem(
        slotId: Int,
        row: Int,
        col: Int,
        itemSeq: Int,
        itemType: Int,
        sink: BattleEventSink? = null,
    ): Int {
        val s = slots.getOrNull(slotId) ?: return -2
        val wasRiding = s.isRiding
        val removedType = board.removeGroundItemAt(row, col, itemSeq = itemSeq)
        val effectiveType = when {
            itemType >= 0 -> itemType
            removedType >= 0 -> removedType
            else -> board.resolveItemType(itemSeq)
        }
        // 只有「真的把东西从这一格拿了下来」才生效（注意 `-1` 表示确实移除了类型未知的道具，仅 `-2` = 未命中）：
        // 客户端 CGameMsgCache::0x00539B63 发出 op 110 后会置 `+20 = 1` 不会单端周期重发，
        // 但多端/Bot 并发抢吃同一格、道具被火焰/推箱销毁后的迟到上报、或重放/改包重复发 op 110
        // 仍会导致同一格重复触发；此时格子已空（`ITEM_NOT_FOUND`），只回显 op 143、不再加属性也不再记事件。
        // ⚠️ 不能按 itemSeq 去重：动态序号 600..999 被回收后会合法地再次出现（见
        // BattleSession.allocateDynamicItemSeq 的跳过占用逻辑），按序号去重会挡掉真实的拾取。
        if (removedType == SimBoard.ITEM_NOT_FOUND) return effectiveType
        val isVehicle = effectiveType >= 0 && BattleAttrCatalog.isVehicleItem(effectiveType)
        if (effectiveType >= 0 && !(isVehicle && wasRiding)) {
            s.stats.applyItem(effectiveType)
        }
        if (effectiveType >= 0 &&
            !(isVehicle && wasRiding) &&
            itemSeq in 0..SimSlotState.MAX_CITEMMAN_SEQ &&
            BattleAttrCatalog.isDroppableOnDeath(effectiveType)
        ) {
            invalidateEatenItemSeq(itemSeq)
            s.recordEatenItem(itemSeq, effectiveType)
        }
        sink?.onItemPicked(slotId, row, col, itemSeq, effectiveType)
        if (isVehicle && !wasRiding) {
            if (s.isSimulated && board.inBounds(row, col)) {
                s.posX = col * SimConfig.CELL_PX
                s.posY = row * SimConfig.CELL_PX + (SimConfig.CELL_PX - 1)
                s.gridRow = row
                s.gridCol = col
            }
            s.moveRemainderSubPx = 0L
            s.action = s.lastMoveDir.idleActionFor(riding = true)
            s.rideAnimLockUntilMs = if (config.mountLockMs > 0L) nowMs + config.mountLockMs else 0L
        }
        return effectiveType
    }

    fun consumeObstacle(slotId: Int, row: Int, col: Int, sink: BattleEventSink? = null): Boolean {
        if (slotId !in 0 until MAX_SESSION_SLOTS) return false
        board.removeObstacle(row, col)
        sink?.onObstacleConsumed(slotId, row, col)
        return true
    }

    fun trapActor(
        slotId: Int,
        x: Int = -1,
        y: Int = -1,
        attackerSlotId: Int = -1,
        sink: BattleEventSink? = null,
    ): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isAlive || s.isTrapped) return false
        s.isTrapped = true
        s.trappedUntilMs = nowMs + config.trappedTimeoutMs
        s.stats.vehicleItemType = -1
        s.dismountInvulnUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearSpringJump()
        resetPushState(s)
        val tx = if (x >= 0) x else s.posX
        val ty = if (y >= 0) y else s.posY
        sink?.onActorTrapped(slotId, tx, ty, attackerSlotId)
        return true
    }

    fun rescueActor(
        slotId: Int,
        saverSlotId: Int = -1,
        x: Int = -1,
        y: Int = -1,
        sink: BattleEventSink? = null,
    ): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isAlive || !s.isTrapped) return false
        s.isTrapped = false
        s.trappedUntilMs = 0L
        val rx = if (x >= 0) x else s.posX
        val ry = if (y >= 0) y else s.posY
        sink?.onActorRescued(slotId, saverSlotId, rx, ry)
        return true
    }

    fun killActor(
        slotId: Int,
        killerSlotId: Int = -1,
        sink: BattleEventSink? = null,
    ): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isAlive) return false
        s.isAlive = false
        s.isTrapped = false
        s.trappedUntilMs = 0L
        s.stats.vehicleItemType = -1
        s.stats.clearActiveItem()
        s.dismountInvulnUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearSpringJump()
        resetPushState(s)
        dropEatenItemsOnDeath(s, sink)
        sink?.onActorDied(slotId, killerSlotId)
        if (config.enableAutoOutcome) {
            evaluateMatchOutcome(sink)
        }
        return true
    }

    /** 使全部槽位中同 `itemSeq` 的已吃记录失效（动态池 600..999 序号被新道具复用覆写时调用）。 */
    fun invalidateEatenItemSeq(itemSeq: Int) {
        if (itemSeq !in 0..SimSlotState.MAX_CITEMMAN_SEQ) return
        for (s in slots) {
            s.removeEatenItemSeq(itemSeq)
        }
    }

    /** 取出并清空 [slotId] 最近一次阵亡产生的爆落道具列表；供在线广播层组装 `S→C op 146 state=4`。 */
    fun drainDeathDrops(slotId: Int): List<SimDeathDropEntry> {
        val s = slots.getOrNull(slotId) ?: return emptyList()
        val n = s.deathDropCount
        if (n <= 0) return emptyList()
        val out = ArrayList<SimDeathDropEntry>(n)
        for (i in 0 until n) {
            out += SimDeathDropEntry(
                itemSeq = s.deathDropSeqs[i],
                itemType = s.deathDropTypes[i],
                row = s.deathDropRows[i],
                col = s.deathDropCols[i],
            )
        }
        s.clearDeathDrops()
        return out
    }

    private fun nextDropRand15(): Int {
        dropRngState = dropRngState * 214013 + 2531011
        return (dropRngState ushr 16) and 0x7FFF
    }

    private fun isValidDeathDropCell(row: Int, col: Int, deathRow: Int, deathCol: Int): Boolean {
        if (!board.inBounds(row, col)) return false
        if (row == deathRow && col == deathCol) return false
        if (!board.isWalkable(row, col)) return false
        if (board.itemSeqAt(row, col) >= 0) return false
        if (board.obstacleTypeAt(row, col) >= 0) return false
        if (hasActiveBombAt(row, col)) return false
        return true
    }

    /**
     * 对齐 CA.exe `sub_65EBF1` + `sub_537142`：
     * 1. 洗牌死者本局吃过的可爆落道具并按 [SimConfig.deathDropPercent] 抽样；
     * 2. 收集全盘合法空地板格（排除死者当前格、墙/箱、已有道具/障碍/水泡格）并洗牌；
     * 3. 写回 [SimBoard] 地面道具池并缓存至 [SimSlotState.deathDropSeqs] 供在线广播，同时清空已吃记录。
     */
    private fun dropEatenItemsOnDeath(s: SimSlotState, sink: BattleEventSink?) {
        s.clearDeathDrops()
        val totalEaten = s.eatenItemCount
        if (!config.enableDeathItemDrop || config.deathDropPercent <= 0 || totalEaten <= 0) {
            s.clearEatenItems()
            return
        }

        val seqs = s.eatenItemSeqs
        val types = s.eatenItemTypes
        for (i in totalEaten - 1 downTo 1) {
            val j = nextDropRand15() % (i + 1)
            if (i != j) {
                val tmpSeq = seqs[i]; seqs[i] = seqs[j]; seqs[j] = tmpSeq
                val tmpType = types[i]; types[i] = types[j]; types[j] = tmpType
            }
        }

        val dropPct = config.deathDropPercent.coerceIn(0, 100)
        var selectedCount = 0
        for (i in 0 until totalEaten) {
            if (dropPct >= 100 || (nextDropRand15() % 100) < dropPct) {
                if (selectedCount != i) {
                    seqs[selectedCount] = seqs[i]
                    types[selectedCount] = types[i]
                }
                selectedCount++
            }
        }
        if (selectedCount <= 0) {
            s.clearEatenItems()
            return
        }

        val deathRow = s.gridRow
        val deathCol = s.gridCol
        var candCount = 0
        for (r in 0 until height) {
            for (c in 0 until width) {
                if (isValidDeathDropCell(r, c, deathRow, deathCol)) {
                    dropCandidateRows[candCount] = r
                    dropCandidateCols[candCount] = c
                    candCount++
                }
            }
        }
        if (candCount <= 0) {
            s.clearEatenItems()
            return
        }

        val dropLimit = minOf(selectedCount, candCount, 255)
        for (i in 0 until dropLimit) {
            val j = i + (nextDropRand15() % (candCount - i))
            if (i != j) {
                val tmpR = dropCandidateRows[i]; dropCandidateRows[i] = dropCandidateRows[j]; dropCandidateRows[j] = tmpR
                val tmpC = dropCandidateCols[i]; dropCandidateCols[i] = dropCandidateCols[j]; dropCandidateCols[j] = tmpC
            }
        }

        for (i in 0 until dropLimit) {
            val itemSeq = seqs[i]
            val itemType = types[i]
            val row = dropCandidateRows[i]
            val col = dropCandidateCols[i]
            if (board.addGroundItem(itemSeq, row, col, itemType, nowMs)) {
                val outIdx = s.deathDropCount++
                s.deathDropSeqs[outIdx] = itemSeq
                s.deathDropTypes[outIdx] = itemType
                s.deathDropRows[outIdx] = row
                s.deathDropCols[outIdx] = col
                sink?.onItemDropped(s.slotId, itemSeq, itemType, row, col)
            }
        }
        s.clearEatenItems()
    }

    fun reviveActor(slotId: Int): Boolean {
        if (phase != SimPhase.RUNNING) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || s.isAlive) return false
        s.isAlive = true
        s.isTrapped = false
        s.trappedUntilMs = 0L
        s.stats.vehicleItemType = -1
        s.stats.clearActiveItem()
        s.dismountInvulnUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearSpringJump()
        resetPushState(s)
        s.clearEatenItems()
        s.clearDeathDrops()
        return true
    }

    fun evaluateMatchOutcome(sink: BattleEventSink? = null) {
        if (phase == SimPhase.FINISHED) return
        var seatedCount = 0
        var distinctTeamCount = 0
        var firstTeam = Int.MIN_VALUE
        var aliveTeamCount = 0
        var aliveTeamId = Int.MIN_VALUE
        var aliveTeamFirstSlot = -1

        for (s in slots) {
            if (!s.hasSeat) continue
            seatedCount++
            if (distinctTeamCount == 0) {
                firstTeam = s.teamId
                distinctTeamCount = 1
            } else if (distinctTeamCount == 1 && s.teamId != firstTeam) {
                distinctTeamCount = 2
            }
            if (s.isAlive) {
                if (aliveTeamCount == 0) {
                    aliveTeamId = s.teamId
                    aliveTeamFirstSlot = s.slotId
                    aliveTeamCount = 1
                } else if (aliveTeamCount == 1 && s.teamId != aliveTeamId) {
                    aliveTeamCount = 2
                }
            }
        }
        if (seatedCount == 0) return

        val decided: SimMatchOutcome
        val winnerSlot: Int
        if (distinctTeamCount <= 1) {
            if (aliveTeamCount > 0) return
            decided = SimMatchOutcome.Draw
            winnerSlot = -1
        } else {
            when (aliveTeamCount) {
                0 -> {
                    decided = SimMatchOutcome.Draw
                    winnerSlot = -1
                }
                1 -> {
                    decided = SimMatchOutcome.TeamWin(aliveTeamId)
                    winnerSlot = aliveTeamFirstSlot
                }
                else -> return
            }
        }

        if (phase == SimPhase.RUNNING) {
            triggerMatchOutcome(decided, winnerSlot, fromDeathReport = true, sink = sink)
        } else if (phase == SimPhase.PENDING_RESULT && outcomeFromDeathReport && decided == SimMatchOutcome.Draw) {
            pendingOutcome = SimMatchOutcome.Draw
        }
    }

    private fun triggerMatchOutcome(
        outcome: SimMatchOutcome,
        winnerSlotId: Int,
        fromDeathReport: Boolean,
        sink: BattleEventSink?,
    ) {
        if (phase != SimPhase.RUNNING) return
        pendingOutcome = outcome
        outcomeFromDeathReport = fromDeathReport
        phase = SimPhase.PENDING_RESULT
        resultDispatchAtMs = nowMs + config.gameOverDelayMs.coerceAtLeast(0L)
        sink?.onMatchOutcomePending(outcome, winnerSlotId)
    }

    private fun finalizeMatch(sink: BattleEventSink?) {
        if (phase == SimPhase.FINISHED) return
        val finalOutcome = pendingOutcome ?: SimMatchOutcome.Draw
        outcome = finalOutcome
        phase = SimPhase.FINISHED
        sink?.onMatchFinished(finalOutcome)
    }

    // ========================================================================
    // 零分配内部观测视图实现
    // ========================================================================

    private inner class SimObservationView : BattleObservationView {
        override var selfSlotId: Int = 0
        override var selfTeamId: Int = 0

        override val nowMs: Long get() = this@BattleSimulation.nowMs
        override val elapsedMs: Long get() = this@BattleSimulation.elapsedMs
        override val mapId: Int get() = this@BattleSimulation.mapId
        override val boardRows: Int get() = this@BattleSimulation.height
        override val boardCols: Int get() = this@BattleSimulation.width
        override val bombFuseMs: Long get() = this@BattleSimulation.config.bombFuseMs
        override val flameWindowMs: Long get() = this@BattleSimulation.board.flameWindowMs
        override val minBombCooldownMs: Long get() = this@BattleSimulation.config.minBombCooldownMs
        override val boxPushHoldMs: Long get() = this@BattleSimulation.config.boxPushHoldMs

        override fun tileKindAt(row: Int, col: Int): TileKind = board.tileKindAt(row, col)

        override fun tileHpAt(row: Int, col: Int): Int = board.tileHpAt(row, col)

        override fun isPinTileAt(row: Int, col: Int): Boolean = board.isPinTileAt(row, col)

        override fun boxSlideRemainingMsAt(row: Int, col: Int): Int =
            board.boxSlideRemainingMsAt(row, col, this@BattleSimulation.nowMs)

        override fun canPushMovableBox(slotId: Int, boxRow: Int, boxCol: Int, dir: BotMoveDirection): Boolean =
            this@BattleSimulation.canPushMovableBox(slotId, boxRow, boxCol, dir)

        override fun hasBombAt(row: Int, col: Int): Boolean = this@BattleSimulation.hasActiveBombAt(row, col)

        override fun dangerAt(row: Int, col: Int): Int {
            if (!board.inBounds(row, col)) return 0
            val buf = ensureDangerMapComputed()
            return buf[board.cellIndex(row, col)]
        }

        override fun flameRemainingMsAt(row: Int, col: Int): Int =
            board.flameRemainingMsAt(row, col, this@BattleSimulation.nowMs)

        override fun obstacleTypeAt(row: Int, col: Int): Int = board.obstacleTypeAt(row, col)

        override fun itemTypeAt(row: Int, col: Int): Int = board.itemTypeAt(row, col)

        override fun itemCategoryAt(row: Int, col: Int): BattleItemCategory? = board.itemCategoryAt(row, col)

        override fun slotHasSeat(slotId: Int): Boolean = slots.getOrNull(slotId)?.hasSeat ?: false
        override fun slotTeamId(slotId: Int): Int = slots.getOrNull(slotId)?.teamId ?: -1
        override fun slotIsAlive(slotId: Int): Boolean = slots.getOrNull(slotId)?.isAlive ?: false
        override fun slotIsTrapped(slotId: Int): Boolean = slots.getOrNull(slotId)?.isTrapped ?: false
        override fun slotPosX(slotId: Int): Int = slots.getOrNull(slotId)?.posX ?: 0
        override fun slotPosY(slotId: Int): Int = slots.getOrNull(slotId)?.posY ?: 0
        override fun slotGridRow(slotId: Int): Int = slots.getOrNull(slotId)?.gridRow ?: 0
        override fun slotGridCol(slotId: Int): Int = slots.getOrNull(slotId)?.gridCol ?: 0
        override fun slotBombCapacity(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.bombCapacity ?: 1
        override fun slotMaxBombCapacity(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.maxBombCapacity ?: 1
        override fun slotActiveBombs(slotId: Int): Int = activeBombCountForSlot(slotId)
        override fun slotBombPower(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.bombPower ?: 1
        override fun slotMaxBombPower(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.maxBombPower ?: 1
        override fun slotSpeedLevel(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.effectiveSpeedLevel ?: 5
        override fun slotMaxSpeedLevel(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.maxSpeedLevel ?: 5
        override fun slotSpeedPxPerSec(slotId: Int): Long =
            slots.getOrNull(slotId)?.stats?.speedPxPerSec ?: DEFAULT_FALLBACK_SPEED_PX_PER_SEC
        override fun slotIsRiding(slotId: Int): Boolean = slots.getOrNull(slotId)?.isRiding ?: false
        override fun slotVehicleItemType(slotId: Int): Int = slots.getOrNull(slotId)?.vehicleItemType ?: -1
        override fun slotCanPassBox(slotId: Int): Boolean = slots.getOrNull(slotId)?.stats?.canPassBox ?: false
        override fun slotCannotEatItem(slotId: Int): Boolean = slots.getOrNull(slotId)?.stats?.cannotEatItem ?: false
        override fun slotCanKick(slotId: Int): Boolean = slots.getOrNull(slotId)?.stats?.canKick ?: false
        override fun slotCanPunch(slotId: Int): Boolean = slots.getOrNull(slotId)?.stats?.canPunch ?: false
        override fun slotHasShield(slotId: Int): Boolean = slots.getOrNull(slotId)?.stats?.hasShield ?: false
        override fun slotNeedleCount(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.needleCount ?: 0
        override fun slotActiveItemType(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.activeItemType ?: -1
        override fun slotActiveItemKind(slotId: Int): ActiveItemKind =
            slots.getOrNull(slotId)?.stats?.activeItemKind ?: ActiveItemKind.NONE
        override fun slotActiveItemCount(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.activeItemCount ?: 0

        override fun slotShieldRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            return (s.shieldUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
        }

        override fun slotIsSpringJumping(slotId: Int): Boolean =
            slots.getOrNull(slotId)?.isSpringJumping(this@BattleSimulation.nowMs) ?: false

        override fun slotSpringJumpRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            if (!s.isSpringJumping(this@BattleSimulation.nowMs)) return 0L
            return (s.springJumpUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
        }

        override fun slotDartCooldownRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            return (s.lastDartAtMs + this@BattleSimulation.config.dartCooldownMs - this@BattleSimulation.nowMs)
                .coerceAtLeast(0L)
        }

        override fun slotInvulnRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            val dismountRem = (s.dismountInvulnUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
            val shieldRem = (s.shieldUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
            return max(dismountRem, shieldRem)
        }

        override fun slotRideAnimLockRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            return (s.rideAnimLockUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
        }

        override fun slotTrappedRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            if (!s.isTrapped || s.trappedUntilMs <= 0L) return 0L
            return (s.trappedUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
        }

        override fun slotBombCooldownRemainingMs(slotId: Int): Long {
            val s = slots.getOrNull(slotId) ?: return 0L
            return (s.lastBombAtMs + this@BattleSimulation.config.minBombCooldownMs - this@BattleSimulation.nowMs)
                .coerceAtLeast(0L)
        }

        override fun slotFacingDir(slotId: Int): BotMoveDirection =
            slots.getOrNull(slotId)?.lastMoveDir ?: BotMoveDirection.DOWN

        override val bombCount: Int get() = this@BattleSimulation.activeBombCount
        override fun bombIdAt(index: Int): Int = bombPool[index].id
        override fun bombOwnerAt(index: Int): Int = bombPool[index].ownerSlotId
        override fun bombRowAt(index: Int): Int = bombPool[index].gridRow
        override fun bombColAt(index: Int): Int = bombPool[index].gridCol
        override fun bombPowerAt(index: Int): Int = bombPool[index].power
        override fun bombRemainingMsAt(index: Int): Long = (bombPool[index].expireAtMs - nowMs).coerceAtLeast(0L)
        override fun bombIsRemoteAt(index: Int): Boolean = bombPool[index].isRemote
        override fun bombIsMovingAt(index: Int): Boolean = bombPool[index].isMoving
        override fun bombLandingFuseMsAt(index: Int): Long = bombPool[index].landingFuseMs

        override val groundItemCount: Int get() = board.activeItemCount
        override fun groundItemSeqAt(index: Int): Int = board.activeItemSeqAt(index)
        override fun groundItemRowAt(index: Int): Int = board.rowOf(board.activeItemCellAt(index))
        override fun groundItemColAt(index: Int): Int = board.colOf(board.activeItemCellAt(index))
        override fun groundItemTypeAt(index: Int): Int = board.activeItemTypeAt(index)
        override fun groundItemCategoryAt(index: Int): BattleItemCategory =
            BattleAttrCatalog.itemCategory(board.activeItemTypeAt(index))
    }

    companion object {
        const val DEFAULT_BOMB_CAPACITY = 128
        const val MAX_ACTIVE_BOMBS = 1024
        const val MAX_PENDING_DARTS = 32
        const val SPRING_ACTION_BASE = 31
        val DEFAULT_FALLBACK_SPEED_PX_PER_SEC: Long = BattleAttrCatalog.speedLevelToPxPerSec(5)

        /** 补全未显式指定像素出生点（`spawnPosX < 0 || spawnPosY < 0`）的槽位规格；全部已指定时零分配原样返回。 */
        fun resolveSlotSpawns(template: MapTemplate?, slotSpecs: List<SimSlotSpec>): List<SimSlotSpec> {
            var needsResolve = false
            for (i in slotSpecs.indices) {
                val spec = slotSpecs[i]
                if (spec.spawnPosX < 0 || spec.spawnPosY < 0) {
                    needsResolve = true
                    break
                }
            }
            if (!needsResolve) return slotSpecs
            return slotSpecs.mapIndexed { idx, spec ->
                if (spec.spawnPosX >= 0 && spec.spawnPosY >= 0) {
                    spec
                } else {
                    val (px, py) = template?.spawnCell(idx)?.toBomberPixel()
                        ?: SimConfig.defaultSpawnPixel(spec.slotId)
                    spec.copy(spawnPosX = px, spawnPosY = py)
                }
            }
        }

        /** 从地图模板与随机种子直接构造一场纯确定性仿真。 */
        fun fromMapTemplate(
            template: MapTemplate?,
            mapId: Int = 0,
            slotSpecs: List<SimSlotSpec>,
            randomSeed: Int = 0,
            config: SimConfig = SimConfig(),
            channelGrade: Int = 0,
            isPracticeMode: Boolean = false,
            startNowMs: Long = 0L,
        ): BattleSimulation {
            val w = template?.width ?: SimConfig.DEFAULT_BOARD_COLS
            val h = template?.height ?: SimConfig.DEFAULT_BOARD_ROWS
            return BattleSimulation(width = w, height = h, mapId = mapId, config = config).apply {
                resetFromMapTemplate(
                    template = template,
                    slotSpecs = slotSpecs,
                    randomSeed = randomSeed,
                    mapId = mapId,
                    config = config,
                    channelGrade = channelGrade,
                    isPracticeMode = isPracticeMode,
                    startNowMs = startNowMs,
                )
            }
        }

        /**
         * 按真端 `CA.exe sub_45A633 + sub_459C69 + sub_4741C5` 估算发射泡从 `origin` 飞往 `landing`
         * 途中首次触发 `(pinRow, pinCol)` 钉子判定的时间（ms）。
         */
        fun estimateClientLaunchedBombPinHitMs(
            originRow: Int,
            originCol: Int,
            landingRow: Int,
            landingCol: Int,
            pinRow: Int,
            pinCol: Int,
        ): Long {
            val cell = SimConfig.CELL_PX
            var curX = originCol * cell
            var curY = originRow * cell + (cell - 1)
            val dstX = landingCol * cell
            val dstY = landingRow * cell + (cell - 1)
            var ticks = 0
            while (ticks < 60) {
                ticks++
                if (curY / cell == pinRow && curX / cell == pinCol) {
                    return ticks * SimConfig.CLIENT_TICK_MS
                }
                if (curX == dstX && curY == dstY) {
                    break
                }
                val stepX = clientLaunchStepPx(curX, dstX)
                val stepY = clientLaunchStepPx(curY, dstY)
                if (dstX < curX) {
                    curX -= stepX
                    if (stepX > cell && curX / cell + 1 == pinCol && curY / cell == pinRow) {
                        curX = pinCol * cell
                    }
                } else if (dstX > curX) {
                    curX += stepX
                    if (stepX > cell && curX / cell - 1 == pinCol && curY / cell == pinRow) {
                        curX = pinCol * cell
                    }
                } else if (dstY > curY) {
                    curY += stepY
                    if (stepY > cell && curY / cell - 1 == pinRow && curX / cell == pinCol) {
                        curY = pinRow * cell
                    }
                } else if (dstY < curY) {
                    curY -= stepY
                    if (stepY > cell && curY / cell + 1 == pinRow && curX / cell == pinCol) {
                        curY = pinRow * cell
                    }
                }
            }
            return ticks * SimConfig.CLIENT_TICK_MS
        }

        private fun clientLaunchStepPx(cur: Int, dst: Int): Int {
            val dist = kotlin.math.abs(dst - cur)
            return when {
                dist > 520 -> 40
                dist > 152 -> (dist - 1) / 8 + 1
                dist > 20 -> 20
                else -> dist
            }
        }
    }
}
