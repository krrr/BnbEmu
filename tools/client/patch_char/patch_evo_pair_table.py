#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""维护 CA.exe 基础私服补丁内置的「基础角色 ↔ 升级角色」双向查找表。

来源说明（重要）
----------------
本脚本修改的并非本仓库新开辟的 `.patch` 区域，而是**最开始这版私服 `CA.exe` 本身就已经加上的
基础查找表**（位于 PE `.patch` 节的 `0x00B94080..0x00B941FF`，文件偏移 `0x6E0080..0x6E01FF`）：

  - `sub_6B4228` (`0x006B4228` -> `jmp 0x00B94080`)：
      查正向表 `0x00B94100..0x00B9417F`（raw `0x6E0100`，32 × int32，缺省 `-1`），
      输入基础角色 ID，返回对应的升级角色 ID。
  - `sub_6B424B` (`0x006B424B` -> `jmp 0x00B940A0`)：
      查反向表 `0x00B94180..0x00B941FF`（raw `0x6E0180`，32 × int32，缺省 `-1`），
      输入升级角色 ID，返回对应的基础角色 ID。

背景与问题
----------
最开始这版私服 `CA.exe` 仅在两张表里填了早期 6 对基础角色（`0..7`）升级映射：
  `0↔14 (Dao/SuperDao)`, `1↔18 (Diz/SuperDiz)`, `2↔17 (Moss/SuperMoss)`,
  `4↔10 (Marid/PoshEvie)`, `6↔12 (Ike/SuperUni)`, `7↔11 (Plunk/LuxuryKephi)`，
其中 `5 (Boz)` 与 `16 (SuperBoz)` 均为 `-1`。

房间选角栏刷新高亮的 `sub_51D269` (`0x0051D269`) 会调用 `CBomberAttr_NormalizeBomberId(bomberId)`
（其内部对 `IsSkinBomber` 区间 `10..18` 查 `sub_6B424B`）：
  - 当 `sub_6B424B(16) == -1` 时，经 `patch_normalize_bomber.py` 回退返回 `16` 而非 `5`；
  - `sub_51D269` 既写越界 `*(this + 134 * 16 + 3519) = 4`，又命中 `if (v21 >= 8)`，
    强行将「问号（随机，button 3200）」高亮并把 `CUDI` 随机标记置 1。

本脚本在此基础查找表中补充 `(5, 16)`（`Boz <-> SuperBoz`），使房间选角高亮、1P/2P 勾选框、
以及依赖 `sub_6B4228`/`sub_6B424B` 的表情/名片路径与其余基础升级角色（尤其是同样共享装扮的
`6 <-> 12 SuperUni`）完全一致。

注意：此表仅维护房间 8 格基础角色（`0..7`）的升级对；`8+` 角色（Sue/HooU/Ray/Lucy/Erini）
由 `patch_upgrade_card_all.py` 统一接管，不加入此表。

用法
----
  python tools/client/patch_evo_pair_table.py            # dry-run，只校验不写入
  python tools/client/patch_evo_pair_table.py --apply    # 备份后原地更新两张查找表
  python tools/client/patch_evo_pair_table.py --verify   # 校验补丁状态并打印表内映射
  python tools/client/patch_evo_pair_table.py --revert   # 从 .evotblbak 还原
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
BAK_SUFFIX = ".evotblbak"

TABLE_SLOTS = 32
TABLE_BYTES = TABLE_SLOTS * 4  # 128B

# 最开始这版私服 CA.exe 已加上的 .patch 查找表地址（紧邻 patch_normalize_bomber 的 0x6E00C0）
FWD_TABLE_VA = 0x00B94100   # sub_6B4228: baseCharId -> evolvedCharId
FWD_TABLE_RAW = 0x006E0100
REV_TABLE_VA = 0x00B94180   # sub_6B424B: evolvedCharId -> baseCharId
REV_TABLE_RAW = 0x006E0180

# 前置指纹校验：确认是包含基础私服查找表跳板的 CA.exe
HOOK_6B4228_RAW = 0x002B4228
HOOK_6B4228_BYTES = bytes.fromhex("e9 53 fe 4d 00")  # jmp 0x00B94080

HOOK_6B424B_RAW = 0x002B424B
HOOK_6B424B_BYTES = bytes.fromhex("e9 50 fe 4d 00")  # jmp 0x00B940A0

TRAMP_6B4228_RAW = 0x006E0080
TRAMP_6B4228_BYTES = bytes.fromhex(
    "8b 44 24 04 83 f8 1f 77 08 8b 04 85 00 41 b9 00 c2 04 00 83 c8 ff c2 04 00"
)

TRAMP_6B424B_RAW = 0x006E00A0
TRAMP_6B424B_BYTES = bytes.fromhex(
    "8b 44 24 04 83 f8 1f 77 08 8b 04 85 80 41 b9 00 c2 04 00 83 c8 ff c2 04 00"
)

# (基础角色 baseCharId, 升级角色 evolvedCharId)
# 前 6 对为最开始这版私服 CA.exe 查找表自带条目，第 7 对为新增的 SuperBoz (16)
EVO_PAIRS: tuple[tuple[int, int], ...] = (
    (0, 14),  # 原私服自带: Dao (0) <-> SuperDao (14)
    (1, 18),  # 原私服自带: Diz (1) <-> SuperDiz (18)
    (2, 17),  # 原私服自带: Moss (2) <-> SuperMoss (17)
    (4, 10),  # 原私服自带: Marid (4) <-> PoshEvie (10)
    (5, 16),  # 新增:       Boz (5) <-> SuperBoz (16)
    (6, 12),  # 原私服自带: Ike (6) <-> SuperUni (12)
    (7, 11),  # 原私服自带: Plunk (7) <-> LuxuryKephi (11)
)


def encode_tables(pairs: tuple[tuple[int, int], ...]) -> tuple[bytes, bytes]:
    fwd = [-1] * TABLE_SLOTS
    rev = [-1] * TABLE_SLOTS
    for base_id, evo_id in pairs:
        if not (0 <= base_id < TABLE_SLOTS and 0 <= evo_id < TABLE_SLOTS):
            raise ValueError(f"角色 ID 越界 (0..{TABLE_SLOTS - 1}): ({base_id}, {evo_id})")
        if fwd[base_id] != -1:
            raise ValueError(f"重复的 baseCharId: {base_id}")
        if rev[evo_id] != -1:
            raise ValueError(f"重复的 evolvedCharId: {evo_id}")
        fwd[base_id] = evo_id
        rev[evo_id] = base_id
    return struct.pack(f"<{TABLE_SLOTS}i", *fwd), struct.pack(f"<{TABLE_SLOTS}i", *rev)


def decode_table(blob: bytes) -> list[tuple[int, int]]:
    vals = struct.unpack(f"<{TABLE_SLOTS}i", blob)
    return [(i, v) for i, v in enumerate(vals) if v != -1]


def verify_prereq(data: bytes) -> None:
    if len(data) < REV_TABLE_RAW + TABLE_BYTES or b".patch\x00\x00" not in data[:0x500]:
        raise SystemExit("[!] 未在 CA.exe 中找到 .patch 节，请确认使用的是基础私服补丁版 CA.exe。")

    checks = [
        ("sub_6B4228 jmp @ 0x6B4228", HOOK_6B4228_RAW, HOOK_6B4228_BYTES),
        ("sub_6B424B jmp @ 0x6B424B", HOOK_6B424B_RAW, HOOK_6B424B_BYTES),
        ("tramp_6B4228 @ 0xB94080", TRAMP_6B4228_RAW, TRAMP_6B4228_BYTES),
        ("tramp_6B424B @ 0xB940A0", TRAMP_6B424B_RAW, TRAMP_6B424B_BYTES),
    ]
    for label, raw, expected in checks:
        cur = data[raw:raw + len(expected)]
        if cur != expected:
            raise SystemExit(
                f"[!] 前置指纹不匹配 ({label})，已中止。\n"
                f"    期望: {expected.hex(' ')}\n"
                f"    实际: {cur.hex(' ')}"
            )


def fmt_pairs(pairs: list[tuple[int, int]]) -> str:
    return ", ".join(f"{a}->{b}" for a, b in pairs)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--exe", type=Path, default=DEFAULT_EXE, help="CA.exe 路径")
    ap.add_argument("--apply", action="store_true", help="真正写入（默认 dry-run）")
    ap.add_argument("--verify", action="store_true", help="只校验当前查找表状态")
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
    verify_prereq(data)

    target_fwd, target_rev = encode_tables(EVO_PAIRS)
    cur_fwd = data[FWD_TABLE_RAW:FWD_TABLE_RAW + TABLE_BYTES]
    cur_rev = data[REV_TABLE_RAW:REV_TABLE_RAW + TABLE_BYTES]

    fwd_match = cur_fwd == target_fwd
    rev_match = cur_rev == target_rev
    all_match = fwd_match and rev_match

    cur_fwd_pairs = decode_table(cur_fwd)
    cur_rev_pairs = decode_table(cur_rev)
    tgt_fwd_pairs = decode_table(target_fwd)
    tgt_rev_pairs = decode_table(target_rev)

    if args.verify:
        print(f"文件 : {exe}")
        print(f"状态 : {'一致' if all_match else '表不同'}")
        print(f"  [{'一致' if fwd_match else '不同'}] 正向表 sub_6B4228 @ 0x{FWD_TABLE_RAW:X} (VA 0x{FWD_TABLE_VA:X})")
        print(f"    当前 ({len(cur_fwd_pairs)} 项): {fmt_pairs(cur_fwd_pairs)}")
        print(f"    目标 ({len(tgt_fwd_pairs)} 项): {fmt_pairs(tgt_fwd_pairs)}")
        print(f"  [{'一致' if rev_match else '不同'}] 反向表 sub_6B424B @ 0x{REV_TABLE_RAW:X} (VA 0x{REV_TABLE_VA:X})")
        print(f"    当前 ({len(cur_rev_pairs)} 项): {fmt_pairs(cur_rev_pairs)}")
        print(f"    目标 ({len(tgt_rev_pairs)} 项): {fmt_pairs(tgt_rev_pairs)}")
        return 0 if all_match else 1

    print(f"文件 : {exe}")
    print(f"  正向表 sub_6B4228 @ 0x{FWD_TABLE_RAW:X} (VA 0x{FWD_TABLE_VA:X}):")
    print(f"    当前 ({len(cur_fwd_pairs)} 项): {fmt_pairs(cur_fwd_pairs)}")
    print(f"    目标 ({len(tgt_fwd_pairs)} 项): {fmt_pairs(tgt_fwd_pairs)}")
    print(f"  反向表 sub_6B424B @ 0x{REV_TABLE_RAW:X} (VA 0x{REV_TABLE_VA:X}):")
    print(f"    当前 ({len(cur_rev_pairs)} 项): {fmt_pairs(cur_rev_pairs)}")
    print(f"    目标 ({len(tgt_rev_pairs)} 项): {fmt_pairs(tgt_rev_pairs)}")

    if all_match:
        print("[=] 两张基础查找表已是目标状态，无需修改。")
        return 0
    if not args.apply:
        print("[dry-run] 未写入。确认无误后加 --apply")
        return 0

    if not bak.is_file():
        shutil.copy2(exe, bak)
        print(f"[ok] 已备份到 {bak}")
    else:
        print(f"[=] 备份已存在，保留不覆盖：{bak}")

    patched = bytearray(data)
    patched[FWD_TABLE_RAW:FWD_TABLE_RAW + TABLE_BYTES] = target_fwd
    patched[REV_TABLE_RAW:REV_TABLE_RAW + TABLE_BYTES] = target_rev
    exe.write_bytes(patched)

    verify_data = exe.read_bytes()
    ok = (
        verify_data[FWD_TABLE_RAW:FWD_TABLE_RAW + TABLE_BYTES] == target_fwd
        and verify_data[REV_TABLE_RAW:REV_TABLE_RAW + TABLE_BYTES] == target_rev
    )
    print(f"[{'ok' if ok else '!!'}] 写入后校验：{'通过' if ok else '失败'}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
