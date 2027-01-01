package bnbemu.server

import bnbemu.server.bot.BotBattleRunner
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.MapCatalog
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimBomb
import bnbemu.server.sim.SimBoard
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimSlotSpec
import bnbemu.server.sim.SimSlotState
import bnbemu.utils.debugMode
import bnbemu.netty.ClientSocket
import bnbemu.netty.PKT
import bnbemu.handler.battle.AirplaneDropTarget
import bnbemu.packet.battle.BOMBER_STATE_DISMOUNT
import bnbemu.packet.battle.BOMBER_STATE_FREE
import bnbemu.packet.battle.BOMBER_STATE_SAVED
import bnbemu.packet.battle.BOMBER_STATE_SHIELD
import bnbemu.packet.battle.BOMBER_STATE_SHIELD_END
import bnbemu.packet.battle.BOMBER_STATE_TRAPPED
import bnbemu.packet.battle.BOMB_FLAG_LAUNCHED
import bnbemu.packet.battle.BombKickThrow
import bnbemu.packet.battle.BomberDeathDrop
import bnbemu.packet.battle.BomberDeathList
import bnbemu.packet.battle.BomberDie
import bnbemu.packet.battle.BomberSpringJump
import bnbemu.packet.battle.DrillResult
import bnbemu.packet.battle.DynamicItemDrop
import bnbemu.packet.battle.EatItemResult
import bnbemu.packet.battle.EatObstacleResult
import bnbemu.packet.battle.GameResult
import bnbemu.packet.battle.GameResultSlotSnapshot
import bnbemu.packet.battle.InitGameResult
import bnbemu.packet.battle.ItemDropEntry
import bnbemu.packet.battle.MAP_SCRIPT_BOMB_ID_FIRST
import bnbemu.packet.battle.MAP_SCRIPT_BOMB_ID_LAST
import bnbemu.packet.battle.MAP_SCRIPT_SLOT
import bnbemu.packet.battle.MONSTER_BOMB_SLOT
import bnbemu.packet.battle.MapEventEntry
import bnbemu.packet.battle.MapEventSync
import bnbemu.packet.battle.MapScriptBomb
import bnbemu.packet.battle.MovableBoxMove
import bnbemu.packet.battle.ReviveBomber
import bnbemu.packet.battle.SetBombState
import bnbemu.packet.battle.SetBombStateBatch
import bnbemu.packet.battle.SetBomberEvent
import bnbemu.packet.battle.SetBomberState
import bnbemu.packet.battle.ThrowDart
import bnbemu.packet.battle.serverClockMs
import bnbemu.packet.battle.WINNER_TEAM_AI
import bnbemu.packet.battle.WINNER_TEAM_DRAW
import bnbemu.packet.battle.WINNER_TEAM_HUMAN
import io.netty.channel.EventLoop
import io.netty.util.concurrent.AbstractScheduledEventExecutor
import io.netty.util.concurrent.ScheduledFuture
import org.tinylog.kotlin.Logger
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

// ============================================================================
// 局内包第 1 栏 E2「context 槽号」= 客户端 CGameContext 在 CGameStage 里的下标（0/1/2），**不是房间号**
// ============================================================================
// 客户端 `CGameStage` 里有一个 CGameContext* 数组（10 槽上限：`sub_548AA4` 对 idx > 9 直接
// 返回 0），实战只建 0/1/2 三个（`sub_55596B` 里三处 `sub_548A61(stage, idx)`），**id 就是槽号**：
//
//     sub_548A61(stage, idx) → sub_536B05(mem, idx) → *(CGameContext + 254080) = idx
//
// 当前用哪一个由 stage / 玩法决定（同一函数里）：
//
//     v4 = 0;
//     if (CMainSystem+328 != 0)  v4 = 1;      // 非普通 stage（SetStage(1) 那类会置 +328）
//     else if (mode == 14)       v4 = 2;      // 怪物玩法
//     sub_548353(stage, v4);                  // *(CGameStage+12492) = ctx[v4]
//
// 客户端拿它做整包校验：`sub_54A3EA`（op 139）开头 `E2 != sub_532BC3(ctx)` 就直接丢弃。
// 于是服务端只能在**开局**按同一个规则算出它（既不是客户端下发，也不能从报文里"学"）：
//
//   · 普通对局（练习房 / 普通房）              → 0  [BATTLE_CONTEXT_NORMAL]
//   · 特殊 stage（SetStage(1) 那类）           → 1  [BATTLE_CONTEXT_SPECIAL_STAGE]
//   · 怪物玩法 boss 关（客户端 mode == 14）    → 2  [BATTLE_CONTEXT_MONSTER]
//
// 抓包实证：真实服 op139（`cap/practice_s2c_op139_24B_*.bin`）第 1 栏恒 0，与本项目当前玩法一致。
// 有请求包可回显的（op106 → op139、op110 → op143）仍原样回显客户端给的值，不要用这里的常量覆盖。
/**
 * 飞机事件在客户端事件链里的事件 id，恒 `1`。
 *
 * `CGameContext` 构造函数（`CA.exe 0x00536B05`）会 `malloc(0x110)` 一个 `CGOItemBird` 并用
 * `sub_5360E2` 塞进事件链 `+0x3D558`；该对象 ctor（`0x00472526`）把 `+0x104`（`+0x104/4 = 65`，
 * 即 `sub_47201F` 读的事件 id）写成 **1**。整条链里只有这一个事件，所以 op 172 的 eventId 只能是 1。
 *
 * ⚠️ 同一个事件对象上：`0x0047299C` 会把**第一条条目的 `dropRow`** 写进 `+54`，`CGOItemBird::Tick`
 * 再算 `Y = 40*dropRow - 40` 作为起飞高度（抓包样本填 0 会让飞机从 Y=-40 起飞、大半截在画面外）。
 * 因此 [onAirplaneDrop] 把条目按 `dropRow` 升序排，飞机就走最高的那个落点行。
 */
const val AIRPLANE_EVENT_ID = 1

const val BATTLE_CONTEXT_NORMAL = 0
const val BATTLE_CONTEXT_SPECIAL_STAGE = 1
const val BATTLE_CONTEXT_MONSTER = 2

/**
 * 槽位在本局内的生命状态。
 * ⚠️ 与 [Slot.state]（meta[0] 的房间旗标 FLAG_CLOSED / CHIEF / READY）无关，那个是房间座位状态。
 */
enum class SlotMatchState {
    /** 本局不参战（空槽）：不参与胜负统计，也不接受阵亡上报 */
    OUT_OF_MATCH,

    /** 参战且存活 */
    ALIVE,

    /** 参战且已阵亡（阵亡已上报；同一槽位后续的重复上报忽略） */
    DEAD
}

/**
 * 单局战斗内单个槽位的控制者身份快照（由 [Slot.occupant] 开局定格，编译期杜绝非法组合）。
 */
sealed interface BattleActor {
    data object None : BattleActor
    data class Human(val userId: Int) : BattleActor
    data class ServerBot(val userId: Int, val brainId: String) : BattleActor
    data class ClientAi(val aiLevel: Int) : BattleActor
}

/**
 * 单局战斗内单个槽位的不可变开局规格（由 [Room.startGame] 或测试构造并传入 [BattleSession]）。
 *
 * 开局一次性写入底层 [BattleSimulation.slots]，运行期统一经由 [BattleSlotState] 委托视图访问，
 * 杜绝开局前“游离态”槽位对象与仿真内核双份状态漂移。
 */
data class BattleSlotInit(
    val slotId: Int,
    val actor: BattleActor = BattleActor.None,
    /** 所属阵营编号（与 [actor] 正交：练习/激战 人类=0/AI=1，普通 PvP 按颜色或混战独立编号）。 */
    val teamId: Int = WINNER_TEAM_HUMAN,
    val bomberId: Int = 0,
    val spawnPosX: Int = -1,
    val spawnPosY: Int = -1,
) {
    val hasSeat: Boolean get() = actor != BattleActor.None
}

/**
 * 单局战斗内单个槽位的轻量委托视图（直接代理底层 [SimSlotState]，零同步拷贝）。
 *
 * - 不可脱离 [BattleSession] 独立构造，开局规格请使用 [BattleSlotInit]；
 * - 物理位置、网格坐标、受困与存活状态唯一存储于 [BattleSimulation.slots]，
 *   本类仅附加开局定格的在线控制者身份 [actor]。
 */
class BattleSlotState internal constructor(
    val slotId: Int,
    val actor: BattleActor,
    private val simSlot: SimSlotState,
) {
    val teamId: Int
        get() = simSlot.teamId

    /** 网格行号（历史命名 `gridX = row`，直接代理 [SimSlotState.gridRow]）。 */
    var gridX: Int
        get() = simSlot.gridRow
        set(value) { simSlot.gridRow = value }

    /** 网格列号（历史命名 `gridY = col`，直接代理 [SimSlotState.gridCol]）。 */
    var gridY: Int
        get() = simSlot.gridCol
        set(value) { simSlot.gridCol = value }

    var posX: Int
        get() = simSlot.posX
        set(value) { simSlot.posX = value }

    var posY: Int
        get() = simSlot.posY
        set(value) { simSlot.posY = value }

    var dir: Int
        get() = simSlot.action
        set(value) { simSlot.action = value }

    var isTrapped: Boolean
        get() = simSlot.isTrapped
        set(value) { simSlot.isTrapped = value }

    var trappedUntilMs: Long
        get() = simSlot.trappedUntilMs
        set(value) { simSlot.trappedUntilMs = value }

    var matchState: SlotMatchState
        get() = when {
            !simSlot.hasSeat -> SlotMatchState.OUT_OF_MATCH
            simSlot.isAlive -> SlotMatchState.ALIVE
            else -> SlotMatchState.DEAD
        }
        internal set(value) {
            when (value) {
                SlotMatchState.OUT_OF_MATCH -> {
                    simSlot.hasSeat = false
                    simSlot.isAlive = false
                    simSlot.isTrapped = false
                    simSlot.trappedAtMs = 0L
                    simSlot.trappedUntilMs = 0L
                    simSlot.rescueInvulnUntilMs = 0L
                    simSlot.clearSuperman()
                }
                SlotMatchState.ALIVE -> {
                    simSlot.hasSeat = true
                    simSlot.isAlive = true
                }
                SlotMatchState.DEAD -> {
                    simSlot.isAlive = false
                    simSlot.isTrapped = false
                    simSlot.trappedAtMs = 0L
                    simSlot.trappedUntilMs = 0L
                    simSlot.rescueInvulnUntilMs = 0L
                    simSlot.clearSuperman()
                }
            }
        }

    val hasSeat: Boolean get() = simSlot.hasSeat
    val isAlive: Boolean get() = simSlot.hasSeat && simSlot.isAlive
    val isInMatch: Boolean get() = simSlot.hasSeat

    /** 是否已通过 UDP 收到过该槽位的实时像素坐标（用于区分本地 AI 模式与联机/PvP 模式）。 */
    var hasUdpPose: Boolean = false

    override fun toString(): String =
        "BattleSlotState(slotId=$slotId, actor=$actor, teamId=$teamId, " +
            "grid=($gridX,$gridY), pos=($posX,$posY), dir=$dir, " +
            "isTrapped=$isTrapped, matchState=$matchState)"
}

/**
 * 单局战斗会话（对局生命周期管理：进入战斗创建、回到房间销毁）。
 *
 * 维护局内所有战斗状态与定时任务：
 * - [onTick] 主循环（水泡倒计时、服务端 Bot 步进、对局超时检测）
 * - 水泡注册 / 移动（op 107 → op 141）/ 飞镖命中引爆（op 108 → op 138）/ 发射泡延时激活
 * - 推箱子去重（op 109 → op 142）、电钻（op 124 → op 156）、飞机空投（op 132 → op 173）
 * - 参战槽位生命状态、死亡上报（op 154 action=5）、只剩一队（op 112 action=0x60）与按阵营胜负结算（op 169/150 → op 155）
 */
class BattleSession(
    private val executor: EventLoop,
    val config: BattleConfig = BattleConfig(),
    /**
     * 局内包第 1 栏 E2 的「context 槽号」= 客户端 `CGameContext` 在 `CGameStage` 里的下标，
     * 取值见 [BATTLE_CONTEXT_NORMAL]。
     *
     * 开局定格、运行期不变；没有请求包可回显的局内消息（地图脚本炮台 op 133 → op 139 等）
     * 统一取它。有请求包可回显的（op 106 → op 139）原样回显客户端值，与本字段无关。
     */
    val contextSlot: Int = BATTLE_CONTEXT_NORMAL,
    mapId: Int = 0,
    randomSeed: Int = 0,
    val channelGrade: Int = 0,
    /**
     * 本局 op 136 下發給客戶端的 CGameClock 基準 (`clockBaseMs`)。
     *
     * op 172 處理器 (`0x00533DCC`) 用 `包內 timeMs - clockBaseMs` 得到 CGOItemBird 的
     * 相對啟動時刻，所以這裡必須與 op 136 用**同一份**值，不能用「對局已進行毫秒」單獨發。
     */
    val gameClockBaseMs: Int = serverClockMs(),
    val isPracticeMode: Boolean = false,
    initialSlots: Array<BattleSlotInit> = Array(MAX_SESSION_SLOTS) { BattleSlotInit(it) },
    private val broadcastAll: (Array<out PKT>) -> Unit = {},
    private val clientsProvider: () -> Sequence<ClientSocket> = { emptySequence() },
    /**
     * 房主连接（`Slot.state & FLAG_CHIEF` 那个真人槽持有的 client）。
     * 用于主持飞机空投等。
     */
    private val hostClientProvider: () -> ClientSocket? = { clientsProvider().firstOrNull() },
    private val resultSlotsProvider: () -> List<GameResultSlotSnapshot>,
    private val onMatchFinished: (MatchOutcome) -> MatchSettlement? = { outcome ->
        val draw = outcome == MatchOutcome.Draw
        val rewards = initialSlots.indices
            .filter { initialSlots[it].actor is BattleActor.Human }
            .associateWith { idx ->
                val won = outcome is MatchOutcome.TeamWin && outcome.teamId == initialSlots[idx].teamId
                val exp = when {
                    draw -> config.drawExpAfter
                    won -> config.winExpAfter
                    else -> config.loseExpAfter
                }
                val lucci = when {
                    draw -> config.drawLucci
                    won -> config.winLucci
                    else -> config.loseLucci
                }
                SlotReward(expBefore = 0, expAfter = exp, lucciGained = lucci)
            }
        MatchSettlement(slotRewards = rewards)
    },
    private val onReturnToRoom: (BattleSession) -> Boolean = { false },
) {
    /** 对局结算写回档案后的按槽进度与收益快照，用于组装 S→C op 150 GameResult。 */
    data class MatchSettlement(
        val slotRewards: Map<Int, SlotReward> = emptyMap(),
    )

    data class SlotReward(
        val expBefore: Int,
        val expAfter: Int,
        val lucciGained: Int,
    )

    enum class Phase {
        CREATED,
        RUNNING,
        RESULT_DISPATCHED,
        DESTROYED,
    }

    sealed interface MatchOutcome {
        val winnerTeam: Int

        data class TeamWin(val teamId: Int) : MatchOutcome {
            override val winnerTeam: Int get() = teamId
        }

        data object Draw : MatchOutcome {
            override val winnerTeam: Int = WINNER_TEAM_DRAW
        }
    }

    private enum class MatchEndTrigger {
        DEATH_REPORT,
        LAST_TEAM_STANDING,
        TIMEOUT,
        MONSTER_CLEAR,
    }

    // 可移动箱子 (CGOTileMovableBox) 的最新推动状态。
    // 来源: C→S op 109 PushMovableBoxReq, 消费后必须广播 S→C op 142 MovableBoxMove。
    // 客户端 (CA.exe 0x0054CABA) 只做格子校验 + 入队, 没有任何本地位移预测,
    // 箱子位移的唯一实现 0x565CE0 只有一个调用者 —— S→C op 142 的 handler 0x0054A5F9。
    // 所以「不回包」会让箱子在任何客户端都不动。
    data class MovableBoxState(
        var gridX: Int,
        var gridY: Int,
        var targetX: Int,
        var targetY: Int,
        var slotId: Int
    )

    // ---- C→S op 107 水泡移动 (抛掷/踢出) → S→C op 141 BombIgnite 回显 (2026-11-09 定案) ----
    //
    // 客户端发包链只做滑行 trace + 入队 (0x0054CCBC / 0x0046E6D7), 没有任何本地位移预测;
    // 水泡位移的唯一驱动是 S→C op 141 的 action=kind 分支 (0x54BD14 -> 0x4598AB 滑行 /
    // 0x459935 抛掷落地), 两个函数全 .text 只有 op141 处理器与 op139 确认链两个调用者。
    // 所以服务端必须把 op 107 前 7 字节 (kind|slot, bombId, from, to) 以 op 141 原样广播,
    // 含踢泡者本人 (他也靠这一包看到球飞)。不要回 op 107 —— EN 局内分发器没有 0x6B 分支。
    //
    // 与 op 109 推箱子同理做去重: 踢/推是 CGameMsgCache 待确认队列 + 每帧 flush 机制,
    // 同一动作可能在帧级重复上报; 而 0x4598AB 会把目标格写进 bomb+0x9C/0xA8 并置 moving,
    // 重复广播同一动作虽无致命后果 (精灵会重新滑向同格), 但会抖动动画与 moving 状态。
    // 窗口 [BattleConfig.bombMoveDedupeWindowMs] 取 400ms: 远大于帧级重发周期,
    // 又短于玩家把球踢回同一位置的连击间隔。
    data class BombMoveState(
        val kind: Int,
        val bombId: Int,
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int
    )

    data class DartDetonation(
        val bombId: Int,
        val targetObjectId: Int,
        val gridX: Int,
        val gridY: Int,
        val delayMs: Int,
    )

    private val clockOriginWallMs: Long = System.currentTimeMillis()
    private val clockOriginNano: Long =
        (executor as? AbstractScheduledEventExecutor)?.ticker()?.nanoTime() ?: System.nanoTime()

    /** 断言当前调用位于本战斗会话所属的单线程 [executor] EventLoop 内。 */
    internal fun assertInEventLoop() {
        check(executor.inEventLoop()) {
            "BattleSession 操作必须在所属 EventLoop 内执行，当前线程=${Thread.currentThread().name}"
        }
    }

    /**
     * 基于所属 [executor] 的统一单调时钟（毫秒）：
     * - 线上使用系统单调时钟，起始锚点为开局墙钟时间；
     * - 单测绑定 [io.netty.channel.embedded.EmbeddedChannel.eventLoop] 时自动跟随 `advanceTimeBy(...)` 推进。
     */
    internal fun nowMs(): Long {
        val ticker = (executor as? AbstractScheduledEventExecutor)?.ticker()
        return if (ticker != null) {
            clockOriginWallMs + TimeUnit.NANOSECONDS.toMillis(ticker.nanoTime() - clockOriginNano)
        } else {
            System.currentTimeMillis()
        }
    }

    var mapId: Int = mapId
        private set

    var randomSeed: Int = randomSeed
        private set

    /** 底层纯确定性仿真内核（与无头模拟共用唯一物理、地形、火焰与道具成长实现）。 */
    val sim: BattleSimulation = BattleSimulation.fromMapTemplate(
        template = MapCatalog.of(mapId),
        mapId = mapId,
        slotSpecs = initialSlots.filter { it.hasSeat }.map { s ->
            val isBot = s.actor is BattleActor.ServerBot
            val hasExplicitSpawn = s.spawnPosX >= 0 && s.spawnPosY >= 0
            SimSlotSpec(
                slotId = s.slotId,
                teamId = s.teamId,
                bomberId = s.bomberId,
                isSimulated = isBot,
                // 显式给了真实出生点时直接灌入；未给时 Bot 由地图模板出生点/默认格填充，真人/客户端 AI 保持 (0,0) 表示尚未上报位置
                spawnPosX = when {
                    hasExplicitSpawn -> s.spawnPosX
                    isBot -> -1
                    else -> 0
                },
                spawnPosY = when {
                    hasExplicitSpawn -> s.spawnPosY
                    isBot -> -1
                    else -> 0
                },
            )
        },
        randomSeed = randomSeed,
        config = config.sim.copy(
            enableDeathItemDrop = (contextSlot != BATTLE_CONTEXT_MONSTER) && config.sim.enableDeathItemDrop,
        ),
        channelGrade = channelGrade,
        isPracticeMode = isPracticeMode,
    )

    val boardWidth: Int get() = sim.width
    val boardHeight: Int get() = sim.height

    var phase: Phase = Phase.CREATED
        private set

    val isDestroyed: Boolean
        get() = phase == Phase.DESTROYED

    /** 各槽位的轻量委托视图数组，运行时字段直接代理 [sim.slots]，无双份存储与双向同步。 */
    val slotStates: Array<BattleSlotState> = Array(MAX_SESSION_SLOTS) { idx ->
        val actor = initialSlots.getOrNull(idx)?.actor ?: BattleActor.None
        BattleSlotState(slotId = idx, actor = actor, simSlot = sim.slots[idx])
    }

    val activeSlotCount: Int
        get() = slotStates.count { it.hasSeat }

    /** 全模式通用战绩计分板（击杀 / 救人 / 死亡 / 连杀），普通模式与 Revival 模式共用。 */
    val scoreboard = BattleScoreboard()

    /** 怪物模式（StageClear / Mode 14）控制器；仅怪物模式对局实例化，随本会话销毁自动释放。 */
    var monster: MonsterBattleController? = null
        internal set

    /** Revival / Survival 模式（Mode 10）控制器；仅 Revival 对局实例化，随本会话销毁自动释放。 */
    var survival: SurvivalBattleController? = null
        internal set

    /** 服务端 PvP Bot 局内驱动器；仅存在 [BattleActor.ServerBot] 时挂载，随本会话销毁自动释放。 */
    var botRunner: BotBattleRunner? = null
        internal set

    private var nextMonsterBombId = MONSTER_BOMB_ID_FIRST

    /** 活跃水泡数量（只读，底层权威存储位于 [sim]）。 */
    val activeBombCount: Int
        get() = sim.activeBombCount

    /** 返回当前全部活跃水泡的解耦副本列表（供测试/诊断安全读取，避免暴露 [sim] 池内复用对象）。 */
    fun activeBombs(): List<SimBomb> = sim.copyActiveBombs()

    private val movableBoxes = HashMap<Int, MovableBoxState>()
    private val movableBoxSentAt = HashMap<Int, Long>()
    private val bombMoves = HashMap<Int, BombMoveState>()
    private val bombMoveSentAt = HashMap<Int, Long>()
    private val dartDetonations = HashMap<Int, DartDetonation>()
    private val dartDetonationFutures = HashSet<ScheduledFuture<*>>()
    private val bombIdByClientToken = HashMap<Long, Int>()
    private val clientTokenByBombId = HashMap<Int, Long>()
    private val managedFutures = HashSet<ScheduledFuture<*>>()
    private val auditDestroyedBoxCells = BooleanArray(sim.width * sim.height)

    private class BombExplosionAudit(
        val bombId: Int,
        val ownerSlot: Int,
        val row: Int,
        val col: Int,
        val power: Int,
    )

    internal fun elapsedAuditMs(now: Long = nowMs()): Long =
        if (matchStartTimeMs > 0L) (now - matchStartTimeMs).coerceAtLeast(0L) else 0L

    private fun markDestroyedBoxCell(row: Int, col: Int) {
        if (row in 0 until boardHeight && col in 0 until boardWidth) {
            auditDestroyedBoxCells[row * boardWidth + col] = true
        }
    }

    internal fun wasBoxDestroyedAt(row: Int, col: Int): Boolean =
        row in 0 until boardHeight && col in 0 until boardWidth &&
            auditDestroyedBoxCells[row * boardWidth + col]

    private var matchStartTimeMs = 0L
    private var lastTickAtMs = 0L

    /** 是否已经触发结算调度 (防止重复调度) */
    var gameOverSent = false
        private set

    /** 是否已经实际发出 op 169/150 (在 gameOverDelayMs 缓冲期内为 false, 供同灭升级平局判断) */
    private var resultDispatched = false

    private var pendingOutcome: MatchOutcome? = null
    private var pendingTrigger: MatchEndTrigger? = null
    private var backSent = false

    private var tickFuture: ScheduledFuture<*>? = null
    private var gameOverFuture: ScheduledFuture<*>? = null
    private var backToRoomFuture: ScheduledFuture<*>? = null

    fun slotState(slotId: Int): BattleSlotState? = slotStates.getOrNull(slotId)

    /** 取出并清零指定槽位本局累计拾取的地面金币（结算时由 Room.settleMatch 调用，避免多关模式重复计入）。 */
    internal fun consumePickedLucci(slotId: Int): Int {
        val slot = sim.slots.getOrNull(slotId) ?: return 0
        val amount = slot.pickedLucci.coerceAtLeast(0)
        slot.pickedLucci = 0
        return amount
    }

    fun updateSlotGrid(slotId: Int, gridX: Int, gridY: Int) {
        assertInEventLoop()
        if (isDestroyed) return
        sim.syncExternalGrid(slotId, row = gridX, col = gridY)
    }

    fun broadcast(vararg packets: PKT) {
        if (isDestroyed || packets.isEmpty()) return
        broadcastAll(packets)
    }

    /** 启动对局主循环 (tick 定时任务与开局计时)。 */
    fun start() {
        assertInEventLoop()
        if (phase == Phase.DESTROYED) return
        tickFuture?.cancel(false)
        gameOverFuture?.cancel(false)
        backToRoomFuture?.cancel(false)
        gameOverFuture = null
        backToRoomFuture = null

        // 每局开局把槽位生命状态重置成 (座位上有人 ? ALIVE : OUT_OF_MATCH) 并清结算标志。
        //
        // 参战槽位 (座位上有人) 置 ALIVE，空槽置 OUT_OF_MATCH —— 保留"空槽"这个第三态，
        // 而不是简单把所有槽位都置 ALIVE，否则 [onBomberDie] 的守卫挡不住
        // "给根本没有 bomber 的槽位广播 op 159" 这类错位/迟到上报。
        //
        // 这里同时把"谁参战"定格成一局开始时的快照：对局中途有人离开也不会把他从结算名单里
        // 抹掉（人是这一局的参战者，离开只是掉线）。
        //
        // ⚠️ 将来若支持"中途入座"，新玩家入座时必须把该槽位置回 [SlotMatchState.ALIVE]，
        //    否则他的阵亡上报会被当成"不参战/重复上报"吞掉，该玩家阵亡后对局永远不会结束。
        gameOverSent = false
        resultDispatched = false
        pendingOutcome = null
        pendingTrigger = null
        backSent = false
        slotStates.forEach {
            it.matchState = if (it.hasSeat) SlotMatchState.ALIVE else SlotMatchState.OUT_OF_MATCH
            it.isTrapped = false
            it.trappedUntilMs = 0L
            sim.slots[it.slotId].trappedAtMs = 0L
            sim.slots[it.slotId].rescueInvulnUntilMs = 0L
            it.hasUdpPose = false
        }
        scoreboard.reset()
        phase = Phase.RUNNING
        auditDestroyedBoxCells.fill(false)
        val now = nowMs()
        matchStartTimeMs = now
        lastTickAtMs = now
        sim.syncClock(now, resetElapsed = true)
        botRunner?.init(now)
        if (debugMode) {
            val mapName = MapCatalog.of(mapId)?.name ?: "unknown"
            val seated = slotStates.filter { it.hasSeat }.joinToString(", ") { s ->
                "slot=${s.slotId}(${s.actor},team=${s.teamId},bomber=${sim.slots[s.slotId].bomberId},pos=(${s.posX},${s.posY}),cell=(${s.gridX},${s.gridY}))"
            }
            Logger.debug(
                "[BattleAudit][start] +0ms mapId=$mapId($mapName) board=${boardWidth}x$boardHeight " +
                    "ctx=$contextSlot seed=$randomSeed slots=[$seated]"
            )
        }
        tickFuture = executor.scheduleAtFixedRate(::onTick, 0, BattleConfig.TICK_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    // CGameSession::Update - 定时更新水泡倒计时并广播爆炸状态；超过对局时限 (默认 3 分钟) 自动判平局结束
    // 注意: S→C op 138 SetBombState(bombId, 0) (CA.exe 0x005481BD -> 0x00534B18 -> 0x00565E9F)
    // 已完整处理水泡引爆、十字水柱、炸箱子与爆出道具。
    // 绝不可在此追加发送 S→C op 148 (CA.exe 0x0054BA1A -> 0x00477CEF), 因为 op 148 实为
    // DropObstacleResult (放置地面障碍物: 1=地雷, 2=陷阱, 3=香蕉皮 Item/BananaGround, 4=图钉 Item/PushpinGround)!
    private fun onTick() {
        assertInEventLoop()
        if (phase != Phase.RUNNING) return
        val now = nowMs()
        val dtMs = (now - lastTickAtMs).coerceIn(1L, 200L)
        lastTickAtMs = now
        if (debugMode && dtMs >= 100L) {
            Logger.warn(
                "[BattleAudit][tick] +${elapsedAuditMs(now)}ms 帧间隔抖动 dt=${dtMs}ms " +
                    "activeBombs=${sim.activeBombCount}"
            )
        }
        val timedOut = !gameOverSent && config.sim.matchTimeoutMs > 0L && matchStartTimeMs > 0L &&
            (now - matchStartTimeMs >= config.sim.matchTimeoutMs)
        if (timedOut) {
            onMatchTimeout()
            return
        }

        if (sim.activeBombCount > 0 || sim.hasPendingDartDetonations) {
            runBombPhase(now, auditLabel = "水泡引爆") { sink ->
                sim.advanceBombsAt(now, sink)
            }
        } else {
            sim.syncClock(now)
        }

        if (!isDestroyed && !gameOverSent) {
            survival?.tick(now)
            botRunner?.tick(now, dtMs)
        }
    }

    private inline fun runBombPhase(
        now: Long,
        auditLabel: String,
        seedAudit: BombExplosionAudit? = null,
        block: (BattleEventSink) -> Unit,
    ) {
        val state1Ids = ArrayList<Int>(4)
        val monsterExplosions = ArrayList<Int>(4)
        val otherExplosions = ArrayList<Int>(4)
        val explodedAudits = if (debugMode) {
            ArrayList<BombExplosionAudit>(4).apply {
                if (seedAudit != null) add(seedAudit)
            }
        } else {
            null
        }
        val waveDestroyedBoxes = if (debugMode) ArrayList<String>(4) else null
        block(object : BattleEventSink {
            override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
                broadcastBotBombPlaced(slotId, bombId, row, col, power)
            }

            override fun onBombLaunched(
                slotId: Int,
                bombId: Int,
                originRow: Int,
                originCol: Int,
                landingRow: Int,
                landingCol: Int,
                launchDirIndex: Int,
                power: Int,
            ) {
                broadcastBotBombLaunched(
                    slotId = slotId,
                    bombId = bombId,
                    originRow = originRow,
                    originCol = originCol,
                    landingRow = landingRow,
                    landingCol = landingCol,
                    launchDirIndex = launchDirIndex,
                    power = power,
                )
            }

            override fun onBombStateChanged(bombId: Int, ownerSlotId: Int, newState: Int) {
                when {
                    newState == 1 -> {
                        if (bombId !in state1Ids) {
                            state1Ids += bombId
                        }
                    }
                    newState == 0 -> {
                        untrackClientBombToken(bombId)
                        if (ownerSlotId == MONSTER_BOMB_SLOT) {
                            monsterExplosions += bombId
                        } else {
                            otherExplosions += bombId
                        }
                    }
                }
            }

            override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
                explodedAudits?.add(BombExplosionAudit(bombId, ownerSlotId, row, col, power))
            }

            override fun onBoxDestroyed(
                row: Int,
                col: Int,
                revealedItemSeq: Int,
                revealedItemType: Int,
                ownerSlotId: Int,
            ) {
                markDestroyedBoxCell(row, col)
                waveDestroyedBoxes?.add(
                    "($row,$col)->seq=$revealedItemSeq,type=$revealedItemType,owner=$ownerSlotId"
                )
            }
        })

        if (isDestroyed) return
        // 先下发 state=1（含怪物海豹系 landingFuseMs==0 冲击即爆泡的落地激活），再发 state=0 引爆
        for (id in state1Ids) {
            broadcast(SetBombState(id, state = 1))
            if (debugMode) {
                Logger.debug("[BattleAudit][op138] +${elapsedAuditMs(now)}ms 落地激活(tick): bombId=$id state=1")
            }
        }
        if (monsterExplosions.isNotEmpty()) {
            broadcast(SetBombStateBatch(monsterExplosions))
            if (debugMode) {
                Logger.debug(
                    "[BattleAudit][op138] +${elapsedAuditMs(now)}ms 怪物泡批引爆: bombIds=$monsterExplosions state=0"
                )
            }
        }
        for (id in otherExplosions) {
            broadcast(SetBombState(id, state = 0))
        }
        if (explodedAudits != null && explodedAudits.isNotEmpty()) {
            val elapsed = elapsedAuditMs(now)
            if (explodedAudits.size == 1) {
                val audit = explodedAudits[0]
                Logger.debug(
                    "[BattleAudit][op138] +${elapsed}ms $auditLabel: bombId=${audit.bombId} owner=${audit.ownerSlot} " +
                        "grid=(${audit.row},${audit.col}) power=${audit.power} " +
                        "destroyed=$waveDestroyedBoxes remainingBombs=${sim.activeBombCount}"
                )
            } else {
                for (audit in explodedAudits) {
                    Logger.debug(
                        "[BattleAudit][op138] +${elapsed}ms $auditLabel: bombId=${audit.bombId} owner=${audit.ownerSlot} " +
                            "grid=(${audit.row},${audit.col}) power=${audit.power} remainingBombs=${sim.activeBombCount}"
                    )
                }
                Logger.debug(
                    "[BattleAudit][op138] +${elapsed}ms $auditLabel 波次消块: bombs=${explodedAudits.map { it.bombId }} " +
                        "destroyed=$waveDestroyedBoxes remainingBombs=${sim.activeBombCount}"
                )
            }
        }
    }

    /**
     * 局内飞机空投（`C→S op 132 AirplaneDropReq` → 一包 `S→C op 172 MapEventSync`，整房广播）。
     *
     * 客户端 `CGameStage_StepTicks → sub_551626` 按 S→C op 175 下发的「首次投弹时刻 + 间隔」
     * 自己驱动飞机（`rand()&7` 命中时调 `sub_54FFC6`），挑好落点与道具后**只发包、本地不生成
     * 任何道具**。落物就写在 `S→C op 172` 的条目标里：每条 =
     * `itemType + 动态序号 + row + col`，客户端 `CGOItemBird::Tick (0x004725DA)` 在飞机 X 越过
     * `40*col` 时执行 `CGameMap_SpawnGroundItem(map, 40*col+20, 40*row-119, row, col, seq, type, 100000)`
     * —— 也就是说**一次空投 = 一包 op 172 + N 条条目**，不再需要逐件 op 173（与真端/参考实现一致）。
     *
     * 客户端侧要点：
     * - 飞机从棋盘**右上角**起飞（`X = 地图宽*40`、`Y = 40*第一条条目的 row - 40`，见 `0x0047299C`
     *   的 `*(this+54) = 第一条条目的 row`），由右往左飞，逐条掠过落点列时抛下一件；
     *   所以条目按 `dropRow` 升序排，让飞机走在最高的那个落点行上，观感最自然；
     * - 落物是**客户端本地生成**的，服务端只提供「道具类型 + 序号 + 落点」；
     * - 两个会话字段与 op 132 前两栏是**同一对 getter**（`sub_532BC3` / `sub_687C57`），
     *   对不上整包静默丢弃。它们在房内是同一份值（context 槽号 / 会话 +0x1F4 的主题值），
     *   所以这里整房广播，让所有玩家都看到同一架飞机与同一批落物。
     *
     * 服务端仍按客户端 `sub_56133D(map, row, col, 1, 0)` 的口径预筛落点（地板 + 该格没东西），
     * 并为每件登记 [SimBoard]（Bot 寻道具、占格判定、拾取删除都依赖这份权威表）。
     * ⚠️ 落地是客户端做的，服务端无法确认：万一飞机飞越该列的瞬间格子刚好被占，客户端会跳过这一件，
     * 服务端就留了一件"幽灵道具"（预筛到这里只差飞机横掠的那几秒，概率极低；拾取路径对未知 seq 也宽容）。
     *
     * **只认房主连接**（`FLAG_CHIEF` 那个真人槽的 client），飞机节奏由客户端的时间轴 + `rand()` 决定，服务端只做转发。
     *
     * @return 真正投下去的件数（便于测试/调试）
     */
    fun onAirplaneDrop(
        client: ClientSocket,
        sessionA: Int,
        themeId: Int,
        targets: List<AirplaneDropTarget>,
    ): Int {
        assertInEventLoop()
        if (isDestroyed || gameOverSent) return 0
        if (!isActiveClient(client)) return 0
        // 只认房主：每个真人客户端都在本地跑同一套飞机时间轴 + rand()，双人局两个客户端会各发一份
        // op 132，都受理就会一次飞机双倍空投（真端只有一个权威来源）。
        val host = hostClientProvider()
        if (host !== client) {
            Logger.debug("[BattleSession] op132 来自非房主连接, 忽略 (房主=${host?.playerId})")
            return 0
        }

        val now = nowMs()
        val accepted = targets.filter { target ->
            BattleAttrCatalog.itemSpec(target.itemType) != null && isAirplaneDropCellFree(target.row, target.col)
        }
        if (accepted.size != targets.size) {
            Logger.debug("[BattleSession] op132 空投: ${targets.size - accepted.size} 件非法道具/占格, 丢弃")
        }
        if (accepted.isEmpty()) return 0

        // 逐件分配动态序号并登记棋盘；只有登记成功的才进 op172 条目（客户端按条目落地）。
        val entries = accepted.mapNotNull { target ->
            val seq = allocateDynamicItemSeq()
            if (!sim.board.addGroundItem(seq, target.row, target.col, target.itemType, now)) return@mapNotNull null
            MapEventEntry(
                itemType = target.itemType,
                itemSeq = seq,
                dropRow = target.row,
                dropCol = target.col,
            )
        }
        if (entries.isEmpty()) return 0
        // 第一条条目的 row 同时是起飞高度（40*row-40），升序排让飞机走最高的那行。
        val ordered = entries.sortedBy { it.dropRow }

        // 一条条目 = 一件道具：客户端鸟飞过该列时自己落地。整房广播，全员看到同一架飞机。
        broadcast(
            MapEventSync(
                sessionA = sessionA,
                themeId = themeId,
                eventId = AIRPLANE_EVENT_ID,
                // CGameClock 的時鐘基準必須與 op 136 完全一致；客戶端 0x00533DCC 會反減回去。
                timeMs = gameClockBaseMs + (now - matchStartTimeMs).toInt(),
                entries = ordered,
            )
        )
        Logger.debug(
            "[BattleSession] 飞机空投 ${ordered.size} 件 → S→C op172(" +
                "条目=${ordered.joinToString { "${it.itemType}#${it.itemSeq}@(${it.dropRow},${it.dropCol})" }})"
        )
        return ordered.size
    }

    /** 对齐客户端 `sub_56133D(map, row, col, 1, 0)`：地板、无方块、无地面道具、无地面障碍。 */
    private fun isAirplaneDropCellFree(row: Int, col: Int): Boolean =
        sim.board.inBounds(row, col) &&
            sim.board.isWalkable(row, col) &&
            sim.board.itemSeqAt(row, col) < 0 &&
            sim.board.obstacleTypeAt(row, col) < 0

    // 完全相同的推箱动作 (同 boxSeq + 同 src/dst) 在 [BattleConfig.movableBoxDedupeWindowMs] 窗口内只广播一次。
    //
    // 去重是必须的: 客户端 0x0054CABA 之后进入 0x5393C2 的待确认队列, OnTick (0x0053A700)
    // 每帧检查、重试计数 > 5 就把**同一个动作**再发一次。而客户端 0x565CE0 会先校验
    // "箱子此刻仍在 (gridX,gridY)" —— 同一个 src→dst 广播第二次必然校验失败, 各客户端会
    // 触发 0x549C35 往服务端回 C→S op 149 回滚上报。
    // 但窗口必须有限: 万一一端的箱子因为漏包/校验失败没动, 玩家再推一次时必须能重播自愈,
    // 否则那个箱子会永久卡死。窗口取 400ms, 远大于一次重发周期(帧级), 又短于人的连点间隔。
    // 箱子被推回去再推回来时 src/dst 都不同, 不会被误判成重复。
    // 返回是否真的广播了 (重复上报不广播, 便于测试/调试)。
    fun onMovableBoxPush(
        boxSeq: Int,
        gridX: Int,
        gridY: Int,
        targetX: Int,
        targetY: Int,
        slotId: Int
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed) return false
        // boxSeq/末尾字节都是 E1/E2 原样字段, 只做宽度兜底, 不做语义过滤:
        // 末尾字节是客户端 CGameMsgCache 待确认队列下标, 收到的这一端 (0x565CE0 第 6 参数) 并不使用,
        // 过滤掉反而可能让某些槽位的推箱永远不生效。
        if (boxSeq !in 0..0xFFFF || slotId !in 0..0xFF) return false

        val now = nowMs()
        val next = MovableBoxState(gridX, gridY, targetX, targetY, slotId)
        val prev = movableBoxes[boxSeq]
        if (prev == next && now - (movableBoxSentAt[boxSeq] ?: 0L) < config.movableBoxDedupeWindowMs) {
            return false
        }
        movableBoxes[boxSeq] = next
        movableBoxSentAt[boxSeq] = now
        val slideUntil = if (sim.config.boxSlideMs > 0L) now + sim.config.boxSlideMs else 0L
        sim.onBoxMoved(
            fromRow = gridX,
            fromCol = gridY,
            toRow = targetX,
            toCol = targetY,
            slideUntilMs = slideUntil,
            explicitBoxSeq = boxSeq,
        )

        // 广播给所有客户端(含推箱者本人): 推箱者自己也需要这一包才会看到箱子动
        broadcast(MovableBoxMove(boxSeq, gridX, gridY, targetX, targetY, slotId))
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op142] +${elapsedAuditMs(now)}ms 推箱广播: slot=$slotId boxSeq=$boxSeq " +
                    "($gridX,$gridY)->($targetX,$targetY)"
            )
        }
        return true
    }

    fun movableBoxState(boxSeq: Int): MovableBoxState? = movableBoxes[boxSeq]

    // ---- C→S op 124 电钻 (Drill) → S→C op 156 DrillResult 回显 ----
    // 客户端用道具「电钻」时 服务端必须把这条请求**原样回放给所有人, 含使用者本人**, 否则谁也不会看到方块消失。
    //
    //   · 槽位进 packet 的高 4 位, 越界 (>=8) 会让客户端 0x533D5C 取到野 bomber, 必须丢;
    //   · 坐标越界时客户端 0x55EAC3 会整包丢弃, 发了也是白发, 直接不发。
    // 不做去重: op 124 是按键一次发一次 (直发, 不走 CGameMsgCache 待确认队列), 不存在帧级重发。
    fun onDrill(gridX: Int, gridY: Int, slotId: Int, action: Int): Boolean {
        assertInEventLoop()
        if (isDestroyed) return false
        if (slotId !in slotStates.indices) {
            if (debugMode) Logger.debug("[BattleSession] op124 电钻: 非法槽位 slot=$slotId, 丢弃")
            return false
        }
        if (!sim.board.inBounds(gridX, gridY)) {
            if (debugMode) Logger.debug("[BattleSession] op124 电钻: 坐标越界 ($gridX,$gridY), 丢弃")
            return false
        }

        sim.onDrill(row = gridX, col = gridY, nowMs = nowMs())
        if (debugMode) markDestroyedBoxCell(gridX, gridY)
        broadcast(DrillResult(gridX, gridY, slotId, action))
        if (debugMode) {
            Logger.debug(
                "[BattleSession] 电钻 slot=$slotId grid=($gridX,$gridY) dir=$action" +
                    " | 已广播 S→C op156"
            )
        }
        return true
    }

    // 返回是否真的广播了 (重复上报不广播, 便于测试/调试)。
    fun onBombMove(
        slotId: Int,
        kind: Int,
        bombId: Int,
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        moveDuration: Int
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed) return false
        val now = nowMs()
        val next = BombMoveState(kind, bombId, fromX, fromY, toX, toY)
        val prev = bombMoves[bombId]
        if (prev == next && now - (bombMoveSentAt[bombId] ?: 0L) < config.bombMoveDedupeWindowMs) {
            return false
        }
        sim.syncClock(now)

        // 更新服务端水泡状态: 滑行期间暂停倒计时, 到点后由 BattleSimulation.advanceBombs 续 2s 再引爆；
        // 直线滑行踢泡 (kind in 4..7)：
        //   1) 若途经固定钉子格，截断落点至首个钉子格并按比例缩放耗时（对齐 CA.exe sub_459C69）；
        //   2) 否则若落点前方紧邻钉柱（PinPillar）带钉面，在落点（柱前一格）到期立即引爆（对齐 CA.exe sub_560935）。
        var simToRow = toX
        var simToCol = toY
        var simDurationMs = moveDuration.toLong()
        var landingFuseMsOverride = -1L
        var detonatesOnPinPillar = false
        if (kind in 4..7) {
            val hitPacked = sim.board.findFirstPinTileOnRay(fromX, fromY, toX, toY)
            if (hitPacked >= 0) {
                val pinRow = hitPacked ushr 16
                val pinCol = hitPacked and 0xFFFF
                val totalSteps = kotlin.math.max(kotlin.math.abs(toX - fromX), kotlin.math.abs(toY - fromY)).coerceAtLeast(1)
                val hitSteps = kotlin.math.max(kotlin.math.abs(pinRow - fromX), kotlin.math.abs(pinCol - fromY))
                simToRow = pinRow
                simToCol = pinCol
                simDurationMs = moveDuration.toLong().coerceAtLeast(0L) * hitSteps / totalSteps
            } else if ((toX != fromX || toY != fromY) && sim.board.isPinPillarAhead(toX, toY, kind - 4)) {
                simDurationMs = (BattleSimulation.estimateClientBombSlideMs(fromX, fromY, toX, toY) +
                    LAUNCHED_BOMB_PIN_FALLBACK_MARGIN_MS).coerceAtLeast(SimConfig.CLIENT_TICK_MS)
                landingFuseMsOverride = 0L
                detonatesOnPinPillar = true
            }
        }
        // 服务端水泡已过期或已被提前移除（如飞镖延时引爆期间）时不得广播 op 141，
        // 否则迟到的踢泡包会把客户端水泡重新打回 +192=0，导致紧随其后的 state=0 引爆失效。
        if (!sim.moveBomb(
                bombId = bombId,
                toRow = simToRow,
                toCol = simToCol,
                moveDurationMs = simDurationMs,
                nowMs = now,
                landingFuseMsOverride = landingFuseMsOverride,
                detonatesOnPinPillar = detonatesOnPinPillar,
            )
        ) {
            return false
        }
        bombMoves[bombId] = next
        bombMoveSentAt[bombId] = now

        // 回显 = op 107 前 7 字节原样 (action = kind, 4..7 滑行 / 0..3 抛掷)。
        // oldX/oldY 传 from: 客户端 0x54BDEA 只用 oldX 与 bomb+0x9C 做校验, 不符也照常执行。
        broadcast(
            BombKickThrow(
                slotId = slotId,
                bombId = bombId,
                x = toX,
                y = toY,
                oldX = fromX,
                oldY = fromY,
                action = kind
            )
        )
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op141] +${elapsedAuditMs(now)}ms 踢/抛水泡广播: slot=$slotId bombId=$bombId " +
                    "kind=$kind ($fromX,$fromY)->($toX,$toY) dur=${moveDuration}ms"
            )
        }
        return true
    }

    fun bombMoveState(bombId: Int): BombMoveState? = bombMoves[bombId]

    // ---- C→S op 108 对象命中上报 → S→C op138 SetBombState(state=0) 引爆  ----
    //
    // 客户端两类触发均共用同一 6B 结构: E2(targetObjectId) E1(gridX) E1(gridY) E2(delayMs):
    //   1) 飞镖 (CGODart, sub_465EC8): 客户端不会本地引爆，必须等服务端下发
    //      S→C op138 0x005481BD → 0x00534B18 → 0x00534338 (按 bombId 找水泡) → 0x00565E9F 引爆。
    //      delayMs = 1200*射程px/1000 - 2*ping（贴脸射出可能钳位为 0）。
    //   2) 水泡本地早爆 (CGOBomb::Update sub_45A633 命中图钉/连锁火焰/发射泡落地邻火):
    //      发 op108 (delayMs = 0) 后立即本地引爆 (bomb+8 置 0)，并把 bomb+240 置 1 锁住
    //      CBombBag::AllocBomb (sub_44C056) 槽位；客户端唯一正常的解锁路径就是收到服务端回发的
    //      S→C op138 state=0 (sub_534B18 第一步清 bomb+240，第二步见 bomb+8==0 直接 return 0 不重复引爆)。
    //      因此无论 delayMs > 0 还是 delayMs == 0，都必须向全体客户端（含发送者本人）广播 op138 state=0！
    //
    // 关于 targetObjectId: sub_44B67A(obj+144) 对于已确认水泡就是 op139 回填进 bomb+144 的 bombId
    // (未确认泡为 0xFFFF)
    // 查找策略:
    //   1) targetObjectId != 0xFFFF 时先按 id == targetObjectId 精确匹配活跃水泡；
    //   2) 未命中时 (例如 op 139 尚未回填前的 0xFFFF 未确认泡本地早爆), 再按 (gridX, gridY) 兜底。
    // · 找到后立刻从 bombs 移除并取消未到点的落地激活排程 (launchedBombActivations)，
    //   既对重复上报去重，也防止 onTick 2.8s 到期再广播一次或补发 state=1。
    // 延时上限见 [BattleConfig.dartDetonationMaxDelayMs]。
    /**
     * @return 是否真的引爆了一颗水泡 (重复上报 / 命中格无泡都返回 false)。
     * @param broadcast false = 只改服务端状态, 供单元测试使用, 不排程广播。
     */
    fun onBombHit(
        targetObjectId: Int,
        gridX: Int,
        gridY: Int,
        delayMs: Int,
        broadcast: Boolean = true
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed) return false
        if (!sim.board.inBounds(gridX, gridY)) return false

        val bomb = sim.removeBombByIdOrCell(targetObjectId, gridX, gridY)
        if (bomb == null) {
            if (debugMode) {
                val known = buildString {
                    for (i in 0 until sim.activeBombCount) {
                        val b = sim.activeBombAt(i)
                        if (i > 0) append(", ")
                        append("id=").append(b.id).append("@(").append(b.gridRow).append(',').append(b.gridCol).append(')')
                    }
                }
                Logger.debug(
                    "[BattleSession] op108 hit -> no bomb at ($gridX,$gridY) objId=$targetObjectId " +
                        "delay=${delayMs}ms bombs=[$known]"
                )
            }
            return false
        }
        untrackClientBombToken(bomb.id)
        // 滑行中水泡或尚未激活的发射泡在客户端均处于 +192=0，飞镖命中或贴钉子踢泡发 op 108 时
        // 客户端并未本地引爆，必须先于 state=0 补发 state=1（若客户端已本地早爆置 bomb+8=0，sub_534B18 会安全忽略）。
        val needsActivationBeforeDetonation = bomb.isMoving || bomb.activateAtMs > 0L

        val delay = delayMs.toLong().coerceIn(0, config.dartDetonationMaxDelayMs)
        dartDetonations[bomb.id] = DartDetonation(
            bomb.id, targetObjectId, gridX, gridY, delayMs
        )

        if (debugMode) {
            Logger.debug(
                "[BattleSession] op108 hit -> detonate bomb=${bomb.id} grid=($gridX,$gridY) " +
                    "objId=$targetObjectId delay=${delay}ms"
            )
        }

        if (broadcast) {
            val packet = SetBombState(bomb.id, state = 0)
            if (delay == 0L) {
                if (needsActivationBeforeDetonation) {
                    broadcast(SetBombState(bomb.id, state = 1))
                }
                broadcast(packet)
                explodeBombWithAudit(bomb.id, bomb.ownerSlotId, bomb.gridRow, bomb.gridCol, bomb.power, "op108_immediate")
            } else {
                var scheduled: ScheduledFuture<*>? = null
                scheduled = executor.schedule({
                    scheduled?.let { dartDetonationFutures.remove(it) }
                    if (isDestroyed) return@schedule
                    if (needsActivationBeforeDetonation) {
                        broadcast(SetBombState(bomb.id, state = 1))
                    }
                    broadcast(packet)
                    explodeBombWithAudit(
                        bomb.id,
                        bomb.ownerSlotId,
                        bomb.gridRow,
                        bomb.gridCol,
                        bomb.power,
                        "op108_delay_${delay}ms",
                    )
                }, delay, TimeUnit.MILLISECONDS)
                dartDetonationFutures.add(scheduled)
            }
        }
        return true
    }

    private fun explodeBombWithAudit(
        bombId: Int,
        ownerSlotId: Int,
        row: Int,
        col: Int,
        power: Int,
        reason: String,
    ) {
        val now = nowMs()
        val seedAudit = if (debugMode) BombExplosionAudit(bombId, ownerSlotId, row, col, power) else null
        runBombPhase(now, auditLabel = "$reason 广播引爆", seedAudit = seedAudit) { sink ->
            sim.explodeAt(
                centerRow = row,
                centerCol = col,
                power = power,
                nowMs = now,
                ownerSlotId = ownerSlotId,
                sink = sink,
                applyChain = true,
            )
        }
    }

    fun dartDetonationState(bombId: Int): DartDetonation? = dartDetonations[bombId]

    /**
     * 处理 `C→S op 154 action=1`（`CA.exe 0x0046D546 / 0x0053DD08` 客户端本地主泡早爆与连锁爆泡 token 上报）。
     * 正常同步下目标泡已被 `onBombHit` 或 `onTick` 连锁移除，直接跳过；
     * 若因地形/时序漂移仍在服务端存活，则打告警日志并同步移除、广播 `S→C op 138`，避免滞留成幽灵泡在 2.8s 到期时误炸新泡。
     */
    fun onClientBombExplodedReport(slotId: Int, bombToken: Int, broadcast: Boolean = true): Boolean {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING) return false
        val key = bombTokenKey(slotId, bombToken)
        val bombId = bombIdByClientToken.remove(key) ?: return false
        clientTokenByBombId.remove(bombId)
        val bomb = sim.removeBombByIdOrCell(bombId, row = -1, col = -1) ?: return false
        val needsActivationBeforeDetonation = bomb.isMoving || bomb.activateAtMs > 0L
        val now = nowMs()
        Logger.warn(
            "[BattleAudit][op154:1] +${elapsedAuditMs(now)}ms 客户端已爆但服务端残留水泡，执行同步清理: " +
                "slot=$slotId token=$bombToken bombId=${bomb.id} grid=(${bomb.gridRow},${bomb.gridCol})"
        )
        if (broadcast) {
            if (needsActivationBeforeDetonation) {
                broadcast(SetBombState(bomb.id, state = 1))
            }
            broadcast(SetBombState(bomb.id, state = 0))
            explodeBombWithAudit(
                bomb.id,
                bomb.ownerSlotId,
                bomb.gridRow,
                bomb.gridCol,
                bomb.power,
                "op154_action1_sync",
            )
        }
        return true
    }

    private fun bombTokenKey(slotId: Int, bombToken: Int): Long =
        ((slotId.toLong() and 0xFFFFL) shl 32) or (bombToken.toLong() and 0xFFFFFFFFL)

    private fun trackClientBombToken(slotId: Int, bombToken: Int, bombId: Int) {
        val key = bombTokenKey(slotId, bombToken)
        bombIdByClientToken.put(key, bombId)?.let { prevBombId ->
            if (prevBombId != bombId) clientTokenByBombId.remove(prevBombId)
        }
        clientTokenByBombId.put(bombId, key)?.let { prevKey ->
            if (prevKey != key && bombIdByClientToken[prevKey] == bombId) {
                bombIdByClientToken.remove(prevKey)
            }
        }
    }

    private fun untrackClientBombToken(bombId: Int) {
        val key = clientTokenByBombId.remove(bombId) ?: return
        if (bombIdByClientToken[key] == bombId) {
            bombIdByClientToken.remove(key)
        }
    }

    // 角色死亡上报处理 (C→S op 154 action=5 -> CA.exe 0x0046DB1D CGOGameBomber::OnDie)
    //
    //   这条上报只对**真人玩家**成立 —— 0x46DB01 处先调 0x45FBD3,
    //   其判据是 `0 <= bomber+0x4D0 < 2`, 而 `+0x4D0` 是调试串 0x892838 "m_selfidx = " 所指的
    //   **网络玩家序号** (相邻的 +0x4DC 是 "m_faislot", AI 槽号)。AI 的 m_selfidx 恒为 -1
    //   (bomber 初始化 0x4680xx 置 -1, 只有真人在 0x639FE3 循环里经 0x45FDDD 赋 0/1),
    //   所以**杀光 AI 时一个 action=5 都不会来**。整段实战日志 (1510 行 / 72 个 op154) 里
    //   action 只有 4 / 1 / 0, 没有 2 / 3 / 5, 也印证了这点。
    //   → 「玩家赢」必须靠 [onLastTeamStanding] (op112 action=0x60); 这里保留 action=5 是为了
    //     处理玩家自己阵亡 (以及将来真正的多真人房)。
    //
    // 结算判定规则
    //   客户端只是把每个阵亡的 bomber 转发给服务端, 自身没有任何"敌人清空"判定, 全部依赖服务端下令。
    //   于是「杀光全部 AI」之后对局永远不会结束。现在按 [BattleSlotState.matchState] 统计双方存活人数,
    //   任意一方全灭即结束对局:
    //     · 双方同时全灭            → 平局 (DRAW, winnerTeam = 0xFF)
    //     · 人类全灭 && AI 存活     → AI 胜 (winnerTeam = 1, 胜利者取一个仍活着的 AI 槽位)
    //     · AI 全灭 && 人类存活     → 人类胜 (winnerTeam = 0, 胜利者取玩家槽位)
    //   结算包延迟 [BattleConfig.gameOverDelayMs] 下发: 客户端要先播完阵亡动画;
    //   在缓冲期内若另一方也全灭则升级为平局。
    //   顺序 op 169 InitGameResult → op 150 GameResult（缺 169/150 不弹结算窗）。
    fun onBomberDie(slotId: Int, killerSlotId: Int = -1) {
        assertInEventLoop()
        if (monster?.isTransitioningOrLoading == true) return
        if (slotId !in slotStates.indices) return
        if (phase != Phase.RUNNING || resultDispatched) return
        // 只有"参战且存活"的槽位才接受阵亡上报（由 sim.killActor 统一执行幂等守卫并置死、清受困）:
        //   · DEAD         → 重复上报 (CGameMsgCache 重发 / 抓包残流 / 连续两次上报), 忽略
        //   · OUT_OF_MATCH → 空槽的错位/迟到上报, 忽略, 绝不能给没有 bomber 的槽位发 op 159
        if (!sim.killActor(slotId, killerSlotId = killerSlotId, sink = null)) return
        onSimActorDied(slotId, killerSlotId = killerSlotId)
    }

    /**
     * 处理已由 [sim.killActor] 完成置死的槽位：广播阵亡包（op 159 + op 146 state=4/5）并触发胜负判定。
     * 由外部死亡上报 [onBomberDie] 与 [BotBattleRunner] 仿真事件回调共用，避免回调重入命中存活守卫。
     */
    internal fun onSimActorDied(slotId: Int, killerSlotId: Int = -1) {
        assertInEventLoop()
        if (isDestroyed || monster?.isTransitioningOrLoading == true) return
        if (slotId !in slotStates.indices) return
        if (phase != Phase.RUNNING || resultDispatched) return
        val slot = slotStates[slotId]
        val drops = sim.drainDeathDrops(slotId)

        // 阵亡广播 = 两条包配合:
        //   1) S→C op159 BomberDie(slot) —— 客户端 0x0054C378: 置状态 17、清队伍桶、
        //      播 0x37（实测这声听不见，所以**光发它等于没声音**）；
        //   2) ServerBot / 已通过 UDP 上报过实时像素坐标的 Human：
        //        有爆落道具时发 S→C op146 state=4 [BomberDeathDrop]（0x54DF68: 设坐标 + 非本机槽摘除 +
        //        将吃过的道具从死者坐标抛向空地板格 + 0x2A 死亡音 + 刷 UI）；
        //        无爆落道具时发 S→C op146 state=5 [BomberDeathList]（0x54E0B8: 摘除Bomber + 刷 UI + 0x2A）。
        //      ClientAi 或未启用 UDP 实时上报的 Human（如本地 AI / 练习模式）：
        //        永远发 op146 state=5 [BomberDeathList]（带 9999 哨兵坐标，防止客户端 0x54DF68 瞬移），
        //        爆落道具改用 op295 [DynamicItemDrop] 下发（sourceX/Y 取落点格中心）。
        //   顺序必须先 159 再 146：146 会把 bomber 摘掉，之后再发 159 会因 `[bomber+8]==0` 提前返回。
        broadcast(BomberDie(slotId))
        val hasRealtimePos = when (slot.actor) {
            is BattleActor.ServerBot -> true
            is BattleActor.Human -> slot.hasUdpPose
            is BattleActor.ClientAi, BattleActor.None -> false
        }
        if (drops.isEmpty()) {
            broadcast(BomberDeathList(listOf(slotId), headerSlot = slotId))
        } else if (!hasRealtimePos) {
            broadcast(BomberDeathList(listOf(slotId), headerSlot = slotId))
            for (drop in drops) {
                broadcast(
                    DynamicItemDrop(
                        itemId = drop.itemType,
                        sourceX = drop.col * SimConfig.CELL_PX + SimConfig.CELL_PX / 2,
                        sourceY = drop.row * SimConfig.CELL_PX + SimConfig.CELL_PX - 1,
                        drops = listOf(ItemDropEntry(itemSeq = drop.itemSeq, row = drop.row, col = drop.col)),
                    )
                )
            }
        } else {
            val (dropX, dropY) = resolveDeathPixel(slot, slotId)
            broadcast(
                BomberDeathDrop(
                    slotId = slotId,
                    x = dropX,
                    y = dropY,
                    killerSlot = killerSlotId,
                    drops = drops.map { ItemDropEntry(itemSeq = it.itemSeq, row = it.row, col = it.col) },
                )
            )
        }
        val actorLabel = when (slot.actor) {
            is BattleActor.Human -> "人类"
            is BattleActor.ServerBot -> "PvP-Bot"
            is BattleActor.ClientAi -> "客户端AI"
            BattleActor.None -> "空槽"
        }
        val aliveTeams = slotStates.filter { it.hasSeat && it.isAlive }
            .groupBy { it.teamId }
            .mapValues { (_, list) -> list.map { it.slotId } }
        val dropDesc = if (drops.isEmpty()) "" else " | 爆落=${drops.size}件"
        val killRecord = scoreboard.recordDeath(victimSlot = slotId, killerSlot = killerSlotId, slots = slotStates)
        val killDesc = if (killRecord.effectiveKillerSlot >= 0) {
            " | killer=${killRecord.effectiveKillerSlot}(kills=${killRecord.killerKills})"
        } else {
            ""
        }
        Logger.info("[BattleSession] BomberDie slot=$slotId ($actorLabel, team=${slot.teamId})$killDesc | 存活阵营=$aliveTeams$dropDesc")

        val survivalCtrl = survival
        if (survivalCtrl != null) {
            survivalCtrl.onActorDied(killRecord = killRecord, nowMs = nowMs())
            return
        }

        finishMatchIfDecided()
    }

    private fun resolveDeathPixel(slot: BattleSlotState, slotId: Int): Pair<Int, Int> {
        if (slot.posX > 0 || slot.posY > 0) return slot.posX to slot.posY
        if (sim.board.inBounds(slot.gridX, slot.gridY)) {
            return (slot.gridY * SimConfig.CELL_PX) to (slot.gridX * SimConfig.CELL_PX + SimConfig.CELL_PX - 1)
        }
        return SimConfig.defaultSpawnPixel(slotId)
    }

    fun onLastTeamStanding(slotId: Int) {
        assertInEventLoop()
        // 怪物模式（Mode 14）与 Revival 模式（Mode 10）均不走客户端"只剩一队"淘汰结算
        if (monster != null || survival != null) return
        if (slotId !in slotStates.indices) return
        if (phase != Phase.RUNNING || gameOverSent) return

        // 单座位房 (1 人无对手) 客户端从第一帧就会满足"只剩一队", 那不是胜负而是没对手;
        // 真正参战的房间至少要有两个座位
        if (activeSlotCount < 2) return

        val winner = slotStates[slotId]
        // 空槽上报丢弃: 客户端只会替参战存活槽位发这个包
        if (!winner.hasSeat) return

        val winnerTeam = winner.teamId
        // 落败阵营一律补记 DEAD, 让 matchState 与服务端认知一致
        slotStates.forEach { s ->
            if (s.hasSeat && s.teamId != winnerTeam) {
                s.matchState = SlotMatchState.DEAD
                s.isTrapped = false
                s.trappedUntilMs = 0L
            }
        }

        // action=0x60 是每帧重发的, 这里靠 gameOverSent 去重
        emitMatchResult(
            outcome = MatchOutcome.TeamWin(winnerTeam),
            winnerSlot = slotId,
            trigger = MatchEndTrigger.LAST_TEAM_STANDING
        )
    }

    /** 对局超时（默认 3 分钟 = 180,000ms，怪物/Revival 模式默认 120,000ms）：普通/练习判平局，怪物模式判失败，Revival 按击杀数判胜负。 */
    fun onMatchTimeout() {
        assertInEventLoop()
        if (phase != Phase.RUNNING || gameOverSent) return
        if (monster?.isTransitioningOrLoading == true) return
        val timeoutOutcome: MatchOutcome = when {
            monster != null -> MatchOutcome.TeamWin(WINNER_TEAM_AI)
            survival != null -> survival!!.resolveTimeoutOutcome()
            else -> MatchOutcome.Draw
        }
        emitMatchResult(
            outcome = timeoutOutcome,
            winnerSlot = -1,
            trigger = MatchEndTrigger.TIMEOUT,
            detail = "对局超时(${config.sim.matchTimeoutMs}ms)"
        )
    }

    /** 响应客户端 `C→S op 144 (SurvivalReviveReq)`，完成 Revival 模式本机玩家复活。 */
    fun onSurvivalClientRevived(slotId: Int): Boolean {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return false
        return survival?.onClientReviveAck(slotId, nowMs()) ?: false
    }

    /**
     * 统一按阵营 (`teamId`) 统计存活方，适用于练习房、激战模式、普通 PvP（组队/混战）与怪物模式：
     * - 多阵营对抗（`allTeams.size >= 2`）：剩 1 队 → 该队胜；剩 0 队 → 平局（缓冲期内双方同灭自动升级为平局）；
     * - 单阵营对局（`allTeams.size == 1`，如怪物模式/纯单人房）：全灭 → `TeamWin(WINNER_TEAM_AI)`，否则继续。
     */
    private fun finishMatchIfDecided() {
        if (phase != Phase.RUNNING || resultDispatched) return

        val seated = slotStates.filter { it.hasSeat }
        if (seated.isEmpty()) return

        val allTeams = seated.map { it.teamId }.distinct()
        val aliveByTeam = seated.filter { it.isAlive }.groupBy { it.teamId }

        val outcome: MatchOutcome
        val winnerSlot: Int
        if (allTeams.size <= 1) {
            // 单阵营（怪物模式或无对手单人房）：只有全灭才结算失败
            if (aliveByTeam.isNotEmpty()) return
            outcome = MatchOutcome.TeamWin(WINNER_TEAM_AI)
            winnerSlot = -1
        } else {
            when (aliveByTeam.size) {
                0 -> {
                    outcome = MatchOutcome.Draw
                    winnerSlot = -1
                }
                1 -> {
                    val (winTeam, survivors) = aliveByTeam.entries.single()
                    outcome = MatchOutcome.TeamWin(winTeam)
                    winnerSlot = survivors.first().slotId
                }
                else -> return // 至少还有两支队伍存活，继续打
            }
        }

        if (!gameOverSent) {
            emitMatchResult(
                outcome = outcome,
                winnerSlot = winnerSlot,
                trigger = MatchEndTrigger.DEATH_REPORT,
                detail = "存活阵营=${aliveByTeam.mapValues { (_, v) -> v.map { it.slotId } }}"
            )
        } else if (pendingTrigger == MatchEndTrigger.DEATH_REPORT && outcome == MatchOutcome.Draw) {
            // 在 gameOverDelayMs 动画缓冲期内另一阵营也全灭（同炸弹/同帧双灭），由单方胜负升级为平局
            pendingOutcome = MatchOutcome.Draw
            Logger.info("[BattleSession] 双方同时全灭，结算结果升级为平局")
        }
    }

    private fun emitMatchResult(
        outcome: MatchOutcome,
        winnerSlot: Int,
        trigger: MatchEndTrigger,
        detail: String = ""
    ) {
        if (phase != Phase.RUNNING || gameOverSent) return
        gameOverSent = true
        pendingOutcome = outcome
        pendingTrigger = trigger

        val outcomeLabel = when (outcome) {
            is MatchOutcome.TeamWin -> "阵营 ${outcome.teamId} 胜"
            MatchOutcome.Draw -> "平局"
        }
        Logger.info(
            "[BattleSession] 对局结束: $outcomeLabel" +
                " | winnerSlot=$winnerSlot" + (if (detail.isEmpty()) "" else " | $detail")
        )

        gameOverFuture = executor.schedule({
            if (phase == Phase.DESTROYED || resultDispatched) return@schedule
            resultDispatched = true
            phase = Phase.RESULT_DISPATCHED
            val finalOutcome = pendingOutcome ?: outcome
            val settlement = onMatchFinished(finalOutcome)
            val missionClear = trigger == MatchEndTrigger.MONSTER_CLEAR &&
                finalOutcome is MatchOutcome.TeamWin && finalOutcome.teamId == WINNER_TEAM_HUMAN
            broadcast(
                InitGameResult(mode = 0, mapId = 0),
                buildGameResultPacket(
                    outcome = finalOutcome,
                    settlement = settlement,
                    delayMs = 2000,
                    missionClear = missionClear,
                )
            )
            // 结算后停掉对局主循环 (水泡倒计时), 与客户端离开棋盘同步
            stopSimulation()
            // ⚠️ 结果窗弹出 ≠ 对局结束: 客户端没有任何本地超时会把结果窗关掉
            // (op150 的 delayMs 只决定「多久后弹窗」, 见 packet/room/BackToRoom.kt)。
            // 必须由服务端补一条 S→C op 155, 客户端才会拆掉 CGameStage 回到 stage 12 房间。
            // resultReturnDelayMs < 0 = 关闭自动回房 (由测试/调试手动触发)。
            if (config.resultReturnDelayMs >= 0L && !isDestroyed) {
                backToRoomFuture = executor.schedule(
                    { if (!isDestroyed) onReturnToRoom(this) },
                    config.resultReturnDelayMs,
                    TimeUnit.MILLISECONDS
                )
            }
        }, config.sim.gameOverDelayMs, TimeUnit.MILLISECONDS)
    }

    /** 抢占本局回房发送权（避免自动定时回房与手动触发重发）。 */
    internal fun claimBackToRoom(force: Boolean): Boolean {
        assertInEventLoop()
        if (phase == Phase.DESTROYED) return false
        if (backSent && !force) return false
        backSent = true
        return true
    }

    /**
     * 调试专用：只广播 S→C op159 [BomberDie]，**不改** `matchState`、**不触发**结算。
     *
     * 用途：验证"op159 到底会不会让客户端播死亡音效 / 进入状态 17"。
     * 对局中在聊天框输入 `!die <slot>` 即可触发（见 handler/ChatMsgReq.kt，仅 debugMode；
     * 前缀不能是 `/`，`/` 开头的整行会被客户端命令表吃掉，op 18 根本不会发出）。
     */
    fun debugBroadcastBomberDie(slotId: Int) {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return
        Logger.debug("[BattleSession][debug] 手动广播 BomberDie slot=$slotId")
        broadcast(BomberDie(slotId))
    }

    /**
     * 广播 S→C op 146 [SetBomberState]：局内 bomber 事件伞（详见 packet/room/SetBomberState.kt）。
     *
     * 已知 state（全部反汇编 + 实机验证）：
     *   · 2  = **困住**（气泡），必须带目标当前坐标，见 [trapBomber]
     *   · 3  = 被救脱困（需要坐标 + grantInvuln 标志，非 saverSlot），见 [freeBomber]
     *   · 5  = **死亡名单**（官方服务端的同一条消息，见 [broadcastDeathList]）
     *   · 9  = 护盾/暂时无敌；10 = 护盾被打破（音效 0x87）
     *   · 12 = 脱困但不改坐标（角色留在原地）
     *   · 13 = 复活卡特效（对别人使用）
     *
     * 调试入口：聊天框 `st <state> <slot> [x y]`（仅 debugMode）。**没有自动调用点**。
     */
    fun setBomberState(slotId: Int, state: Int, x: Int = 0, y: Int = 0, grantInvuln: Boolean? = null) {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return
        if (!slotStates[slotId].hasSeat) return
        broadcast(SetBomberState(slotId, state, x, y, grantInvuln))
        Logger.debug(
            "[BattleSession] SetBomberState slot=$slotId state=$state x=$x y=$y" +
                if (grantInvuln != null) " grantInvuln=$grantInvuln" else ""
        )
    }

    /**
     * 把某个槽位的 bomber 装进泡泡（op146 state 2，客户端 0x54DEE5）。
     *
     * ⚠️ 必须传目标**当前坐标**：state 2 的第一步就是 `vt[0x64](x, y)` 设位置，
     *    传 0,0 会把角色瞬移到地图左上角（实测"发完 trap 人物就不见了"）。
     *    坐标的唯一来源是 C→S op112 上报后由 [updateSlotGrid] 记下的 [BattleSlotState.gridX]/[gridY]
     *    （AI 也有，客户端会替它发）；本函数不会自动取用，调用方必须显式传入。
     *
     * ⚠️ 只发 state 2 就够：实测再补 state 9 只会让目标套上护盾（见 [setBomberState]），
     *    并不会让"撞上去"变成破泡。客户端的破泡分支判的是 `0x45D15B` = `[+0x2AB8] >= 0`，
     *    而 `+0x2AB8` 是**护盾计时**（0x45E923 / 0x45E998），不是被困计时。
     *
     * @param x/y 显式坐标；未知时拒绝下发（宁可不动也不能瞬移）。
     * @return 是否真的发出了包
     */
    fun trapBomber(slotId: Int, x: Int = -1, y: Int = -1): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        val slot = slotStates[slotId]
        if (!slot.hasSeat) return false
        if (x < 0 || y < 0) {
            Logger.warn("[BattleSession] 无法困住 slot=$slotId: 没有坐标")
            return false
        }
        broadcast(SetBomberState(slotId, BOMBER_STATE_TRAPPED, x, y))
        Logger.debug("[BattleSession] 困住 slot=$slotId: state=2 x=$x y=$y")
        return true
    }

    /**
     * 让骑乘中的槽位受击下马（op146 state=1，客户端 `0x54DEAA -> sub_460A4A`），进入 ~50 帧脱骑无敌。
     */
    fun dismountBomber(slotId: Int, x: Int = -1, y: Int = -1): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        val slot = slotStates[slotId]
        if (!slot.hasSeat) return false
        if (x < 0 || y < 0) {
            Logger.warn("[BattleSession] 无法下马 slot=$slotId: 没有坐标")
            return false
        }
        broadcast(SetBomberState(slotId, BOMBER_STATE_DISMOUNT, x, y))
        Logger.debug("[BattleSession] 下马 slot=$slotId: state=1 x=$x y=$y")
        return true
    }

    /**
     * 让某个槽位从泡泡里出来。两种 state：
     *   · 12（默认）= 脱困但不改坐标 —— 实测角色留在原地，最安全（`a2 = 0`）；
     *   · 3（传了 `saverSlot >= 0` 且有坐标）= 脱困并设位置与格子特效（CA.exe `0x54DF1E`），
     *     尾字节写入 [grantInvuln]（`true -> 1` 触发 33 帧 `990ms` 无敌闪烁，`false -> 0` 无无敌），不写 `saverSlot`。
     *
     * @return 是否真的发出了包
     */
    fun freeBomber(
        slotId: Int,
        saverSlot: Int = -1,
        x: Int = -1,
        y: Int = -1,
        grantInvuln: Boolean = false,
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        val slot = slotStates[slotId]
        if (!slot.hasSeat) return false

        if (saverSlot < 0) {
            // 12 = 脱掉气泡但**不改坐标**（角色留在原地）—— 实测最安全。
            // 不要顺手发 state 10：那是"破盾"，会把 target 的护盾（如果有）一起打掉并播 0x87。
            broadcast(SetBomberState(slotId, BOMBER_STATE_FREE))
            Logger.debug("[BattleSession] 脱困 slot=$slotId: state=12")
            return true
        }

        if (x < 0 || y < 0) {
            Logger.warn("[BattleSession] 无法用 state 3 救下 slot=$slotId: 没有坐标, 退回 state 12")
            broadcast(SetBomberState(slotId, BOMBER_STATE_FREE))
            return true
        }
        broadcast(SetBomberState(slotId, BOMBER_STATE_SAVED, x, y, grantInvuln = grantInvuln))
        Logger.debug("[BattleSession] SetBomberState slot=$slotId state=${BOMBER_STATE_SAVED}(被救) x=$x y=$y saver=$saverSlot grantInvuln=$grantInvuln")
        return true
    }

    /**
     * 广播"死亡名单"（op146 state=5）—— 真正用来通知阵亡的消息。
     *
     * 调试入口：聊天框 `!kill <slot>[ <slot>...]`（仅 debugMode）。**没有自动调用点**。
     */
    fun broadcastDeathList(slotIds: List<Int>, debug: Boolean = false) {
        assertInEventLoop()
        if (isDestroyed) return
        val valid = slotIds.filter { it in slotStates.indices && slotStates[it].hasSeat }
        if (valid.isEmpty()) return
        // 通用头指向名单第一个槽：客户端判空在 case5 摘除之前，此刻它一定还在。
        broadcast(BomberDeathList(valid, headerSlot = valid.first()))
        Logger.debug("[BattleSession] BomberDeathList slots=$valid" + (if (debug) " (debug)" else ""))
    }

    /**
     * 把某个已阵亡的槽位拉回场上（S→C op 160 [ReviveBomber] 的入口）。
     *
     * 目前**没有任何调用点**：这是给"复活币"类道具预留的基础设施 —— 客户端侧 0x55345D 会
     * 把 bomber 置活、清掉陷阱/水泡并播状态 43 的复活动作，服务端这里同步自己的 `matchState`，
     * 否则下一次 [finishMatchIfDecided] 仍会把这名玩家算作阵亡。
     *
     * 接入复活币时要补的东西（等 C→S 侧的道具使用包实测后再接）：
     *   1. 道具校验（持有量 / 是否局内 / 是否真死），
     *   2. 扣道具 + 下发对应的背包同步包，
     *   3. 决定复活后的位置/保护期（客户端 0x4606C2 会把位置交还给本地状态机）。
     *
     * @return true 表示确实下线了复活的 160 包
     */
    fun reviveBomber(slotId: Int): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        if (phase != Phase.RUNNING || gameOverSent) return false   // 已经结算, 复活没有意义
        if (!sim.reviveActor(slotId)) return false                 // 空槽或存活槽无法复活
        broadcast(ReviveBomber(slotId))
        Logger.info("[BattleSession] ReviveBomber slot=$slotId")
        return true
    }

    /** 返回指定水泡当前是否仍处于待落地激活状态（由 [BattleSimulation] 按 `activateAtMs` 推进；命中钉子格或钉柱的泡不另排激活）。 */
    fun launchedBombActivationPending(bombId: Int): Boolean {
        val bomb = sim.findBombById(bombId) ?: return false
        return bomb.activateAtMs > 0L && !bomb.detonatesOnPinPillar && !sim.board.isPinTileAt(bomb.gridRow, bomb.gridCol)
    }

    /**
     * 登记坦克发射型水泡（`C→S op 106` `bombFlags & 0x20`）：
     * 射线截断、飞行耗时估算与落地激活状态机（`activateAtMs -> onBombStateChanged(..., 1)`）已统一由
     * [BattleSimulation.registerLaunchedBomb] 管理；在线真人路径仅额外补充 `op 108` 兜底宽限。
     */
    fun addLaunchedBomb(
        slotId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        power: Int = 1,
        clientToken: Int? = null,
        launchDirIndex: Int = -1,
    ): Int {
        assertInEventLoop()
        if (isDestroyed) return -1
        val id = sim.allocateBombId()
        if (id < 0) {
            Logger.warn("[BattleSession] addLaunchedBomb 失败: 无法分配有效 bombId")
            return -1
        }
        sim.syncClock(nowMs())
        val isServerBot = slotStates.getOrNull(slotId)?.actor is BattleActor.ServerBot
        val activationDelayMs = config.sim.launchedBombActivationDelayMs.coerceAtLeast(0L)
        val registered = sim.registerLaunchedBomb(
            bombId = id,
            ownerSlotId = slotId,
            originRow = originRow,
            originCol = originCol,
            landingRow = landingRow,
            landingCol = landingCol,
            power = power,
            totalFuseMs = activationDelayMs + config.sim.defaultLandingFuseMs.coerceAtLeast(0L),
            activationDelayMs = activationDelayMs,
            pinFallbackMarginMs = if (isServerBot) 0L else LAUNCHED_BOMB_PIN_FALLBACK_MARGIN_MS,
            launchDirIndex = launchDirIndex,
        )
        if (registered == null) {
            Logger.warn("[BattleSession] addLaunchedBomb 失败: 仿真内核水泡池已满 (count=${sim.activeBombCount}) id=$id")
            return -1
        }
        if (clientToken != null) {
            trackClientBombToken(slotId, clientToken, id)
        }
        return id
    }

    fun addBomb(
        slotId: Int,
        gridX: Int,
        gridY: Int,
        isSpecial: Boolean = false,
        unk: Int = 0,
        bombId: Int? = null,
        broadcastInitialState: Boolean = true,
        power: Int = 1,
        isRemote: Boolean = false,
        isMoving: Boolean = false,
        fuseMs: Long = config.sim.bombFuseMs,
        landingFuseMs: Long = 2000L,
        clientToken: Int? = null,
    ): Int {
        assertInEventLoop()
        if (isDestroyed) return -1
        val now = nowMs()
        val id = bombId ?: sim.allocateBombId()
        if (id < 0) {
            Logger.warn("[BattleSession] addBomb 失败: 无法分配有效 bombId")
            return -1
        }
        // 遥控水泡 (C→S op 106 bombFlags & 0x40)：挂起自动引信，永不到期，等待客户端按放泡键
        // (CA.exe sub_45EA06 -> sub_46DE5B) 上报 C→S op 108 经 onBombHit 引爆；
        // 例外：落在固定钉子格时 BattleSimulation.addBombInternal 仍把 expireAtMs 置为 nowMs（落钉即爆）。
        val expireAtOverrideMs = if (isRemote) Long.MAX_VALUE else now + fuseMs.coerceAtLeast(0L)
        val registered = sim.registerBomb(
            bombId = id,
            ownerSlotId = slotId,
            row = gridX,
            col = gridY,
            power = power.coerceAtLeast(1),
            fuseMs = fuseMs,
            landingFuseMs = landingFuseMs,
            isMoving = isMoving,
            isRemote = isRemote,
            isSpecial = isSpecial,
            expireAtOverrideMs = expireAtOverrideMs,
        )
        if (registered == null) {
            Logger.warn("[BattleSession] addBomb 失败: 仿真内核水泡池已满 (count=${sim.activeBombCount}) id=$id")
            return -1
        }
        if (clientToken != null) {
            trackClientBombToken(slotId, clientToken, id)
        }
        if (broadcastInitialState && !isDestroyed) {
            broadcast(SetBombState(id, state = 1))
        }
        return id
    }

    fun getBomb(bombId: Int): SimBomb? = sim.findBombById(bombId)?.copy()

    // ========================================================================
    // 服务端 PvP Bot 与局内 UDP 协作接口
    // ========================================================================

    /** 客户端开局出场动画 (CA.exe action=24) 播完并切入待机态 (action=15) 时上报 C→S op 172。 */
    fun onIntroFinished() {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING) return
        botRunner?.unlockIntro(reason = "op172")
    }

    fun onHumanUdpProbe(sender: InetSocketAddress) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING) return
        botRunner?.respondProbes(nowMs())
    }

    /**
     * 更新真人槽位的最新位置快照（经由 `room.post` 串行运行在所属 EventLoop 内，直接写入 [sim] 唯一槽位存储）。
     */
    fun onHumanUdpMove(slotId: Int, posX: Int, posY: Int, action: Int) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING) return
        val state = slotStates.getOrNull(slotId) ?: return
        if (state.actor !is BattleActor.Human) return
        state.hasUdpPose = true
        sim.syncExternalPose(slotId, posX = posX, posY = posY, action = action)
    }

    /** 客户端上报 op 126 炸毁方块时清除对应障碍格。 */
    fun onBoxDestroyed(row: Int, col: Int) {
        assertInEventLoop()
        if (isDestroyed) return
        val serverHadBox = sim.board.isDestructible(row, col)
        sim.onBoxDestroyed(row, col)
        if (debugMode) {
            markDestroyedBoxCell(row, col)
            Logger.debug(
                "[BattleAudit][op126] +${elapsedAuditMs()}ms 客户端消块同步: grid=($row,$col) serverHadBox=$serverHadBox"
            )
        }
    }

    /**
     * 处理 C→S op 154 `action = 4` 炸毁方块/障碍与隐藏道具序号上报：
     * - `flag == 0`：方块被炸毁，同步清除地形格；若带有效 `itemSeq > 0` 则登记地面待拾取道具；
     * - `flag == 1`：地面障碍被炸毁，同步清除障碍物。
     */
    fun onBoxItemSpawnEntry(
        itemSeq: Int,
        row: Int,
        col: Int,
        flag: Int,
        nowMs: Long = nowMs(),
    ) {
        assertInEventLoop()
        if (isDestroyed) return
        when (flag) {
            0 -> {
                val serverHadBox = sim.board.isDestructible(row, col)
                sim.onBoxDestroyed(row, col, nowMs = nowMs)
                if (itemSeq in 0 until 0xFFFF) {
                    sim.board.onClientReportedGroundItem(itemSeq = itemSeq, row = row, col = col, nowMs = nowMs)
                }
                if (debugMode) {
                    markDestroyedBoxCell(row, col)
                    Logger.debug(
                        "[BattleAudit][op154:4] +${elapsedAuditMs(nowMs)}ms 客户端炸毁方块上报: " +
                            "grid=($row,$col) itemSeq=$itemSeq serverHadBox=$serverHadBox"
                    )
                }
            }
            1 -> {
                sim.board.removeObstacle(row, col)
                if (debugMode) {
                    Logger.debug(
                        "[BattleAudit][op154:4] +${elapsedAuditMs(nowMs)}ms 客户端炸毁障碍上报: " +
                            "grid=($row,$col) itemSeq=$itemSeq"
                    )
                }
            }
        }
    }

    /**
     * 统一拾取地面道具入口（真人 C→S op 110 与服务端 Bot 共用）：
     * 1. 从 [sim] 棋盘地面道具池移除；
     * 2. 更新该槽位 [bnbemu.server.sim.ActorBattleStats]（若 `itemType >= 0`）；
     * 3. 广播 S→C op 143 [EatItemResult]。
     */
    fun eatGroundItem(
        slotId: Int,
        row: Int,
        col: Int,
        itemSeq: Int,
        itemType: Int,
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        val effectiveType = sim.eatGroundItem(slotId, row, col, itemSeq, itemType)
        val wireItemType = effectiveType.coerceIn(0, 255)
        broadcast(EatItemResult(slotId, row, col, itemSeq, wireItemType))
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op143] +${elapsedAuditMs()}ms 拾取道具广播: slot=$slotId grid=($row,$col) " +
                    "seq=$itemSeq reqType=$itemType wireType=$wireItemType"
            )
        }
        return true
    }

    /** 统一踩地面障碍物入口（真人 C→S op 111 与服务端 Bot 共用）：清障碍并广播 S→C op 144。 */
    fun consumeObstacle(slotId: Int, row: Int, col: Int): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        sim.consumeObstacle(slotId, row, col)
        broadcast(EatObstacleResult(slotId, row, col))
        if (debugMode) {
            Logger.debug("[BattleAudit][op144] +${elapsedAuditMs()}ms 触发障碍广播: slot=$slotId grid=($row,$col)")
        }
        return true
    }

    /** 同步真人受困上报（C→S op 112 `action = 0x20`），使服务端 Bot 能感知并救队友或补刀。 */
    fun onHumanTrappedReport(slotId: Int, nowMs: Long = nowMs()) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val state = slotStates.getOrNull(slotId) ?: return
        if (!state.hasSeat || !state.isAlive) return
        sim.setRiding(slotId, riding = false)
        state.isTrapped = true
        sim.slots[slotId].trappedAtMs = sim.nowMs
        sim.slots[slotId].rescueInvulnUntilMs = 0L
        sim.slots[slotId].clearSuperman()
        state.trappedUntilMs = nowMs + sim.config.trappedTimeoutMs
    }

    /** 同步真人骑乘受击下马（C→S op 112 `action = 0x10`，CA.exe `0x0054BE12 -> sub_460A4A`）。 */
    fun onHumanDismount(slotId: Int, posX: Int, posY: Int) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val state = slotStates.getOrNull(slotId) ?: return
        if (!state.hasSeat || !state.isAlive) return
        if (!sim.dismountActor(slotId, posX, posY, sink = null)) return
        if (posX >= 0 && posY >= 0) {
            dismountBomber(slotId, posX, posY)
        }
    }

    /** 同步真人脱困/被队友救起上报（C→S op 112 `action = 0x30`, `isItemRescue = 0`）。 */
    fun onHumanRescuedReport(slotId: Int, saverSlot: Int = -1) {
        assertInEventLoop()
        if (isDestroyed) return
        val state = slotStates.getOrNull(slotId) ?: return
        state.isTrapped = false
        sim.slots[slotId].trappedAtMs = 0L
        state.trappedUntilMs = 0L
        if (phase == Phase.RUNNING && !gameOverSent && saverSlot >= 0) {
            if (scoreboard.recordSave(rescuedSlot = slotId, saverSlot = saverSlot, slots = slotStates)) {
                Logger.info("[BattleSession] 队友救起: rescued=$slotId saver=$saverSlot(saves=${scoreboard.statsOf(saverSlot)?.saves})")
            }
        }
    }

    /** 仿真器/Bot 触发队友碰触救起：统一记入通用计分板并广播 S→C op 146 state=3。 */
    internal fun onSimActorRescued(
        slotId: Int,
        saverSlot: Int,
        x: Int,
        y: Int,
        grantInvuln: Boolean = false,
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed) return false
        if (phase == Phase.RUNNING && !gameOverSent && saverSlot >= 0) {
            if (scoreboard.recordSave(rescuedSlot = slotId, saverSlot = saverSlot, slots = slotStates)) {
                Logger.info("[BattleSession] 队友救起: rescued=$slotId saver=$saverSlot(saves=${scoreboard.statsOf(saverSlot)?.saves})")
            }
        }
        return freeBomber(slotId, saverSlot = saverSlot, x = x, y = y, grantInvuln = grantInvuln)
    }

    /** 广播槽位开启护盾（S→C op 146 state=9，`0x54E20F -> sub_45E923`）。 */
    fun activateShield(slotId: Int): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        if (!slotStates[slotId].hasSeat) return false
        broadcast(SetBomberState(slotId, BOMBER_STATE_SHIELD))
        if (debugMode) {
            Logger.debug("[BattleAudit][op146:9] +${elapsedAuditMs()}ms 开启护盾: slot=$slotId")
        }
        return true
    }

    /** 广播槽位护盾受击缩减/闪烁（S→C op 146 state=10，`0x54E21B -> sub_45E998`）。 */
    fun breakShield(slotId: Int): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        if (!slotStates[slotId].hasSeat) return false
        broadcast(SetBomberState(slotId, BOMBER_STATE_SHIELD_END))
        if (debugMode) {
            Logger.debug("[BattleAudit][op146:10] +${elapsedAuditMs()}ms 护盾受击闪烁: slot=$slotId")
        }
        return true
    }

    /** 广播槽位使用弹簧鞋跳跃（S→C op 146 state=8，`0x54E1C1 -> sub_45D572`）。 */
    fun springJumpBomber(
        slotId: Int,
        fromX: Int,
        fromY: Int,
        dstRow: Int,
        dstCol: Int,
        jumpCount: Int,
        dir: Int,
    ): Boolean {
        assertInEventLoop()
        if (isDestroyed || slotId !in slotStates.indices) return false
        if (!slotStates[slotId].hasSeat) return false
        if (fromX < 0 || fromY < 0 || !sim.board.inBounds(dstRow, dstCol)) return false
        broadcast(BomberSpringJump(slotId, fromX, fromY, dstRow, dstCol, jumpCount, dir))
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op146:8] +${elapsedAuditMs()}ms 弹簧鞋跳跃: slot=$slotId " +
                    "from=($fromX,$fromY) dst=($dstRow,$dstCol) count=$jumpCount dir=$dir"
            )
        }
        return true
    }

    /** 广播服务端 Bot 投掷飞镖的视觉动画（S→C op 147，`0x005496CE -> CGODart`）。 */
    internal fun broadcastBotDartThrown(
        slotId: Int,
        startX: Int,
        startY: Int,
        dir: Int,
        rangePx: Int,
    ) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        broadcast(ThrowDart(startX, startY, dir, rangePx))
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op147] +${elapsedAuditMs()}ms Bot发射飞镖: slot=$slotId " +
                    "start=($startX,$startY) dir=$dir range=${rangePx}px"
            )
        }
    }

    /** 真人使用护盾道具上报同步（C→S op 112 `action = 0x00` 且 `spec.action == 29`）。 */
    fun onHumanShieldActivated(slotId: Int, itemType: Int) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val state = slotStates.getOrNull(slotId) ?: return
        if (!state.hasSeat || !state.isAlive || state.isTrapped) return
        sim.activateExternalShield(slotId, itemType)
    }

    /** 真人护盾受击上报同步（C→S op 112 `action = 0xA0`）。 */
    fun onHumanShieldBroken(slotId: Int) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        sim.breakExternalShield(slotId)
    }

    /** 真人使用自救针脱困（C→S op 112 `action = 0x00` 且道具为自救针）：清受困态、同步 990ms 无敌窗并广播 S→C op 146 state=12。 */
    fun onHumanSelfNeedle(slotId: Int) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val state = slotStates.getOrNull(slotId) ?: return
        if (!state.hasSeat || !state.isAlive || !state.isTrapped) return
        state.isTrapped = false
        sim.slots[slotId].trappedAtMs = 0L
        state.trappedUntilMs = 0L
        sim.activateExternalRescueInvuln(slotId)
        freeBomber(slotId)
    }

    fun hasActiveBombAt(row: Int, col: Int): Boolean = sim.hasActiveBombAt(row, col)

    fun activeBombCountForSlot(slotId: Int): Int = sim.activeBombCountForSlot(slotId)

    /** 广播服务端 Bot 放泡的 S→C op 139 [SetBomberEvent]（水泡实体已直接登记于 [sim]）。 */
    internal fun broadcastBotBombPlaced(slotId: Int, bombId: Int, gridRow: Int, gridCol: Int, power: Int) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val effectivePower = power.coerceIn(1, 15)
        broadcast(
            SetBomberEvent(
                slotId = slotId,
                originGridX = gridRow,
                originGridY = gridCol,
                bombToken = bombId,  // 其他远程玩家/bot把id传给token没有影响，只有自己放泡才需要正确传tokne
                bombId = bombId,
                contextSlot = contextSlot,
                bombFlags = effectivePower,
            )
        )
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op139] +${elapsedAuditMs()}ms Bot放泡广播: slot=$slotId bombId=$bombId " +
                    "grid=($gridRow,$gridCol) power=$effectivePower ctx=$contextSlot " +
                    "activeBombs=${sim.activeBombCount}"
            )
        }
    }

    /** 广播服务端 Bot 坦克发射水泡的 S→C op 139 [SetBomberEvent]（含 `BOMB_FLAG_LAUNCHED` 落点扩展）。 */
    internal fun broadcastBotBombLaunched(
        slotId: Int,
        bombId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        launchDirIndex: Int,
        power: Int,
    ) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val effectivePower = power.coerceIn(1, 15)
        broadcast(
            SetBomberEvent(
                slotId = slotId,
                originGridX = originRow,
                originGridY = originCol,
                bombToken = bombId,
                bombId = bombId,
                contextSlot = contextSlot,
                bombFlags = effectivePower or BOMB_FLAG_LAUNCHED,
                landingGridX = landingRow,
                landingGridY = landingCol,
                launchDirection = launchDirIndex,
            )
        )
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op139] +${elapsedAuditMs()}ms Bot坦克发射泡广播: slot=$slotId bombId=$bombId " +
                    "origin=($originRow,$originCol) landing=($landingRow,$landingCol) dir=$launchDirIndex power=$effectivePower"
            )
        }
    }

    /** 广播服务端 Bot 踢泡滑行的 S→C op 141 [BombKickThrow]（`action = 4 + dirIndex`）。 */
    internal fun broadcastBotBombKicked(
        slotId: Int,
        bombId: Int,
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        dirIndex: Int,
    ) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        val action = 4 + (dirIndex and 0x03)
        val now = nowMs()
        bombMoves[bombId] = BombMoveState(action, bombId, fromRow, fromCol, toRow, toCol)
        bombMoveSentAt[bombId] = now
        broadcast(
            BombKickThrow(
                slotId = slotId,
                bombId = bombId,
                x = toRow,
                y = toCol,
                oldX = fromRow,
                oldY = fromCol,
                action = action,
            )
        )
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op141] +${elapsedAuditMs(now)}ms Bot踢泡广播: slot=$slotId bombId=$bombId " +
                    "action=$action ($fromRow,$fromCol)->($toRow,$toCol)"
            )
        }
    }

    /** 广播服务端 Bot 推动可移动箱子的 S→C op 142 [MovableBoxMove]（棋盘位移已由 [sim] 完成）。 */
    internal fun broadcastBotBoxPushed(
        slotId: Int,
        boxSeq: Int,
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
    ) {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return
        if (boxSeq !in 0..0xFFFF || slotId !in 0..0xFF) return
        val now = nowMs()
        movableBoxes[boxSeq] = MovableBoxState(fromRow, fromCol, toRow, toCol, slotId)
        movableBoxSentAt[boxSeq] = now
        broadcast(MovableBoxMove(boxSeq, fromRow, fromCol, toRow, toCol, slotId))
        if (debugMode) {
            Logger.debug(
                "[BattleAudit][op142] +${elapsedAuditMs(now)}ms Bot推箱广播: slot=$slotId boxSeq=$boxSeq " +
                    "($fromRow,$fromCol)->($toRow,$toCol)"
            )
        }
    }

    /**
     * 服务端 Bot 放泡：委托 [sim] 唯一水泡池分配全局唯一 `bombId` 并登记，然后广播 S→C op 139 [SetBomberEvent]。
     * 2.8s 后由 [onTick] 通过 [sim.advanceBombsAt] 自动广播 op 138 state=0 引爆，与真人水泡共用同一状态机。
     */
    fun placeBotBomb(
        slotId: Int,
        gridRow: Int,
        gridCol: Int,
        power: Int = 1,
        nowMs: Long = nowMs(),
    ): Int {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return -1
        val state = slotStates.getOrNull(slotId) ?: return -1
        if (state.actor !is BattleActor.ServerBot || !state.isAlive || state.isTrapped) return -1

        val effectivePower = power.coerceIn(1, 15)
        sim.syncClock(nowMs)
        val bombId = sim.placeBotBomb(
            slotId = slotId,
            row = gridRow,
            col = gridCol,
            power = effectivePower,
        )
        if (bombId < 0) return -1

        broadcastBotBombPlaced(slotId, bombId, gridRow, gridCol, effectivePower)
        return bombId
    }

    /** 将服务端 Bot 置入被水泡困住态并广播 S→C op 146 state=2。 */
    fun trapBotSlot(slotId: Int, x: Int, y: Int, nowMs: Long = nowMs()): Boolean {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return false
        sim.syncClock(nowMs)
        if (!sim.trapActor(slotId, x = x, y = y, sink = null)) return false
        return trapBomber(slotId, x, y)
    }

    /** 友方碰触或情侣针（op 112 0xB0）救起受困服务端 Bot 并广播 S→C op 146 state=3。 */
    fun rescueBotSlot(slotId: Int, saverSlot: Int, x: Int, y: Int, grantInvuln: Boolean = false): Boolean {
        assertInEventLoop()
        if (isDestroyed || phase != Phase.RUNNING || gameOverSent) return false
        if (!sim.rescueActor(slotId, saverSlotId = saverSlot, x = x, y = y, grantInvuln = grantInvuln, sink = null)) return false
        return onSimActorRescued(slotId, saverSlot = saverSlot, x = x, y = y, grantInvuln = grantInvuln)
    }

    // ========================================================================
    // 地图脚本炮台 (C→S op 133 -> S→C op 139)
    // ========================================================================

    /**
     * 炮台泡的 bombId 循环计数（[MAP_SCRIPT_BOMB_ID_FIRST]..[MAP_SCRIPT_BOMB_ID_LAST]）。
     *
     * 与玩家/Bot 泡完全隔离：玩家与 Bot 统一由 `sim.allocateBombId()` 在 `1000..0x5FFF` 单调分配，
     * 而炮台泡固定使用 `600..999`（客户端 `CMapPublicValue` 的动态对象预留区）。
     */
    private var nextScriptBombId = MAP_SCRIPT_BOMB_ID_FIRST

    private fun allocateScriptBombId(): Int {
        val id = nextScriptBombId
        nextScriptBombId = if (id >= MAP_SCRIPT_BOMB_ID_LAST) MAP_SCRIPT_BOMB_ID_FIRST else id + 1
        return id
    }

    /**
     * 地图脚本炮台开火：客户端 (C→S op 133) 已经挑好格子，这里只做**落地 + 广播**。
     *
     * 每格注册一颗 slot=[MAP_SCRIPT_SLOT] 的泡，并广播一条 S→C op 139（带炮口像素），
     * 让所有客户端（含发起者，它本地不预建泡）看到「从炮口飞进该格」；
     * 2.8s 引信后由 [onTick] 广播 op 138 引爆，与玩家泡同一条路径。
     *
     * ⚠️ 不发 op 138 state=1：那会截断起飞动画（同发射型水泡的坑，见
     * `SetBomberEventReq` 注释）。炮台泡走的是 op139 的 `+68 → sub_578AC1 → sub_4597B2`
     * 起飞路径，`bomb+192`(激活位) 保持工厂默认值 1，直接 state=0 就能炸。
     *
     * @param cells `(row, col)`，与 op 133 线序一致
     */
    fun onMapScriptBombs(
        client: ClientSocket,
        mapId: Int,
        power: Int,
        sourceX: Int,
        sourceY: Int,
        initialState: Int,
        cells: List<Pair<Int, Int>>,
    ) {
        assertInEventLoop()
        if (isDestroyed) return
        if (clientsProvider().none { it === client }) return
        val template = MapCatalog.of(mapId)
        // 客户端的扫描已经过一轮过滤，这里只做越界兜底（个别图不是 15x13）。
        val targets = cells.distinct().filter { (row, col) -> template?.containsCell(col, row) != false }
        if (targets.isEmpty()) return

        val now = nowMs()
        targets.forEach { (row, col) ->
            if (isDestroyed) return@forEach
            val id = allocateScriptBombId()
            val registered = sim.registerBomb(
                bombId = id,
                ownerSlotId = MAP_SCRIPT_SLOT,
                row = row,
                col = col,
                power = power.coerceAtLeast(1),
                fuseMs = config.sim.bombFuseMs,
                isMoving = false,
                isRemote = false,
                isSpecial = false,
                expireAtOverrideMs = now + config.sim.bombFuseMs,
            )
            if (registered == null) {
                Logger.warn("[BattleSession] onMapScriptBombs 跳过: 仿真内核水泡池已满 id=$id")
                return@forEach
            }
            broadcast(
                MapScriptBomb(
                    power = power,
                    bombId = id,
                    sourceX = sourceX,
                    sourceY = sourceY,
                    row = row,
                    col = col,
                    initialState = initialState,
                    contextSlot = contextSlot,
                )
            )
            if (debugMode) {
                Logger.debug(
                    "[BattleAudit][op139] +${elapsedAuditMs(now)}ms 脚本炮台放泡: bombId=$id " +
                        "grid=($row,$col) power=$power ctx=$contextSlot"
                )
            }
        }
    }

    private var nextDynamicItemSeq = DYNAMIC_ITEM_SEQ_FIRST

    /**
     * 分配 `CItemMan` 动态道具序号（`600..999` 环形），供 `S→C op 172` / `S→C op 183` / `S→C op 295` 共用。
     *
     * **跳过仍在棋盘上的序号**：客户端把 `itemSeq` 当实例身份，同一个 seq 落到新格会把旧格那件
     * 道具挪过去（`SimBoard.placeGroundItemAtCell` 的注释），所以必须避开 [SimBoard.hasGroundItemSeq]。
     * 池子 400 槽 > 棋盘最多 195 格，正常情况下永远不会耗尽；真耗尽则退化为环形覆盖（返回最早那个
     * 仍在场的序号），保证调用方总能拿到一个合法编号。
     */
    internal fun allocateDynamicItemSeq(): Int {
        assertInEventLoop()
        val poolSize = DYNAMIC_ITEM_SEQ_LAST - DYNAMIC_ITEM_SEQ_FIRST + 1
        var fallback = -1
        repeat(poolSize) {
            val seq = nextDynamicItemSeq
            nextDynamicItemSeq = if (seq >= DYNAMIC_ITEM_SEQ_LAST) DYNAMIC_ITEM_SEQ_FIRST else seq + 1
            if (!sim.board.hasGroundItemSeq(seq)) {
                sim.invalidateEatenItemSeq(seq)
                return seq
            }
            if (fallback < 0) fallback = seq
        }
        if (fallback >= 0) sim.invalidateEatenItemSeq(fallback)
        return fallback
    }

    internal fun resetDynamicItemSeq() {
        nextDynamicItemSeq = DYNAMIC_ITEM_SEQ_FIRST
    }

    /**
     * 金银岛金钱方块被炸（`C→S op 134 LucciTileHitReq` → `S→C op 295 DynamicItemDrop`）。
     *
     * @param cells `(row, col)`，与 op 134 线序一致
     */
    fun onLucciTileHit(
        client: ClientSocket,
        mapId: Int,
        itemId: Int,
        sourceX: Int,
        sourceY: Int,
        cells: List<Pair<Int, Int>>,
    ) {
        assertInEventLoop()
        if (isDestroyed || gameOverSent) return
        if (!isActiveClient(client)) return
        if (itemId !in 1..255) return
        val template = MapCatalog.of(mapId)
        val targets = cells.distinct()
            .filter { (row, col) -> template?.containsCell(col, row) != false }
            .take(255)
        if (targets.isEmpty()) return

        val now = nowMs()
        val drops = targets.map { (row, col) ->
            val seq = allocateDynamicItemSeq()
            sim.board.addGroundItem(itemSeq = seq, row = row, col = col, itemType = itemId, nowMs = now)
            ItemDropEntry(itemSeq = seq, row = row, col = col)
        }
        broadcast(
            DynamicItemDrop(
                itemId = itemId,
                sourceX = sourceX.coerceIn(0, 0xFFFF),
                sourceY = sourceY.coerceIn(0, 0xFFFF),
                drops = drops,
            )
        )
    }

    // ========================================================================
    // 怪物模式内部支撑方法（供 MonsterBattleController 调用）
    // ========================================================================

    internal fun isActiveClient(client: ClientSocket): Boolean =
        clientsProvider().any { it === client }

    internal fun isHostClient(client: ClientSocket): Boolean =
        hostClientProvider() === client

    /** 向当前权威房主连接单播一条局内包；对局已销毁或无房主时返回 null。 */
    internal fun sendToHost(packet: PKT): ClientSocket? {
        if (isDestroyed) return null
        val host = hostClientProvider() ?: return null
        host.send(packet)
        return host
    }

    /** 合并按槽位结算收益并组装 S→C op 150 GameResult（终局结算与怪物模式中间关共用）。 */
    internal fun buildGameResultPacket(
        outcome: MatchOutcome,
        settlement: MatchSettlement?,
        delayMs: Int,
        missionClear: Boolean = false,
    ): PKT {
        val isSurvival = survival != null
        val mergedSlots = resultSlotsProvider().mapIndexed { idx, snap ->
            val reward = settlement?.slotRewards?.get(idx)
            val stat = scoreboard.statsOf(idx)
            when (snap) {
                is GameResultSlotSnapshot.Human -> snap.copy(
                    expBefore = reward?.expBefore ?: snap.expBefore,
                    expAfter = reward?.expAfter ?: snap.expAfter,
                    lucciGained = reward?.lucciGained ?: snap.lucciGained,
                    kills = stat?.kills ?: snap.kills,
                    saves = stat?.saves ?: snap.saves,
                    deaths = if (isSurvival) (stat?.deaths ?: snap.deaths) else snap.deaths,
                    maxCombo = if (isSurvival) (stat?.maxCombo ?: snap.maxCombo) else snap.maxCombo,
                )
                is GameResultSlotSnapshot.Ai -> snap.copy(
                    kills = stat?.kills ?: snap.kills,
                    saves = stat?.saves ?: snap.saves,
                )
                GameResultSlotSnapshot.Empty -> snap
            }
        }
        return GameResult(
            winnerTeam = outcome.winnerTeam,
            delayMs = delayMs,
            slots = mergedSlots,
            missionClear = missionClear,
            survivalMode = isSurvival,
        )
    }

    internal fun settleIntermediateStage(): MatchSettlement? =
        onMatchFinished(MatchOutcome.TeamWin(WINNER_TEAM_HUMAN))

    /** 怪物模式最终关通关胜利（header[0] missionClear = true）。 */
    internal fun finishMonsterVictory(winnerSlot: Int, detail: String = "") {
        assertInEventLoop()
        emitMatchResult(
            outcome = MatchOutcome.TeamWin(WINNER_TEAM_HUMAN),
            winnerSlot = winnerSlot,
            trigger = MatchEndTrigger.MONSTER_CLEAR,
            detail = detail,
        )
    }

    /** 分配一个尚未在活跃炸弹列表中的怪物泡 ID（0x6000..0x7FFF），供瞬爆泡使用。 */
    internal fun allocateMonsterBombId(): Int? {
        assertInEventLoop()
        if (isDestroyed) return null
        repeat(MONSTER_BOMB_ID_LAST - MONSTER_BOMB_ID_FIRST + 1) {
            val candidate = nextMonsterBombId
            nextMonsterBombId = if (candidate >= MONSTER_BOMB_ID_LAST) MONSTER_BOMB_ID_FIRST else candidate + 1
            if (sim.findBombById(candidate) == null) return candidate
        }
        return null
    }

    /** 同步分配并登记一颗怪物泡（slot = 9，ID 区间 0x6000..0x7FFF）。 */
    internal fun registerMonsterBomb(
        row: Int,
        col: Int,
        isMoving: Boolean = false,
        fuseMs: Long = config.sim.bombFuseMs,
        landingFuseMs: Long = 2000L,
    ): Int? {
        assertInEventLoop()
        if (isDestroyed) return null
        val id = allocateMonsterBombId() ?: return null
        val now = nowMs()
        val registered = sim.registerBomb(
            bombId = id,
            ownerSlotId = MONSTER_BOMB_SLOT,
            row = row,
            col = col,
            power = 1,
            fuseMs = fuseMs,
            landingFuseMs = landingFuseMs,
            isMoving = isMoving,
            isRemote = false,
            isSpecial = false,
            expireAtOverrideMs = now + fuseMs.coerceAtLeast(0L),
        )
        if (registered == null) {
            Logger.warn("[BattleSession] registerMonsterBomb 失败: 仿真内核水泡池已满 (count=${sim.activeBombCount}) id=$id")
            return null
        }
        return id
    }

    /** 调度受本会话生命周期托管的延时任务；会话 [destroy] 时自动取消，防止定时泄漏。 */
    internal fun scheduleManagedTask(delayMs: Long, task: () -> Unit): ScheduledFuture<*>? {
        assertInEventLoop()
        if (isDestroyed) return null
        var scheduled: ScheduledFuture<*>? = null
        scheduled = executor.schedule({
            scheduled?.let { managedFutures.remove(it) }
            if (!isDestroyed) task()
        }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        managedFutures.add(scheduled)
        return scheduled
    }

    /** 怪物模式中间小关通关后暂停仿真循环并清空残留炸弹，保留会话用于无缝换盘（不发 BackToRoom）。 */
    internal fun pauseForStageTransition() {
        assertInEventLoop()
        tickFuture?.cancel(false)
        tickFuture = null
        clearSimulationState()
    }

    /** 怪物模式跨小关下发 `MonsterNextBoard` 时同步重载棋盘静态地形与隐藏道具表（保留槽位属性加成）。 */
    internal fun reloadBoardForStageTransition(nextMapId: Int, nextRandomSeed: Int) {
        assertInEventLoop()
        if (phase == Phase.DESTROYED) return
        val template = MapCatalog.of(nextMapId)
        clearSimulationState()
        if (template != null && (template.width != sim.width || template.height != sim.height)) {
            Logger.warn(
                "[BattleSession] 怪物模式换盘尺寸不匹配: current=${sim.width}x${sim.height} " +
                    "next=$nextMapId(${template.name}, ${template.width}x${template.height})，跳过地形重载"
            )
            return
        }
        mapId = nextMapId
        randomSeed = nextRandomSeed
        sim.reloadBoardFromMapTemplate(
            template = template,
            mapId = nextMapId,
            randomSeed = nextRandomSeed,
            channelGrade = channelGrade,
            isPracticeMode = isPracticeMode,
        )
    }

    /** 怪物模式客户端回 `C131` 换盘加载完毕后重启仿真循环并重置新一关的时限与玩家存活态。 */
    internal fun resumeAfterStageTransition(newMatchTimeoutMs: Long) {
        assertInEventLoop()
        if (phase == Phase.DESTROYED) return
        tickFuture?.cancel(false)
        config.sim = config.sim.copy(matchTimeoutMs = newMatchTimeoutMs)
        sim.config = sim.config.copy(matchTimeoutMs = newMatchTimeoutMs)
        slotStates.forEach {
            it.matchState = if (it.hasSeat) SlotMatchState.ALIVE else SlotMatchState.OUT_OF_MATCH
            it.isTrapped = false
            it.trappedUntilMs = 0L
            sim.slots[it.slotId].trappedAtMs = 0L
            sim.slots[it.slotId].rescueInvulnUntilMs = 0L
        }
        scoreboard.reset()
        phase = Phase.RUNNING
        val now = nowMs()
        matchStartTimeMs = now
        lastTickAtMs = now
        sim.syncClock(now, resetElapsed = true)
        tickFuture = executor.scheduleAtFixedRate(::onTick, 0, BattleConfig.TICK_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    /** 结算后停止对局仿真循环与水泡状态（保留 backToRoomFuture 等待自动回房）。 */
    fun stopSimulation() {
        assertInEventLoop()
        tickFuture?.cancel(false)
        tickFuture = null
        clearSimulationState()
    }

    /** 回到房间或强制重置时销毁整场战斗：取消全部定时任务并清空所有战斗状态。 */
    fun destroy() {
        assertInEventLoop()
        if (phase == Phase.DESTROYED) return
        phase = Phase.DESTROYED
        tickFuture?.cancel(false)
        gameOverFuture?.cancel(false)
        backToRoomFuture?.cancel(false)
        tickFuture = null
        gameOverFuture = null
        backToRoomFuture = null
        val managedSnapshot = managedFutures.toList()
        managedFutures.clear()
        managedSnapshot.forEach { it.cancel(false) }
        monster = null
        survival?.clear()
        survival = null
        botRunner?.destroy()
        botRunner = null
        clearSimulationState()
    }

    private fun clearSimulationState() {
        sim.clearDynamicState()
        auditDestroyedBoxCells.fill(false)
        nextScriptBombId = MAP_SCRIPT_BOMB_ID_FIRST
        nextMonsterBombId = MONSTER_BOMB_ID_FIRST
        resetDynamicItemSeq()
        movableBoxes.clear()
        movableBoxSentAt.clear()
        bombMoves.clear()
        bombMoveSentAt.clear()
        dartDetonations.clear()
        val dartSnapshot = dartDetonationFutures.toList()
        dartDetonationFutures.clear()
        dartSnapshot.forEach { it.cancel(false) }
        bombIdByClientToken.clear()
        clientTokenByBombId.clear()
    }

    companion object {
        const val MONSTER_BOMB_ID_FIRST = 0x6000
        const val MONSTER_BOMB_ID_LAST = 0x7FFF

        /**
         * 客户端 `CItemMan`（`sub_65DB41` / `sub_65DF5E`）动态道具序号保留区间（含端点）。
         * 总容量 1000 槽（`0..999`），`0..599` 给开局地图/箱子道具，`600..999` 供局内动态掉落
         * （`S→C op 153 MonsterClearBonusDrop`、`S→C op 183 MonsterDropItem`、`S→C op 295 DynamicItemDrop`）。
         */
        const val DYNAMIC_ITEM_SEQ_FIRST = 600
        const val DYNAMIC_ITEM_SEQ_LAST = 999

        /**
         * 命中钉子的真人发射泡等待客户端 `op 108` 的服务端兜底宽限（ms）：
         * 必须覆盖 `RTT + 客户端 30ms tick 对齐抖动`，避免服务端在客户端尚未飞抵钉子格前抢跑发包。
         */
        const val LAUNCHED_BOMB_PIN_FALLBACK_MARGIN_MS = 200L
    }
}
