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
 *
 * Switch on the power line
 * Remember to put on protection
 * Lay down your pieces
 * And let's begin object creation
 * Fill in my data parameters
 * Initialization
 * Set up our new world
 * And let's begin the simulation
 */
class BattleSimulation(
    val width: Int = SimConfig.DEFAULT_BOARD_COLS,
    val height: Int = SimConfig.DEFAULT_BOARD_ROWS,
    var mapId: Int = 0,
    var config: SimConfig = SimConfig(),
) {
    val board: SimBoard = SimBoard(
        width = width,
        height = height,
        flameWindowMs = config.flameWindowMs,
        defaultBoxBreakMs = config.defaultBoxBreakMs,
        enableBoxBreakDelay = config.enableBoxBreakDelay,
    )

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
    private val kinematicCursor = SimKinematicCursor()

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
        board.defaultBoxBreakMs = config.defaultBoxBreakMs
        board.enableBoxBreakDelay = config.enableBoxBreakDelay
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
            s.trappedAtMs = 0L
            s.trappedUntilMs = 0L
            s.dismountInvulnUntilMs = 0L
            s.rescueInvulnUntilMs = 0L
            s.releaseAnimLockUntilMs = 0L
            s.rideAnimLockUntilMs = 0L
            s.clearShield()
            s.clearTimedBuffs()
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
            s.clearPendingKick()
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
        val tiles = resolveTemplateTiles(template)
        val precomputed = precomputeTemplateItems(
            template = template,
            randomSeed = randomSeed,
            channelGrade = channelGrade,
            isPracticeMode = isPracticeMode,
            activePlayerCount = slotSpecs.size,
        )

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

    /**
     * 仅重载棋盘静态地形、固定钉子与预计算隐藏道具（用于怪物模式跨小关换盘），
     * 保留参战槽位及其跨关继承的角色属性。
     */
    fun reloadBoardFromMapTemplate(
        template: MapTemplate?,
        mapId: Int,
        randomSeed: Int = 0,
        channelGrade: Int = 0,
        isPracticeMode: Boolean = false,
    ) {
        val tiles = resolveTemplateTiles(template)
        val precomputed = precomputeTemplateItems(
            template = template,
            randomSeed = randomSeed,
            channelGrade = channelGrade,
            isPracticeMode = isPracticeMode,
            activePlayerCount = activeSlotCount(),
        )
        this.mapId = mapId
        dropRngState = randomSeed
        clearBombs()
        nextBombId = SimConfig.SERVER_BOMB_ID_FIRST
        board.reset(tiles, precomputed)
        invalidateDangerCache()
    }

    private fun resolveTemplateTiles(template: MapTemplate?): Array<InitialCellTile> {
        if (template != null) {
            require(template.width == width && template.height == height) {
                "MapTemplate size (${template.width}x${template.height}) does not match BattleSimulation (${width}x${height})"
            }
            return if (cachedTemplate === template) {
                cachedTemplateTiles!!
            } else {
                template.copyInitialTileGrid().also {
                    cachedTemplate = template
                    cachedTemplateTiles = it
                }
            }
        }
        return cachedEmptyTiles ?: Array(width * height) { InitialCellTile.EMPTY }.also { cachedEmptyTiles = it }
    }

    private fun precomputeTemplateItems(
        template: MapTemplate?,
        randomSeed: Int,
        channelGrade: Int,
        isPracticeMode: Boolean,
        activePlayerCount: Int,
    ): PrecomputedMapItems = template?.let { tpl ->
        MapItemGenerator.generate(
            template = tpl,
            randomSeed = randomSeed,
            channelGrade = channelGrade,
            isPracticeMode = isPracticeMode,
            activePlayerCount = activePlayerCount.coerceAtLeast(1),
        )
    } ?: PrecomputedMapItems.EMPTY

    /** 对齐虚拟时钟（在线适配层或单元测试需要自定义起点时间时调用）。 */
    fun syncClock(newNowMs: Long, resetElapsed: Boolean = false) {
        nowMs = newNowMs
        if (resetElapsed) elapsedMs = 0L
        board.advanceBreakingBoxes(nowMs)
        expireTimedBuffs()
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

        // 0. 推进破箱 Broken 动画计时与限时 Buff（如超人 4.32s）到期结算
        board.advanceBreakingBoxes(nowMs)
        expireTimedBuffs()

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
        board.advanceBreakingBoxes(this.nowMs)
        expireTimedBuffs()
        stepActorsInternal(clampedDt, sink)
        if (config.enableAutoOutcome) {
            evaluateMatchOutcome(sink)
            if (phase == SimPhase.PENDING_RESULT && this.nowMs >= resultDispatchAtMs) {
                finalizeMatch(sink)
            }
        }
    }

    /** 统一结算到期的限时状态（对齐 CA.exe 逐帧递减 `m_nSuperManTimer`，涵盖真人与 Bot 全部槽位）。 */
    private fun expireTimedBuffs() {
        for (slot in slots) {
            if (slot.stats.isSuperman && nowMs >= slot.supermanUntilMs) {
                slot.clearSuperman()
            }
        }
    }

    /** 仅推进炸弹倒计时与连锁引爆（供在线层在 intro 锁定期间独立驱动炸弹）。 */
    fun advanceBombsAt(nowMs: Long, sink: BattleEventSink? = null) {
        this.nowMs = nowMs
        invalidateDangerCache()
        board.advanceBreakingBoxes(this.nowMs)
        advanceBombs(sink)
    }

    private fun enqueueBombForDetonation(
        poolIdx: Int,
        chainTail: Int,
        sink: BattleEventSink?,
    ): Int {
        var nextTail = chainTail
        if (nextTail < chainIds.size) {
            val b = bombPool[poolIdx]
            // 踢/抛滑行中或尚未激活的水泡在客户端处于未激活态（sub_4598AB/sub_459935 置 +192=0），
            // 而 op138 state=0（sub_534B18 -> sub_565E9F）会忽略 +192==0 的水泡；
            // 若在未激活期内被飞镖或定时到期提前引爆，必须在入队时先补发 state=1（sub_45976E 恢复 +192=1），
            // 否则水泡将永久滞留场上（正常激活路径已先清 isMoving/activateAtMs，不会触发此分支）。
            if (b.isMoving || b.activateAtMs > 0L) {
                sink?.onBombStateChanged(b.id, b.ownerSlotId, 1)
            }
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

    private fun enqueueChainedBombsFromOpenCells(
        fromOpenIdx: Int,
        toOpenIdx: Int,
        initialTail: Int,
        sink: BattleEventSink?,
    ): Int {
        var tail = initialTail
        for (i in fromOpenIdx until toOpenIdx) {
            val cell = board.waveOpenCellAt(i)
            while (tail < chainIds.size) {
                val hitIdx = bombIndexAtCell[cell]
                if (hitIdx < 0) break
                val hitBomb = bombPool[hitIdx]
                if (hitBomb.isMoving || hitBomb.pendingLaunchAtMs > 0L || hitBomb.isUnactivated(nowMs)) {
                    // 滑行中（踢/抛未激活）、驻留期或未激活期（落地后等待激活）的水泡均不可被连锁引爆
                    // （对齐原版 CA.exe sub_563689 仅收集 +192 != 0 的已激活水泡）；
                    // 若同格碰巧叠有其他已激活水泡，仍按线性扫描将其引爆。
                    val row = cell / width
                    val col = cell % width
                    var idx = 0
                    while (idx < activeBombCount && tail < chainIds.size) {
                        val b = bombPool[idx]
                        if (b.active && b.gridRow == row && b.gridCol == col &&
                            !b.isMoving && b.pendingLaunchAtMs <= 0L && !b.isUnactivated(nowMs)
                        ) {
                            tail = enqueueBombForDetonation(idx, tail, sink)
                        } else {
                            idx++
                        }
                    }
                    break
                }
                tail = enqueueBombForDetonation(hitIdx, tail, sink)
            }
        }
        return tail
    }

    private fun drainChainDetonationQueue(
        initialTail: Int,
        sink: BattleEventSink?,
    ) {
        val chainEnabled = config.enableChainDetonation
        var chainHead = 0
        var chainTail = initialTail
        // Phase 1：BFS 连锁引爆只展开全波水柱并记录首碰阻挡格，不中途拆箱（对齐 CA.exe sub_565E9F）
        while (chainHead < chainTail) {
            val bombId = chainIds[chainHead]
            val ownerSlot = chainOwners[chainHead]
            val row = chainRows[chainHead]
            val col = chainCols[chainHead]
            val power = chainPowers[chainHead]
            chainHead++

            sink?.onBombStateChanged(bombId, ownerSlot, 0)
            sink?.onBombExploded(bombId, ownerSlot, row, col, power)
            val prevOpen = board.waveOpenCount
            board.expandExplosionWave(row, col, power, ownerSlot)

            if (chainEnabled && activeBombCount > 0) {
                chainTail = enqueueChainedBombsFromOpenCells(prevOpen, board.waveOpenCount, chainTail, sink)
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
                chainTail = enqueueBombForDetonation(poolIdx, chainTail, sink)
            }
        }

        // 0.5) 到期的坦克待发射水泡（先在炮口格短暂驻留 bombKickDelayMs，再正式射出）
        for (k in 0 until activeBombCount) {
            val b = bombPool[k]
            if (!b.active || b.state == 0 || b.pendingLaunchAtMs <= 0L || nowMs < b.pendingLaunchAtMs) continue
            launchPendingTankBomb(b, sink)
        }

        var i = 0
        while (i < activeBombCount) {
            val b = bombPool[i]
            if (!b.active) {
                removeBombAtPoolIndex(i)
                continue
            }
            if (!b.isMoving && b.activateAtMs > 0L && nowMs >= b.activateAtMs) {
                b.activateAtMs = 0L
                b.state = 1
                sink?.onBombStateChanged(b.id, b.ownerSlotId, 1)
            }
            if (nowMs < b.expireAtMs) {
                i++
                continue
            }
            if (b.isMoving) {
                b.isMoving = false
                b.expireAtMs = if (b.isRemote) Long.MAX_VALUE else nowMs + b.landingFuseMs
                val hitPinTile = board.isPinTileAt(b.gridRow, b.gridCol)
                val hitPinPillar = b.detonatesOnPinPillar
                val immediateDetonate = b.landingFuseMs == 0L || hitPinTile || hitPinPillar
                if (immediateDetonate) {
                    // 命中固定钉子格截停引爆的泡在客户端走本地钉子触发（+192 自动补偿激活），
                    // 不能向客户端发 state=1（sub_534B18 会把水泡瞬移回未截断的远端墙前落点再引爆）。
                    // 命中钉柱（PinPillar）的泡落点即柱前一格，补发 state=1 不会错位瞬移，且可避免
                    // 服务端早于客户端到达时 state=0 因 +192==0 被静默忽略。
                    b.activateAtMs = 0L
                    b.state = 1
                    if (!hitPinTile) {
                        sink?.onBombStateChanged(b.id, b.ownerSlotId, 1)
                    }
                    chainTail = enqueueBombForDetonation(i, chainTail, sink)
                    continue
                }
                if (!b.isUnactivated(nowMs)) {
                    b.activateAtMs = 0L
                    b.state = 1
                    sink?.onBombStateChanged(b.id, b.ownerSlotId, 1)
                }
                i++
            } else {
                chainTail = enqueueBombForDetonation(i, chainTail, sink)
            }
        }

        if (chainTail > 0) {
            board.beginExplosionWave()
            drainChainDetonationQueue(chainTail, sink)
            board.commitExplosionWave(nowMs, sink)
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
            if (slot.action == BotMoveDirection.RELEASE_ACTION && !slot.isReleaseAnimLocked(nowMs)) {
                // 对齐 CA.exe CGOBomber::OnUpdate case 26: 16 tick 播完后切回 15 Stop Down
                slot.lastMoveDir = BotMoveDirection.DOWN
                slot.action = BotMoveDirection.DOWN.idleAction
            }
            if (slot.isRescueInvulnActive(nowMs)) {
                // 对齐 CA.exe CGameStage_CheckFlameHitBomber (0x54C8B3) -> sub_46040D (vt[0x94])：
                // 道具脱困无敌（bomber+0x5B4 > 0）在火焰与护盾判定之前直接跳过，不触发受困也不消耗护盾。
                continue
            }
            if (board.isHitboxOnFlame(slot.posX, slot.posY, nowMs)) {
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
                val attacker = board.flameHitOwnerAt(slot.posX, slot.posY, nowMs)
                trapActor(slot.slotId, slot.posX, slot.posY, attackerSlotId = attacker, sink = sink)
            }
        }
    }

    /** 按当前已注入的意图推进单个受控角色的主动道具、放泡、移动、地面交互与碰触受困目标（先在观测格落泡再移动，避免贴边跨格错放）。 */
    fun stepSingleActorIntent(slotId: Int, dtMs: Long, sink: BattleEventSink? = null) {
        val slot = slots.getOrNull(slotId) ?: return
        if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive) return
        flushPendingBombKickIfDue(slot, sink)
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
                if (!slot.isTrapped) return
            }
            val clampedDt = dtMs.coerceIn(1L, 200L)
            applyTrappedMovement(slot, slot.intentMove, clampedDt, sink)
            return
        }
        if (slot.isRideAnimLocked(nowMs) || slot.isReleaseAnimLocked(nowMs)) {
            slot.moveRemainderSubPx = 0L
            resetPushState(slot)
            return
        }
        if (slot.action == BotMoveDirection.RELEASE_ACTION) {
            slot.lastMoveDir = BotMoveDirection.DOWN
            slot.action = BotMoveDirection.DOWN.idleAction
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
        val prevX = slot.posX
        val prevY = slot.posY
        applyMovement(slot, dir, clampedDt, sink)
        handleGroundInteractions(slot, sink)
        handleTouchTrappedTargets(slot, sink, prevX = prevX, prevY = prevY)
    }

    private fun resetPushState(slot: SimSlotState) {
        slot.pushTargetCell = -1
        slot.pushDir = BotMoveDirection.NONE
        slot.pushHoldMs = 0L
    }

    private fun applyMovement(
        slot: SimSlotState,
        dir: BotMoveDirection,
        dtMs: Long,
        sink: BattleEventSink?,
    ) {
        val canPassBox = slot.stats.canPassBox
        if (dir != BotMoveDirection.NONE) {
            // 对齐 CA.exe sub_469728 (case 4..7 / 20..23) + sub_46876E：
            // 角色朝向与行走状态始终跟随当前按住的行走方向 dir，拐角滑移或顶墙受阻时均保持该方向与行走动画
            slot.lastMoveDir = dir
            val preX = slot.posX
            val preY = slot.posY
            kinematicCursor.set(preX, preY, slot.moveRemainderSubPx)
            SimKinematics.step(
                cursor = kinematicCursor,
                dir = dir,
                effectiveSpeedLevel = slot.stats.effectiveSpeedLevel,
                dtMs = dtMs,
                width = width,
                height = height,
                canPassBox = canPassBox,
                isWalkable = { r, c -> board.isWalkable(r, c) },
                isDestructible = { r, c -> board.isBoxOrBreaking(r, c) },
                hasActiveBomb = { r, c -> hasActiveBombAt(r, c) },
                canAlignMovableBox = { boxRow, boxCol, pushDir ->
                    canPushMovableBox(slot.slotId, boxRow, boxCol, pushDir) ||
                        (board.isMovableBoxSliding(boxRow, boxCol, nowMs) && canPushMovableBoxTarget(boxRow, boxCol, pushDir))
                },
                tileMoveMask = { r, c -> board.moveMaskAt(r, c) },
            )
            slot.posX = kinematicCursor.posX
            slot.posY = kinematicCursor.posY
            slot.moveRemainderSubPx = kinematicCursor.moveRemainderSubPx

            val kicked = if (slot.stats.canKick && !slot.isRiding && kinematicCursor.attemptedStepPx > 0) {
                tryKickBombsOnMoveSweep(slot, preX, preY, dir, kinematicCursor.attemptedStepPx, sink)
            } else {
                false
            }

            if (kinematicCursor.moved || kicked) {
                resetPushState(slot)
            } else {
                tryPushMovableBox(slot, dir, dtMs, sink)
            }
        } else {
            slot.moveRemainderSubPx = 0L
            resetPushState(slot)
        }

        val riding = slot.isRiding
        val action = if (dir != BotMoveDirection.NONE) {
            dir.moveActionFor(riding)
        } else {
            slot.lastMoveDir.idleActionFor(riding)
        }
        slot.action = action
        slot.gridRow = SimConfig.pixelToGridRow(slot.posY, height)
        slot.gridCol = SimConfig.pixelToGridCol(slot.posX, width)
        sink?.onActorMoved(slot.slotId, slot.posX, slot.posY, action)
    }

    /**
     * 受困水泡内极慢移动（对齐 CA.exe `0x469728` case 52..55：`++*(a1+10672) == 2` 时调用 `sub_46876E(dir, 1)`，
     * 即每 2 tick = 60ms 移动 1px ≈ 16.67 px/s；不推箱、不吃道具、不放泡）。
     */
    private fun applyTrappedMovement(
        slot: SimSlotState,
        dir: BotMoveDirection,
        dtMs: Long,
        sink: BattleEventSink?,
    ) {
        var moved = false
        if (dir != BotMoveDirection.NONE) {
            slot.lastMoveDir = dir
            kinematicCursor.set(slot.posX, slot.posY, slot.moveRemainderSubPx)
            SimKinematics.step(
                cursor = kinematicCursor,
                dir = dir,
                effectiveSpeedLevel = 1,
                dtMs = dtMs,
                width = width,
                height = height,
                canPassBox = false,
                isWalkable = { r, c -> board.isWalkable(r, c) },
                isDestructible = { r, c -> board.isBoxOrBreaking(r, c) },
                hasActiveBomb = { r, c -> hasActiveBombAt(r, c) },
                tickDivisorMs = SimConfig.TRAPPED_MOVE_TICK_MS,
                tileMoveMask = { r, c -> board.moveMaskAt(r, c) },
            )
            slot.posX = kinematicCursor.posX
            slot.posY = kinematicCursor.posY
            slot.moveRemainderSubPx = if (kinematicCursor.attemptedStepPx > 0 && !kinematicCursor.moved) {
                0L
            } else {
                kinematicCursor.moveRemainderSubPx
            }
            moved = kinematicCursor.moved
        } else {
            slot.moveRemainderSubPx = 0L
        }

        val action = dir.trappedAction()
        slot.action = action
        slot.gridRow = SimConfig.pixelToGridRow(slot.posY, height)
        slot.gridCol = SimConfig.pixelToGridCol(slot.posX, width)
        if (moved) {
            sink?.onActorMoved(slot.slotId, slot.posX, slot.posY, action)
        }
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
        // 沿推箱轴贴齐箱子正面即可蓄力推箱，正交轴不做额外强制对齐（对齐 CA.exe sub_46876E + sub_54CABA）
        val alignedOnPushAxis = if (dir.dx != 0) {
            slot.posX == curCol * cell
        } else {
            slot.posY == curRow * cell + (cell - 1)
        }
        if (!alignedOnPushAxis) {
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

    /** 对齐 CA.exe `sub_55E32C`：检查是否有任意非滞空存活角色的 40×40 包围盒与目标格重叠（且未与源格重叠）。 */
    private fun hasActorOccupyingBoxTarget(toRow: Int, toCol: Int, fromRow: Int, fromCol: Int): Boolean {
        val cell = SimConfig.CELL_PX
        for (other in slots) {
            if (!other.hasSeat || !other.isAlive) continue
            if (other.hasPendingSpringLanding()) continue
            val ox: Int
            val oy: Int
            if (!other.isSimulated && other.posX == 0 && other.posY == 0 && (other.gridRow != 0 || other.gridCol != 0)) {
                ox = other.gridCol * cell
                oy = other.gridRow * cell + (cell - 1)
            } else {
                ox = other.posX
                oy = other.posY
            }
            if (SimBombTrajectory.isActorBoxBlockingStep(ox, oy, fromRow, fromCol, toRow, toCol)) {
                return true
            }
        }
        return false
    }

    private fun handleGroundInteractions(slot: SimSlotState, sink: BattleEventSink?) {
        val r = slot.gridRow
        val c = slot.gridCol
        if (!slot.stats.cannotEatItem) {
            val itemSeq = board.itemSeqAt(r, c)
            if (itemSeq >= 0) {
                val itemType = board.itemTypeAt(r, c)
                // 原版行为：骑乘非飞艇载具踩到地面载具道具时，同样触发拾取（消费掉道具并广播 op 143），
                // 但 eatGroundItem 内在 wasRiding == true 时不换乘也不触发上马硬直，相当于浪费该载具道具。
                val blockedByDismountInvuln = itemType >= 0 &&
                    BattleAttrCatalog.isVehicleItem(itemType) &&
                    nowMs < slot.dismountInvulnUntilMs
                if (!blockedByDismountInvuln) {
                    eatGroundItem(slot.slotId, r, c, itemSeq, itemType, sink)
                }
            }
        }
        if (!slot.stats.canPassBox && board.obstacleTypeAt(r, c) >= 0) {
            consumeObstacle(slot.slotId, r, c, sink)
        }
    }

    /**
     * 判断角色当前是否具备触碰受困水泡（救援队友 / 补刀敌人）的资格。
     *
     * 对齐 CA.exe `CGameStage_CheckBomberBubbleAndTouch` (`0x54E4EC`) -> `CGOBomber_CanUseActiveItem` (`0x46013B`)：
     * 处于上下马动画硬直（`m_nShipRideCount != 0`）、脱困 `26 Release` 硬直（`action == 26`）
     * 或弹簧鞋滞空期（`action in 31..34`）的角色均不可触发水泡碰触判定。
     */
    private fun canTouchTrappedBubble(slot: SimSlotState): Boolean =
        slot.hasSeat &&
            slot.isAlive &&
            !slot.isTrapped &&
            !slot.isRideAnimLocked(nowMs) &&
            !slot.isReleaseAnimLocked(nowMs) &&
            !slot.hasPendingSpringLanding()

    private fun handleTouchTrappedTargets(
        actor: SimSlotState,
        sink: BattleEventSink?,
        prevX: Int = actor.posX,
        prevY: Int = actor.posY,
    ) {
        if (!canTouchTrappedBubble(actor)) return
        for (target in slots) {
            if (target.slotId == actor.slotId || !target.hasSeat || !target.isAlive || !target.isTrapped) continue
            if (target.posX == 0 && target.posY == 0) continue
            if (target.isBubbleTouchLocked(nowMs, config.bubbleTouchLockMs)) continue
            if (SimConfig.isBubbleTouchSweptOverlap(prevX, prevY, actor.posX, actor.posY, target.posX, target.posY)) {
                if (target.teamId == actor.teamId) {
                    rescueActor(target.slotId, saverSlotId = actor.slotId, x = target.posX, y = target.posY, sink = sink)
                } else if (target.isSimulated) {
                    // 非仿真角色（真人玩家）的死亡由客户端本地 0x54E4EC 权威判定并经 op 112 action=0x40 上报；
                    // 客户端收到针对本机槽位的 op 146 state=4 不会摘除角色，若服务端提前判死会导致提前结算而客户端继续跑气泡倒计时。
                    killActor(target.slotId, killerSlotId = actor.slotId, sink = sink)
                }
            }
        }
    }

    private fun handleTrappedActor(actor: SimSlotState, sink: BattleEventSink?) {
        if (!actor.isBubbleTouchLocked(nowMs, config.bubbleTouchLockMs)) {
            for (other in slots) {
                if (other.slotId == actor.slotId || !canTouchTrappedBubble(other)) continue
                if (other.posX == 0 && other.posY == 0) continue
                if (SimConfig.isBubbleTouchOverlap(other.posX, other.posY, actor.posX, actor.posY)) {
                    if (other.teamId == actor.teamId) {
                        rescueActor(actor.slotId, saverSlotId = other.slotId, x = actor.posX, y = actor.posY, sink = sink)
                    } else {
                        killActor(actor.slotId, killerSlotId = other.slotId, sink = sink)
                    }
                    return
                }
            }
        }
        if (actor.trappedUntilMs in 1..nowMs) {
            // 受困计时耗尽自然死亡不归属放泡者或任何人，killerSlotId 恒为 -1 (0xFF)。
            killActor(actor.slotId, killerSlotId = -1, sink = sink)
        }
    }

    // ========================================================================
    // 权威状态操作接口（供内部逻辑与在线协议适配器共用）
    // ========================================================================

    fun onBoxDestroyed(row: Int, col: Int, nowMs: Long = -1L) {
        board.onBoxDestroyed(row, col, nowMs = nowMs)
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
        board.beginExplosionWave()
        board.expandExplosionWave(centerRow, centerCol, power, ownerSlotId)
        if (applyChain && config.enableChainDetonation && activeBombCount > 0) {
            val chainTail = enqueueChainedBombsFromOpenCells(0, board.waveOpenCount, initialTail = 0, sink = sink)
            if (chainTail > 0) {
                drainChainDetonationQueue(chainTail, sink)
            }
        }
        val count = board.commitExplosionWave(nowMs, sink)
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
        s.rescueInvulnUntilMs = 0L
        s.releaseAnimLockUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearTimedBuffs()
        s.clearSpringJump()
        s.stats = ActorBattleStats.fromBase(BattleAttrCatalog.bomberStats(bomberId))
    }

    fun isRiding(slotId: Int): Boolean = slots.getOrNull(slotId)?.isRiding ?: false

    fun isRideAnimLocked(slotId: Int): Boolean = slots.getOrNull(slotId)?.isRideAnimLocked(nowMs) ?: false

    fun isReleaseAnimLocked(slotId: Int): Boolean = slots.getOrNull(slotId)?.isReleaseAnimLocked(nowMs) ?: false

    fun isSpringJumping(slotId: Int): Boolean = slots.getOrNull(slotId)?.isSpringJumping(nowMs) ?: false

    fun isShieldActive(slotId: Int): Boolean = slots.getOrNull(slotId)?.isShieldActive(nowMs) ?: false

    fun isSupermanActive(slotId: Int): Boolean = slots.getOrNull(slotId)?.isSuperman ?: false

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

    /** 同步外部槽位（真人客户端）自救针脱困后的 33 帧（990ms）无敌窗，供 Bot 观测对齐。 */
    fun activateExternalRescueInvuln(slotId: Int) {
        val s = slots.getOrNull(slotId) ?: return
        if (!s.hasSeat || !s.isAlive) return
        s.rescueInvulnUntilMs = if (config.rescueInvulnMs > 0L) nowMs + config.rescueInvulnMs else 0L
    }

    // ========================================================================
    // 主动道具执行：针 (Needle)、盾牌 (Shield)、弹簧鞋 (Spring)、飞镖 (Dart)
    // ========================================================================

    /** 受困角色使用自救针脱困（消耗 1 次口袋计数，清受困态、赋予 33 帧 990ms 脱困无敌与 16 帧 480ms `26 Release` 硬直并回调 [BattleEventSink.onActorUsedNeedle]）。 */
    fun tryUseNeedle(slotId: Int, sink: BattleEventSink? = null): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || !s.isTrapped) return false
        if (s.stats.activeItemKind != ActiveItemKind.NEEDLE) return false
        if (!s.stats.consumeActiveItem(1)) return false
        s.isTrapped = false
        s.trappedAtMs = 0L
        s.trappedUntilMs = 0L
        s.moveRemainderSubPx = 0L
        s.rescueInvulnUntilMs = if (config.rescueInvulnMs > 0L) nowMs + config.rescueInvulnMs else 0L
        s.releaseAnimLockUntilMs = if (config.releaseAnimLockMs > 0L) nowMs + config.releaseAnimLockMs else 0L
        s.lastMoveDir = BotMoveDirection.DOWN
        s.action = if (config.releaseAnimLockMs > 0L) BotMoveDirection.RELEASE_ACTION else BotMoveDirection.DOWN.idleAction
        resetPushState(s)
        sink?.onActorUsedNeedle(slotId, s.posX, s.posY)
        return true
    }

    /** 激活护盾（消耗 1 次口袋计数，开启 2000ms 无敌与 1000ms 受击闪烁窗，对齐 CA.exe `sub_45E923`）。 */
    fun tryUseShield(slotId: Int, sink: BattleEventSink? = null): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || s.isTrapped) return false
        if (s.isRideAnimLocked(nowMs) || s.isReleaseAnimLocked(nowMs) || s.isSpringJumping(nowMs) || s.isShieldActive(nowMs)) return false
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
        if (s.isRiding || s.isRideAnimLocked(nowMs) || s.isReleaseAnimLocked(nowMs) || s.isSpringJumping(nowMs)) return 0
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
        if (s.isRideAnimLocked(nowMs) || s.isReleaseAnimLocked(nowMs) || s.isSpringJumping(nowMs)) return false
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
        var prevR = r
        var prevC = c
        while (true) {
            r += dir.dy
            c += dir.dx
            if (!board.inBounds(r, c)) break
            if (!board.canProjectileStep(prevR, prevC, r, c, dir.dirIndex)) break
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
            // 对齐 CA.exe sub_560803：墙与箱子挡住飞镖；铁丝网 (BARBED_WIRE) 与草丛按 Data[2] 方向掩码穿透
            val kind = board.tileKindAt(r, c)
            if (kind.blocksFlame) break
            rangePx += SimConfig.CELL_PX
            prevR = r
            prevC = c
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
            if (BattleAttrCatalog.itemSpec(itemType)?.category == BattleItemCategory.SUPERMAN) {
                s.activateSuperman(nowMs, config.supermanDurationMs)
            }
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
        if (s.isRideAnimLocked(nowMs) || s.isReleaseAnimLocked(nowMs)) return -1
        if (activeBombsBySlot[slotId] >= s.stats.effectiveBombCapacity) return -1
        if (s.stats.activeShipSpec?.isTank == true) {
            val launchDir = when {
                s.intentMove != BotMoveDirection.NONE -> s.intentMove
                s.lastMoveDir != BotMoveDirection.NONE -> s.lastMoveDir
                else -> BotMoveDirection.DOWN
            }
            return tryLaunchTankBomb(slotId, launchDir, sink)
        }
        return placeBotBomb(slotId, s.gridRow, s.gridCol, s.stats.effectiveBombPower, sink)
    }

    /**
     * 坦克骑乘状态下沿指定方向发射水泡（对齐 CA.exe 坦克炮泡 `bombFlags & 0x20` 与 `sub_53A6E4` 队列延时）：
     * - 若发射格本身为固定钉子格或前方紧邻阻挡（飞行距离 0 格），立即退回炮口格原地落泡（钉子格当帧瞬爆，无 90ms 驻留）；
     * - 否则先在炮口格 `(originRow, originCol)` 生成静止水泡驻留 [SimConfig.bombKickDelayMs]，
     *   到期时在 [launchPendingTankBomb] 按实时盘面重算落点、结算钉子截断与引信，并触发 [BattleEventSink.onBombLaunched]。
     */
    fun tryLaunchTankBomb(
        slotId: Int,
        dir: BotMoveDirection = BotMoveDirection.NONE,
        sink: BattleEventSink? = null,
    ): Int {
        if (phase == SimPhase.FINISHED) return -1
        val s = slots.getOrNull(slotId) ?: return -1
        if (!s.hasSeat || !s.isSimulated || !s.isAlive || s.isTrapped) return -1
        if (s.isRideAnimLocked(nowMs) || s.isReleaseAnimLocked(nowMs) || s.hasPendingSpringLanding()) return -1
        if (s.stats.activeShipSpec?.isTank != true) return -1
        if (activeBombsBySlot[slotId] >= s.stats.effectiveBombCapacity) return -1

        val effDir = when {
            dir != BotMoveDirection.NONE -> dir
            s.intentMove != BotMoveDirection.NONE -> s.intentMove
            s.lastMoveDir != BotMoveDirection.NONE -> s.lastMoveDir
            else -> BotMoveDirection.DOWN
        }
        val originRow = s.gridRow
        val originCol = s.gridCol
        val originOnPinTile = board.isPinTileAt(originRow, originCol)
        val farPacked = if (originOnPinTile) {
            (originRow shl 16) or (originCol and 0xFFFF)
        } else {
            traceBombSlideEnd(originRow, originCol, effDir)
        }
        val farRow = farPacked ushr 16
        val farCol = farPacked and 0xFFFF
        if (originOnPinTile || (farRow == originRow && farCol == originCol)) {
            val bombId = placeBotBomb(slotId, originRow, originCol, s.stats.effectiveBombPower, sink)
            if (bombId >= 0 && !originOnPinTile && board.isPinPillarAhead(originRow, originCol, effDir.dirIndex)) {
                findBombById(bombId)?.let { b ->
                    b.expireAtMs = nowMs
                    b.detonatesOnPinPillar = true
                    invalidateDangerCache()
                }
            }
            return bombId
        }

        if (hasActiveBombAt(originRow, originCol)) return -1
        if (activeBombCount >= bombPool.size && !ensureBombCapacity()) return -1
        val bombId = allocateBombId()
        if (bombId < 0) return -1
        val effPower = s.stats.effectiveBombPower.coerceIn(1, 15)
        val delayMs = config.bombKickDelayMs
        val b = addBombInternal(
            bombId = bombId,
            ownerSlotId = slotId,
            row = originRow,
            col = originCol,
            power = effPower,
            expireAtMs = nowMs + config.bombFuseMs + delayMs,
            landingFuseMs = config.defaultLandingFuseMs,
            isMoving = false,
            isRemote = false,
            isSpecial = true,
        )
        b.pendingLaunchAtMs = nowMs + delayMs
        b.pendingLaunchDir = effDir
        s.lastMoveDir = effDir
        return b.id
    }

    private fun launchPendingTankBomb(b: SimBomb, sink: BattleEventSink?) {
        val originRow = b.gridRow
        val originCol = b.gridCol
        val launchDir = b.pendingLaunchDir
        val slotId = b.ownerSlotId
        val power = b.power
        val bombId = b.id
        b.clearPendingLaunch()

        // 射出时刻按实时盘面沿发射方向重算最远无阻挡落点（对齐原版服务端收到 op 106 时按实时盘面判定）
        val farPacked = traceBombSlideEnd(originRow, originCol, launchDir)
        val landingRow = farPacked ushr 16
        val landingCol = farPacked and 0xFFFF
        if (landingRow == originRow && landingCol == originCol) {
            // 驻留期间前方格被阻挡：退回炮口格；若前方紧邻钉柱带钉面则立即贴柱引爆（对齐 CA.exe 0x46E0xx）
            val hitPillar = board.isPinPillarAhead(originRow, originCol, launchDir.dirIndex)
            b.isSpecial = false
            b.isMoving = false
            b.detonatesOnPinPillar = hitPillar
            b.expireAtMs = if (hitPillar) nowMs else nowMs + config.bombFuseMs
            invalidateDangerCache()
            sink?.onBombPlaced(slotId, bombId, originRow, originCol, power)
            return
        }

        val flightMs = estimateClientBombSlideMs(originRow, originCol, landingRow, landingCol)
            .coerceAtLeast(SimConfig.CLIENT_TICK_MS)
        val activationDelayMs = maxOf(flightMs, config.launchedBombActivationDelayMs.coerceAtLeast(0L))
        val totalFuseMs = activationDelayMs + config.defaultLandingFuseMs.coerceAtLeast(0L)
        applyLaunchedBombTrajectory(
            b = b,
            originRow = originRow,
            originCol = originCol,
            landingRow = landingRow,
            landingCol = landingCol,
            totalFuseMs = totalFuseMs,
            flightDurationMs = flightMs,
            activationDelayMs = activationDelayMs,
            launchDirIndex = launchDir.dirIndex,
        )
        sink?.onBombLaunched(
            slotId = slotId,
            bombId = bombId,
            originRow = originRow,
            originCol = originCol,
            landingRow = landingRow,
            landingCol = landingCol,
            launchDirIndex = launchDir.dirIndex,
            power = power,
        )
    }

    /**
     * 踢出角色前方相邻格的静止水泡（需具备踢泡能力 [ActorBattleStats.canKick] 且未骑乘）。
     *
     * @return 被踢出的 `bombId`，无法踢出时返回 `-1`。
     */
    fun tryKickBomb(
        slotId: Int,
        dir: BotMoveDirection,
        sink: BattleEventSink? = null,
    ): Int {
        val s = slots.getOrNull(slotId) ?: return -1
        if (dir == BotMoveDirection.NONE) return -1
        val curRow = SimConfig.pixelToGridRow(s.posY, height)
        val curCol = SimConfig.pixelToGridCol(s.posX, width)
        return tryKickBombAtCell(s, curRow + dir.dy, curCol + dir.dx, dir, sink)
    }

    /**
     * 对齐 CA.exe `CGOBomber_StepLinearCollision` (`0x004636D2`) -> `CGameStage_HandleTilePushOrKick` (`0x0054EC0D`)：
     * - 第一段碰撞（40×40 完整包围盒）：移动方向前缘跨入新行/新列时，对前缘覆盖的 1~2 个格子均尝试踢泡
     *   （支持边角踢泡，且与 `TryCornerSlide` 拐角滑行同帧共存）；
     * - 第二段碰撞（15px 内缩 10×10 中心盒）：角色刚离开水泡中心盒、40×40 盒仍轻微重叠水泡格时折返撞泡，
     *   同样触发踢泡（对应原版 `a6 = 1`）。
     */
    private fun tryKickBombsOnMoveSweep(
        slot: SimSlotState,
        preX: Int,
        preY: Int,
        dir: BotMoveDirection,
        attemptedStepPx: Int,
        sink: BattleEventSink?,
    ): Boolean {
        if (phase == SimPhase.FINISHED || dir == BotMoveDirection.NONE || attemptedStepPx <= 0) return false
        if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive || slot.isTrapped) return false
        if (slot.isRiding || !slot.stats.canKick) return false
        if (slot.isRideAnimLocked(nowMs) || slot.isReleaseAnimLocked(nowMs) || slot.hasPendingSpringLanding()) return false

        return SimKinematics.forEachSweepKickCandidate(
            preX = preX,
            preY = preY,
            postX = slot.posX,
            postY = slot.posY,
            dir = dir,
            attemptedStepPx = attemptedStepPx,
            width = width,
            height = height,
        ) { bombRow, bombCol ->
            requestKickBombAtCell(slot, bombRow, bombCol, dir, sink)
        }
    }

    /**
     * 登记一次移动触碰触发的踢泡请求：
     * - 锁存待踢水泡并在 [SimConfig.bombKickDelayMs] 到期前保留水泡占位，
     *   使角色在踢泡动作刚开始时感受到短暂物理阻力（对齐 CA.exe `sub_539494`/`sub_53A6E4` 队列延时）；
     * - 边角触碰锁存后即使角色继续完成拐角滑行，到期时仍会将该水泡踢出。
     */
    private fun requestKickBombAtCell(
        slot: SimSlotState,
        bombRow: Int,
        bombCol: Int,
        dir: BotMoveDirection,
        sink: BattleEventSink?,
    ): Boolean {
        if (phase == SimPhase.FINISHED || dir == BotMoveDirection.NONE) return false
        if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive || slot.isTrapped) return false
        if (slot.isRiding || !slot.stats.canKick) return false
        if (slot.isRideAnimLocked(nowMs) || slot.isReleaseAnimLocked(nowMs) || slot.hasPendingSpringLanding()) return false

        if (!board.inBounds(bombRow, bombCol)) return false
        val poolIdx = bombIndexAtCell[board.cellIndex(bombRow, bombCol)]
        if (poolIdx < 0) return false
        val b = bombPool[poolIdx]
        if (!b.active || b.state == 0 || b.isMoving || b.pendingLaunchAtMs > 0L || b.isUnactivated(nowMs)) return false

        val farPacked = traceBombSlideEnd(bombRow, bombCol, dir)
        val farRow = farPacked ushr 16
        val farCol = farPacked and 0xFFFF
        if (farRow == bombRow && farCol == bombCol && !board.isPinPillarAhead(bombRow, bombCol, dir.dirIndex)) return false

        // 已经针对同一颗水泡锁存了待踢计时：保持原有倒计时不重置
        if (slot.pendingKickBombId == b.id &&
            slot.pendingKickRow == bombRow &&
            slot.pendingKickCol == bombCol &&
            slot.pendingKickDir == dir
        ) {
            return true
        }
        slot.pendingKickBombId = b.id
        slot.pendingKickRow = bombRow
        slot.pendingKickCol = bombCol
        slot.pendingKickDir = dir
        slot.pendingKickExecuteAtMs = nowMs + config.bombKickDelayMs
        return true
    }

    private fun flushPendingBombKickIfDue(slot: SimSlotState, sink: BattleEventSink?) {
        val targetBombId = slot.pendingKickBombId
        if (targetBombId < 0 || nowMs < slot.pendingKickExecuteAtMs) return
        val row = slot.pendingKickRow
        val col = slot.pendingKickCol
        val dir = slot.pendingKickDir
        slot.clearPendingKick()

        if (!board.inBounds(row, col)) return
        val poolIdx = bombIndexAtCell[board.cellIndex(row, col)]
        if (poolIdx < 0) return
        val b = bombPool[poolIdx]
        if (!b.active || b.id != targetBombId || b.state == 0 || b.isMoving) return

        tryKickBombAtCell(slot, row, col, dir, sink)
    }

    private fun tryKickBombAtCell(
        slot: SimSlotState,
        bombRow: Int,
        bombCol: Int,
        dir: BotMoveDirection,
        sink: BattleEventSink?,
    ): Int {
        if (phase == SimPhase.FINISHED || dir == BotMoveDirection.NONE) return -1
        if (!slot.hasSeat || !slot.isSimulated || !slot.isAlive || slot.isTrapped) return -1
        if (slot.isRiding || !slot.stats.canKick) return -1
        if (slot.isRideAnimLocked(nowMs) || slot.isReleaseAnimLocked(nowMs) || slot.hasPendingSpringLanding()) return -1

        if (!board.inBounds(bombRow, bombCol)) return -1
        val poolIdx = bombIndexAtCell[board.cellIndex(bombRow, bombCol)]
        if (poolIdx < 0) return -1
        val b = bombPool[poolIdx]
        if (!b.active || b.state == 0 || b.isMoving || b.pendingLaunchAtMs > 0L || b.isUnactivated(nowMs)) return -1

        val farPacked = traceBombSlideEnd(bombRow, bombCol, dir)
        val farRow = farPacked ushr 16
        val farCol = farPacked and 0xFFFF
        if (farRow == bombRow && farCol == bombCol) {
            // 贴柱 0 格踢泡：若踢击方向紧邻钉柱带钉面，对齐 CA.exe sub_54CCBC (op 108 delayMs=300) 原地延时引爆（不发 op 141）
            if (!board.isPinPillarAhead(bombRow, bombCol, dir.dirIndex)) return -1
            b.detonatesOnPinPillar = true
            b.landingFuseMs = 0L
            b.expireAtMs = minOf(b.expireAtMs, nowMs + SimConfig.PIN_PILLAR_POINT_BLANK_KICK_MS)
            invalidateDangerCache()
            return b.id
        }

        val hitPacked = board.findFirstPinTileOnRay(bombRow, bombCol, farRow, farCol)
        val simToRow: Int
        val simToCol: Int
        val slideMs: Long
        val hitGroundPin: Boolean
        val hitPinPillar: Boolean
        if (hitPacked >= 0) {
            val pinRow = hitPacked ushr 16
            val pinCol = hitPacked and 0xFFFF
            simToRow = pinRow
            simToCol = pinCol
            slideMs = estimateClientLaunchedBombPinHitMs(
                originRow = bombRow,
                originCol = bombCol,
                landingRow = farRow,
                landingCol = farCol,
                pinRow = pinRow,
                pinCol = pinCol,
            ).coerceAtLeast(SimConfig.CLIENT_TICK_MS)
            hitGroundPin = true
            hitPinPillar = false
        } else {
            simToRow = farRow
            simToCol = farCol
            slideMs = estimateClientBombSlideMs(bombRow, bombCol, farRow, farCol)
                .coerceAtLeast(SimConfig.CLIENT_TICK_MS)
            hitGroundPin = false
            hitPinPillar = board.isPinPillarAhead(farRow, farCol, dir.dirIndex)
        }

        val moveDurationMs = if (hitGroundPin || hitPinPillar) {
            slideMs
        } else {
            maxOf(config.bombKickMoveDurationMs, slideMs)
        }
        val bombId = b.id
        if (!moveBomb(
                bombId = bombId,
                toRow = simToRow,
                toCol = simToCol,
                moveDurationMs = moveDurationMs,
                nowMs = nowMs,
                landingFuseMsOverride = if (hitGroundPin || hitPinPillar) 0L else -1L,
                detonatesOnPinPillar = hitPinPillar,
            )
        ) {
            return -1
        }
        sink?.onBombKicked(
            slotId = slot.slotId,
            bombId = bombId,
            fromRow = bombRow,
            fromCol = bombCol,
            toRow = farRow,
            toCol = farCol,
            dirIndex = dir.dirIndex,
            moveDurationMs = moveDurationMs,
        )
        return bombId
    }

    /**
     * 沿正交方向 `dir` 从 `(fromRow, fromCol)` 追踪水泡滑行/发射的最远无阻挡落点（不含固定钉子格截断）。
     * 对齐 CA.exe `sub_5635FB` -> `sub_5619AD` + `sub_55E32C`：
     * - 遇越界、不可通行实体地形（墙/箱/破箱中残骸）、方向投射物掩码阻挡、已有水泡、地面障碍物，
     *   或任意非滞空存活角色的 `40×40` 包围盒与目标格重叠且未与上一格重叠时，停在前一个合法落点；
     * - 铁丝网（[TileKind.BARBED_WIRE]）在投射物方向掩码允许穿透（如 `Tile16_Passble/Line01..04`）时允许水泡穿过，
     *   但水泡不能停在铁丝网格本身：若铁丝网对面一格被障碍物/角色/水泡/越界阻挡，则停在铁丝网前一格；
     *   实心变体（如 `IceHouse00`，`passProjectileMask = NONE`）在 [SimBoard.canProjectileStep] 处直接截断。
     * 返回打包坐标 `(row shl 16) or col`。
     */
    private fun traceBombSlideEnd(
        fromRow: Int,
        fromCol: Int,
        dir: BotMoveDirection,
    ): Int = SimBombTrajectory.traceSlideEnd(
        fromRow = fromRow,
        fromCol = fromCol,
        dir = dir,
        width = width,
        height = height,
        canProjectileStep = { r0, c0, r1, c1, dirIdx -> board.canProjectileStep(r0, c0, r1, c1, dirIdx) },
        isWalkable = { r, c -> board.tileKindAt(r, c).walkable },
        isBarbedWire = { r, c -> board.tileKindAt(r, c) == TileKind.BARBED_WIRE },
        hasActiveBomb = { r, c -> hasActiveBombAt(r, c) },
        hasObstacle = { r, c -> board.obstacleTypeAt(r, c) >= 0 },
        hasBlockingActor = { r0, c0, r1, c1 -> hasActorOccupyingBoxTarget(toRow = r1, toCol = c1, fromRow = r0, fromCol = c0) },
    )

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
        if (s.isRideAnimLocked(nowMs) || s.isReleaseAnimLocked(nowMs)) return -1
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
     *   - 未命中钉子格：落点为 `(landingRow, landingCol)`，登记为 `isMoving = true`，
     *     按 `flightDurationMs`（默认同 `activationDelayMs`）结束滑行并续命 `(totalFuseMs - flightMs).coerceAtLeast(0L)`，
     *     并在 `maxOf(flightMs, activationDelayMs)` 到点时由 [advanceBombs] 统一触发 `onBombStateChanged(id, owner, 1)` 落地激活。
     */
    fun registerLaunchedBomb(
        bombId: Int,
        ownerSlotId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        power: Int = 1,
        activationDelayMs: Long = config.launchedBombActivationDelayMs,
        totalFuseMs: Long = activationDelayMs.coerceAtLeast(0L) + config.defaultLandingFuseMs.coerceAtLeast(0L),
        pinFallbackMarginMs: Long = 0L,
        launchDirIndex: Int = -1,
    ): SimBomb? {
        val b = registerBomb(
            bombId = bombId,
            ownerSlotId = ownerSlotId,
            row = landingRow,
            col = landingCol,
            power = power.coerceAtLeast(1),
            fuseMs = totalFuseMs.coerceAtLeast(0L),
            isMoving = false,
            isRemote = false,
            isSpecial = true,
        ) ?: return null
        return applyLaunchedBombTrajectory(
            b = b,
            originRow = originRow,
            originCol = originCol,
            landingRow = landingRow,
            landingCol = landingCol,
            totalFuseMs = totalFuseMs,
            activationDelayMs = activationDelayMs,
            pinFallbackMarginMs = pinFallbackMarginMs,
            launchDirIndex = launchDirIndex,
        )
    }

    /**
     * 将一颗已入池的水泡按 `(originRow, originCol) -> (landingRow, landingCol)` 结算发射落点、飞行时长与落点引信：
     * - 途经固定钉子格时截断至首个钉子格并置 `landingFuseMs = 0L`（撞钉即爆）；
     * - 未途经地面钉子但落点前方紧邻钉柱（PinPillar）带钉面时，在落点（柱前一格）落地即爆；
     * - 否则移至目标落点、按 `(totalFuseMs - flightMs).coerceAtLeast(0L)` 续命落地引信，
     *   并将 `activateAtMs` 置为 `nowMs + maxOf(flightMs, activationDelayMs)`，到点由 [advanceBombs] 统一激活。
     */
    private fun applyLaunchedBombTrajectory(
        b: SimBomb,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        totalFuseMs: Long,
        activationDelayMs: Long,
        flightDurationMs: Long = activationDelayMs,
        pinFallbackMarginMs: Long = 0L,
        launchDirIndex: Int = -1,
    ): SimBomb {
        val effTotalFuseMs = totalFuseMs.coerceAtLeast(0L)
        val effActivationDelayMs = activationDelayMs.coerceAtLeast(0L)
        val hitPacked = board.findFirstPinTileOnRay(originRow, originCol, landingRow, landingCol)
        if (hitPacked >= 0) {
            val pinRow = hitPacked ushr 16
            val pinCol = hitPacked and 0xFFFF
            val travelMs = (estimateClientLaunchedBombPinHitMs(
                originRow = originRow,
                originCol = originCol,
                landingRow = landingRow,
                landingCol = landingCol,
                pinRow = pinRow,
                pinCol = pinCol,
            ) + pinFallbackMarginMs.coerceAtLeast(0L)).coerceAtLeast(SimConfig.CLIENT_TICK_MS)
            moveBomb(
                bombId = b.id,
                toRow = pinRow,
                toCol = pinCol,
                moveDurationMs = travelMs,
                nowMs = nowMs,
                landingFuseMsOverride = 0L,
                detonatesOnPinPillar = false,
            )
            b.isSpecial = true
            b.activateAtMs = nowMs + travelMs
            return b
        }
        val effDir = inferOrthogonalDirIndex(originRow, originCol, landingRow, landingCol, launchDirIndex)
        if (effDir in 0..3 && board.isPinPillarAhead(landingRow, landingCol, effDir)) {
            val travelMs = (estimateClientBombSlideMs(originRow, originCol, landingRow, landingCol) +
                pinFallbackMarginMs.coerceAtLeast(0L)).coerceAtLeast(SimConfig.CLIENT_TICK_MS)
            moveBomb(
                bombId = b.id,
                toRow = landingRow,
                toCol = landingCol,
                moveDurationMs = travelMs,
                nowMs = nowMs,
                landingFuseMsOverride = 0L,
                detonatesOnPinPillar = true,
            )
            b.isSpecial = true
            b.activateAtMs = nowMs + travelMs
            return b
        }
        val flightMs = flightDurationMs.coerceAtLeast(0L)
        val remainingLandingFuseMs = (effTotalFuseMs - flightMs).coerceAtLeast(0L)
        moveBomb(
            bombId = b.id,
            toRow = landingRow,
            toCol = landingCol,
            moveDurationMs = flightMs,
            nowMs = nowMs,
            landingFuseMsOverride = remainingLandingFuseMs,
            detonatesOnPinPillar = false,
        )
        b.isSpecial = true
        val effActivateDelay = maxOf(flightMs, effActivationDelayMs)
        b.activateAtMs = if (effActivateDelay > 0L) nowMs + effActivateDelay else 0L
        return b
    }

    private fun inferOrthogonalDirIndex(
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        fallbackDirIndex: Int,
    ): Int {
        val dr = toRow - fromRow
        val dc = toCol - fromCol
        return when {
            dr == 0 && dc < 0 -> 0 // LEFT
            dr < 0 && dc == 0 -> 1 // UP
            dr == 0 && dc > 0 -> 2 // RIGHT
            dr > 0 && dc == 0 -> 3 // DOWN
            fallbackDirIndex in 0..3 -> fallbackDirIndex
            else -> -1
        }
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
        val expireAt = when {
            expireAtOverrideMs >= 0L -> expireAtOverrideMs
            isRemote -> Long.MAX_VALUE
            else -> nowMs + fuseMs.coerceAtLeast(0L)
        }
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
        b.detonatesOnPinPillar = false
        b.state = -1
        b.clearPendingLaunch()
        b.activateAtMs = 0L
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
        landingFuseMsOverride: Long = -1L,
        detonatesOnPinPillar: Boolean = false,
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
                b.detonatesOnPinPillar = detonatesOnPinPillar
                if (landingFuseMsOverride >= 0L) {
                    b.landingFuseMs = landingFuseMsOverride
                }
                b.state = -1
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
            if (BattleAttrCatalog.itemSpec(effectiveType)?.category == BattleItemCategory.SUPERMAN) {
                s.activateSuperman(nowMs, config.supermanDurationMs)
            }
            val lucciValue = BattleAttrCatalog.lucciValue(effectiveType)
            if (lucciValue > 0) {
                s.pickedLucci += lucciValue
            }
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
        s.trappedAtMs = nowMs
        s.trappedUntilMs = nowMs + config.trappedTimeoutMs
        s.stats.vehicleItemType = -1
        s.dismountInvulnUntilMs = 0L
        s.rescueInvulnUntilMs = 0L
        s.releaseAnimLockUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.moveRemainderSubPx = 0L
        s.intentMove = BotMoveDirection.NONE
        s.action = BotMoveDirection.LOCKED_IN_STOP
        s.clearShield()
        s.clearTimedBuffs()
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
        grantInvuln: Boolean = false,
        sink: BattleEventSink? = null,
    ): Boolean {
        if (phase == SimPhase.FINISHED) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || !s.isAlive || !s.isTrapped) return false
        s.isTrapped = false
        s.trappedAtMs = 0L
        s.trappedUntilMs = 0L
        s.moveRemainderSubPx = 0L
        s.rescueInvulnUntilMs = if (grantInvuln && config.rescueInvulnMs > 0L) nowMs + config.rescueInvulnMs else 0L
        s.releaseAnimLockUntilMs = if (config.releaseAnimLockMs > 0L) nowMs + config.releaseAnimLockMs else 0L
        s.lastMoveDir = BotMoveDirection.DOWN
        s.action = if (config.releaseAnimLockMs > 0L) BotMoveDirection.RELEASE_ACTION else BotMoveDirection.DOWN.idleAction
        resetPushState(s)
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
        s.trappedAtMs = 0L
        s.trappedUntilMs = 0L
        s.stats.vehicleItemType = -1
        s.stats.clearActiveItem()
        s.dismountInvulnUntilMs = 0L
        s.rescueInvulnUntilMs = 0L
        s.releaseAnimLockUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearTimedBuffs()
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

    fun reviveActor(
        slotId: Int,
        spawnPosX: Int? = null,
        spawnPosY: Int? = null,
        invulnMs: Long = 0L,
        resetStats: Boolean = false,
    ): Boolean {
        if (phase != SimPhase.RUNNING) return false
        val s = slots.getOrNull(slotId) ?: return false
        if (!s.hasSeat || s.isAlive) return false
        s.isAlive = true
        s.isTrapped = false
        s.trappedAtMs = 0L
        s.trappedUntilMs = 0L
        if (resetStats) {
            s.stats = ActorBattleStats.fromBase(BattleAttrCatalog.bomberStats(s.bomberId))
        } else {
            s.stats.vehicleItemType = -1
            s.stats.clearActiveItem()
        }
        s.dismountInvulnUntilMs = 0L
        s.rescueInvulnUntilMs = if (invulnMs > 0L) nowMs + invulnMs else 0L
        s.releaseAnimLockUntilMs = 0L
        s.rideAnimLockUntilMs = 0L
        s.clearShield()
        s.clearTimedBuffs()
        s.clearSpringJump()
        resetPushState(s)
        s.clearEatenItems()
        s.clearDeathDrops()
        if (spawnPosX != null && spawnPosY != null) {
            s.posX = spawnPosX
            s.posY = spawnPosY
            s.gridRow = SimConfig.pixelToGridRow(spawnPosY, height)
            s.gridCol = SimConfig.pixelToGridCol(spawnPosX, width)
            s.lastMoveDir = BotMoveDirection.DOWN
            s.action = BotMoveDirection.DOWN.idleAction
            s.moveRemainderSubPx = 0L
        }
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
        override val boxPushHoldMs: Long get() = this@BattleSimulation.config.boxPushHoldMs
        override val bombKickDelayMs: Long get() = this@BattleSimulation.config.bombKickDelayMs
        override val bombKickMoveDurationMs: Long get() = this@BattleSimulation.config.bombKickMoveDurationMs
        override val defaultLandingFuseMs: Long get() = this@BattleSimulation.config.defaultLandingFuseMs
        override val launchedBombActivationDelayMs: Long get() = this@BattleSimulation.config.launchedBombActivationDelayMs

        override fun tileKindAt(row: Int, col: Int): TileKind = board.tileKindAt(row, col)

        override fun moveMaskAt(row: Int, col: Int): Int = board.moveMaskAt(row, col)

        override fun projectileMaskAt(row: Int, col: Int): Int = board.projectileMaskAt(row, col)

        override fun flameMaskAt(row: Int, col: Int): Int = board.flameMaskAt(row, col)

        override fun tileHpAt(row: Int, col: Int): Int = board.tileHpAt(row, col)

        override fun isPinTileAt(row: Int, col: Int): Boolean = board.isPinTileAt(row, col)

        override fun pinPillarMaskAt(row: Int, col: Int): Int = board.pinPillarMaskAt(row, col)

        override fun boxSlideRemainingMsAt(row: Int, col: Int): Int =
            board.boxSlideRemainingMsAt(row, col, this@BattleSimulation.nowMs)

        override fun boxBreakDurationMsAt(row: Int, col: Int): Int =
            board.boxBreakDurationMsAt(row, col).toInt()

        override fun boxBreakRemainingMsAt(row: Int, col: Int): Int =
            board.boxBreakRemainingMsAt(row, col, this@BattleSimulation.nowMs)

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
        override fun slotBombCapacity(slotId: Int): Int =
            slots.getOrNull(slotId)?.stats?.effectiveBombCapacity ?: 1
        override fun slotMaxBombCapacity(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.maxBombCapacity ?: 1
        override fun slotActiveBombs(slotId: Int): Int = activeBombCountForSlot(slotId)
        override fun slotBombPower(slotId: Int): Int =
            slots.getOrNull(slotId)?.stats?.effectiveBombPower ?: 1
        override fun slotMaxBombPower(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.maxBombPower ?: 1
        override fun slotSpeedLevel(slotId: Int): Int =
            slots.getOrNull(slotId)?.stats?.effectiveSpeedLevel ?: 5
        override fun slotBaseSpeedLevel(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.speedLevel ?: 5
        override fun slotMaxSpeedLevel(slotId: Int): Int = slots.getOrNull(slotId)?.stats?.maxSpeedLevel ?: 5
        override fun slotSpeedPxPerSec(slotId: Int): Long =
            slots.getOrNull(slotId)?.stats?.speedPxPerSec ?: DEFAULT_FALLBACK_SPEED_PX_PER_SEC
        override fun slotIsRiding(slotId: Int): Boolean = slots.getOrNull(slotId)?.isRiding ?: false
        override fun slotVehicleItemType(slotId: Int): Int = slots.getOrNull(slotId)?.vehicleItemType ?: -1
        override fun slotIsTank(slotId: Int): Boolean =
            slots.getOrNull(slotId)?.stats?.activeShipSpec?.isTank == true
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
            val rescueRem = (s.rescueInvulnUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
            val shieldRem = (s.shieldUntilMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
            return max(max(dismountRem, rescueRem), shieldRem)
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

        override fun slotFacingDir(slotId: Int): BotMoveDirection =
            slots.getOrNull(slotId)?.lastMoveDir ?: BotMoveDirection.DOWN

        override fun slotMoveRemainderSubPx(slotId: Int): Long =
            slots.getOrNull(slotId)?.moveRemainderSubPx ?: 0L

        override fun slotPendingKickBombId(slotId: Int): Int {
            val s = slots.getOrNull(slotId) ?: return -1
            if (!s.hasSeat || !s.isAlive || s.isTrapped || s.isRiding || !s.stats.canKick) return -1
            return s.pendingKickBombId
        }

        override fun slotPendingKickRow(slotId: Int): Int =
            if (slotPendingKickBombId(slotId) >= 0) slots[slotId].pendingKickRow else -1

        override fun slotPendingKickCol(slotId: Int): Int =
            if (slotPendingKickBombId(slotId) >= 0) slots[slotId].pendingKickCol else -1

        override fun slotPendingKickDir(slotId: Int): BotMoveDirection =
            if (slotPendingKickBombId(slotId) >= 0) slots[slotId].pendingKickDir else BotMoveDirection.NONE

        override fun slotPendingKickRemainingMs(slotId: Int): Long {
            if (slotPendingKickBombId(slotId) < 0) return 0L
            return (slots[slotId].pendingKickExecuteAtMs - this@BattleSimulation.nowMs).coerceAtLeast(0L)
        }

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
        override fun bombIsPendingLaunchAt(index: Int): Boolean = bombPool[index].pendingLaunchAtMs > 0L
        override fun bombPendingLaunchRemainingMsAt(index: Int): Long {
            val b = bombPool[index]
            return if (b.pendingLaunchAtMs <= 0L) 0L else (b.pendingLaunchAtMs - nowMs).coerceAtLeast(0L)
        }
        override fun bombPendingLaunchDirAt(index: Int): BotMoveDirection =
            if (bombPool[index].pendingLaunchAtMs > 0L) bombPool[index].pendingLaunchDir else BotMoveDirection.NONE
        override fun bombActivateRemainingMsAt(index: Int): Long {
            val b = bombPool[index]
            return if (b.activateAtMs <= 0L) 0L else (b.activateAtMs - nowMs).coerceAtLeast(0L)
        }

        override val pendingDartCount: Int get() = this@BattleSimulation.pendingDartCount
        override fun pendingDartBombIdAt(index: Int): Int = pendingDartBombId[index]
        override fun pendingDartRowAt(index: Int): Int = pendingDartRow[index]
        override fun pendingDartColAt(index: Int): Int = pendingDartCol[index]
        override fun pendingDartRemainingMsAt(index: Int): Long = (pendingDartAtMs[index] - nowMs).coerceAtLeast(0L)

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
         * 按真端 `CA.exe sub_459C69` 估算水泡从 `(fromRow, fromCol)` 滑行/发射至 `(toRow, toCol)` 所需耗时（ms）。
         */
        fun estimateClientBombSlideMs(
            fromRow: Int,
            fromCol: Int,
            toRow: Int,
            toCol: Int,
        ): Long = SimBombTrajectory.estimateClientBombSlideMs(fromRow, fromCol, toRow, toCol)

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
        ): Long = SimBombTrajectory.estimateClientLaunchedBombPinHitMs(
            originRow = originRow,
            originCol = originCol,
            landingRow = landingRow,
            landingCol = landingCol,
            pinRow = pinRow,
            pinCol = pinCol,
        )
    }
}
