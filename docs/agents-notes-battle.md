- **对局阶段启动与水泡引爆机制**：
    1. **练习房/单人模式（tst.pcap stream 4）**：
       由 `StartGameReq` (C→S op 92) 触发开始序列：`[111 StartGameResult, 112 GameStartMapInfo, 100 SetPlayer(isStart=true), 136 GameStart]`。
       - **S→C op 112 GameStartMapInfo（对局地图与出生点/角色槽位初始化，165 字节，CA.exe 0x51F29C）**：在开局时初始化随机数种子、主题 ID、加密地图名（`EncodeCipherStr` 经 `0x75daf0` 加密为 10B `"Cemetery04"`）、地图 ID、槽位出生点/角色/队伍标志等。若地图校验失败会弹出 `"InvalidMapReturnToLobby"` 退回大厅。实现见 `packet/room/GameStartMapInfo.kt`。
       - ⚠️ **这份包同时是「开局有几个电脑」的唯一名册**：`CA.exe 0x0051F522` 读 `E1(slotCount)` 写到 `CGameContext+0x154`，`0x0051F52A` 起按 slotCount 循环读 N 条 17B 记录（`E1 slotIdx / E1 spawnPos / E1 bomber / E1 teamFlag / E1 state / E4×3`），每条第一个字节是**真实槽号**（客户端 `0x51F555/0x51F568/0x51F57B` 用它索引 `CGameContext+0x1e0+slot*0x1e4`），不是循环序号。`0x51F29C` 开头那段 10 次循环由 `0x51F2DF` 的 `je 0x51f408` 在练习房模式直接跳过。
         房间阶段 op 89 踢 AI 只清 `CPrepareStrategyAIBattle` 的本地槽位（`0x52B450 → 0x685ED9` 把 12B AI 配置清成 `(0,0,-1)`），**开局仍以 op112 名册为准**。旧实现写死 `Encode1(8)` + `for (0 until 8)` + `team = if (i==0) 0 else 8`，于是无论踢几个，开局都重建 7 个 AI。
         现已改为由 `StartGameReq` 把 `Room.slots` 中「`user != null || isAI`」的参战槽，连同出生点/角色/队伍组成 `GameStartSlotConfig` 传进 `GameStartMapInfo(slotConfigs=...)`（包层唯一入口，必填参数；不再保留 `activeSlots` / `spawnPositions` 第二通道，也没有默认名册）。抓包原值只存在于测试侧 `CaptureFixtures.OP112_SLOT_CONFIGS`，用来逐字节比对 `cap/practice_s2c_op112_167B_0.bin`。参战判据必须与 `BattleSession.start()` 按 `hasSeat()` 定格的参战名单一致，否则会出现服务端按 6 AI 判胜负、客户端显示 7 AI 的错位。回归测试 `GameStartMapInfoTest` 2 项。
         ⚠️ **出生点数量由地图决定**：真端 `CGameSession::LaunchGameStage` 取 `spawns = min(maxPlayer, 8)` 再洗 `0..spawns-1`（`GameSession.ts:1384`），4 人图只有 0..3 四个出生点。旧实现恒洗 `0..7`，4 人图会把玩家放到不存在的出生点。现由 `assignSpawnPositions(mapId, activeSlots)`（`packet/room/GameStartMapInfo.kt`）按参战槽号顺序取用 `MapCatalog.spawnPermutation(mapId)`，`Room.startGame()` 的 JP/TW/CN 分支同源；人数上限查 `MapCatalog.maxPlayerOf(mapId)`。
       **S→C op 136 `GameStart`（开局令，178B，`packet/battle/GameStart.kt`）**（`0x00556b1d` -> `0x00553aa0`）
       会调用 `0x0053291c` 启动对局全局时钟 `CGameClock` 并初始化所有 Bomber 槽位（设置 `m_bActive = 1`）。
       它**不含任何棋盘/地形数据**（旧名 `PracticeBoard` 是误称）：地图与出生点在 op 112，方块表由客户端按
       `resource/fx/Map/*.bin` 模板本地生成。真端把内容拆成 `DoStartGame`(S2C 150) 与 `OnUDPPeerInfo`(S2C 120)
       两个包，EN 合并成这一个：
       - `E4 clockBase`（服务端 `timeGetTime()` 毫秒，客户端只拿它启动时钟，值写进 `CGameClock+5` 后无人读）
       - `E4 sessionKey`（真端 `局次 serial ^ version`；客户端 `0x0054C3E8` 用低 8 位校验局内包：`包内字节 == key ^ CUser+12`。抓包为 0）
       - `E4`/`E4` 两个秒级时长（客户端 ×1000 写 `+13808`/`+13812`，**写后无读取点**；真端同位置是地图模板的
         ghostStart/ghostFreq，但抓包 180/0 与 Cemetery04 模板的 40/30 不符，真端更像会话级覆盖值）
       - `E1 tickFlag`（非 0 → 局内 tick 固定 30ms，否则取配置值 → `CGameSession+63505`）
       - `E4 ip + E2 port + E1 timeout`（本机 UDP 端点 + 对端存活窗口秒数 → `CUDPPeerManBase+1944/1948`、`peer+136`）
       - 10 项（`8 + 2`，`0x0053350A` 取槽数 8 后循环到 `i+2`）：`E1 occupied`，占用时再跟 3 组 `(E4 ip, E2 port)`
         （真端 `UDP_HOST_CAPACITY = 3`；抓包每槽是同一 relay 端点重复 3 次，端口 = 4151 + 槽号）
       ⚠️ `occupied` 是**名册校验**不是"有没有 UDP"：`flag=1` 但名册无人会回 C→S op 149（`0x00549C35(-1,0,-1)`，
       即 Ready Ack）；`flag=0` 但名册有人会直接删掉该用户（`0x006892A2`）。所以必须与 op 112 的参战名单同源。
       本模拟器只有 TCP，所有端点填 0（客户端 `0x00789FD0` 对 `ip/port == 0` 直接跳过，不会去连早已下线的
       66.135.19.7）；回归测试 `GameStartTest` 5 项（含用抓包原值逐字节还原 178B）。
       ⚠️ **练习房绝不能发送 op 170 / op 171**（op 171 的 `0x00558667` 会设置 `[esi + 0x311c] = 1` 开启多人倒计时 UI；若传入 0 秒时限会导致界面顶部倒计时初始即为 0 且超时卡死）。
    2. **局内炸弹状态与引爆机制（S→C op 138 SetBombState / S→C op 141 DetonateBomb / S→C op 148 TileBombExplode）**：
        - **S→C op 138 SetBombState**（`0x55A627` -> `0x5481BD`）：`Encode1(count) + N * [Encode2(bombId) + Encode1(state) + if (state == 0) Encode4(param)]`。生成炸弹时下发 state=1 激活状态；`0x534B18` 收到 state=0 时调用 `0x565E9F` 引爆炸弹。
        - **S→C op 141 DetonateBomb / BombIgnite**（`0x55A600` -> `0x54BD14`）：`Encode1((action << 4) | (slotId & 0x0F)) + Encode2(bombId) + Encode1(x) + Encode1(y) + Encode1(isSpecial) + Encode1(flags) + Encode1(power)`。action=0 为放置水泡，action=4 为引爆炸弹。
        - ⚠️ **S→C op 148 实为 DropObstacleResult（放置地面障碍物，绝非 TileBombExplode！）**（`0x55A69B` -> `0x54BA1A` -> `0x477CEF`）：`Encode1((hasItem<<6) | (obstacleType&0x0F)) + Encode1(x) + Encode1(y)`（3 字节）。`0x477CEF` 根据低 4 位 `obstacleType` 在地图格生成地面陷阱：`1`=地雷、`2`=陷阱、`3`=`Item/BananaGround`（香蕉皮）、`4`=`Item/PushpinGround`（图钉/钉子）。此前误把水泡 `ownerSlotId` 传给 op 148，导致 AI 槽位 3/4 每次水泡爆炸都在原地凭空生成香蕉皮或钉子！水泡正常到期引爆**只需下发 S→C op 138 SetBombState(bombId, state=0)**（`0x534B18 -> 0x565E9F` 已完整执行十字水柱、炸毁箱子与爆出道具）。
        - **水柱动画与伤害判定时序**：**两者共用同一帧计数器，差 0 帧（最多 1 逻辑帧 ≤30ms）**，不存在"动画播完才判伤"的延迟。
          `0x565E9F` 收到 op138 同帧调 `0x46CE44`（`0x566221` 中心 / `0x56632A` 四向）写水柱记录 `(动画id, 帧计数=0, owner, slot)`，初值 0（`0x566267`），**无逐格扩散延迟**；tile 帧更新 `0x46D030`（虚表 `0x893150`）每帧 +1，到 `0x47BF14 = GetAnimCount(id)` 删记录（反汇编 = `(end-start)>>3`）。
          `resource/fx/ObjectTable/ObjectTable.bin` 的 `Bomb/Fire00` 模板 76 个动画、帧项 `(贴图帧,1)`：中心 `FireC01` **9 帧**、四向 `FireL/U/R/D01` **19 帧**（其余 9~20 帧）→ 按 `1000*a3/30`（`0x45CBB8`）= 30ms/帧，即 **≈270ms / ≈570ms**。
          判定在角色帧更新 `0x4757D5 → 0x4751E6`：`0x46CF29` 读同一帧计数 v17 与 `GetAnimCount-1`，窗口 `v17>=2 || v17<=animCount-3`（`0x4752EA/0x4752F3/0x4752F6`）对 9/19 帧恒真 → **帧 0 起生效，危险期 = 动画期**。命中后 `0x65E4E3` case `'0'` → `0x4611C3 → 0x45E8AF(bomber,500)` 本地起泡泡并置 `+0x2AC4=500`（`0x44B9B4` 每帧 -1，归零走 `0x46DAE4` 发 op154 action=5 / op112 0x60），**"命中 → 死亡上报"另有 500 帧 ≈15s**，与动画无关（ms 值依赖 30ms/帧基准）。
          ⚠️ 服务端含义：`BattleSession.onTick` 只在 2.8s 引信到期广播 op138、伤害全本地判，别在 T0 结算；若改服务端权威判定，窗口应为 op138 到达后 **0~19 帧（0~570ms）按十字格逐帧判**；最长动画 570ms < `gameOverDelayMs`(1000ms)，结算延迟已覆盖。
    3. **客户端事件与状态同步上报机制（C→S op 149 EventItemReq）**：
        - **开局就绪通知（Ready Ack）**：当客户端收到 `GameStart (op 136)` 完成本地棋盘与槽位初始化后，于 `CA.exe 0x00553E5F` 自动发送 **C→S op 149**（`slotId = -1 (0xFF)`, `token = userId (7215)`, `action = 0`, `param = -1`，混淆字节 `A5 96 CA 4F BA 5A 69 35 AC 6A`）。此包为对局加载就绪同步包，**绝非放置炸弹**。
        - **局内异常回退与状态上报**：客户端在 `0x0044BD9B -> 0x0044BE31` (收到 op 139 时未找到匹配待确认水泡)、`0x0054A58A` (Action 1: 炸弹计数不一致)、`0x0054A678` (Action 2: 放置炸弹失败回退)、`0x0054BFF7` (Action 3: 碰撞校验不一致)、`0x0054A6E7` (Action 4: 引爆炸弹失败回退)、`0x00549DDF` (Action 10: 特殊道具/事件) 等处发送 **C→S op 149**，作为状态同步/异常回退通知。
        - **局内操作包（C→S op 112）**：局内本地玩家移动、使用道具（Action 0x20）与踢水泡（Action 0x40）等在 `0x0054C8B3` 构造并发送 **C→S op 112**。
- **S→C op 172 = MapEventSync：飞机"出现"的唯一开关，也是空投落物的载体**：
  - 客户端处理链：局内分发器 `0x0055A76D` 表项 → `0x00559FA1`（读 `E2 sessionA / E2 themeId /
    E1 eventId / E4 timeMs / E1 count / count×[E1 itemType, E2 itemSeq, E1 dropRow, E1 dropCol]`）→ 两个会话字段校验
    （`sub_532BC3` / `sub_687C57`，**与 C→S op 132 前两栏是同一对 getter**，值对不上整包静默丢弃）
    → `CGameContext::OnEvent 0x00533DBE`（按 `[event+0x104]` 匹配事件链 `+0x3D558`）
    → `0x0047299C` 激活事件。
  - **事件链里只有一个事件**：`CGameContext` 构造（`0x00536B05`）时 `malloc(0x110)` 建一个
    `CGOItemBird`（"道具鸟" = 空投飞机）塞进 `+0x3D558`，其 ctor（`0x00472526`）把 `+0x104`
    （`sub_47201F` 读的事件 id）写成 **1**。所以 **op 172 的 `eventId` 只能是 1**。
  - `0x0047299C` 做四件事：① `vtable+5` = `sub_457972` → `sub_47F7E0(动画管理器, "Game/AirPlane1")`
    加载**飞机动画**；② 组 `"Wave/" + 名字` 交给 `0x767920` 播**音效**；③ 置计数/条目并把对象激活；
    ④ **把第一条条目的 `dropRow` 写进 `+54`（`+0xD8`）**，Tick 用它算起飞纵坐标。
  - ⚠️ **EN 客户端三份发行包都没有 `Game/AirPlane1` 动画，也没有 `Wave/Game/AirPlane1` 音效**
    （实测 `resource/fx/_idd_manifest.json`：`Game/` 下只有 `SmallBird00..04`，`Wave/` 下只有
    `Npc_SmallBird`；`reference/原版客户端`、`reference/国服最新客户端` 的 fx 包同样没有；且
    `Wave/*.bin` 全是 OggS **音频**，不是画面）。`sub_47F7E0` 查不到就返回 0，鸟没有动画 →
    **无论服务端发什么都不会画出飞机**。本项目在 `resource/fx/` 下补了一份别名资源
    `Game/AirPlane1.bin`（内容 = `Bonus/Airplane1.bin`，8 帧 152×120 的真飞机动画，
    sha256 完全相同），打包器会自动把它作为明文条目加进 idx；要生效必须用启动器重建客户端资源。
  - ⚠️ **timeMs 必须与 op136 首栏 `clockBaseMs` 同一时间基准**：`0x00533DCC` 会算
    `timeMs - [CGameClock+5]`（+5 就是 op136 写入的 `clockBaseMs`）作为鸟的相对启动时刻，
    `0x004725FE/0x00472604` 再用**无符号** `cmp/jb` 判断「是否到起飞时刻」。所以服务端要发
    `clockBaseMs + 对局已进行毫秒`；若只发「对局已进行毫秒」，减法溢出成巨大无符号数
    （本机实测 clockBase≈3600 万 vs elapsed≈5.8 万 → 约 42.9 亿），飞机永远不起飞。
    实现上 `StartGameReq` 只取一次 `serverClockMs()`，同时传给 `GameStart(clockBaseMs=...)`、
    `Room.startGame(gameClockBaseMs=...)` → `BattleSession.gameClockBaseMs` → op172 的 `timeMs`。
  - ⚠️ **起飞高度 = `40 * 第一条条目的 dropRow - 40`**，X 固定在地图右边缘 `地图宽度*40`
    （`0x00472635`），由右往左飞。抓包样本 `dropRow=0` → Y=-40，飞机大半在画面外；
    本项目把条目按 `dropRow` 升序排，飞机就走**最高的那个落点行**（行 2 → Y=40），152×120 的贴图
    完整进画面。
  - **落物就在同一条条目的后两栏**：`dropCol`（第 4 个 E1）是落点列，Tick（`0x004725DA`）里
    `birdX + 2 < 40*col` 时继续等，越过该列就
    `CGameMap_SpawnGroundItem(map, 40*col+20, 40*row-119, row, col, seq, type, 100000)`
    —— `itemType`/`itemSeq` 就是这件地面道具的类型与 `CItemMan` 实例序号。
    也就是说 **一次空投 = 一包 op172 + N 条条目**，客户端自己逐条落地，**不需要 op 173**。
  - 服务端策略：收到 `C→S op 132` 且至少有一件能落地时，**整房广播一包 op 172**
    （`eventId=1`、`timeMs`=上述同域时刻、`count`=落地件数、每件一条
    `(itemType, itemSeq=600..999, dropRow, dropCol)`）。两栏会话值原样取请求者上报的那一对：
    它们在房内是同一份值（context 槽号 0 / 会话 +0x1F4 的主题值），所以广播不会让别家丢包。
    ⚠️ **只认房主连接**（`Slot.state & FLAG_CHIEF` 那个真人槽的 client，`Room` 通过
    `hostClientProvider` 注入）：双人局里两名玩家的客户端各自本地跑同一套时间轴 + `rand()`，
    都受理就会一次飞机双倍空投；非房主的请求直接丢弃，但**广播仍然发给全员**。
    "飞机表现不对"的四层原因：① 旧实现从不发 op 172；② 缺少动画资源；③ timeMs 与 op136 时钟基准
    不同域；④ `dropRow=0` 导致起飞过高。
  - ⚠️ 不要恢复"每 ~400ms 周期广播 op 172"：真实服那套节拍只是维持事件时间轴，本项目改成
    **一次空投 = 一次激活**（每次激活都会重新播一遍波/重置鸟的状态）。
  - 复现脚本 `tools/rev_op172.py`（分发表 + 处理器反汇编 + 抓包样本解码）。

- **局内放置水泡与引爆完整闭环（C→S op 106 SetBomberEventReq / S→C op 139 SetBomberEvent）**：
    1. **客户端放置水泡请求（C→S op 106，按标志位变长）**：玩家或 AI 放泡时（`0x006375A1` / `0x00534CCA`），先由 `CBombBag::0x0044C056` 在本地水泡池 `[esi+0x3c]` 分配待确认水泡（`+0xc0=1, +0x90=-1`），通过 `0x0044BFE0` 生成全局唯一 `bombToken = slotId + 8*k`（存入 `bomb+0x13c`，第 1 轮恰等于 `slotId`，第 2 轮为 `slotId+8`），再经 `CGameMsgCache::0x005391AB -> 0x00539A4B` 发送 **C→S op 106**。
       - 定长 11B = `E2(sessionId) E1(slotId) E4(bombToken) E1(originGridX) E1(originGridY) E1(reservedField) E1(bombFlags)`；`sessionId` 是 `sub_532BC3(gameSession)` 的场次 id（op139 开头校验，必须原样回显），`reservedField` 是客户端 `v6+36` 保留栏（接收侧读出即丢弃），`bombFlags` 低 4 位 = 威力、`0x80/0x40/0x20` 是 `0x00539A4B` 按队列状态置位的特性位。
       - ⚠️ **`bombFlags & 0x20`（发射型水泡 / 坦克炮泡）时追加 5B → 共 16B**：`E1(landingGridX) E1(landingGridY) E1(launchDirection) E2(flightRange)`。前 3 个 E1 是落点格与方向，客户端 `sub_54A3EA → sub_534C3D → sub_4598AB` 把它们写入水泡 `+156/+168/+304`（`sub_459A0B` 按 40px/格换算像素）。实测样本 `A5 69 5A 96 CA 53 BD 50 5B 5A 7D 50 56 58 A2 B9` → session=0 slot=0 token=40 炮口=(10,1) reserved=0 flags=0x27(power 7 + 0x20) 落点=(10,12) 方向=2 射程=2000。
       - 服务端 `handler/room/SetBomberEventReq.kt` 按 `0x20` 续读 5B，用**落点**注册 `BattleSession.addBomb`（`isSpecial` 也由此位判定，不是旧的 `flag0 != 0`），角色槽位仍记炮口；`flightRange` 只上报、op139 不读故无需回显。残包（标志置位但扩展字节不足）退回炮口，不得越界读断线。回归测试 `src/test/kotlin/bnbemu/netty/SetBomberEventTest.kt`。
    2. **服务端确认与倒计时注册（S→C op 139，同样变长）**：服务端在 `SetBomberEventReq.kt` 收到 op 106 后，必须：
        - 调用 `BattleSession.addBomb(slotId, landingGridX, landingGridY, bombId = bombToken, isSpecial = bombFlags & 0x20)` 将水泡加入 `BattleSession.bombs` 并启动 2.8s 倒计时；
        - 回显 **S→C op 139 SetBomberEvent**：定长 24B = `E2(sessionId) E1(slotId) E4(bombToken) E4(0) E4(0) E1(originGridX) E1(originGridY) E1(reservedField) E1(bombFlags) E2(bombId) E2(0) E1(0)`；**当 `bombFlags & 0x20` 时必须在 `bombFlags` 之后、`bombId` 之前补写 3B `E1(landingGridX) E1(landingGridY) E1(launchDirection)`（→ 27B）**。客户端 `0x0054A3EA` 读到 `v6 & 0x20` 会多解码 `v18/v19/v20` 三个字节，漏写就会把 `bombId` 的字节当成落点格（实测变成 (165,65) → 40px/格 → 水泡画到屏幕外），且 `bombId` 错乱导致后续 op138 引爆按 id 找不到泡。2026-11-14 根因定案并修复，常量 `bombFlagLaunched` 定义在 `packet/room/SetBomberEvent.kt`。
        - ⚠️ **发射型水泡必须延时补一包 S→C op 138 `SetBombState(bombId, state=1)`「落地激活」**（2026-11-14 23:24 实测「停在障碍前永不爆炸」根因）：普通泡由 `sub_45AB56` 写入 `+192=1`（已激活）、`+292=0`；发射泡被 op139 的 `sub_534C3D -> sub_4598AB` 改成 `+192=0`（未激活）、`+292=1`（飞行中），且只 `sub_5606C6` 清旧格、不 `sub_560693` 占新格。`sub_565E9F` 引爆要求水泡已激活，而服务端 `state=0` 路径 `sub_534B18` 没有激活补偿，单发 `state=0` 会静默失败，这就是水泡永远不炸的原因。客户端本地撞到图钉（`obstacleType=4`）时有一段补偿 `if (+192 == 0) sub_45976E(this,-1)` 再 `sub_565E9F`（`CA.exe.c:79375`），所以「只有射到钉子才立即爆炸」。`sub_534B18` 的 `state=1` 分支正好调 `sub_45976E(v7,-1)` 设 `+192=1`、清 `+292`、`sub_560693` 占格，且 `a2 == -1` 时不覆盖 `+0x90`，后续 `state=0` 仍按同一 id 找到泡。**顺序必须 op139 在前**（先创建/匹配水泡）；但不能紧跟着发，否则 `sub_45976E` 会清掉 `+292` 截断发射动画。现由 `BattleSession.scheduleLaunchedBombActivation` 延时 `BattleConfig.launchedBombActivationDelayMs`（默认 **500ms**，可调）下发，**刻意不改 `expireAt`**，2.8s 引信仍从收到 op106 起算；到点由 `BattleSession.activateLaunchedBomb` 检查 `bombs` 里该 id 是否还活着，已被飞镖/钉子 `onObjectHit` 或 `onTick` 提前引爆移除则直接跳过，不给死泡发激活包。排程用 `ScheduledFuture` 记录，幂等且 `BattleSession.destroy()` / `Room.reset()` 会统一 cancel；普通泡不需要这包。回归测试 `SetBomberEventTest` 7 项。
        - 客户端 `0x0054A3EA -> 0x00534C3D -> 0x0044BD9B` 用第 3 栏 `bombToken` 匹配待确认水泡（`0x0044BE05`），匹配成功后调用 `0x0045976E` 将 `bombId` 写入 `bomb->m_nBombId (+0x90)` 并扣减 `pendingBombs[slotId]`。
    3. **2.8s 到期引爆（仅 S→C op 138 state=0）**：`BattleSession.onTick` 到期后仅广播 `SetBombState(bombId, state=0)`（不发 op 148）；客户端 `0x00534B18 -> 0x00534338` 按 `bombId` 查找到 `bomb+0x90` 匹配的水泡并调用 `0x00565E9F` 引爆、清除棋盘格与危险区、调用 `vtable[+0x0c](0)` 释放槽位水泡容量，AI 随即恢复移动与下一轮放泡。实现见 `handler/room/SetBomberEventReq.kt` + `packet/room/SetBomberEvent.kt` + `server/BattleSession.kt`；回归测试 `tools/test_ai_sync.py`。
    4. **飞镖引爆水泡（C→S op 121 + op 108 → S→C op 138）**：
       - `op 121` (`0x00539CC2`，入队点 `0x00465EC8`) 8B = `E1(0) E2(起点Xpx) E2(起点Ypx) E1(方向) E2(射程px)`；
         `op 108` 6B = `E2(targetObjectId) E1(gridX) E1(gridY) E2(delayMs)`，`delayMs` = `1200*射程px/1000 - 2*ping`（贴脸飞镖可能钳位为 0；水泡本地早爆亦发 `delayMs=0`）。
       - ⚠️ **飞镖命中绝不本地引爆**：`0x00465EC8` 命中分支只有 `CSendPacket_CtorWithOp(108)+Send`，全函数无 `sub_565E9F`；
         CGODart 只是本地飞行动画 + 射线命中判定。客户端在等服务端下令：`S→C op138` (`0x005481BD → 0x00534B18 → 0x00534338 → 0x00565E9F`)。
         曾误把 `0x0046DFAD`（`sub_5B67BA` vtable 调用，水泡自身帧更新撞障碍时本地引爆）当成飞镖路径，已纠正。
       - ⚠️ **`op108` 的 `objId` 实为 `bomb+144` = `bombId`**：`sub_45AB56` 将 op139 的 `bombId` 写入 `bomb+144`，
         `sub_534338`、`C2S_Op108_And_Op154_Action1` 与飞镖 `sub_465EC8` 读的都是同一个 `sub_44B67A(obj+144)`（未确认泡为 `0xFFFF`）；
       - 服务端实现 `BattleSession.onBombHit`（`server/BattleSession.kt`）：
         1. `targetObjectId != 0xFFFF` 时**先按 `id == targetObjectId` 精确匹配**活跃水泡；
            若未命中（例如 `op 139` 尚未回填的 `0xFFFF` 本地早爆泡），再按 `(gridX, gridY)` 兜底；仍未命中或越界则跳过。
         2. 找到即**立刻从 `bombs` 移除**并取消 `launchedBombActivations` 尚未触发的落地激活排程
            （既对连发重复上报去重，也防止 `onTick` 2.8s 二次引爆或补发 `state=1`）。
         3. 按 `delayMs` 延时向**包含发射者在内的全体客户端**广播 `S→C op138 SetBombState(bombId, state=0)`：
            - `CGOBomb::Update` (`sub_45A633`) 命中图钉/连锁火焰/发射泡落地邻火发 `op108(delayMs=0)` 后会本地引爆并把 `bomb+240` 置 `1` 锁住 `CBombBag::AllocBomb` 槽位，**唯一正常解锁路径就是收到服务端回发的 `S→C op138 state=0`**（`sub_534B18` 先清 `bomb+240`，再因 `bomb+8==0` 直接返回、不重复引爆）；
            - 贴脸飞镖同样会钳位出 `delayMs == 0` 且客户端本地并未引爆，也必须包含发射者。
       - handler：`handler/room/ThrowDartReq.kt`（op121，仅解析）、`handler/room/BombHitReq.kt`（op108）；
         `EN_18_recv.yaml` 里旧的 `PlayEmotionReq: 108`（真端 TS 另一版本语义）已注释。
         回归测试 `ThrowDartReqTest` / `BombHitReqTest` / `DartDetonationTest`。
- **局内炸箱子、爆出道具与拾取道具/障碍物闭环**：
    1. **炸毁可破坏方块上报（C→S op 126 DestroyBoxReq，`0x0054CE36`）**：水泡爆炸在 `0x00476F31` / `0x0047739B` 本地消除方块并生成隐藏道具（`0x00471F4B`）后，发送 5B `E1(gridX) E1(gridY) E1(slotId) E2(nextBoxState)`。服务端 `DestroyBoxReq.kt` 消费即可。
    2. **水泡炸出地面道具列表与角色状态上报（C→S op 154 BomberEventReportReq，`0x0053DD08` / `0x0046DB1D`）**：
        - `action = 5`（`0x0046DB1D`，`CGOGameBomber::OnDie`，4B `E2(slotId) E2(5)`）：角色死亡上报。服务端必须广播 **S→C op 159 BomberDie(slotId)**（`0x0054C378`）触发客户端播放死亡动画与淘汰；若玩家阵亡（slot 0），须依序广播 **S→C op 169 InitGameResult**（创建 `CGameResultDocument` 与结算 UI）+ **S→C op 150 GameResult**（填充结算金币经验与结果，触发结算弹窗 `0x00558EE1`）。缺少 169/150 不弹结算窗。
        - `action = 4`（`0x0053DDD1`，变长）：`0x00565E9F` 爆炸结算末尾调用，发送 `E2(0) E2(4) E2(slotId) E2(count) + count * [E2(itemSeq) E2(gridY) E2(gridX) E1(flag)]`。
        - `action = 2 / 3`（`0x0046D986` / `0x0046D9F8`，4B `E2(slotId) E2(2/3)`）：角色受困/被救状态变更。
        - `action = 1`（`0x0046D5C3` / `0x0053DD81`，8B `E2(slotId) E2(1) E4(token)`）：实体/炸弹 token 同步。
        - `action = 0`（`0x0046133A C2S_Op154_Action0`，8B `E2(slotId) E2(0) E2(prevItemId) E2(prevCount)`）：拾取 `ItemAttr.d2 != 0` 的主动道具（飞镖/针/盾等）覆盖快捷栏时，上报槽位内原有的旧道具 ID 与剩余数量（空槽时 `prevItemId=0xFFFF, prevCount=0`），**并非使用自救针**。
        - ⚠️ 绝不可在收到 op 154 时未匹配 action 就盲目读取额外字节或无条件广播死人，否则炸箱子会误杀玩家、角色死亡时会因越界断线。
    3. **拾取地面道具（C→S op 110 EatItemReq → S→C op 143 EatItemResult）**：玩家或 AI 踩到道具时由 `CGameMsgCache::0x0053922F -> 0x00539B63` 发送 **C→S op 110**（20B = `E1(slotId) E1(gridX) E1(gridY) E2(itemSeq) E1(itemType) E4(0)×3 DecodeStr("")`；原 TW_5 误配为 144）。服务端必须广播 **S→C op 143 EatItemResult**（`0x0055A64B -> 0x0054BE87`，原 TW_5 误配为 358）：`E1(slotId) E1(gridX) E1(gridY) E2(itemSeq) E1(itemType) + [14B 金币袋扩展字段 E1(1) E1(0) E4(10) E4(0) E4(0)]`，客户端收到后通过 `0x00539313` 移出待确认队列并调用 `CBomber::OnEatItem (+0x180)` 销毁地面道具、生效属性加成。
       ⚠️ **属性只在"服务端真的把该格那件拿下来"时生效**（`BattleSimulation.eatGroundItem` 里仅当 `removeGroundItemAt` 返回 `-2` / `ITEM_NOT_FOUND` 时只回显、不加属性；`-1` 表示格上有道具但类型未知，仍按调用方 `itemType` 首次生效）：单个正常客户端的 `CGameMsgCache::0x00539B63` 发包后会置 `+20 = 1` 不再周期重发，但多端/Bot 抢吃同一格、道具被烧毁/箱压后迟到上报、或改包/重放重复发包仍会命中已空格子，不去重就会重复加 buff。**不能按 `itemSeq` 去重**——动态序号 600..999 被回收后会合法地再次出现（见 `allocateDynamicItemSeq` 的跳过占用）。
    4. **踩地面障碍物（C→S op 111 EatObstacleReq → S→C op 144 EatObstacleResult）**：踩到地面陷阱/障碍物时由 `0x00539C38` 发送 **C→S op 111**（3B = `E1(slotId) E1(gridX) E1(gridY)`），服务端回显 **S→C op 144 EatObstacleResult**（`0x0054A684`，3B 同构）触发障碍物效果并移除障碍物。
    5. **「生成」地面道具的唯一入口是 S→C op 295（反向：C→S op 134）**：客户端 `sub_548AF3` 对每个 `(itemSeq, row, col)` 先查 `sub_56133D(map, row, col, 1, 0)`（该格是地板且没东西），再调 **`CGameMap_SpawnGroundItem(map, srcX, srcY, row, col, itemSeq, itemType, 10)`**（`0x0055C96F`）→ `CItemMan_SetItemType/ActivateItemSlot/SetItemGridPos` + `CGOItem_Spawn`（从 `(srcX, srcY)` 像素抛物到该格）。**它不区分道具种类**，所以可以拿来发任意 `itemType`（调试命令 `!ride` 就靠它把载具摆到角色脚下）。
       ⚠️ `itemType`（op 143 / op 295 的第 1 栏 E1）是 **`ItemAttr` 的记录下标**：客户端 `0x0054BE87` 与 `0x0054BF1C` 都按 `244 * itemType + CItemAttr` 取记录，`+172` 是 action。整表 **143 条**，前面 13~23 是 11 条 `Item/EventItem00..10`（资源名 `Icon/...`，`tools/parse_item_attr.py` 会把它们过滤掉，**直接用它打印的序号会整体少 11**）。载具（`action == 2`，记录 `+184` = 船 id）在下标 **25..37**：`25` 飞艇 / `26` 猫头鹰 / `27`·`28` 乌龟 / `29` 破飞艇 / `30`·`31` 章鱼 / `32` 轨道车 / `33` 小鸡 / `34`·`35` 卡丁车 / `36` 坦克 / `37` 幼虫。
    6. **骑乘（坦克/猫头鹰…）完全是客户端本地行为**：吃掉 `action == 2` 的道具后 `sub_534E41 → sub_66064D → sub_65FE86(case 2)` 调 `CBomber::vtable+260(船id, 像素x, 像素y)` 把角色放到载具上，服务端**没有任何包**可以"命令"角色上载具。所以只能"把载具道具摆到角色所在格 → 客户端自己踩到就发 op 110 → 回 op 143 即骑上"。
       调试命令 `!ride <vehicle> [row col]`（`server/ChatDebugCommands.kt`）就是这么做的；默认落点取 `BattleSlotState.gridX/gridY`，它的来源只有动作类 **C→S op112 的像素坐标**（`handler/battle/BomberActionReq.kt` 现已在每个 action 分支前统一 `updateSlotGrid(posY/40, posX/40)`）与放泡 op106 —— 客户端不为"移动"单独发包，所以长时间只走路时该坐标是旧的，此时显式给 `row col`。回归测试 `src/test/kotlin/bnbemu/netty/RideCommandTest.kt` 9 项。
- **推动可移动箱子（C→S op 109 PushMovableBoxReq，2026-11-04 逆向 CA.exe 确认；复现脚本 `tools/rev_op109.py`）**：
    1. **触发链路**：队列由 `0x005393C2`（7 参数：slot + 5 字段 + 立即发送标志）填充，唯一调用者 `0x0054CABA` 是角色移动/碰撞时**尝试推动可移动方块**的处理（`0x005618B3` / `0x0055E32C` / `0x0055D9C2` / `0x0055C845` / `0x0055E42F` 校验格子与像素坐标 `*0x28`），由本地帧循环 `0x0046D878 → 0x0054EC0D` 驱动。⚠️ 该函数**只做校验 + 入队，没有任何本地位移调用**（0x0054CABA 尾部即 `0x5393C2` 后 `ret 0x10`）；`CAIGoalPushBlock` 只是 AI 决策层，所谓「客户端已完成本地预测」的旧结论是**错的**。
    2. **载荷 7B = `E2(boxSeq) E1(gridX) E1(gridY) E1(targetX) E1(targetY) E1(slotId)`**：字段宽度用同一个 `[cache+0xD8]` COutPacket 对象的 C→S op 110（`0x00539BAE`，`E1`×3 走虚表 `+0x20`、`E2(itemSeq)` 走 `+0x28`）交叉验证，编码点 `0x00539D73` 本身也可见 `movzx cx,[edi+4]`(E2) 与 5 次 `+0x20`(E1)。实测日志 `A5 60 59 58 59 59 5C` 经 `xor 0x5A / 0xA569` 解出 `(1, 1,3, 1,4, 0)`，即把箱子从 (1,3) 推到 (1,4)。末字节是客户端 CGameMsgCache 待确认队列的槽位（OnTick 循环下标 0..7），不是玩家槽位。
    3. **服务端必须广播 S→C op 142 `MovableBoxMove`**（2026-11-05 定论）：局内 S→C 分发器入口 `0x0055A4D8`（`Decode2 0x78F090` 读 2B opcode）在 `141→0x54BD14(DetonateBomb)` 与 `143→0x54BE87(EatItemResult)` 之间，`142` 走 `0x54A5F9`：依序 `Decode2 + 5×Decode1`，然后 `call 0x565CE0` —— **该函数是全 `.text` 里唯一移动可移动箱子的实现，且全文件只有 `0x0054A668`（即 0x54A5F9 内）这一个调用者**，证明箱子位移 100% 由服务端驱动。`0x565CE0(map, idx, x1,y1, x2,y2, slot)`：`map+idx*4+0x19A23C` 取 `CGOTileMovableBox`（idx 即 op109 的 boxSeq）→ 要求 `[box+0x88]/[box+0x8C]` 等于 (x1,y1) → 清源格 `0x5606C6`/`0x5608CF(_,0)`、占目标格 `0x560693`/`0x5608CF(_,1)`、虚表 `+0x64` 更新像素位；失败则 `0x549C35(slot,2,-1)` 回 C→S op 149 回滚上报。广播载荷与 op109 **逐字节同构**，原样回放即可（含推箱者本人）。实现：`packet/room/MovableBoxMove.kt`(`EN_18_send.yaml: MovableBoxMove: 142`)、`server/BattleSession.kt` `onMovableBoxPush` 去重 + `BC`。**去重必要**：持续推箱时 OnTick 每 >5 帧重发同一动作，而 `0x565CE0` 会校验「箱子仍在 (x1,y1)」，重复广播第二次必然失败并触发回滚包，故同 boxSeq+同 src/dst 的上报在 `movableBoxDedupeWindowMs`(默认 400ms) 窗口内只播一次；窗口必须有限，否则某端漏包导致箱子没动时玩家再推也无法重播自愈、箱子会永久卡死。⚠️ 旧 TW_5 的 S→C op 155 / 357 在 EN 客户端没有任何分发分支，发了会被静默丢弃；EN 也没有 C→S op 143 发包点。回归测试 `src/test/kotlin/bnbemu/netty/PushMovableBoxTest.kt` 7 项（handler 绑定 / 7B 实测样本解码 / 残包防御 / 广播 opcode=142 / 广播载荷逐字节对比 / 重复上报不重播 + 连续推动可播 / 越界丢弃）。
- **局内道具「电钻 (Drill)」：C→S op 124 DrillReq → S→C op 156 DrillResult**：
    1. **道具定位**：`resource/fx/Attr/ItemAttr.bin` 里 `Drill` / `Item/Drill` 那条记录的 action 栏 = **27**
       （相邻 `RemoteBomb` = 28）。物品使用分派器 `0x0065E4E3` 按 action 分支：
       `case 26 → 0x4660E6`（C→S op 112 action=0x80）、`case 27 → 0x46636B`（**本包 op 124**）、`case 28 → 0x46649B`（遥控炸弹）。
       按键调用链：`0x00461479`（先经 CItemMan 校验持有量）→ `0x65E4E3` → 本包。
    2. **客户端行为（`0x0046636B`）**：`sub_5618B3(map, x, y, dir, &x, &y, 0)` 沿角色朝向（虚表 `+180`）trace 出**目标格**
       （不是脚下），目标格上若有「可破坏方块 `vtable+88()==1`」或「地面障碍 `sub_55E42F != null`」才继续；
       随后播本地音效 `0x2C` 并直接 `CSendPacket_CtorWithOp(124)`。**全函数没有任何本地消块、也没有本地动作设置**。
    3. **载荷 3B（三个 `+0x20` = E1，与 op 106/109 同一套 COutPacket 虚表）**：
       `E1(gridX 行 0..12) E1(gridY 列 0..14) E1((slotId << 4) | (dir & 0x0F))`。
       实测（2026-11-18 用户日誌）：`5F 5F 5B` → `(5,5, slot0, dir1)`；`5A 5E 5A` → `(0,4, slot0, dir0)`。
    4. **消块只能由服务端下令**：局内 S→C 分发器 `0x0055A4D8` 的 `case 156 → 0x0054987D` 依序读
       `E1 行 / E1 列 / E1 (slot<<4)|action`，然后
       · `sub_55EAC3` 越界整包丢弃；
       · `sub_560529 → vtable+88 >= 1 → sub_476F31(tile, 0)` 销毁方块（**与水泡炸箱子同一函数**，它结尾还会回 C→S op 126 上报）；
       · `sub_55E42F → sub_47739B(obstacle, 0)` 连带销毁地面障碍（香蕉皮/图钉/地雷）；
       · `sub_533D5C(slot) → vtable+92(action + 35)` 播 35..38 四套电钻动作。
       全 `.text` 里**只有这里**能从封包销毁任意格方块 —— 这就是 op 124 的 S→C 端。
    5. **实现**：`packet/room/DrillResult.kt`（`EN_18_send.yaml: DrillResult: 156`）、
       `handler/room/DrillReq.kt`（`EN_18_recv.yaml: DrillReq: 124`）、`BattleSession.onDrill`。
       广播**含使用者本人**（他本地没炸过），与 op109→op142、op107→op141 同构；载荷与请求逐字节一致。
       服务端没有方块/地图状态模型（消块在各客户端本地确定性重算），故只校验「槽位 0..7」+「坐标不越界」，
       不做去重（op 124 是按键一次发一次，直发不走 CGameMsgCache 待确认队列）。
    6. **回归测试** `src/test/kotlin/bnbemu/netty/DrillTest.kt` 11 项（双向 opcode 绑定 / 两个实测样本编解码 /
       端到端广播逐字节对比 / 朝向与槽位 nibble / 残包与多余字节防御 / 越界槽位与越界坐标丢弃）。
- **道具表全量清点（`fx/Attr/ItemAttr`）**：解析脚本 `tools/parse_item_attr.py`
  （记录 = `[len][name][len][Item/资源][d1][d2][action][5×3×u32 效果参数]`；action 在 record+172，
  `0x0065E4E3` 读的 `base+196` 就是它）。共 **132 条记录 / 38 个 action**，只有 **6 个 action 会发 C→S 包**：
    1. **action 21 飞镖**（`ItemDart` / `ItemDartC`）→ `0x465EC8` 发 C→S op 108（命中）+ op 121（发射队列）。✅ 已实现。
    2. **action 26 弹簧**（`Spring` / `SpringG` / `SpringC`）→ `0x4660E6` 发 C→S op 112 `action=0x80`
       （`E1(slot|0x80) E2(x) E2(y) E1(x2) E2(y2) E1((count<<4)|dir)`，弹跳落点）。⚠️ `BomberActionReq`
       只分派 0x20/0x40/0x60，0x80 被忽略 —— 本人本地跳没问题，只是别的客户端要靠后续移动包才看到。
    3. **action 27 电钻**（`Drill`）→ C→S op 124。✅ 本条。
    4. **action 28 遥控水泡**（`RemoteBomb` / `RemoteBombG`）→ `0x46649B` 走 `CGameMsgCache::0x005391AB` 队列发
       **C→S op 106**，第 9 参数传 1 → `0x00539A4B` 把它写进 `bombFlags` 的 **0x40** 位
       （队列项 +28 = 0x40 / +24 = 0x80 / +32 = 0x20 即发射泡扩展）。⚠️ 服务端 `SetBomberEventReq`
       只认 0x20，0x40 也照常挂 2.8s 引信 → **遥控泡会自己提前炸**，要做到"手动引爆"必须按 flag 挂起倒计时。
    5. 另外每条道具**用成功后**都会补一包 C→S op 112 `action=0x00`（`0x00461479` 尾部：
       `E1(slot) E2(x) E2(y) E1(用掉数量) E1(itemId) E1(剩余) [E4(bagItemSeq)]`）—— 这是"背包/快捷栏扣减"的唯一上报点；其中 `action 23/46`（自救针）已映射至 `BattleSession.onHumanSelfNeedle(slotId)`（受困时清状态并广播 `op 146 state=12`）。
    6. **action 45 情侣针**（`ItemCpNiddle`）→ `0x46271B` 发 **C→S op 112 `action=0xB0`**
       （`E1(slot|0xB0) E2(目标x) E2(目标y) E1(目标槽位) E2(itemSeq)`）：救队友脱困。
       已映射到 `BattleSession.rescueBotSlot` / `freeBomber(目标槽, saver=自己)`（S→C op 146 state=3）。
       ⚠️ `op 154 action=0`（`0x0046133A C2S_Op154_Action0`）是拾取 `d2 != 0` 主动道具入槽时上报旧槽位道具（`E2(slot) E2(0) E2(prevItemId) E2(prevCount)`）
    7. 其余 32 个 action **纯本地、无发包点**（属性类 1 / 骑乘类 2 / 障碍放置 11 的 `vtable+292` /
       修理 12 / 盾 29 / 传感器 30 / 氮气 31 / 燃料 32 / 空心泡 33 / 饼干 34 / 刺猬 41·42 /
       人参 48 / 奖励与金币 90..100 等），服务端不需要任何处理 —— 唯一例外是 **action 47 救援币 / 49 复活券**
       （`vtable+388 / +392`）属于复活链路，`BattleSession.reviveBomber`（S→C op 160）早已就绪但**没有调用点**。
- **对局结束判定（赢/输都是服务端下令，2026-11-05 二次修正：改用 op 112 action=0x60）**：
    1. **op154 action=5 只对真人玩家成立，AI 阵亡永不上报**（2026-11-05 定论，含客户端铁证）：
       死亡链是 `0x46897x`（CBomber 帧更新：`0x45CE9E` 命中判定 → `bomber+0x2AC4` 倒计时归零）
       → `vtable+0x1E0 = 0x46DAE4`（对所有 bomber 都会调用）→ **`0x46DB01` 先调 `0x45FBD3`**，
       `je 0x46DB5C` 不通过就整个跳过发包。`0x45FBD3` 的判据是 `0 <= bomber+0x4D0 < 2`；
       `+0x4D0` 就是 `0x45F0xx` 调试格式化串 `0x892838 "m_selfidx = "` 所指的**网络玩家序号**
       （相邻的 `+0x4DC` 是 `0x89282C "m_faislot"` = AI 槽号）。bomber 初始化（`0x4680xx`）把
       `m_selfidx` 置 **-1**，真人序号只在 `0x639FE3` 的"遍历玩家"循环里经 `0x45FDDD` 写入 0/1。
       → **AI 的 m_selfidx 恒 -1，闸门永不通过**。实测日志（1510 行 / 72 个 op154）里 action 只有
       `4 / 1 / 0`，**没有 2 / 3 / 5**，所以"AI 被困/被救会上报"的推测也是错的，别再拿 action 2 兜底。
    2. **真正的结束信号：C→S op 112 action = 0x60**（`CA.exe 0x54B380~0x54B450`，帧更新每帧跑）：
       ```c
       int cnt[9] = {0};                                  // [ebp-0x5C], 0x24 = 9*4
       for (b in bombers) if (b->vtable[0xAC]())  ++cnt[b->+0x84];   // +0x84 = 队伍号 (0..8)
       if (countNonEmpty(cnt) > 1) return;                // 还有两队以上 → 继续打
       for (b in bombers) if (b->+0x8 && b->vtable[0x150]() == 0)
           0x54A773(b);                                   // 发 op112: E1(0x60|slot)+E2(x)+E2(y)
       ```
       `vtable[0x150] = 0x45FBA0`（`m_selfidx<0 && m_faislot==0` 才跳过）→ 真人和 AI 的存活者都会发。
       **客户端每帧重发，直到服务端下发结算**：实测杀光 AI 后连发数百条同一条 `3A A5 39 A7 6E`
       （slot 0 / x=80 / y=519），同时其它局内包全部停摆 —— 就是"对局卡住不动"的真身。
       → `handler/room/BomberActionReq.kt` 已接 `0x60 -> Room.battle?.onLastTeamStanding(slotId)`，
       `BattleSession.onLastTeamStanding` 按"存活方是真人槽还是 AI 槽"决定谁胜，用 `gameOverSent` 去重，
       补记落败方 `matchState = DEAD`，然后走 `op169 → op150` 结算二连。
    3. **op154 action=5 路径保留**，用于玩家自己阵亡（以及将来真正的多真人房）：
       每个 `BattleSlotState` 带三态 `matchState`（`OUT_OF_MATCH / ALIVE / DEAD`，开局 `Room.startGame → BattleSession.start()`
       按「座位上有人?ALIVE:OUT_OF_MATCH」重置）。`OUT_OF_MATCH` 同时充当 `onBomberDie` 的守卫，
       挡掉给空槽广播 op 159 的错位包。
        - **人类全灭** → AI 胜，`op 150 winnerTeam = 1`（胜利方槽位取一个仍活着的 AI）；
        - **AI 全灭 && 人类存活** → **玩家胜**，`op 150 winnerTeam = 0`（玩家槽位 0）；
        - 同一槽位的重复上报只广播一次 op 159，`gameOverSent` 保证结算只下发一次，1.5s 延迟
          （`BattleConfig.gameOverDelayMs`）是为了让阵亡动画播完；
        - 顺序 `op 169 InitGameResult → op 150 GameResult`，缺 169/150 不弹结算窗。
    4. ⚠️ **走 action=0x60 路径时不要补发 op 159**：AI 的阵亡动画是客户端本地播的（OnDie 本地调用，
       只是发包被 m_selfidx 卡住），服务端再发 159 会让死亡动作重播。`onLastTeamStanding` 只补记状态。
    4.1 **结果页字段语义（2026-11-08 逆向定案，`packet/room/GameResult.kt`）**——此前这两个字段都是按布尔量猜的，全都猜错：
       - `op150` 头第 1 字节 `gameType`（doc+6612）**必须为 0**。结果页装配函数 `0x558EE1` 开头即
         `if (*(dword *)sub_53E1B4(doc) != 0) → new CGOMissionGlyph + 贴图 "Game/Mission"`（`0x44DAE3/0x44DB94`），
         于是普通练习房的结果页顶部会盖一枚 **"MISSION PERFECT!!" 通关印章**。旧实现写死 `Encode1(1)`，这就是它的来源。
       - 每个槽记录的 `+68`（Human 第 2 个字段 / AI 第 1 个字段）**不是 win/loss 布尔，而是"结果标签贴图帧索引"（0..4）**：
         列 2 绘制 `0x46F544 → 0x53E7CF(target, x, y, slot+68)`，实测帧 **0 = "YOU WIN!!"、1 = "PERFECT!!"**。
         旧实现（真人 `winnerTeam==0?1:0`、AI 恒 0）导致真人显示 PERFECT!!、AI 显示 YOU WIN!! —— **两行都是"赢"的帧**，
         这就是"杀死电脑对手后电脑对手仍显示胜利"的原因。输的一方要写 `LOSE` 帧（当前取 2，待实机复核）。
       - 僵尸模式 `0x5B574B` 把 `slot+68` 与 `header.winnerTeam` 按 `(0,0)/(1,2)` 配对比较 → 该字段同时承担"阵营/结果编号"语义，
         绝不可当 0/1 布尔复用。
       - 列内容：`doc+6624`（头第 4 字节）== 0 → 第 4 列画 `slot+72/+76`（KILLS/SAVES）；非 0 → 画 `slot+84/+92`（EXP/LUCCI）。
       - **EXP% / LUCCI 两列的数据源（2026-11-08 补充）**：列绘制在 `0x46F544` 的 case 5 / case 6，
         且**只对 `slotType==1` 的真人槽生效**（AI 行这两格天生是空的）：
         · case 5 → `0x53E617(doc, slot)` = `min(槽+124 + doc+6251, 槽+128)`，单位千分比
           （`0x53F998` 按 `/10` + `%10` 拆成 "xx.x" 再配一个 "%" 字形，1000 特判成 "100"）。
           **`+128` 是总闸**：它为 0 则这一列永远 `00.0%`。`+124` = 战前进度，`+128` = 战后进度，
           `+124 > +128` 时按升级回卷（+1000 取模）处理。`doc+6251` 不是包字段，是结果窗计时器
           （`0x46F38F` 每帧写 `count-66`）驱动的涨条动画，所以看起来是从战前 % 涨到战后 %。
           `+148`（E2）只在 feature 36 分支里作为"带正负号的 EXP"读，正常不生效。
         · case 6 → `0x53E880(..., 槽+152, ...)`，**`+152`（E4，有符号）= LUCCI 数字**，负值会画减号。
         · 旧实现把 50/100 写进 `+84/+92`，而默认列布局（头第 4 字节 == 0）根本不看这两个字段，
           所以结果页恒显示 `00.0%` / `000000`。现在 `+124/+128/+152` 才是显示源。
         · 回归测试：`GameOverTest.testGameResultResultScreenFields` / `testGameResultAiWinSwapsFrames`
           （包长 119B、gameType==0、胜负帧、`+124/+128/+152` 偏移全部钉死）。
    4.2 **杀 AI 为什么没有死亡音，官方是怎么做到的（2026-11-11 定案）**：
       - **死亡音 0x2A 只有一个来源**：全 `.text` 里 `sub_4DEDAD(..., 42, ...)` 仅两处，
         都在 op146 处理器 `0x0054DDD1` 的收尾（`case 4` 死亡+掉落 / `case 5` 死亡名单）。
         op159 播的是 **0x37**（`0x0054C378: sub_4DEDAD(..., 55, ...)`），实测无声 ——
         「音效是 BomberDie 触发的」这个印象，实际来自同一批下发里的 op146 state=5。
       - **客户端对 AI 一条濒死包都不发**（实测整局 72 个 op154，action 只有 1 / 4）：
         · action 5 死亡上报 → 闸门 `IsLocalPlayerIndex_0or1`（`0x45FBD3`：`0 <= bomber+0x4D0 < 2`），
           AI 的 `m_selfidx` 恒 -1，永不过；
         · action 2/3 被困/被救 → 闸门 `IsNonLocal_And_SlotTypeZero`（`0x45FBA0`：只有
           `m_selfidx<0 && slotType==0` 才跳过），AI 座位 slotType 非 0 能过 —— **这是 AI 唯一的濒死信号**。
       - **本模拟器落地（唯一路径）**：`tools/patch_ai_die.py` 把 `0x0046DB08` 的 `74 52`（`je 0x46DB5C`，
         即 `IsLocalPlayerIndex_0or1` 不通过就整段跳过发包）改成 `90 90`。打完补丁后**每个 bomber
         （含 AI）阵亡都发 C→S op154 action=5**，走的正是人类那条路 → 服务端 `BattleSession.onBomberDie`
         广播 159 + op146 state=5 → 客户端播 0x2A。时机精确、每个 AI 一声，与官方客户端等价；
         对人类玩家行为零变化。

    5. **op 160 = `ReviveBomber`（复活某个 bomber）：
       分发表 `0x55A6A2`（`sub eax,0x90` / `cmp 0x1A` / `movzx byte[0x55AA48+..]` / `jmp [0x55AA08+idx*4]`）
       里 `0xA0 → 0x55A719 → call 0x55345D`。处理器：
       · `Decode1(slot)` → `0x5347EE(session, slot)` → `0x533D5C(slot)` 取 bomber
       · `0x5347EE` 内部：`vtable+0xC(1)` 置活 → `0x4606C2`（清陷阱/水泡、`vtable+0x5C(0x2B)` 置状态 43）
       · 用字符串表 key `RebirthToGhost`（`0x8A4CD0`，fx.idd 文案 `"%s has been resurrected!"`）
         拼出 `"XXX has been resurrected!"`，经 `0x4E3CBE → vtable+0x130(0,msg)` 发到聊天/公告栏
       · 遍历 UI 观察者 `[this+0x3BF8]` 回调 `vtable+0x38(slot)`
       旁证：key `SomeoneResurecction`（`0x8A8558`，`0x57BE4x` 的救援币路径）打的是同一句文案。
       → 包类已按真实语义定名 `packet/room/ReviveBomber.kt`（`EN_18_send.yaml: ReviveBomber: 160`），
         作为**复活币**的协议基础；服务端入口 `BattleSession.reviveBomber(slotId)`（校验 → `matchState = ALIVE`
         → 广播 op160），目前无调用点。接入复活币时要补：道具校验/扣减 + 背包同步 + 复活后的位置与保护期。
    6. **排查用日志**：`[BattleSession] BomberDie slot=N (人类/AI) | ...` 与 `[BattleSession] 对局结束: 玩家胜/AI 胜 | winnerSlot=N`。
       若杀光 AI 后只看到几百条 `BomberActionReq act=0x60 slot=0` 而没有 `对局结束`，说明 handler 没绑上 op 112。
    7. **回归测试**：`src/test/kotlin/bnbemu/netty/GameOverTest.kt`（20 项：action=0x60 handler 绑定 /
       实测样本 `3A A5 39 A7 6E` 端到端结算 / 不重播 159 / 洪水去重 / 结算后迟到包忽略 / 空槽忽略 /
       结算不含 op160 / `reviveBomber` 复活 DEAD 槽位并下发 op160、拒绝 ALIVE·空槽·越界·已结算）；
       端到端脚本 `tools/test_game_win.py`（启动模拟器后跑）。
- **C→S op 107 是「水泡移动（抛掷/踢出）请求」，回应 S→C op 141，见第 5 条）**：
    1. **发包点**：全 `.text` 只有 `0x00539DF6` 一处 `push 0x6b` + `COutPacket::Init(0x64EE5D)`，
       所在函数 `0x00539DC8` 由 `CGameMsgCache::OnTick`(`0x0053A700`) 的 `0x0053A7DD` 调用 ——
       和 op109 推箱子同一套「待确认队列 + 每帧 flush」机制（队列数组 `[cache+0x80] + idx*0x20`，idx 0..7，
       队列填充函数 `0x00539494`，发完 `and [entry],0` 清 active）。
    2. **载荷 9B = `E1((kind<<4)|slot) E2(bombId) E1(fromX) E1(fromY) E1(toX) E1(toY) E2(ms)`**
       宽度由 COutPacket 虚表 `0x8B66F4` 交叉验证：`+0x20`/`+0x24` 写 1B、`+0x28` 写 2B、`+0x2C` 写 4B（共 9B，与实测 dump 长度吻合）。
       `bombId` 就是服务端在 op139 里回填的 `bomb->m_nBombId (+0x90)`（== 我们的 bombToken）。
    3. **唯一两个入队调用点都在「水泡滑行」逻辑里**：`0x0054CDEB`（`0x0054CCBC`，由帧循环
       `0x0054EC0D → 0x0054CDF8` 驱动，先 `0x005635FB` 沿朝向 trace 出目标格，`kind = 方向+4`）与
       `0x0046E6D7`（bomber 帧更新里对 `bomb+0x9c/+0xa8`（格子坐标）的同类处理，`kind = bomber->vtable[0xb4]`）。
       两处都是 `from = 水泡当前格`、`to = trace 出的目标格`。
    4. **实测解码**（`tools/rev_op107.py` 第 6 节）：
    5. **服务端必须回 S→C op 141 BombKickThrow**：
       水泡位移的唯一驱动是 **S→C op 141 (BombKickThrow, `0x54BD14`)**
       的 action 分支（反汇编逐指令核实，0x78F030=ReadUInt8×5 + 0x78F090=ReadUInt16×1，共 **7 字节**）：
       - 载荷 = `E1((action<<4)|slot) E2(bombId) E1(oldX) E1(oldY) E1(x) E1(y)`
         （oldX 仅与 bomb+0x9C 校验、oldY 读取丢弃；x/y 即目标格 = op107 的 to 字段）
       - `action > 3` → `sub_4598AB(bomb, x, y, action-4)`：置 moving(+292)=1、方向(+304)=action-4，
         帧更新 `sub_459C69` 逐帧把精灵滑到目标格；`action 0..3` → `sub_459935`：重定位/抛掷落地
         （+280=1，帧更新 `sub_459EEB` 播弧线）。两函数全 exe 只有 op141 处理器与 op139 确认链
         （`sub_534C3D`）两个调用者 —— **客户端没有任何本地位移预测，不回 op141 水泡纹丝不动**。
       - **action 高 4 位与 op107 的 kind 一一对应**（kind=方向+4 踢出 / 0..3 触碰推行）；
         回显载荷 = op107 9B 去掉末尾 E2(ms) 的**前 7 字节原样**，广播给所有人含踢泡者本人
         （与 op109→op142 推箱子同构）。
       - 坐标字段序全链一致：`(gridX 行 0..12, gridY 列 0..14)`；方向增量表
         `dword_9886E4/9886E8[2*dir] = (-1,0,1,0)/(0,-1,0,1)` 交叉验证（kind=6→dir=2 走 gridY+1，
         与用户实测样本 (2,3)→(2,4) 吻合）。
       - 旧候选已证伪：op138 SetBombState 状态机只有 0 引爆/1 激活，无移动状态；
         笔记里的"op145 14 分支 action 表"实为 **op 146**（`sub_54DDD1`）的 bomber 动作同步
         （case 0..13），驱动的是角色不是水泡。
       - 实现：`handler/room/BombKickThrowReq.kt` → `BattleSession.onBombMove`（`BattleConfig.bombMoveDedupeWindowMs`，默认 400ms 同动作去重 + 更新水泡位置/倒计时
         + 广播 op141）；`packet/room/BombKickThrow.kt` 。回归测试 `BombMoveTest.kt` 10 项
- **对局结束回房间：S→C op 155 BackToRoom**：
    1. **客户端不会自己回房**。结果窗是纯本地 UI：`0x005597FD CheckResultDoc_AndShow` 每帧把 `doc+6520`
       减 30，归零才调 `0x00558EE1` 装配弹窗；而 `doc+6520` 由 `0x00559F8B → 0x0053E181(delayMs-1500)`
       一次性设置 —— **op150 的 delayMs 只决定「多久后弹结果窗」，与「多久后回房」无关**。
       弹窗之后没有任何计时器关窗（`0x0046F38F` 只跑涨条动画），所以只发 169/150 会让客户端永久停在结果页。
    2. **唯一出口**：全 `.text` 里能在游戏阶段（stage 13）改阶段的入口只有 `0x0054FC14` 末尾
       `sub_68DC53(CStageManager, 12)`（`0x68DC53` 是全 exe 唯一的「请求切阶段」入口），
       它的唯一调用者是局内分发器 `0x0055A4D8` 的 `case 155`：
       `sub_67CDCE()` 为真（僵尸/团战）→ `0x0054A221` → 回 stage 11/20 并清 UI 子窗；否则 → `0x0054FC14` → 回 stage 12 房间。
    3. **op 97 走不通**：op97 处理器 `0x5CDD15` 只挂在「选频道/房间」阶段虚表（`0x8AF0B4` 表 index 48）上，
       局内分发器没有 97 分支，在 stage 13 收到会被静默丢弃（它接受的目标值仅 12/18/16/17，见 `0x4F748F`）。
    4. **载荷**：`E1(chState)` + 固定 3 条 `{ E1 flag; flag!=0 → 3B 槽位状态{state,x,y} | flag==0 → E4 id + CRoomInfo(房名等) + 3B + E1 + Str + 用户列表 }`。
       进入时客户端先本地清空 8 个槽位（`state&0xE3` 只清 0x1C，**保留 0x01/0x02 的房主位**；bomber/color/map=-1），
       特殊模式再清 10 条频道记录。3 字节里的 `state` 与 op105 `Slot.meta[0]` 同一套（0x01 关闭 / **0x02 房主** / 0x04 准备）。
       写入侧 `0x6865AC` 只用传入字节并自己重算 key/校验和，传什么都安全（`dword_A373C8` 只在**读回**校验失败时触发）。
    5. **实机验证（2026-11-08 第一轮）**：只发 155 能回房间、AI 也还在，但
       **「开始」按钮退化成「准备」= 房主位丢失** —— 因为旧实现把 3 条状态一律写 0，把槽 0 的 0x02 抹掉了。 现在由Room.kt正确写入。
       另一条必修项：155 只把客户端「切回 stage 12」，房间对象/会话是空的 ——
       `Room.backToRoom` 默认在 155 之后立即补推整条房间链
       （`server/RoomEntryChain.kt`，与 C→S op 75 的回应同一串 87/83/4×2/113/100/108/106×8/114·104·105·103）。
    6. **对局结束回房间弹 "InvalidLevelPlayGame" 并踢回大厅（2026-11-09 根因定案并修复）**：
       - **现象**：从大厅进房间时等级正常（5级）不报错，但对局结束通过 `op 155 BackToRoom` 返回房间时弹出 `InvalidLevelPlayGame` 并被踢回大厅。
       - **根因**：`CGameStage` 处理 `S→C op 150 GameResult` 的虚函数 `0x00559854`（此前 `CA.exe.c` 因 `control flows out of bounds` 漏反编译）在解析真人槽记录（`sub_541205`，`esi = doc + 244 * slot + 6648`）后：
         · 用 `word[esi + 0x88]`（`+136`）调用 `sub_6E4AAD(CUserDynamicInfo, localPlayerIdx, level)` 无条件覆写本机玩家等级（`CUDI + 12*idx + 24`）；
         · 用 `dword[esi + 0x84]`（`+132`）更新房间槽位对象（`edi + 0x6C`）及 `CUserMap`（`sub_4E03C1`）的玩家等级；
         · 同段还用 `+84/+88/+100/+104` 更新 `CLadderInfo` 与房间槽天梯字段，用 `+240/+241/+242`（`0x6E4C72/0x6E4C8C/0x6E4CA6`）更新 `CUserDynamicInfo` 的胜/负/平场次。
       - 旧 `GameResult.kt` 将 `+132` 和 `+136` 硬编码为 `0`，导致客户端一收到 `op 150` 就把 `CUserDynamicInfo` 里的玩家等级从 `5` 抹成 `0`；随后收到 `op 155` 重建 Stage 12 房间（`sub_525250`）时，`sub_67CAC3(1)` 等级门禁读出 `0 < 1` 触发 `InvalidLevelPlayGame` 并踢回大厅（而补推的 `sendRoomEntryChain` 延迟 400ms 且 `op 20` 只挂在 `CLobbyStage` 上，救不回来）。
       - **修复**：`GameResult.kt` 中真人槽 `+132` 与 `+136` 改为写入 `(slot?.user?.level ?: 5).coerceAtLeast(1)`，`+240/+241/+242` 写入玩家胜/负/平场次。回归测试 `GameOverTest.testGameResultPreservesCustomPlayerLevelAndClampsZero`。
    7. **时序/调参**：`BattleConfig.resultReturnDelayMs`（默认 7s，负数关闭自动发送）、
       `BattleConfig.reenterRoomAfterBack`（默认 true）。
- **地图脚本炮台（金银岛等 30 张图，C→S op 133 / op 134）**：地图 `.bin` 尾部 `<mapscript>` 的
  `<time ms><bomb x y power count state targetrow targetcol extendscope/></time>` 到点后，
  **客户端**自己挑空格子（`sub_5364F3` 扫矩形/全图 + `sub_5345B3` 过滤 + 洗牌）发 op 133 上报；
  服务端逐格广播 S→C op 139（**slot=8** = CGOBombSprinkler + **炮口像素 sourceX/Y** + 落点格），
  2.8s 后照常用 op 138 引爆。⚠️ **落点两栏是 `(row, col)`，不许转置**（op 139 第 6 栏 = 行 →
  泡 +156 → `SetPos y = 40*row+39`；第 7 栏 = 列 → +168 → `x = 40*col`，与 op 133 线序相同；
  写反了泡会落到对角翻转的格子=客户端没筛过的墙/箱子上，踩格写坏占用记录后引爆必崩）。
  ⚠️ **op 100 的 meta[0] bit1 一位两用**：准备阶段叫「房主」(FLAG_CHIEF=0x2)，
  **局内**叫「地图脚本控制权」（客户端 `sub_68848D` 就读它决定谁发 op 133）——
  开局那一发必须给 0 号槽补回这一位（`SetPlayer.mapScriptController`，由 `StartGameReq` 按
  `MapCatalog.of(mapId)?.hasMapScriptBombs` 传入），否则炮台全程哑火。
  op 134 **不是炮台射击**，是「金钱方块（CGOTileLucci）被炸、滚出一枚金币」的上报（`sub_578D5A`）：
  `E1 金币 itemId + E4 瓦片像素X + E4 瓦片像素Y + N×(row,col) 落点`，只有地图脚本控制权持有者发，
  客户端本地不建对象。
  **别回声 S→C 134**（那是另一个 1 字节包，会让所有客户端弹 UI）；原配回包是 **S→C op 295**
  （`sub_548AF3`：`E1(itemId) E2(sourceX) E2(sourceY) E1(count) + count×{E2(itemSeq), E1(row), E1(col)}`，
  `itemSeq` 与 `MonsterDropItem` 共用 `CItemMan` 动态池 `600..999`），见 `handler/battle/LucciTileHitReq.kt`、
  `packet/battle/DynamicItemDrop.kt`。
  详见`handler/battle/MapScriptBombReq.kt`、`packet/battle/MapScriptBomb.kt`。

- **局内飞机空投（S→C op 175 配置表 / C→S op 132 上报 → S→C op 172 逐条落地）**：
  真端 `FxServer.exe` 的 `CGameSession::SendAirplaneItemProb`（`:36914`）在 `LaunchGameStage` 末尾发
  「两个时间 dword + 一张 `道具名 权重` 表」；EN 客户端把这张表搬到了 **op 175
  `SetDynamicItemTable`**，落物则写在 **op 172 `MapEventSync` 的条目标里**（客户端 `CGOItemBird`
  自己飞过去抛下，见上一条）。
  旧实现（`Airplane=376` / `AirplaneItemProb=375` / `C→S 156 AirplaneReq`）是 TW 版编号，
  EN 局内分发器 `0x0055A4D8` 里根本没有 375/376 分支，C→S 156 在 EN 是怪物模式的 NPC 事件
  （`handler/room/NpcEventReq.kt`），所以这套包在 EN 客户端下**一个都不生效**。
  1. **S→C op 175 `SetDynamicItemTable`（`0x0054D0A6`）**：
     `E4 firstDropMs`（→ `CGameStage+0x30FC`）+ `E4 intervalMs`（→ `+0x3108`）+ `E1 missionPercent`
     （→ `+0x36CC`）+ `E1 count` + `count × [E1 itemType, E1 weight]`。
     handler 里两个 dword 有 `< 1000 → ×1000` 的**单位归一**（`0x0054AB56` 是 `imul`，不是钳位），
     随后把每条 `itemType` 重复 `weight` 次填进 `CItemMan+0x26484` 那个 **100 槽**池子（`0x0065E879`）。
     所以：地图头 +44/+48 既有毫秒值（600 张图 60000/22000）也有秒值（几十张 30/30），**原值直传**即可。
     ⚠️ **这两个 dword 是时间轴不是概率**（真端源码沿用 `m_dwAirplaneItemProb` 旧名误导）：
     驱动者是 `CGameStage_StepTicks → sub_551626`（`0x00551626`），逐帧判定
     「`firstDropMs` 与 `intervalMs` 都非 0 → `elapsed > firstDropMs` → 距上次 ≥ `intervalMs` →
     `(rand() & 7) == 0`」才调 `sub_54FFC6`。**不发这包 == 两者都是 0 == 全局永不投弹**。
  2. **C→S op 132 `AirplaneDropReq`（发包点唯一：`sub_54FFC6` `0x0054FFC6`）**：
     `E2 sessionA`（= `sub_532BC3`，CGameContext 槽号）+ `E2 themeId`（`sub_687C57`）
     + `E1 count` + `count × [E1 itemType, E1 row, E1 col]`（**线序 item → 行 → 列**）。
     客户端做的事：`sub_53755D` 按行分桶枚举可落点（行 2..rows-1，`sub_5345B3` 过滤）→ 随机一行
     → 打乱后取 `rand()%min(len-1,2)+1` 件（**一次最多 2 件**）→ 每件 `sub_65E286` 从 op175 建的池子里
     `rand()%100` 抽一件（抽到 `-1` 中止）→ 发包。**全函数没有本地生成任何道具**。
  3. **S→C op 172 `MapEventSync`（`0x00559FA1` → `0x0047299C` → `0x004725DA`）**：
     一包携带 `count` 条条目，每条 `E1 itemType + E2 itemSeq + E1 dropRow + E1 dropCol`；
     `CGOItemBird::Tick` 在飞机 X 越过 `40*col` 时
     `CGameMap_SpawnGroundItem(map, 40*col+20, 40*row-119, row, col, itemSeq, itemType, 100000)`。
     落地前客户端会自己校验（`sub_55C845` 格上物件 + `sub_535840` 地形），不通过就静默跳过这一件。
     ⚠️ 必须整房广播：落物是**每个客户端各自生成**的，只发给请求者会让其他玩家看不到飞机与道具。
  4. **实现**：`packet/battle/DynamicItemTable.kt`（op 175）、`packet/battle/MapEventSync.kt`
     （op 172，条目即落物；`DropItemWithArc.kt` 保留为 op 173 的协议参考，当前无调用方）、
     `handler/battle/AirplaneDropReq.kt`（op 132 解码）、`server/BattleSession.onAirplaneDrop`
     （只认房主 + 按 `SimBoard` 预筛落点 + 分配**跳过占用**的动态 `itemSeq 600..999` + 登记棋盘 +
     整房广播一包 op 172）、`data/AirplaneItemTable.kt` + `resources/data/airdrop_items.json`
     （真端工作目录 `iteminfo.txt` 的 JSON 版，kaml 解析、schema=`bnbemu/airdrop_items@1`，两份列表都解析，
     只下发列表一；列表二是客户端本地表，服务端填不了）。
     开局在 `StartGameReq` 的 `op 136` 之后补发 op 175。
  5. **地图是 0/0 的 64 张图**（Cemetery01~20、Tomb01~18、ExTomb、SnowyFields01、Bula06~20、
     MonRobot16~18、MonSeal98）真端本来就没有飞机：op 175 的两个 dword 传 0，客户端 `sub_551626`
     直接 return，那些图完全不会出现飞机（当前严格按地图头取值不兜底）。
  6. 回归测试 `src/test/kotlin/bnbemu/netty/AirplaneDropTest.kt`（opcode 绑定 / 三个包逐字段
     编解码 / op 132 正负样本 / airdrop_items.json 解析与 ItemAttr 下标解析（含坏数据 fail-fast）/
     开局 op 175 取值 / op 172 条目与落地登记 / 序号跳过占用 / 非法格与非法道具丢弃 / 外来连接不得投放）。

- 局内包第 1 栏 E2「context 槽号」= **客户端 CGameContext 在 CGameStage 里的下标（0/1/2）**，不是房间号：
  客户端在构造时写死（`sub_536B05` 的第 2 参 → `+254080`，`sub_532BC3` 读它），
  按玩法选槽（普通 0 / 特殊 stage 1 / 怪物 mode==14 2），**没有任何报文能改**。
