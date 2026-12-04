# BnBEmu 架构与并发模型备忘

> 面向未来开发与重构的架构速查文档。本文只关注运行时架构、并发模型、世界模型、无头仿真与模块边界等宏观层面。

---

## 1. 总体分层架构

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ 接入与协议层 (netty/ + codec/ + handler/ + packet/)                      │
│   TCP 3838 (ClientSocket) · UDP 3839/4849 (HandlerRouterUDP)            │
│   BattleUDP 3840..3847 (BattleUdpBridge) · Passport 47611               │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ room.post { ... } / 同 EventLoop 直调
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 房间与对局编排层 —— 每房间单线程 Actor (server/)                          │
│   Room(executor: EventLoop) ──► BattleSession                           │
│                                   ├── MonsterBattleController           │
│                                   ├── BotBattleRunner (在线 Bot 适配壳)  │
│                                   └── BattleWorldState (世界模型门面)    │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ 共享同一实例
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 纯确定性仿真内核 (server/sim/) —— 零 Netty · 零锁 · 虚拟时钟 · 零堆分配   │
│   BattleSimulation ──► SimBoard (棋盘/火焰/道具/陷阱/危险图)             │
│                     ──► SimSlotState / SimBomb / SimObservationView     │
└───────────────▲─────────────────────────────────────────▲───────────────┘
                │                                         │
┌───────────────┴──────────────┐          ┌───────────────┴───────────────┐
│ 无头评测与 RL 层 (utils/headless/)      │ 领域/服务/持久化与静态数据      │
│   HeadlessMatchRunner (多核批量评测)    │   domain/ → PlayerService     │
│   BattleGymEnv / BattleFeatureEncoder   │   → Sqlite/InMemoryRepository │
│   BotBrain / BotBrainRegistry           │   data/ (Map/Attr/Shop 目录)  │
└─────────────────────────────────────────┴───────────────────────────────┘
```

---

## 2. 并发模型：基于 Netty `EventLoop` 的「每房间单线程 Actor」

### 2.1 线程拓扑
* **线上运行时**：`NettyServer.workerGroup` 为 **1 线程** `MultiThreadIoEventLoopGroup`。
  * TCP 3838（`ClientSocket`）、UDP 3839/4849（`HandlerRouterUDP`）、局内 UDP 3840..3847（`BattleUdpBridge`）、Passport 47611（`PassportServer`）以及 `BattleSession` 所有定时任务均运行在这**同一条 EventLoop 线程**上。
  * JVM 停机钩子（`Main.kt` → `NettyServer.shutdown()`）通过 `executor.submit { Room.leave() }.syncUninterruptibly()` 把房间清理归位到房间所属 `EventLoop`，避免停机线程跨线程销毁。
* **单元测试运行时**：
  * 每个测试将 `Room(executor = ch.eventLoop())` 绑定到 `EmbeddedChannel` 自带的 `EmbeddedEventLoop`（运行在 JUnit 主线程）；
  * `CreateSessionReq` 创建房间时自动绑定 `c.ch.eventLoop()`，线上拿 `workerGroup`，单测自动拿 `EmbeddedEventLoop`；
  * 单测全程**单线程、不拉起后台 NIO 线程组、零 `Thread.sleep`**。

### 2.2 Actor 契约与无锁边界
* **邮箱与断言**（`Room.kt` / `BattleSession.kt`）：
  * `room.post { ... }`：若 `executor.inEventLoop()` 为 `true` 直接同步执行（零排队开销），否则 `executor.execute(...)` 异步入队。UDP 入口（`BattleUdpBridge`、`HandlerRouterUDP`）均走 `room.post`。
  * `assertInEventLoop()`：在 `Room`（`startGame` / `backToRoom` / `destroy` / `addServerBot` / `removeServerBot`）、`BattleSession`（`start` / `onTick` / `onBomberDie` / `addBomb` / `onBombHit` / `destroy` 等）与 `MonsterBattleController` 关键入口执行 `check(executor.inEventLoop())`，第一时间暴露跨线程违规。
* **房间/战斗层 0 细粒度锁**：
  * `Room`、`Slot`、`BattleSession`、`MonsterBattleController`、`BattleWorldState`、`BotBattleRunner` 内部**不使用 `synchronized`、`ConcurrentHashMap` 或 `@Volatile`**，所有容器均为普通 `HashMap` / `HashSet` / 数组。
* **明确保留同步的外部边界**（不属于单房间内部状态）：
  * 持久化与玩家档案：`PlayerService`、`SqlitePlayerRepository`、`InMemoryPlayerRepository`；
  * 全局只读/懒加载缓存与注册表：`ItemDefCatalog`、`MapItemGenerator.defaultPoolCache`、`BotBrainRegistry`、`ServerConfig`；
  * 网络连接/日志基础设施：`ClientSocket.activeSockets`、`PassportServer.SESSIONS`、`BattleUdpBridge.channelsByPort`、`ColorConsoleWriter`。

### 2.3 统一时钟（虚拟时钟联动）
* `BattleSession.nowMs()` 读取所属 `(executor as? AbstractScheduledEventExecutor)?.ticker()`：
  * **线上**：`SingleThreadIoEventLoop` 的 `ticker()` 为系统单调时钟（锚定开局 wall-clock，免疫时钟回拨）；
  * **单测**：`EmbeddedEventLoop` 的 `ticker()` 为 Netty 4.2 `MockTicker`，调用 `ch.advanceTimeBy(ms, MILLISECONDS)` + `ch.runScheduledPendingTasks()` 时，定时回调与 `nowMs()`（水泡 2.8s 引信、对局超时、推箱/踢泡/海星踢壳去重、Bot tick `dtMs`）**同步精确推进**。
* 回归守护：`RoomActorContractTest.kt` 验证跨线程拒绝、`room.post` 串行执行与虚拟时钟确定性引爆。

---

## 3. 世界模型与核心仿真内核 (`server/sim/`)

在线服务端与离线高速仿真**共用同一套权威物理与规则内核**，避免“两套规则漂移”。

### 3.1 `SimBoard`（权威棋盘状态）
* 全原语定长扁平数组（按 `row * width + col` 索引），零装箱、O(1) 查询：
  * **地形与耐久**：`tileKindOrd`（`EMPTY` / `WALL` / `BOX` / `MOVABLE_BOX` / `PASSABLE_HIDE`）、`tileHp`、`blockTileId`；
  * **箱内隐藏道具与地面道具**：`hiddenItemSeq/Type`、O(1) 格索引 `itemSeqAtCell/itemTypeAtCell` + 紧凑活跃表 `activeItemCells`；
  * **火焰窗口**：`flameExpireAt[idx]` 与 `flameOwnerAt[idx]`，过期判定直接比 `nowMs <= flameExpireAt[idx]`，无需后台清理扫描；
  * **地面障碍/陷阱**：`obstacleAtCell[idx]`；
  * **零 GC 工作区**：预分配 `flameScratch`（十字水柱输出）与 `dangerBuf`（含连锁引爆推演的逐格剩余安全时间，`-1`=安全、`0`=当前火焰、`>0`=距引爆毫秒数）。
* `reset(initialTiles, precomputedItems)` 原地清空并复用全部数组，适配 RL `reset()` 高频调用。

### 3.2 `BattleSimulation`（权威战斗引擎）
* **零 Netty / 零锁 / 虚拟时钟推进**，单核可跑数万 tick/s：
  * **紧凑水泡池**：预分配 `bombPool`（按需扩容）+ `bombIndexAtCell` 实现 O(1) 碰撞与连锁查询；
  * **统一核心规则**：水泡倒计时与连锁引爆、40×40 像素移动碰撞与拐角滑动、拾取道具与角色属性成长（`ActorBattleStats`：泡数/威力/移速）、水柱命中受困、友方触碰救援、敌方触碰补刀、受困超时死亡与阵营胜负判定；
  * **懒计算危险图**：用 `stateVersion` vs `dangerComputedVersion` 标记，仅在有观测读取 `dangerAt` 的帧重算一次；
  * **零分配只读视图**：`SimObservationView` 实现 `BattleObservationView`，直接透读原语数组，供在线 Bot、进化评测、RL 编码器共享；
  * **零装箱副作用输出**：通过 `BattleEventSink` 回调通知移动/放泡/爆炸/拾取/受困/救援/死亡事件——无头模式传 `null` 或 `SimMetricsSink` 零额外开销，在线模式由 `BotBattleRunner` 转为协议广播。

### 3.3 `BattleWorldState`（在线世界门面）
* 挂载在 `BattleSession` 时通过 `BattleWorldState.wrapping(sim)` 直接共享 `sim.board` 与 `sim.slots[i].stats`；
* 修改地形（炸箱、推箱、电钻、爆炸）时同步触发 `sim.invalidateDangerCache()`；
* 在独立世界模型单测中也可不依赖 `BattleSession` 单独构造。

### 3.4 地图与道具确定性生成
* `MapCatalog` 从 `resource/` 解析地图模板（`MapTemplate`：尺寸、初始格子、出生点、`MonsterStageSpec`）；
* `MapItemGenerator` 按 `(template, randomSeed, channelGrade, isPracticeMode, activePlayerCount)` 确定性预计算全图箱内隐藏道具与初始地面道具（`PrecomputedMapItems`），确保服务端对道具类型的认知与客户端一致。

---

## 4. 在线编排、玩法扩展与 Bot 架构

### 4.1 房间与槽位 (`Room.kt` / `Slot.kt`)
* 槽位占用使用封闭代数类型 `SlotOccupant`，编译期杜绝非法组合态：
  * `Empty`（空槽/封闭位）
  * `Human(userId, client)`（远端真人）
  * `ServerBot(profile, brainId)`（服务端 PvP 机器人，协议层伪装为普通玩家，不落盘）
  * `ClientAi(level)`（客户端本地 AI，练习/激战模式）
* 支持 4 种模式：`PRACTICE`、`AI_BATTLE`、`MONSTER`、`NORMAL_PVP`。
* 单房间，全局静态单例，单机版够用并且简单

### 4.2 对局会话 (`BattleSession.kt`)
* 生命周期状态机：`CREATED → RUNNING → RESULT_DISPATCHED → DESTROYED`；`destroy()` 统一取消全部定时任务（`tickFuture`、`gameOverFuture`、`backToRoomFuture`、`managedFutures`、`dartDetonationFutures`、`launchedBombActivations`）。
* 承载在线协议特有逻辑：推箱/踢泡防重发去重、飞镖/本地早爆（`op 108`）、发射泡延时落地激活、地图脚本炮台（`op 133`）、金银岛金钱方块动态掉落（`op 134 → op 295`）、结算缓冲期同灭升级平局与自动回房（`op 155`）。

### 4.3 怪物模式组件 (`MonsterBattleController.kt`)
* 仅 Mode 14 实例化并挂在 `BattleSession.monster` 上，随 `BattleSession.destroy()` 释放；
* 管理怪物网络对象生命周期（`S178`/`C136→S177`/`C137→S179`）、血量与 Boss 狂暴/锁泡/终结、机器人双半身两阶段合体、21 种怪物状态事件、5 种怪物攻击、以及中间小关无缝换盘（`pauseForStageTransition` → `S169 mode=2` → `C131` → `resumeAfterStageTransition` + `S136` + `S178`）。

### 4.4 在线 Bot 适配壳 (`server/bot/BotDriver.kt` & `BotContracts.kt`)
* `BotBattleRunner` 是极薄的协议适配器，**不重复实现物理与战斗规则**，只负责：
  1. 开局出场动画锁（等 `C→S op 172` 或兜底超时，防抢跑覆盖动作 24）；
  2. UDP Peer 保活探测与递增 `udpSeq` 移动帧发送（`BattleUdpBridge`）；
  3. 将 `BattleSimulation` 发出的 `BattleEventSink` 翻译为 `BattleSession` TCP 广播。
* 决策层通过 `BotBrain` 接口 + `BotBrainRegistry` 注册解耦，同一套 `BotBrain` 实现可无缝用于**在线 PvP 房**与**离线无头评测**。

---

## 5. 无头模拟器与 AI / RL 训练层 (`utils/headless/`)

完全脱离 Netty、`Room`、`OpcodeManager` 与日志 I/O，直接驱动 `BattleSimulation`：

* **`HeadlessMatchRunner`（高速批量评测 / 进化 / 锦标赛）**：
  * `runMatch(spec)` 跑纯同步紧循环，支持 `decisionIntervalTicks` 跳帧决策提速；
  * `runBatchParallel(...)` 按线程复用独立 `BattleSimulation` 与 `SimMetricsSink`，多核线性扩展，结果严格按输入 `specs` 顺序确定性返回 `BatchEvalSummary`（含胜率、平局、吞吐 `matchesPerSec` / `ticksPerSec` 与逐槽适应度指标 `SlotMatchMetrics`）。
* **`BattleGymEnv`（强化学习单/多智能体环境）**：
  * **动作空间（`BattleActionSpace`）**：10 个离散动作 = 5 移动方向（`NONE/LEFT/UP/RIGHT/DOWN`）× `{不放泡, 放泡}`；
  * **零分配特征编码（`BattleFeatureEncoder`）**：直接写入调用方预分配 `FloatArray`：
    * 空间张量 `CHW`（12 通道：`WALL, BOX, MOVABLE_BOX, PASSABLE_HIDE, BOMB, DANGER_URGENCY, ACTIVE_FLAME, ITEM, SELF, ALLY, ENEMY, TRAPPED`）；
    * 标量向量（12 维：归一化坐标、炸弹上限/活跃/可用数、威力、移速、存活/受困、时间进度、友/敌存活数）；
  * **奖励塑造（`RewardWeights`）**：支持稀疏终局奖励与击杀/受困/救援/炸箱/拾取/步惩稠密奖励，内部高频复用数组实现低 GC 训练。

---

## 6. 领域、服务与静态数据层

* **`domain/`**：纯业务逻辑与数据模型（`PlayerProfile`、`EquipSlot`、`CharacterRules`、`InventoryRules`、`AppearanceRules`、`StarterKit`），不依赖 Netty。
* **`service/PlayerService` → `repository/PlayerRepository`**：
  * 所有 Handler 对玩家持久化状态（金币、点券、背包、装备、角色、战绩）的读写统一经由 `PlayerService`；
  * 线上使用 `SqlitePlayerRepository`（SQLite + WAL 持久化），单测注入 `InMemoryPlayerRepository`。
* **`data/`**：启动/懒加载客户端 `resource/` 静态资产（`MapCatalog`、`ObjectTableCatalog`、`TileInfoCatalog`、`BattleAttrCatalog`、`ShopCatalogData`、`ItemDefCatalog`、`CsysStr`）。

---

