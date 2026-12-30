#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""将 CA.exe 商城选角下拉面板改造成 4×4 布局（13 名非升级版角色）。

背景
----
原版 EN 客户端 `CShopStageNew` 选角下拉框存在两处错配与一处重复问题：
  1. `CBomberAttr_GetNormalBomberLimit` (0x004D65D3) 漏减了 cat5，返回 11 (0..10)；
  2. 按钮坐标表 `unk_984A48` (.data 0x00984A48) 仅填了前 8 项，且 CRT 启动初始化器
     `0x0087F483` 会把 `[8..31]` 清零为 (0, 0)；
  3. 槽位 0..7 会经 `sub_672024` 映射已装备的进阶卡（如蓝蓝默认装备 2082 进阶卡显示为蓝妹妹），
     若再把 `10`（蓝妹妹）等升级版直接列入新格子，面板会出现重复头像。

本补丁配合自制 4×4 底框 `Shop/S_DlgSelecChar_4x4`（282×224，由 `tools/data/build_shop_dlg_4x4.py`
生成）将商城选角面板改为 **4×4 网格（实际填充 13 个非升级版角色）**：
  - 槽位 0..7   ：基础 8 角色（保留 `sub_672024` 进阶卡映射）
  - 槽位 8..12  ：8(月野兔) / 9(小忽) / 16(洋葱妹妹) / 19(雷) / 26(露西)
  - 按钮 ID 仍保持 `6000 + bomberId`（利用 `CTabList` 红黑树稀疏键特性），因此点击回调
    `sub_5CEC8C`、默认高亮与商城筛选均无需反向查表。

修改点
------
  1. `.patch` (VA 0x00B94500, raw 0x6E0500, 预留 0xB00 B)：
     - 字符串 `"Shop/S_DlgSelecChar_4x4\\0"`；
     - 13 字节映射表 `[0..7, 8, 9, 16, 19, 26]`；
     - `tramp_map`：供 `sub_5CF58A` 将循环下标 `0..12` 映射为真实 `bomberId`；
     - `tramp_draw_dropdown`：在 `sub_5D0774` 末尾（角色预览 `sub_4D60BA` 与昵称 `sub_5CFF37`
       之后）再绘制展开态底框、`CTabList` 与收起按钮 `6100`，防止 224 px 高面板被预览角色遮挡。
  2. `CShopStage_SelectBomber` (0x005CEBE5)：加载底框路径改向 `"Shop/S_DlgSelecChar_4x4"`。
  3. `unk_984A48` (VA 0x00984A48, raw 0x584A48)：写入 4×4 前 13 格坐标
     Row 0..3 (`y = 4 / 50 / 96 / 142`, `x = 516 / 584 / 652 / 720`)。
  4. `0x0087F483` (raw 0x47F483)：CRT 动态清零起点由 `[8]` (24 项) 延后至 `[13]` (19 项)。
  5. `sub_5CCF47` (0x005CCFA8)：展开后 `S_BtSelecCharUp` 的 Y 坐标 `115 → 195` (`0xC3`)。
  6. `sub_5CF58A` (0x005CF606 / 0x005CF6EA / 0x005CF61A)：循环上限 `= 13`，通过 `tramp_map`
     取表内 `bomberId`。
  7. `sub_5D0774`：
     - `0x005D079A`：展开态跳过早期的底框/`CTabList` 绘制（先平衡 `0x5d0790` 压栈再跳至 `0x5d07c2`）；
     - `0x005D0A1A`：调用 `tramp_draw_dropdown` 在预览层之上绘制展开面板与按钮 `6100`；
     - `0x005D0A30`：Tooltip 悬停矩形 `(518, 11, 268, 89)` → `(518, 4, 268, 186)`；
     - `0x005D0A80` / `0x005D0AFB`：Tooltip 循环上限改为 `27`（覆盖最大 ID `26`）。

用法
----
  python tools/client/patch_shop_char_dlg.py            # dry-run，只校验不写入
  python tools/client/patch_shop_char_dlg.py --apply    # 备份后写入
  python tools/client/patch_shop_char_dlg.py --verify   # 检查补丁状态
  python tools/client/patch_shop_char_dlg.py --revert   # 从 .schardlgbak 还原
"""
from __future__ import annotations

import argparse
import shutil
import struct
import sys
from pathlib import Path

if sys.stdout.encoding != "utf-8":
    sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")

DEFAULT_EXE = Path(r"F:\Games\PopTag\CA.exe")
BAK_SUFFIX = ".schardlgbak"

IMAGE_BASE = 0x00400000
PATCH_AREA_VA = 0x00B94500
PATCH_AREA_RAW = 0x006E0500
PATCH_AREA_LEN = 0x0B00  # 0x6E0500..0x6E1000（0x6E0200..0x6E0494 由 patch_shop_chara_banner 占用）

SHOP_CHAR_LIST: tuple[int, ...] = (0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 30, 19, 26)
TOOLTIP_LOOP_LIMIT = max(SHOP_CHAR_LIST) + 1  # 31
DLG_PATH_STR = b"Shop/S_DlgSelecChar_4x4\x00"

OLD_COORDS = (
    (516, 15), (584, 15), (652, 15), (720, 15),
    (516, 61), (584, 61), (652, 61), (720, 61),
    (0, 0), (0, 0), (0, 0), (0, 0),
    (0, 0),
)
NEW_COORDS = (
    (516, 4), (584, 4), (652, 4), (720, 4),
    (516, 50), (584, 50), (652, 50), (720, 50),
    (516, 96), (584, 96), (652, 96), (720, 96),
    (516, 142),
)
assert len(OLD_COORDS) == len(NEW_COORDS) == len(SHOP_CHAR_LIST)


def pack_points(pts: tuple[tuple[int, int], ...]) -> bytes:
    return b"".join(struct.pack("<ii", x, y) for x, y in pts)


def rel32(src_va: int, instr_len: int, dst_va: int) -> bytes:
    return struct.pack("<i", dst_va - (src_va + instr_len))


def build_patch_area() -> tuple[bytes, int, int, int]:
    """构造 .patch 载荷，返回 (payload, str_va, tramp_map_va, tramp_draw_va)。"""
    buf = bytearray()

    def cur_va() -> int:
        return PATCH_AREA_VA + len(buf)

    str_va = cur_va()
    buf.extend(DLG_PATH_STR)

    list_va = cur_va()
    buf.extend(bytes(SHOP_CHAR_LIST))

    while len(buf) % 4 != 0:
        buf.append(0)

    # 1. tramp_map: 将循环索引 [ebp - 0x2c] 查表映射为 esi=bomberId，并补回 mov ecx, [0x993e68]
    tramp_map_va = cur_va()
    buf.extend(b"\x8B\x45\xD4")                          # mov eax, dword ptr [ebp - 0x2c]
    buf.extend(b"\x0F\xB6\xB0" + struct.pack("<I", list_va))  # movzx esi, byte ptr [eax + list_va]
    buf.extend(b"\x8B\x0D\x68\x3E\x99\x00")              # mov ecx, dword ptr [0x993e68]
    buf.extend(b"\xC3")                                  # ret

    # 2. tramp_draw_dropdown: 在 sub_5D0774 预览角色与昵称绘制后，绘制展开态选角面板与按钮 6100
    tramp_draw_va = cur_va()
    buf.extend(b"\x83\xBB\x9C\x76\x00\x00\x00")          # cmp dword ptr [ebx + 0x769c], 0
    je_off = len(buf)
    buf.extend(b"\x74\x00")                              # je done (保持 ZF=1)
    buf.extend(b"\x6A\x00")                              # push 0
    buf.extend(b"\xFF\xB3\x94\x76\x00\x00")              # push dword ptr [ebx + 0x7694]
    buf.extend(b"\x6A\x00")                              # push 0
    buf.extend(b"\x68\x00\x02\x00\x00")                  # push 0x200 (x=512)
    buf.extend(b"\x8B\xCE")                              # mov ecx, esi
    c1_va = cur_va()
    buf.extend(b"\xE8" + rel32(c1_va, 5, 0x0075E110))    # call 0x75e110
    buf.extend(b"\x8D\x8B\xCC\x3D\x00\x00")              # lea ecx, [ebx + 0x3dcc]
    buf.extend(b"\x8B\x01")                              # mov eax, dword ptr [ecx]
    buf.extend(b"\x56")                                  # push esi
    buf.extend(b"\xFF\x50\x18")                          # call dword ptr [eax + 0x18] (CTabList::Draw)
    buf.extend(b"\x8D\x8B\xE4\x67\x00\x00")              # lea ecx, [ebx + 0x67e4] (按钮 6100)
    buf.extend(b"\x8B\x01")                              # mov eax, dword ptr [ecx]
    buf.extend(b"\x8B\xD6")                              # mov edx, esi
    buf.extend(b"\xFF\x50\x40")                          # call dword ptr [eax + 0x40] (CCtrlButton::Draw)
    buf.extend(b"\x83\xC8\x01")                          # or eax, 1 (确保 ZF=0，使调用方 je 不跳转)
    done_va = cur_va()
    buf[je_off + 1] = done_va - (PATCH_AREA_VA + je_off + 2)
    buf.extend(b"\xC3")                                  # ret

    if len(buf) > PATCH_AREA_LEN:
        raise ValueError(f".patch 载荷超出预留区: {len(buf)} > {PATCH_AREA_LEN}")

    return bytes(buf), str_va, tramp_map_va, tramp_draw_va


def build_patches() -> list[tuple[str, int, bytes, bytes]]:
    payload, str_va, tramp_map_va, tramp_draw_va = build_patch_area()

    return [
        (
            ".patch 区域 (串/角色表/跳板)",
            PATCH_AREA_RAW,
            b"\x00" * len(payload),
            payload,
        ),
        (
            "CShopStage_SelectBomber 底框路径指针",
            0x1CEBE5,
            bytes.fromhex("68 f8 eb 8a 00"),
            b"\x68" + struct.pack("<I", str_va),
        ),
        (
            "unk_984A48 选角按钮 4x4 坐标表 (13 格)",
            0x584A48,
            pack_points(OLD_COORDS),
            pack_points(NEW_COORDS),
        ),
        (
            "unk_984A48 CRT 清零起点延后至 [13]",
            0x47F483,
            bytes.fromhex("6a 17 b8 88 4a 98 00"),
            bytes.fromhex("6a 12 b8 b0 4a 98 00"),
        ),
        (
            "sub_5CCF47 展开态收起按钮 Y=195",
            0x1CCFA8,
            bytes.fromhex("c7 40 04 73 00 00 00"),
            bytes.fromhex("c7 40 04 c3 00 00 00"),
        ),
        (
            "sub_5CF58A 按钮循环初始上限=13",
            0x1CF606,
            bytes.fromhex("e8 c8 6f f0 ff"),
            struct.pack("<BI", 0xB8, len(SHOP_CHAR_LIST)),
        ),
        (
            "sub_5CF58A 按钮循环步进上限=13",
            0x1CF6EA,
            bytes.fromhex("e8 e4 6e f0 ff"),
            struct.pack("<BI", 0xB8, len(SHOP_CHAR_LIST)),
        ),
        (
            "sub_5CF58A 循环下标查表映射为真实 bomberId",
            0x1CF61A,
            bytes.fromhex("8b 75 d4 8b 0d 68 3e 99 00"),
            b"\xE8" + rel32(0x005CF61A, 5, tramp_map_va) + b"\x90" * 4,
        ),
        (
            "sub_5D0774 展开态跳过早期下拉框绘制",
            0x1D079A,
            bytes.fromhex("ff b3 94 76 00 00 50 57 e8 69 d9 18 00 8d 8b cc 3d 00 00 8b 01 56 ff 50 18 eb 0d"),
            # pop eax (平衡 0x5d0790 的 push eax); jmp 0x5d07c2; nop * 24
            bytes.fromhex("58 eb 25") + b"\x90" * 24,
        ),
        (
            "sub_5D0774 预览层之后绘制展开面板与按钮 6100",
            0x1D0A1A,
            bytes.fromhex("83 bb 9c 76 00 00 00"),
            b"\xE8" + rel32(0x005D0A1A, 5, tramp_draw_va) + b"\x90\x90",
        ),
        (
            "sub_5D0774 Tooltip 悬停命中矩形 (h=186)",
            0x1D0A30,
            bytes.fromhex("c7 45 e8 06 02 00 00 c7 45 ec 0b 00 00 00 c7 45 f0 0c 01 00 00 c7 45 f4 59 00 00 00"),
            bytes.fromhex("c7 45 e8 06 02 00 00 c7 45 ec 04 00 00 00 c7 45 f0 0c 01 00 00 c7 45 f4 ba 00 00 00"),
        ),
        (
            f"sub_5D0774 Tooltip 循环初始上限={TOOLTIP_LOOP_LIMIT}",
            0x1D0A80,
            bytes.fromhex("e8 4e 5b f0 ff"),
            struct.pack("<BI", 0xB8, TOOLTIP_LOOP_LIMIT),
        ),
        (
            f"sub_5D0774 Tooltip 循环步进上限={TOOLTIP_LOOP_LIMIT}",
            0x1D0AFB,
            bytes.fromhex("e8 d3 5a f0 ff"),
            struct.pack("<BI", 0xB8, TOOLTIP_LOOP_LIMIT),
        ),
    ]


def verify_pe_layout(data: bytes) -> None:
    if len(data) < PATCH_AREA_RAW + PATCH_AREA_LEN:
        raise SystemExit(
            f"[!] CA.exe 长度不足 ({len(data)} B)，缺少 .patch 节（请先确认基础补丁版 CA.exe）。"
        )
    if b".patch\x00\x00" not in data[:0x500]:
        raise SystemExit("[!] 未在 PE 节表中找到 .patch 节，已中止。")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--exe", type=Path, default=DEFAULT_EXE, help="CA.exe 路径")
    ap.add_argument("--apply", action="store_true", help="真正写入（默认 dry-run）")
    ap.add_argument("--verify", action="store_true", help="只校验当前补丁状态")
    ap.add_argument("--revert", action="store_true", help=f"从 *{BAK_SUFFIX} 备份还原")
    args = ap.parse_args()

    exe: Path = args.exe
    if not exe.is_file():
        print(f"[!] 找不到 {exe}")
        return 2

    bak = exe.with_suffix(exe.suffix + BAK_SUFFIX)
    if args.revert:
        if not bak.is_file():
            print(f"[!] 没有备份文件 {bak}")
            return 2
        shutil.copy2(bak, exe)
        print(f"[ok] 已从 {bak.name} 还原 {exe}")
        return 0

    data = exe.read_bytes()
    verify_pe_layout(data)
    patches = build_patches()

    statuses: list[tuple[str, str]] = []
    all_patched = True
    all_clean = True
    has_conflict = False
    for name, off, old, new in patches:
        assert len(old) == len(new), f"长度不一致: {name}"
        cur = data[off:off + len(new)]
        if cur == new:
            statuses.append((name, "已打"))
            all_clean = False
        elif cur == old:
            statuses.append((name, "未打"))
            all_patched = False
        else:
            statuses.append((name, f"未知/冲突 ({cur[:12].hex(' ')}{'...' if len(cur) > 12 else ''})"))
            all_patched = False
            all_clean = False
            has_conflict = True

    if args.verify:
        state = "已打" if all_patched else ("未打" if all_clean else "部分/冲突")
        print(f"文件 : {exe}")
        print(f"状态 : {state}")
        for name, st in statuses:
            print(f"  [{st}] {name}")
        return 0 if all_patched else 1

    print(f"文件 : {exe}")
    for name, st in statuses:
        print(f"  [{st}] {name}")

    if all_patched:
        print("[=] 补丁已是目标状态，无需修改")
        return 0
    if has_conflict:
        print("[!] 存在指纹冲突（如已打旧版补丁，请先 --revert 再 --apply），已中止。")
        return 2
    if not args.apply:
        print("[dry-run] 未写入。确认无误后加 --apply")
        return 0

    if not bak.is_file():
        shutil.copy2(exe, bak)
        print(f"[ok] 已备份到 {bak}")
    else:
        print(f"[=] 备份已存在，保留不覆盖：{bak}")

    out = bytearray(data)
    for _, off, _, new in patches:
        out[off:off + len(new)] = new
    exe.write_bytes(out)

    verify_data = exe.read_bytes()
    ok = all(verify_data[off:off + len(new)] == new for _, off, _, new in patches)
    print(f"[{'ok' if ok else '!!'}] 写入后校验：{'通过' if ok else '失败'}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
