#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""扩展 CA.exe 跨角色共用 AvatarDeco（category=19 纸娃娃装扮）的兼容映射表。

背景
----
原版 `CA.exe` 的 `sub_6B42A2(itemSkinId, currentBomberId)` (0x006B42A2, 仅 29B，
紧邻 `sub_6B42BF` 无填充空间) 只硬编码了一组跨角色映射：

    BOOL __cdecl sub_6B42A2(int a1, int a2)
    {
        return a1 == a2 || a2 == 12 && a1 == 6;   // SuperUni(12) -> Ike(6)
    }

此外，图层构建路径 `sub_45878F` (0x0045878F) 在 `0x00458821` 处直接做严格相等校验
`v26 == v7`，绕过了 `sub_6B42A2`。

由于 `sub_6B42A2` 原地仅有 29 字节（最多容纳 1 对映射，连原版 + 新增 1 对共 2 对都放不下），
本补丁使用 `.patch` 节空闲区 `0x00B94600..0x00B9467F`（raw `0x6E0600`，128B，位于
`patch_shop_char_dlg.py` 的 `0x00B94500..0x00B94575` 之后）放置表驱动跳板：

  1. `.patch` `0x00B94600` (59B): `tramp_6B42A2`
     - 若 `a1 == a2` 直接返回 1；
     - 若 `a1` 或 `a2` 超出 `0..254`（含 `-1`）返回 0；
     - 查 `0x00B94660` 处的 `(bomber_id, item_skin_id)` 2 字节对表（以 `0x0000` 结尾），
       命中返回 1，否则返回 0。
  2. `.patch` `0x00B94640` (25B): `tramp_45878F`
     - 承接 `sub_45878F` `0x00458821` 的跳转，调用 `tramp_6B42A2(v26, v7)`，
       返回非 0 跳回 `0x0045884D`，否则继续执行 `0x00458826`。
  3. `.patch` `0x00B94660..0x00B9467F` (32B): 兼容映射表
     - 每对占 2 字节 + 2 字节 `0x0000` 终止符，预留 **15 对**映射空间。
  4. `.text` `0x006B42A2` (29B): 替换为 `jmp 0x00B94600` (5B) + 24×NOP。
  5. `.text` `0x00458821` (5B): `cmp [ebp-0x1c], eax; je 0x45884d` 替换为 `jmp 0x00B94640`。

后续新增兼容组合
----------------
直接编辑下方 `COMPAT_PAIRS` 列表，重新运行 `--apply` 即可原地更新映射表（无需先 `--revert`）。

用法
----
  python tools/client/patch_avatar_deco_compat.py            # dry-run，只校验不写入
  python tools/client/patch_avatar_deco_compat.py --apply    # 备份后写入（已打补丁时可更新映射表）
  python tools/client/patch_avatar_deco_compat.py --verify   # 检查补丁状态并打印当前映射表
  python tools/client/patch_avatar_deco_compat.py --revert   # 从 .avatardecobak 还原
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
BAK_SUFFIX = ".avatardecobak"

# (当前角色 currentBomberId, 可穿戴的 AvatarDeco itemSkinId)
# 单向映射：例如 (15, 8) 表示角色 15 (SuperSue) 可穿戴 skin_id=8 (Sue) 的装扮。
# 若需双向互穿，可同时写 (15, 8) 与 (8, 15)。
COMPAT_PAIRS: tuple[tuple[int, int], ...] = (
    (12, 6),   # 原版保留: SuperUni (12) -> Ike (6)
    (15, 8),   # SuperSue (15) -> Sue (8)
    (16, 5),   # SuperBoz (16) -> Boz (5)
    (25, 9),   # SuperHooU (25) -> HooU (9)
    (27, 19),  # SuperRay (27) -> Ray (19)
    (28, 26),  # SuperLucy (28) -> Lucy (26)
    (31, 30),  # SuperErini (31) -> Erini (30)
)

# .patch 节分配区: 0x00B94600..0x00B9467F (128B)
# 已占用参考:
#   0x00B94000..0x00B940BF  基础补丁
#   0x00B940C0..0x00B940FF  patch_normalize_bomber.py
#   0x00B94100..0x00B941FF  基础补丁查表
#   0x00B94200..0x00B94493  patch_shop_chara_banner.py
#   0x00B94500..0x00B94574  patch_shop_char_dlg.py
PATCH_VA = 0x00B94600
PATCH_RAW = 0x006E0600
PATCH_AREA_LEN = 0x80

TRAMP_6B42A2_VA = 0x00B94600
TRAMP_6B42A2_RAW = 0x006E0600
TRAMP_6B42A2_MAX = 0x40

TRAMP_45878F_VA = 0x00B94640
TRAMP_45878F_RAW = 0x006E0640
TRAMP_45878F_MAX = 0x20

TABLE_VA = 0x00B94660
TABLE_RAW = 0x006E0660
TABLE_AREA_LEN = 0x20  # 32B -> 最多 (32 - 2) // 2 = 15 对
MAX_PAIRS = (TABLE_AREA_LEN - 2) // 2

# .text hook 1: sub_6B42A2 (0x006B42A2..0x006B42BE, 29B)
HOOK_6B42A2_VA = 0x006B42A2
HOOK_6B42A2_RAW = 0x002B42A2
HOOK_6B42A2_ORIG = bytes.fromhex(
    "8b 44 24 08 39 44 24 04 75 04 33 c0 40 c3 "
    "83 f8 0c 75 07 83 7c 24 04 06 74 f0 33 c0 c3"
)

# .text hook 2: sub_45878F 严格相等校验 (0x00458821..0x00458825, 5B)
HOOK_45878F_VA = 0x00458821
HOOK_45878F_RAW = 0x00058821
HOOK_45878F_ORIG = bytes.fromhex("39 45 e4 74 27")
HOOK_45878F_MATCH_VA = 0x0045884D
HOOK_45878F_CONT_VA = 0x00458826


def rel32(src_va: int, instr_len: int, dst_va: int) -> bytes:
    return struct.pack("<i", dst_va - (src_va + instr_len))


def encode_table(pairs: tuple[tuple[int, int], ...]) -> bytes:
    """将 (bomber_id, item_skin_id) 列表编码为定长 TABLE_AREA_LEN 字节块。"""
    seen: list[tuple[int, int]] = []
    for bomber_id, skin_id in pairs:
        if not (0 <= bomber_id <= 254 and 0 <= skin_id <= 254):
            raise ValueError(f"角色 ID 超出 0..254 范围: ({bomber_id}, {skin_id})")
        if bomber_id == skin_id:
            continue  # a1 == a2 已由快速路径处理，避免写入 0x0000 终止符
        pair = (bomber_id, skin_id)
        if pair not in seen:
            seen.append(pair)

    if len(seen) > MAX_PAIRS:
        raise ValueError(f"兼容对数超限: {len(seen)} > {MAX_PAIRS}")

    raw = bytearray()
    for bomber_id, skin_id in seen:
        # little-endian uint16: low byte = itemSkinId (a1), high byte = bomberId (a2)
        raw += struct.pack("<H", (bomber_id << 8) | skin_id)
    raw += b"\x00\x00"  # 终止符
    raw += b"\x00" * (TABLE_AREA_LEN - len(raw))
    return bytes(raw)


def decode_table(blob: bytes) -> list[tuple[int, int]]:
    pairs: list[tuple[int, int]] = []
    for off in range(0, len(blob) - 1, 2):
        val = struct.unpack_from("<H", blob, off)[0]
        if val == 0:
            break
        pairs.append((val >> 8, val & 0xFF))
    return pairs


def build_tramp_6b42a2() -> bytes:
    """构造 0x00B94600 处的表驱动 sub_6B42A2 跳板（__cdecl，仅使用 eax/ecx/edx）。"""
    # 布局（带相对跳转自动回填）:
    #   mov eax, [esp+8]        ; a2 = currentBomberId
    #   mov ecx, [esp+4]        ; a1 = itemSkinId
    #   cmp eax, ecx
    #   je  ret_true
    #   cmp eax, 0xFE
    #   ja  ret_false
    #   cmp ecx, 0xFE
    #   ja  ret_false
    #   shl eax, 8
    #   or  eax, ecx            ; eax = (a2 << 8) | a1 (必非 0)
    #   mov edx, TABLE_VA
    # loop:
    #   movzx ecx, word ptr [edx]
    #   test ecx, ecx
    #   jz  ret_false
    #   cmp ecx, eax
    #   je  ret_true
    #   inc edx
    #   inc edx
    #   jmp loop
    # ret_true:
    #   xor eax, eax
    #   inc eax
    #   ret
    # ret_false:
    #   xor eax, eax
    #   ret
    buf = bytearray()
    fixups_rel8: list[tuple[int, str]] = []
    labels: dict[str, int] = {}

    def jcc8(opcode: bytes, target: str) -> None:
        buf.extend(opcode)
        fixups_rel8.append((len(buf), target))
        buf.append(0)

    buf += b"\x8B\x44\x24\x08"              # mov eax, [esp+8]
    buf += b"\x8B\x4C\x24\x04"              # mov ecx, [esp+4]
    buf += b"\x39\xC8"                      # cmp eax, ecx
    jcc8(b"\x74", "ret_true")               # je  ret_true
    buf += b"\x3D\xFE\x00\x00\x00"          # cmp eax, 0xFE
    jcc8(b"\x77", "ret_false")              # ja  ret_false
    buf += b"\x81\xF9\xFE\x00\x00\x00"      # cmp ecx, 0xFE
    jcc8(b"\x77", "ret_false")              # ja  ret_false
    buf += b"\xC1\xE0\x08"                  # shl eax, 8
    buf += b"\x09\xC8"                      # or  eax, ecx
    buf += b"\xBA" + struct.pack("<I", TABLE_VA)  # mov edx, TABLE_VA

    labels["loop"] = len(buf)
    buf += b"\x0F\xB7\x0A"                  # movzx ecx, word ptr [edx]
    buf += b"\x85\xC9"                      # test ecx, ecx
    jcc8(b"\x74", "ret_false")              # jz  ret_false
    buf += b"\x39\xC1"                      # cmp ecx, eax
    jcc8(b"\x74", "ret_true")               # je  ret_true
    buf += b"\x42\x42"                      # inc edx; inc edx
    jcc8(b"\xEB", "loop")                   # jmp loop

    labels["ret_true"] = len(buf)
    buf += b"\x33\xC0\x40\xC3"              # xor eax, eax; inc eax; ret

    labels["ret_false"] = len(buf)
    buf += b"\x33\xC0\xC3"                  # xor eax, eax; ret

    for pos, target in fixups_rel8:
        disp = labels[target] - (pos + 1)
        assert -128 <= disp <= 127, f"rel8 溢出: {target} disp={disp}"
        buf[pos] = disp & 0xFF

    assert len(buf) <= TRAMP_6B42A2_MAX, f"tramp_6B42A2 超限: {len(buf)} > {TRAMP_6B42A2_MAX}"
    return bytes(buf)


def build_tramp_45878f() -> bytes:
    """构造 0x00B94640 处的 sub_45878F 跳板，将 v26 == v7 转发给 tramp_6B42A2。"""
    buf = bytearray()

    def cur_va() -> int:
        return TRAMP_45878F_VA + len(buf)

    buf += b"\x50"                                          # push eax (v7 = currentBomberId)
    buf += b"\xFF\x75\xE4"                                  # push dword ptr [ebp-0x1c] (v26 = itemSkinId)
    buf += b"\xE8" + rel32(cur_va(), 5, TRAMP_6B42A2_VA)    # call tramp_6B42A2
    buf += b"\x83\xC4\x08"                                  # add  esp, 8
    buf += b"\x85\xC0"                                      # test eax, eax
    buf += b"\x0F\x85" + rel32(cur_va(), 6, HOOK_45878F_MATCH_VA)  # jnz 0x0045884D
    buf += b"\xE9" + rel32(cur_va(), 5, HOOK_45878F_CONT_VA)       # jmp 0x00458826

    assert len(buf) <= TRAMP_45878F_MAX, f"tramp_45878F 超限: {len(buf)} > {TRAMP_45878F_MAX}"
    return bytes(buf)


def build_patch() -> tuple[bytes, bytes, bytes, bytes, bytes]:
    tramp_6b42a2 = build_tramp_6b42a2()
    tramp_45878f = build_tramp_45878f()
    table_blob = encode_table(COMPAT_PAIRS)
    hook_6b42a2 = b"\xE9" + rel32(HOOK_6B42A2_VA, 5, TRAMP_6B42A2_VA) + b"\x90" * (len(HOOK_6B42A2_ORIG) - 5)
    hook_45878f = b"\xE9" + rel32(HOOK_45878F_VA, 5, TRAMP_45878F_VA)
    return tramp_6b42a2, tramp_45878f, table_blob, hook_6b42a2, hook_45878f


def verify_pe_layout(data: bytes) -> None:
    if len(data) < PATCH_RAW + PATCH_AREA_LEN or b".patch\x00\x00" not in data[:0x500]:
        raise SystemExit("[!] 未在 CA.exe 中找到 .patch 节，请确认使用的是基础补丁版 CA.exe。")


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
    tramp_6b42a2, tramp_45878f, table_blob, hook_6b42a2, hook_45878f = build_patch()

    cur_t1 = data[TRAMP_6B42A2_RAW:TRAMP_6B42A2_RAW + len(tramp_6b42a2)]
    cur_t2 = data[TRAMP_45878F_RAW:TRAMP_45878F_RAW + len(tramp_45878f)]
    cur_tbl = data[TABLE_RAW:TABLE_RAW + TABLE_AREA_LEN]
    cur_h1 = data[HOOK_6B42A2_RAW:HOOK_6B42A2_RAW + len(hook_6b42a2)]
    cur_h2 = data[HOOK_45878F_RAW:HOOK_45878F_RAW + len(hook_45878f)]

    code_applied = (cur_t1 == tramp_6b42a2 and cur_t2 == tramp_45878f
                    and cur_h1 == hook_6b42a2 and cur_h2 == hook_45878f)
    table_applied = cur_tbl == table_blob

    all_clean = (
        all(b == 0 for b in data[PATCH_RAW:PATCH_RAW + PATCH_AREA_LEN])
        and cur_h1 == HOOK_6B42A2_ORIG
        and cur_h2 == HOOK_45878F_ORIG
    )

    if args.verify:
        print(f"文件      : {exe}")
        print(f"  [{'已打' if cur_t1 == tramp_6b42a2 else ('未打' if all(b == 0 for b in cur_t1) else '未知')}] "
              f"tramp_6B42A2 @ 0x{TRAMP_6B42A2_RAW:X} (VA 0x{TRAMP_6B42A2_VA:X}, {len(tramp_6b42a2)}B)")
        print(f"  [{'已打' if cur_t2 == tramp_45878f else ('未打' if all(b == 0 for b in cur_t2) else '未知')}] "
              f"tramp_45878F @ 0x{TRAMP_45878F_RAW:X} (VA 0x{TRAMP_45878F_VA:X}, {len(tramp_45878f)}B)")
        print(f"  [{'已打' if cur_h1 == hook_6b42a2 else ('未打' if cur_h1 == HOOK_6B42A2_ORIG else '未知')}] "
              f"sub_6B42A2 hook @ 0x{HOOK_6B42A2_RAW:X} (VA 0x{HOOK_6B42A2_VA:X})")
        print(f"  [{'已打' if cur_h2 == hook_45878f else ('未打' if cur_h2 == HOOK_45878F_ORIG else '未知')}] "
              f"sub_45878F hook @ 0x{HOOK_45878F_RAW:X} (VA 0x{HOOK_45878F_VA:X})")
        cur_pairs = decode_table(cur_tbl) if code_applied else []
        print(f"  [{'一致' if table_applied else ('未打' if all(b == 0 for b in cur_tbl) else '表不同')}] "
              f"映射表 @ 0x{TABLE_RAW:X} (VA 0x{TABLE_VA:X}, 容量 {MAX_PAIRS} 对)")
        if cur_pairs:
            print(f"    当前表内映射 ({len(cur_pairs)} 对): "
                  + ", ".join(f"{b}->{s}" for b, s in cur_pairs))
        print(f"    脚本目标映射 ({len(COMPAT_PAIRS)} 对): "
              + ", ".join(f"{b}->{s}" for b, s in COMPAT_PAIRS))
        return 0 if (code_applied and table_applied) else 1

    if code_applied and table_applied:
        print(f"[=] {exe} 已经打过本补丁且映射表一致，无需修改。")
        return 0

    if not all_clean and not code_applied:
        print("[!] 指纹不匹配，已中止：")
        print(f"    .patch[0x{PATCH_RAW:X}..+0x{PATCH_AREA_LEN:X}] 非全零且跳板不匹配")
        print(f"    sub_6B42A2 @ 0x{HOOK_6B42A2_RAW:X}: 实际 {cur_h1[:8].hex(' ')}...")
        print(f"    sub_45878F @ 0x{HOOK_45878F_RAW:X}: 实际 {cur_h2.hex(' ')}")
        return 2

    mode = "原地更新映射表" if code_applied else "首次打补丁"
    print(f"文件      : {exe}  ({mode})")
    print(f"  tramp_6B42A2 @ 0x{TRAMP_6B42A2_RAW:X} (VA 0x{TRAMP_6B42A2_VA:X}, {len(tramp_6b42a2)}B)")
    print(f"  tramp_45878F @ 0x{TRAMP_45878F_RAW:X} (VA 0x{TRAMP_45878F_VA:X}, {len(tramp_45878f)}B)")
    print(f"  映射表       @ 0x{TABLE_RAW:X} (VA 0x{TABLE_VA:X}, {len(COMPAT_PAIRS)}/{MAX_PAIRS} 对): "
          + ", ".join(f"{b}->{s}" for b, s in COMPAT_PAIRS))
    print(f"  sub_6B42A2   @ 0x{HOOK_6B42A2_RAW:X} (VA 0x{HOOK_6B42A2_VA:X}): jmp 0x{TRAMP_6B42A2_VA:X}")
    print(f"  sub_45878F   @ 0x{HOOK_45878F_RAW:X} (VA 0x{HOOK_45878F_VA:X}): jmp 0x{TRAMP_45878F_VA:X}")

    if not args.apply:
        print("[dry-run] 未写入。确认无误后加 --apply")
        return 0

    if not bak.is_file():
        shutil.copy2(exe, bak)
        print(f"[ok] 已备份到 {bak}")
    else:
        print(f"[=] 备份已存在，保留不覆盖：{bak}")

    patched = bytearray(data)
    patched[TRAMP_6B42A2_RAW:TRAMP_6B42A2_RAW + len(tramp_6b42a2)] = tramp_6b42a2
    patched[TRAMP_45878F_RAW:TRAMP_45878F_RAW + len(tramp_45878f)] = tramp_45878f
    patched[TABLE_RAW:TABLE_RAW + TABLE_AREA_LEN] = table_blob
    patched[HOOK_6B42A2_RAW:HOOK_6B42A2_RAW + len(hook_6b42a2)] = hook_6b42a2
    patched[HOOK_45878F_RAW:HOOK_45878F_RAW + len(hook_45878f)] = hook_45878f
    exe.write_bytes(patched)

    verify = exe.read_bytes()
    ok = (
        verify[TRAMP_6B42A2_RAW:TRAMP_6B42A2_RAW + len(tramp_6b42a2)] == tramp_6b42a2
        and verify[TRAMP_45878F_RAW:TRAMP_45878F_RAW + len(tramp_45878f)] == tramp_45878f
        and verify[TABLE_RAW:TABLE_RAW + TABLE_AREA_LEN] == table_blob
        and verify[HOOK_6B42A2_RAW:HOOK_6B42A2_RAW + len(hook_6b42a2)] == hook_6b42a2
        and verify[HOOK_45878F_RAW:HOOK_45878F_RAW + len(hook_45878f)] == hook_45878f
    )
    print(f"[{'ok' if ok else '!!'}] 写入后校验：{'通过' if ok else '失败'}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
