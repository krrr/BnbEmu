#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PopTag 客户端主窗口任务栏图标资源 ID 修复补丁（124 -> 104）。

背景
----
CA.exe 的 .rsrc 节中仅存在 ID = 104 (0x68) 的 RT_GROUP_ICON 资源（32x32 24bpp,
Lang=1042），但主窗口类注册函数（0x00691DE6，失败时报错
"! Main window class register failed"）却硬编码传入了 0x7C (124)：

  0x00691E19: 6A 7C          push 0x7c        ; MAKEINTRESOURCEA(124) -> hIcon
  0x00691E1F: FF D6          call esi         ; LoadIconA (返回 NULL)
  0x00691E21: 6A 7C          push 0x7c        ; MAKEINTRESOURCEA(124) -> hIconSm
  0x00691E29: FF D6          call esi         ; LoadIconA (返回 NULL)

由于不存在 ID = 124 的图标资源，WNDCLASSEXA.hIcon 与 hIconSm 均为 NULL，
且主窗口 WndProc (0x00691817) 未处理 WM_GETICON / WM_SETICON。
在 Windows 11 异步任务栏下，这会导致图标大概率显示为系统缺省白板图标，
仅在 Shell/AppResolver 异步回退或缓存命中 .exe 首图标时低概率显示正常。

补丁
----
将上述两处 `push 0x7c`（6A 7C）修改为 `push 0x68`（6A 68，即资源 ID 104）：
  1. 0x00691E19 (文件偏移 0x291E19): 6A 7C -> 6A 68 (hIcon)
  2. 0x00691E21 (文件偏移 0x291E21): 6A 7C -> 6A 68 (hIconSm)

用法
----
  python tools/client/patch_icon_id.py             # 应用补丁（首次自动备份 CA.exe.iconbak）
  python tools/client/patch_icon_id.py --dry-run   # 仅预览偏移与字节，不写入
  python tools/client/patch_icon_id.py --verify    # 校验当前补丁状态
  python tools/client/patch_icon_id.py --restore   # 从 CA.exe.iconbak 还原

⚠️ 打补丁前请关闭游戏客户端（文件被占用时写入会失败）。
"""

import argparse
import shutil
import struct
import sys
from pathlib import Path

if sys.stdout.encoding != "utf-8":
    sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")

DEFAULT_EXE = r"F:\Games\PopTag\CA.exe"
BAK_SUFFIX = ".iconbak"

# 补丁点列表: (名称, 起始VA, 原始字节, 补丁字节)
PATCHES = [
    (
        "MainWnd hIcon (LoadIconA #1)",
        0x00691E19,
        bytes.fromhex("6A 7C"),  # push 0x7c (124)
        bytes.fromhex("6A 68"),  # push 0x68 (104)
    ),
    (
        "MainWnd hIconSm (LoadIconA #2)",
        0x00691E21,
        bytes.fromhex("6A 7C"),  # push 0x7c (124)
        bytes.fromhex("6A 68"),  # push 0x68 (104)
    ),
]


def load_pe(path: Path):
    data = bytearray(path.read_bytes())
    pe = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe:pe + 4] != b"PE\0\0":
        raise SystemExit(f"{path} 不是有效的 PE 文件")
    nsec = struct.unpack_from("<H", data, pe + 6)[0]
    optsz = struct.unpack_from("<H", data, pe + 20)[0]
    opt = pe + 24
    image_base = struct.unpack_from("<I", data, opt + 28)[0]
    sec = opt + optsz
    sections = []
    for i in range(nsec):
        o = sec + i * 40
        name = data[o:o + 8].rstrip(b"\0").decode(errors="replace")
        vsz, va, rsz, ro = struct.unpack_from("<IIII", data, o + 8)
        sections.append((name, va, max(vsz, rsz), ro))
    return data, image_base, sections


def va_to_off(va: int, image_base: int, sections) -> int | None:
    rva = va - image_base
    for _name, sva, size, raw in sections:
        if sva <= rva < sva + size:
            return raw + (rva - sva)
    return None


def main() -> int:
    ap = argparse.ArgumentParser(description="修复 CA.exe 主窗口 LoadIconA 资源 ID (124 -> 104)")
    ap.add_argument("--exe", default=DEFAULT_EXE, help=f"CA.exe 路径（默认 {DEFAULT_EXE}）")
    ap.add_argument("--dry-run", action="store_true", help="只预览偏移与状态，不写入文件")
    ap.add_argument("--verify", action="store_true", help="只校验当前补丁状态")
    ap.add_argument("--restore", action="store_true", help=f"从 *{BAK_SUFFIX} 备份还原")
    args = ap.parse_args()

    exe = Path(args.exe)
    if not exe.is_file():
        print(f"[x] 找不到 {exe}")
        return 1
    bak = exe.with_name(exe.name + BAK_SUFFIX)

    if args.restore:
        if not bak.is_file():
            print(f"[x] 没有备份 {bak}，无法还原")
            return 1
        shutil.copy2(bak, exe)
        print(f"[+] 已从 {bak.name} 还原 {exe.name}")
        return 0

    data, image_base, sections = load_pe(exe)
    print(f"[i] {exe} (imagebase = 0x{image_base:08X})")

    resolved = []
    states = []
    for name, va, orig, patched in PATCHES:
        assert len(orig) == len(patched), f"{name} 补丁字节长度不一致"
        off = va_to_off(va, image_base, sections)
        if off is None:
            print(f"[x] {name}: 0x{va:08X} 不在任何节内，PE 布局异常")
            return 1
        cur = bytes(data[off:off + len(orig)])
        state = "patched" if cur == patched else "original" if cur == orig else "unknown"
        print(f"    {name:32s} VA 0x{va:08X} -> off 0x{off:X} ({state})")
        if state == "unknown":
            print(f"      当前: {cur.hex(' ')}")
            print(f"      预期: {orig.hex(' ')}")
        resolved.append((name, off, orig, patched))
        states.append(state)

    if "unknown" in states:
        print("[!] 存在字节不匹配的补丁点（客户端版本不符或已装冲突补丁），拒绝修改")
        return 2

    if all(s == "patched" for s in states):
        print("[i] 全部 2 处均已打补丁，无需重复处理")
        return 0

    if args.verify or args.dry_run:
        print("[i] 尚未打补丁（或部分未打），预览/校验结束，未写入任何修改")
        return 0

    if not bak.is_file():
        shutil.copy2(exe, bak)
        print(f"[+] 已备份 -> {bak.name}")
    else:
        print(f"[i] 已存在备份 {bak.name}（保留最初版本，不覆盖）")

    for name, off, orig, patched in resolved:
        if bytes(data[off:off + len(orig)]) != patched:
            data[off:off + len(orig)] = patched
            print(f"[+] 已修补 {name}: {orig.hex(' ')} -> {patched.hex(' ')}")

    exe.write_bytes(data)
    print("[+] 完成！主窗口注册时将正确加载 ID=104 图标资源")
    print(f'    回滚命令: python tools/client/patch_icon_id.py --restore --exe "{exe}"')
    return 0


if __name__ == "__main__":
    sys.exit(main())