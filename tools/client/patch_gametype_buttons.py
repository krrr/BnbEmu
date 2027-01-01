#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PopTag 客户端「显示创建房间 / 房间信息对话框中的全部游戏子模式按钮」补丁。

背景
----
`VCCreateDlgRenew`（创建房间对话框，渲染函数 `sub_4A7D8F`）与房间信息对话框
（渲染函数 `sub_4BA350`）在绘制 4 个游戏子模式按钮（Survival / Hedgehog / Captain / TimeBomb）时，
都带有一个针对 `english` 地区掩码（`CNewConfig + 4` 位 `0x10`）的隐藏判断：

1) 创建房间对话框 `sub_4A7D8F`（VA `0x004A7F15`）：
    004A7F15: 6A 10                push 0x10
    004A7F17: E8 86 86 21 00       call 0x006C05A2      ; sub_6C05A2(16)
    004A7F1C: 85 C0                test eax, eax
    004A7F1E: 59                   pop ecx
    004A7F1F: 74 16                je   0x004A7F37      ; ★ 改为 EB 16 (jmp)
    004A7F21: 81 7D C0 F1 13 00 00 cmp  [ebp-0x40], 5105
    004A7F28: 7C 0D                jl   0x004A7F37
    004A7F2A: 81 7D C0 F3 13 00 00 cmp  [ebp-0x40], 5107
    004A7F31: 0F 8E DC 01 00 00    jle  0x004A8113      ; 跳过绘制 5105~5107

2) 房间信息对话框 `sub_4BA350`（VA `0x004BA39B`）：
    004BA39B: 6A 10                push 0x10
    004BA39D: E8 00 62 20 00       call 0x006C05A2      ; sub_6C05A2(16)
    004BA3A2: 85 C0                test eax, eax
    004BA3A4: 59                   pop ecx
    004BA3A5: 74 16                je   0x004BA3BD      ; ★ 改为 EB 16 (jmp)
    004BA3A7: 81 7D C8 90 13 00 00 cmp  [ebp-0x38], 5008
    004BA3AE: 7C 0D                jl   0x004BA3BD
    004BA3B0: 81 7D C8 92 13 00 00 cmp  [ebp-0x38], 5010
    004BA3B7: 0F 8E DE 01 00 00    jle  0x004BA59B      ; 跳过绘制 5008~5010

由于运行时 `CNewConfig + 4 == 0` 默认回落为 `16`（`english`），`sub_6C05A2(16)` 恒为真，
导致 Hedgehog / Captain / TimeBomb 三个子模式按钮直接隐藏。

补丁
----
不改动区域掩码，仅将两处 `74 16`（`je +0x16`）改为 `EB 16`（`jmp +0x16`），
无条件进入绘制分支；`pop ecx` 在跳转前已完成，栈完全平衡。
配合服务端 `FxConfig`（op 212）下发模式 ID `10, 11, 12, 13` 即可在界面完整显示并启用全部 4 个子模式。

用法
----
  python tools/client/patch_gametype_buttons.py           # 应用（首次自动备份 CA.exe.gametypebak）
  python tools/client/patch_gametype_buttons.py --dry-run # 只预览偏移与字节，不写入
  python tools/client/patch_gametype_buttons.py --verify  # 校验当前补丁状态
  python tools/client/patch_gametype_buttons.py --restore # 从 CA.exe.gametypebak 还原
"""

import argparse
import shutil
import struct
import sys
from pathlib import Path

if sys.stdout.encoding != "utf-8":
    sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")

DEFAULT_EXE = r"F:\Games\PopTag\CA.exe"
BAK_SUFFIX = ".gametypebak"

PATCHES = [
    {
        "name": "VCCreateDlgRenew (创建房间对话框 5105..5107)",
        "anchor_va": 0x004A7F15,
        "anchor_orig": bytes.fromhex(
            "6A 10 E8 86 86 21 00 85 C0 59 74 16 "
            "81 7D C0 F1 13 00 00 7C 0D 81 7D C0 F3 13 00 00 0F 8E DC 01 00 00"
        ),
        "patch_va": 0x004A7F1F,
        "orig": bytes.fromhex("74 16"),
        "patched": bytes.fromhex("EB 16"),
    },
    {
        "name": "RoomInfoDlg (房间信息对话框 5008..5010)",
        "anchor_va": 0x004BA39B,
        "anchor_orig": bytes.fromhex(
            "6A 10 E8 00 62 20 00 85 C0 59 74 16 "
            "81 7D C8 90 13 00 00 7C 0D 81 7D C8 92 13 00 00 0F 8E DE 01 00 00"
        ),
        "patch_va": 0x004BA3A5,
        "orig": bytes.fromhex("74 16"),
        "patched": bytes.fromhex("EB 16"),
    },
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


def expected_anchor_patched(p: dict) -> bytes:
    rel = p["patch_va"] - p["anchor_va"]
    b = bytearray(p["anchor_orig"])
    b[rel:rel + len(p["patched"])] = p["patched"]
    return bytes(b)


def inspect_site(data: bytearray, ib: int, sections, p: dict):
    a_off = va_to_off(p["anchor_va"], ib, sections)
    p_off = va_to_off(p["patch_va"], ib, sections)
    if a_off is None or p_off is None:
        raise SystemExit(f"无法映射 VA: {p['name']}")
    cur_anchor = bytes(data[a_off:a_off + len(p["anchor_orig"])])
    if cur_anchor == p["anchor_orig"]:
        state = "original"
    elif cur_anchor == expected_anchor_patched(p):
        state = "patched"
    else:
        state = "mismatch"
    return a_off, p_off, state, bytes(data[p_off:p_off + len(p["orig"])])


def main():
    ap = argparse.ArgumentParser(description="Patch CA.exe to show Hedgehog/Captain/TimeBomb buttons")
    ap.add_argument("--exe", default=DEFAULT_EXE, help=f"CA.exe 路径（默认 {DEFAULT_EXE}）")
    ap.add_argument("--dry-run", action="store_true", help="只预览偏移与字节，不写入")
    ap.add_argument("--verify", action="store_true", help="校验当前补丁状态")
    ap.add_argument("--restore", action="store_true", help="从备份还原")
    args = ap.parse_args()

    exe = Path(args.exe)
    bak = exe.with_name(exe.name + BAK_SUFFIX)

    if args.restore:
        if not bak.exists():
            raise SystemExit(f"备份不存在: {bak}")
        shutil.copy2(bak, exe)
        print(f"已从 {bak} 还原 {exe}")
        return

    if not exe.exists():
        raise SystemExit(f"找不到目标文件: {exe}")

    data, ib, sections = load_pe(exe)
    states = []
    for p in PATCHES:
        a_off, p_off, state, cur = inspect_site(data, ib, sections, p)
        states.append((p, p_off, state, cur))
        print(
            f"[{state:8s}] {p['name']}\n"
            f"           VA=0x{p['patch_va']:08X} off=0x{p_off:X} cur={cur.hex(' ')} "
            f"orig={p['orig'].hex(' ')} patched={p['patched'].hex(' ')}"
        )

    if any(s == "mismatch" for _, _, s, _ in states):
        raise SystemExit("锚点字节不匹配，中止操作！")

    if args.verify:
        if all(s == "patched" for _, _, s, _ in states):
            print("校验通过：两处补丁均已生效。")
            return
        if all(s == "original" for _, _, s, _ in states):
            print("校验结果：当前为未打补丁的原版字节。")
            sys.exit(1)
        print("校验警告：补丁处于部分应用状态。")
        sys.exit(2)

    if all(s == "patched" for _, _, s, _ in states):
        print("两处补丁均已应用，无需重复写入。")
        return

    if args.dry_run:
        print("dry-run 模式：未修改文件。")
        return

    if not bak.exists():
        shutil.copy2(exe, bak)
        print(f"已创建备份: {bak}")

    for p, p_off, state, _ in states:
        if state == "original":
            data[p_off:p_off + len(p["patched"])] = p["patched"]

    exe.write_bytes(data)
    print(f"补丁写入完成: {exe}")


if __name__ == "__main__":
    main()
