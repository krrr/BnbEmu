#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""修补 CA.exe `CBomberAttr_NormalizeBomberId` (0x006B4B13) 对 -1 的回退逻辑。

背景
----
`CBomberAttr_NormalizeBomberId` (0x006B4B13) 在 `CBomberAttr_IsSkinBomber(a2)` 为真
（`BomberAttr.bin` cat=2 区间 `10..18`，含 `15 SuperSue`、`16 Erini`）时，会直接透传
`sub_6B424B(this, a2)` 的返回值，未检查 `-1`：

    if ( CBomberAttr_IsSkinBomber(this, a2) )
      return sub_6B424B(this, a2);   // 未映射项返回 -1，直接透传！
    return a2;

当 `CUserDynamicInfo_SetBomber` (0x006E4BAB) 写入 `15` 或 `16` 时，`-1` 被截断为
`0xFF` 存入 CUDI；读取时经过 `patch_char_mask.py` 的 `& 0x1F` 掩码变成 `31` (Santa)，
房间槽位渲染 `sub_4EF7FD` 等调用点同样拿到 `-1`。

补丁
----
利用 `.patch` 节空闲区 `0x00B940C0..0x00B940FF`（raw `0x6E00C0`，64B）：
  1. 在 `0x00B940C0` 写入 21B 跳板 `tramp_normalize_fallback`：
     转发调用 `0x00B940A0`（`sub_6B424B` 查表跳板），若返回 `-1` 则回退返回原参数 `a2`；
  2. 将 `0x006B4B28` 处的 `call 0x006B424B`（5B）重定向为 `call 0x00B940C0`。

不修改 `sub_6B424B` 本身的 `-1` 返回语义（保留给 `sub_6774F2` 等判空调用方），
也不修改 `BomberAttr.bin` 避免 `IsSkinBomber` 区间错位挤出 `18 SuperDiz`。

用法
----
  python tools/client/patch_normalize_bomber.py            # dry-run，只校验不写入
  python tools/client/patch_normalize_bomber.py --apply    # 备份后写入
  python tools/client/patch_normalize_bomber.py --verify   # 检查补丁状态
  python tools/client/patch_normalize_bomber.py --revert   # 从 .normbak 还原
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
BAK_SUFFIX = ".normbak"

PATCH_VA = 0x00B940C0
PATCH_RAW = 0x006E00C0
PATCH_AREA_LEN = 0x40  # 0x6E00C0..0x6E0100

SUB_6B424B_TRAMP_VA = 0x00B940A0

HOOK_VA = 0x006B4B28
HOOK_RAW = 0x002B4B28  # .text VA - 0x400000
HOOK_ORIG = bytes.fromhex("e8 1e f7 ff ff")  # call 0x006B424B

# 前置校验：确认 0x006B424B 已经是跳转到 0x00B940A0 的基础补丁版
PREREQ_6B424B_RAW = 0x002B424B
PREREQ_6B424B_BYTES = bytes.fromhex("e9 50 fe 4d 00")  # jmp 0x00B940A0


def rel32(src_va: int, instr_len: int, dst_va: int) -> bytes:
    return struct.pack("<i", dst_va - (src_va + instr_len))


def build_patch() -> tuple[bytes, bytes]:
    """构造 (.patch 21B 跳板, 0x006B4B28 5B call 指令)。"""
    buf = bytearray()

    def cur_va() -> int:
        return PATCH_VA + len(buf)

    # push dword ptr [esp + 4]          ; a2
    buf += b"\xFF\x74\x24\x04"
    # call 0x00B940A0                   ; sub_6B424B 查表跳板 (ret 4)
    buf += b"\xE8" + rel32(cur_va(), 5, SUB_6B424B_TRAMP_VA)
    # cmp eax, -1
    buf += b"\x83\xF8\xFF"
    # jne done (+4, 跳过 mov eax, [esp + 4])
    buf += b"\x75\x04"
    # mov eax, dword ptr [esp + 4]      ; 回退原 a2
    buf += b"\x8B\x44\x24\x04"
    # done: ret 4
    buf += b"\xC2\x04\x00"

    assert len(buf) <= PATCH_AREA_LEN, f".patch 载荷超限: {len(buf)} > {PATCH_AREA_LEN}"
    hook_new = b"\xE8" + rel32(HOOK_VA, 5, PATCH_VA)
    return bytes(buf), hook_new


def verify_pe_layout(data: bytes) -> None:
    if len(data) < PATCH_RAW + PATCH_AREA_LEN or b".patch\x00\x00" not in data[:0x500]:
        raise SystemExit("[!] 未在 CA.exe 中找到 .patch 节，请确认使用的是基础补丁版 CA.exe。")
    cur_6b424b = data[PREREQ_6B424B_RAW:PREREQ_6B424B_RAW + len(PREREQ_6B424B_BYTES)]
    if cur_6b424b != PREREQ_6B424B_BYTES:
        raise SystemExit(
            f"[!] 0x006B424B 不是预期的 jmp 0x00B940A0（实际 {cur_6b424b.hex(' ')}），已中止。"
        )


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

    if args.revert:
        bak = exe.with_suffix(exe.suffix + BAK_SUFFIX)
        if not bak.is_file():
            print(f"[!] 没有备份文件 {bak}")
            return 2
        shutil.copy2(bak, exe)
        print(f"[ok] 已从 {bak.name} 还原 {exe}")
        return 0

    data = exe.read_bytes()
    verify_pe_layout(data)
    tramp, hook_new = build_patch()

    cur_tramp = data[PATCH_RAW:PATCH_RAW + len(tramp)]
    cur_hook = data[HOOK_RAW:HOOK_RAW + len(hook_new)]

    tramp_applied = cur_tramp == tramp
    hook_applied = cur_hook == hook_new
    tramp_clean = all(b == 0 for b in cur_tramp)
    hook_clean = cur_hook == HOOK_ORIG

    if args.verify:
        print(f"文件      : {exe}")
        print(f"  [{'已打' if tramp_applied else ('未打' if tramp_clean else '未知')}] "
              f".patch 跳板 @ 0x{PATCH_RAW:X} (VA 0x{PATCH_VA:X}, {len(tramp)}B)")
        print(f"  [{'已打' if hook_applied else ('未打' if hook_clean else '未知')}] "
              f"CBomberAttr_NormalizeBomberId call @ 0x{HOOK_RAW:X} (VA 0x{HOOK_VA:X})  {cur_hook.hex(' ')}")
        return 0 if (tramp_applied and hook_applied) else 1

    if tramp_applied and hook_applied:
        print(f"[=] {exe} 已经打过本补丁，无需修改。")
        return 0

    if not (tramp_clean and hook_clean):
        print(f"[!] 指纹不匹配，已中止：")
        print(f"    .patch @ 0x{PATCH_RAW:X}: 期望全零 ({len(tramp)}B)，实际 {cur_tramp.hex(' ')}")
        print(f"    hook   @ 0x{HOOK_RAW:X}: 期望 {HOOK_ORIG.hex(' ')}，实际 {cur_hook.hex(' ')}")
        return 2

    print(f"文件      : {exe}")
    print(f"  .patch 跳板 @ 0x{PATCH_RAW:X} (VA 0x{PATCH_VA:X}, {len(tramp)}B): {tramp.hex(' ')}")
    print(f"  hook        @ 0x{HOOK_RAW:X} (VA 0x{HOOK_VA:X}): {HOOK_ORIG.hex(' ')} -> {hook_new.hex(' ')}")

    if not args.apply:
        print("[dry-run] 未写入。确认无误后加 --apply")
        return 0

    bak = exe.with_suffix(exe.suffix + BAK_SUFFIX)
    if not bak.is_file():
        shutil.copy2(exe, bak)
        print(f"[ok] 已备份到 {bak}")
    else:
        print(f"[=] 备份已存在，保留不覆盖：{bak}")

    patched = bytearray(data)
    patched[PATCH_RAW:PATCH_RAW + len(tramp)] = tramp
    patched[HOOK_RAW:HOOK_RAW + len(hook_new)] = hook_new
    exe.write_bytes(patched)

    verify = exe.read_bytes()
    ok = (
        verify[PATCH_RAW:PATCH_RAW + len(tramp)] == tramp
        and verify[HOOK_RAW:HOOK_RAW + len(hook_new)] == hook_new
    )
    print(f"[{'ok' if ok else '!!'}] 写入后校验：{'通过' if ok else '失败'}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
