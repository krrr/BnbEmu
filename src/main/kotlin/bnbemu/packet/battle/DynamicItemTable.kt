package bnbemu.packet.battle

import bnbemu.netty.PKT

// ============================================================================
// S→C op 175 SetDynamicItemTable —— 局内「飞机空投道具」的配置表 + 投弹时间轴
// ============================================================================
// 逆向结论 (CA.exe, Locale=EN / v18):
//   分发: 局内分发器 0x0055A4D8 `case 175: S2C_Op175_SetDynamicItemTable` → 处理函数 0x0054D0A6
//   字段 (0x0054D0A6 逐条读, 宽度已用反汇编核对):
//     E4 firstDropMs     → CGameStage+0x30FC (getter 0x00477ED0 / setter 0x0045BFF4)
//     E4 intervalMs      → CGameStage+0x3108
//     E1 missionPercent  → CGameStage+0x36CC (单字节, `movzx al` 写入)
//     E1 count           → 条目数, 上限 100
//       count × [E1 itemType, E1 weight]
//   随后:
//     if (firstDropMs  < 1000) firstDropMs  *= 1000;   // 0x0054D105 → 0x0054AB56 (imul)
//     if (intervalMs   < 1000) intervalMs   *= 1000;
//     pool[100] ← 对每条合法条目把 itemType 重复 weight 次 (总量截断到 100) → 0x0065E879
//
// ⚠️ **前两个 dword 不是概率, 是时间轴**（真端源码里叫 `m_dwAirplaneItemProb` / `m_dwArg76`
//    是沿用旧名，EN 客户端实际当时间用）：
//   · `CGameStage_StepTicks` (`0x0055A432`) 每帧调 `sub_551626` (`0x00551626`)：
//         elapsed = 对局已进行毫秒数 (CGameClock 0x00532840)
//         if (等待状态) return;                        // sub_54836C: +0x30D0 == 1
//         if (firstDropMs == 0 || intervalMs == 0) return;      // 时间轴没配置 → 全局不投弹
//         if (firstDropMs >= elapsed) return;                   // 还没到首次投弹时刻
//         if (lastDropMs != 0 && elapsed - lastDropMs <= intervalMs) return;
//         if ((rand() & 7) != 0) return;               // 1/8 概率(≈每 8 帧, 33ms/帧)
//         lastDropMs = elapsed;                        // +0x30F0
//         sub_54FFC6()  ← 真的挑格子挑道具并发 C→S op 132
//   · 单位混用是刻意的: 地图头 +44/+48 里既有 60000/22000(毫秒, 600 张图) 也有 30/30(秒,
//     几十张图), 所以客户端用「小于 1000 就当秒」这条规则统一。原值直接下发即可。
//   · 两个字段只要有一个是 0, 客户端就永远不投弹(49 张图 +44/+48 都是 0, 那些图本来就没有飞机)。
//     **不发送本包 == 两个字段都是 0 == 全局没有飞机**, 这就是旧实现"飞机从不出现"的根因。
//
// missionPercent: 客户端 `sub_65E286` 里 `if (sub_67C9E0() && rand()%100 < missionPercent)` 时
//   改从 `CItemAttr+0x72764` 那份**客户端本地**列表抽道具(任务图/卡丁车图)，否则从本包建的
//   100 槽池子里抽。那份本地列表服务端填充不了，而 `sub_67C9E0()` 只在客户端模式 id
//   0x2B..0x47 才为真(普通房 0 / 练习房 15 / 怪物房 14 全为假)，所以本模拟器按地图头 +52
//   (missionType) 原样下发不会触发它；这里保留字段只为与真端逐字段同构。

fun DynamicItemTable(
    firstDropMs: Int,
    intervalMs: Int,
    missionPercent: Int,
    entries: List<AirplaneItemWeight>
) = PKT {
    Encode4(firstDropMs)
    Encode4(intervalMs)
    Encode1(missionPercent)
    Encode1(entries.size)
    entries.forEach { entry ->
        Encode1(entry.itemType)
        Encode1(entry.weight)
    }
}

/**
 * 空投池条目：`itemType` = `ItemAttr` 记录下标（与 op 143 / op 295 的第 1 栏同一套编号），
 * `weight` = 权重（客户端按「重复 weight 次」展开到 100 槽池子里）。
 */
data class AirplaneItemWeight(
    val itemType: Int,
    val weight: Int
)
