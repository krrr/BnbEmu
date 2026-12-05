# BnBEmu 服务端 Bot AI 架构与算法设计

> 本文记录 BnBEmu 服务端 PvP Bot AI 的整体架构、核心算法实现思路、关键踩坑总结、无头对抗基准，以及面向后续演进的改进路线图。

---

## 1. 总体架构与模块边界

Bot AI 严格遵循「**决策与协议解耦、在线与无头同源、全路径零堆分配**」的设计原则：

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ 运行宿主层（在线 / 离线双端复用同一份 Brain 实现）                         │
│   在线 PvP:  BattleSession ──► BotBattleRunner (BotDriver.kt)           │
│   无头评测:  HeadlessMatchRunner / BattleGymEnv (utils/headless/)       │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ obs = sim.observationView(slotId)
                                │ intent = brain.decideBattle(obs)
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 契约与注册表层 (server/bot/BotContracts.kt)                              │
│   BattleObservationView (零分配只读视图)                                 │
│   BotBattleIntent(move, placeBomb)                                      │
│   BotBrainRegistry: "dummy" | "basic" | "tactical"                       │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ 每实例独享复用工作区（无全局可变状态）
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 算法实现层 (server/bot/)                                                 │
│   BotSpaceTimeGrid   —— 共享零分配 82 桶时空危险图 + 双假想泡反事实模拟   │
│   ├── DummyBotBrain     ("dummy")    协议冒烟极简脚本                    │
│   ├── BasicBotBrain      ("basic")     基准靶子                         │
│   └── TacticalBotBrain  ("tactical") 进阶可参数化战术大脑 (TacticalParams)│
└───────────────────────────────▲─────────────────────────────────────────┘
                                │ 零装箱读取原语数组
┌───────────────────────────────┴─────────────────────────────────────────┐
│ 权威仿真内核 (server/sim/)                                               │
│   BattleSimulation ──► SimBoard (地形/耐久/火焰/道具/陷阱)               │
│                     ──► SimSlotState / SimBomb / 像素碰撞与拐角滑动      │
└─────────────────────────────────────────────────────────────────────────┘
```

### 核心工程约束
1. **线程安全**：`HeadlessMatchRunner.runBatch` 按局并发执行，每个 `BotBrain` 实例完全持有私有的 `BotSpaceTimeGrid` 与全部工作区数组，杜绝类似原生客户端 `g_aiWork` / `g_aiSnapshot` 的全局静态可变状态。
2. **虚拟时钟驱动**：大脑内所有节流、冷却、防卡死计时全部基于 `obs.nowMs` / `obs.elapsedMs`，零墙钟依赖，保证无头评测严格确定性。
3. **零堆分配**：热路径（`decideBattle`）复用定长原语数组与预缓存 `BotBattleIntent` 枚举数组，单帧零装箱，支撑多核 2.5 万~5.2 万 ticks/s 的对抗评测吞吐。
4. **物理执行下沉**：原生 `basic` 依赖客户端侧 `AI_MoveSM` 与 `.a33rx` 120 帧缓动来保证平滑走位；BnBEmu 的 `BattleSimulation.applyMovement` + `tryAlignOrNudgeInPlace` 已在服务端仿真内核统一完成 40×40 包围盒碰撞与拐角辅助，因此 `BotBrain` 只需输出离散方向与放泡意图。

---

## 2. 观测视图契约（`BattleObservationView`）

为支撑精确时空规划、道具边际估值与载具/陷阱感知，在 `BotContracts.kt`、`SimBoard.kt` 与 `BattleSimulation.kt` 中补齐了完整的 **P0 只读观测字段**：

| 分类 | 核心接口 | 语义与关键约定 |
|---|---|---|
| **时序配置** | `bombFuseMs` / `flameWindowMs` / `minBombCooldownMs` | 直接透传 `SimConfig`，`BattleSimulation.reset` 同步刷新 `board.flameWindowMs`，避免写死 2800/570ms |
| **火焰与危险** | `dangerAt(r, c)` / `flameRemainingMsAt(r, c)` | `flameRemainingMsAt` 精确返回活跃火焰距熄灭剩余毫秒，严格保证 `flameRemainingMsAt > 0 ⇔ isCellOnFlame` |
| **地形与陷阱** | `tileKindAt` / `tileHpAt` / `obstacleTypeAt` / `isPassableForSlot` | 支持多耐久箱子（StrongBox）、地面陷阱（地雷/香蕉皮/图钉）与载具穿箱判定 |
| **槽位能力与上限** | `slotBombCapacity/Max`、`slotBombPower/Max`、`slotSpeedLevel/Max`、`slotCanPassBox`、`slotCannotEatItem`、`slotCanKick/Punch/HasShield/NeedleCount` | 支撑按“当前值 vs 上限”计算道具边际价值，避免满配后绕路贪无用道具 |
| **槽位实时计时** | `slotInvulnRemainingMs`、`slotTrappedRemainingMs`、`slotBombCooldownRemainingMs`、`slotFacingDir`、`selfCanPlaceBombNow` | 支撑利用下马无敌帧、判断是否来得及救队友/补刀敌人、精确卡冷却放连泡 |
| **水泡扩展态** | `bombIsMovingAt`、`bombLandingFuseMsAt`、`bombIsRemoteAt` | 滑行水泡按 `remainingMs + landingFuseMs` 预测真实引爆时刻；遥控泡保守按 `min(rem, 500ms)` 估计 |

---

## 3. 核心算法实现思路

### 3.1 共享底座：`BotSpaceTimeGrid`（时空危险图）

文件：[BotSpaceTimeGrid.kt](file:///e:/workspace/BnbEmu/src/main/kotlin/bnbemu/server/bot/BotSpaceTimeGrid.kt)

1. **连锁引爆与多耐久模拟**：
   - 将场上所有活跃泡 + 可选的 1~2 颗假想泡（`extraCell1` / `extraCell2`）装入紧凑槽位池（上限 64 颗）；
   - 按预计引爆时刻从小到大贪心展开：水柱遇墙停、遇箱扣减模拟耐久 `simBoxHp`（归零记录 `boxDestroyMs`）后截断、命中更晚引爆的泡则将其引爆时刻提前（连锁传导）；
   - 后续更晚引爆的水柱可以穿透已被先前水泡炸毁的箱子格。
2. **82 桶 100ms 前缀和（O(1) 区间安全查询）**：
   - 每格记录 64-bit `cellBombMask` 与当前活跃火焰 `cellFlameRemMs`；
   - **安全格 fast-path**：`mask == 0L && fRem == 0` 直接整段清零跳过，大幅提速；
   - 其余格按 100ms 切片生成单调前缀和 `dangerPrefix[cell * 82 + b]`，查询任意区间 `[b0, b1]` 是否安全只需比对 `prefix[b1 + 1] != prefix[b0]`；
   - 配合 `isPassableAt(cell, timeMs, ...)`，时空 BFS 能天然识别“走到该格时，原来的箱子/水泡刚好已经炸掉可以穿过”。
3. **关键物理修正（开发期实测发现并解决的两个坑）**：
   - **坑 1（原地等待免对齐虫洞）**：时空 BFS 中如果只在 `mark == START_MARK` 时计入首步对齐时间，会导致“先原地等 1 桶变成 `WAIT_MARK` 再移动”比“立刻移动”耗时更短，从而令角色走出半格即原地卡死。必须按 `isOriginStart = (cell == startCell && firstDir < 0)` 判定，确保未迈出起始格前等待任意桶数都按首步规则计费。
   - **坑 2（像素偏移反增耗时）**：原生 `basic` 将 `|posX - centerX| + |posY - centerY|` 作为正向惩罚叠加到所有方向的移动耗时上，导致角色朝目标格走过 14px 后反而被算成“离目标更远”，进而误判逃生无解。现改为 `firstStepTimeMs(posX, posY, targetRow, targetCol, speedPx)`，直接按到目标邻格格心的**真实剩余曼哈顿像素距离**计算耗时，物理精确且走位丝滑。

---

### 3.2 基准靶子：`BasicBotBrain` (`"basic"`)

文件：[BasicBotBrain.kt](file:///e:/workspace/BnbEmu/src/main/kotlin/bnbemu/server/bot/BasicBotBrain.kt)

忠实复现 `basic` 的核心决策流程并移除客户端私服硬编码：
1. **势场计算**：多源 BFS 求到地面良性道具距离（`distToItem`）、到敌人空地距离（`distToEnemy`）、穿箱加权 Dijkstra（`walkCost`：空地 1 / 未炸箱 4 / 将炸箱 1）、安全距离场（`safeDist`：以“逃生方向 ≥3 且 300ms 安全”格为种子 BFS）。
2. **时空评分 BFS**：逃生模式大幅强化安全自由度与逃生速度；正常模式按 `basic` 经典权重融合追敌、补刀、吃道具、直线瞄准、过近避险、炸箱倾向与方向惯性。
3. **救队友专项 BFS**：安全状态下优先 3 秒内安全营救受困队友。
4. **脚下放泡反事实前瞻**：模拟脚下放 1 颗泡，同时校验“不坑死队友 + 自身有逃生路”，按 `200 * 新炸箱 + 12 * 压缩敌人可达格(+40 封死) + 40 * 直接覆盖敌人` 决定是否放泡，附带 `WalkCost` 无效炸箱剪枝。
5. **防卡死**：持续移动超时且像素位移 `< 2px` 时，将 `(cell, dir)` 拉入 1200ms 临时禁行表。

---

### 3.3 进阶战术大脑：`TacticalBotBrain` (`"tactical"`)

文件：[TacticalBotBrain.kt](file:///e:/workspace/BnbEmu/src/main/kotlin/bnbemu/server/bot/TacticalBotBrain.kt)

直击 `basic` 的短板（0/1 道具盲区、单箱盲炸、静态追屁股、3.4s 过长视界、不避陷阱、无连环泡规划），做了六大结构性升级，并抽离参数类 `TacticalParams`：

1. **属性感知的道具边际估值 + 环形 SPFA 价值扩散**：
   - 按 `selfBombCapacity / Max`、`selfSpeedLevel / Max`、`selfBombPower / Max` 与载具特性动态算分（如第 1→2 颗泡 `2500`、满编 `0`；未满速极高、满速 `0`；穿箱/高速载具高权、龟速载具低权；快被烧毁的道具价值折减）；
   - 通过带 `bfsInQueue` 位图的环形 SPFA 队列扩散势场，满配后立刻停止贪道具转入全力猎杀。
2. **多箱发育势场（`buildBoxYieldField`）**：
   - 计算每个空地放泡一击能炸毁的未爆箱数（1/2/3/4 箱呈非线性梯度：`460 / 960 / 1420 / 1820`），按自身发育需求 `farmNeed ∈ [0..1]` 动态缩放，开局发育速度远超 `basic`。
3. **敌方逃生走廊预测与咽喉封口（`buildEnemyInterceptField`）+ 控中逼角**：
   - 对未受困敌人做 5 格安全走廊 BFS，识别其逃生必经格，对出路 `<= 2` 的**咽喉格**叠加封口分；
   - 同时加入棋盘中心控制分与 L 型对角夹击位加分，把对手挤向边缘死角。
4. **1.8s 战术封锁视界 + 双泡连环封杀前瞻**：
   - `basic` 用 ~3.4s 视界评估敌人逃生格，导致在开阔图敌人几乎总能跑出全图；`TacticalBotBrain` 改用 **1.8s 战术压迫视界**衡量即时压缩效果；
   - 放泡仍严格限定在安全格（实测证明在未来水柱线上盲补泡会显著降低 2v2 存活率），但在手握 `>= 2` 颗空余泡且单泡已将敌人压窄至 `<= 8` 格时，利用 `BotSpaceTimeGrid` 的 `extraCell1 + extraCell2` 前瞻验证“逃生步落下第 2 颗泡能否彻底封死”，命中即触发二连泡组合拳；
   - 识别“新泡触发已有泡提前连锁命中敌人”的瞬爆收益，并在后期满配近战时保留战斗泡避免盲炸空箱。
5. **精准受困交互**：
   - 结合 `slotTrappedRemainingMs`，只要 `arrivalMs + 250ms < trappedRemainingMs` 且路径安全，第一优先级冲刺救队友，第二优先级冲刺补刀受困敌人（防止被敌方队友救走）。
6. **全面利用 P0 观测**：
   - 正常与紧急路径避开地面陷阱（`obstacleTypeAt`）；下马无敌窗口内跳过火焰拦截；骑乘穿箱载具时解锁穿箱路径。

---

## 4. 无头对抗基准实测

测试文件：[BotAiComparisonTest.kt](file:///e:/workspace/BnbEmu/src/test/kotlin/bnbemu/bot/BotAiComparisonTest.kt)  
复现命令：`$env:JAVA_HOME = "C:\Program Files\Java\jdk21.0.12_9"; mvn test -Dtest="BotAiComparisonTest"`

在 `Village10`、`Bula00`、`Cemetery04` 三张经典地图上正反换边（消除出生点偏差），90 秒超时判平：

| 对阵                          | 总局数 | A 胜 | B 胜 | 平局 | 非平局胜率 | 击杀比 (A:B) | 炸箱比 (A:B) | 吃道具比 (A:B) | 并发吞吐 |
|-----------------------------|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Basic vs Dummy (1v1)**    | 24 | 24 | 0 | 0 | **100.0%** | 10 : 0 | 28 : 40 | 8 : 9 | 22,655 ticks/s |
| **Tactical vs Dummy (1v1)** | 24 | 24 | 0 | 0 | **100.0%** | 9 : 0 | 50 : 36 | 11 : 9 | 23,752 ticks/s |
| **Tactical vs Basic (1v1)** | 60 | **14** | **1** | 45 | **93.3%** | **13 : 1** | **384 : 111** | **70 : 23** | **51,853 ticks/s** |
| **Tactical vs Basic (2v2)** | 36 | **5** | **1** | 30 | **83.3%** | **18 : 9** | **559 : 359** | **91 : 81** | **25,035 ticks/s** |

**数据解读**：
- 96 场 `Tactical` vs `Basic` 对抗中，`Tactical` 以 **19 胜 2 负（非平局胜率 90.5%）**、**3.1× 击杀比**、**2.0× 炸箱效率**、**1.55× 道具获取**取得压倒性优势；
- 同时暴露了当前规则 AI 互搏的共性瓶颈：**两个零失误时空避险 AI 对打时超时平局率仍较高（约 75%~83%）**，这正是后续迭代最具价值的突破口。

---

## 5. 后续改进路线图

### 阶段 A：短期低成本高收益（可直接落地）
1. **在线房间接入与难度分级**：
   - 将普通 PvP 房默认 Bot 或调试指令（如 `!bot add [dummy|basic|tactical]`）映射到 `BotBrainRegistry`，支持玩家在客户端直接按难度选配“简单 (`dummy`) / 普通 (`basic`) / 困难 (`tactical`)”。
2. **基于 `TacticalParams` 的自动化进化调优**：
   - 依托 `HeadlessMatchRunner`（60 局仅需 ~2.6s）和 `SimMetricsSink`，实现一个轻量进化调参脚本（CMA-ES / (μ+λ)-ES），以“胜率 + 击杀净胜 - 超时惩罚”为适应度，针对多张地图自动优化 `TacticalParams` 权重，**核心目标是在保持低自损的同时把对 `Basic` 的平局率从 ~75% 压到 40% 以下**。
3. **扩大地图与特例覆盖**：
   - 把 `Square01` 等超大奖励图、多耐久箱图、含大量 `MOVABLE_BOX` / `PASSABLE_HIDE` 的地图纳入自动化回归基准。

### 阶段 B：中期战术天花板突破（解决高平局率）
1. **多步布雷规划（Move-Then-Bomb Search）**：
   - 当前只对“脚下格”做反事实放泡评估；可扩展为在近战时（敌人距离 ≤ 5）对 1~2 步内的候选交汇格直接评估“走过去立刻放泡能否形成封杀”，主动制造必杀局，而不是等碰巧走到绝杀格才放。
2. **动态敌方意图预测（非静态截杀）**：
   - 当前假设敌人静止在当前格算压缩量；改为预测敌人的“最快逃生路径/最可能抢的道具”，提前向其必经节点投送水泡实现**预判截杀（Lead-Targeting）**。
3. **2v2 团队协同机制**：
   - 给同队 Bot 增加轻量级共享黑板（或确定性哈希分工）：避免双人挤同一条走廊吃同一个道具、支持“一人卡退路 + 一人封死角”的双人夹击。
4. **特殊地形利用**：
   - 主动利用草丛（`PASSABLE_HIDE`）藏泡伏击；利用可推箱子（`MOVABLE_BOX`）封堵敌人或挡住即将爆开的水柱。

### 阶段 C：中长期 P1 主动道具与交互闭环
若要让服务端 Bot 像高水平人类与 `basic` 完整版一样使用主动道具，需要按以下顺序补齐 5 层基础设施：
1. **放开受困态调度锁**：移除 `BotDriver.kt`、`HeadlessMatchRunner.kt`、`BattleSimulation.kt` 中 `if (isTrapped) continue` 的硬跳过，使大脑在受困时仍能响应决策（用于自救针，并配合 `flameRemainingMsAt < 100ms` 等火退再扎针）。
2. **扩展 `BotBattleIntent`**：增加 `activeAction`（如 `USE_NEEDLE`、`USE_SHIELD`、`THROW_DART`、`REMOTE_DETONATE`、`KICK_BOMB`），保持零堆分配枚举/原语设计。
3. **补齐主动道具库存与冷却**：在 `ActorBattleStats` 与 `BattleObservationView` 补齐快捷栏道具（飞镖/弹簧/遥控泡）余量与冷却查询。
4. **仿真内核执行逻辑**：在 `BattleSimulation` 实现自救针脱困、定时护盾无敌状态机、飞镖直线射线引爆、遥控水泡挂起引信与手动引爆、踢泡/抛泡物理触发。
5. **在线协议广播同步**：在 `BattleEventSink` 与 `BotBattleRunner` 对接 EN 协议广播（自救针 `op 146 state=12`、飞镖引爆 `op 138`、遥控泡 `op 106 0x40` 挂起与引爆等）。

### 阶段 D：长期混合架构（规则安全盾 + 轻量学习策略）
- 本项目已具备 [BattleGymEnv.kt](file:///e:/workspace/BnbEmu/src/main/kotlin/bnbemu/utils/headless/BattleGymEnv.kt) 强化学习环境；
- 最佳实践不是端到端纯神经网络替代规则（纯 RL 在泡泡堂极易犯低级踩火错误），而是 **Hybrid 架构**：
  - 底层由 `BotSpaceTimeGrid` 充当**硬安全护盾（Action Mask）**，屏蔽所有必死移动与自杀放泡；
  - 上层由轻量级策略网络 / 进化树在合法安全动作中选择走位与进攻节奏，兼顾零自杀下限与超越人类直觉的高阶围杀创造力。
