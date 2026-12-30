#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""修补 CA.exe 商城角色主题横幅表 (Shop/S_Chara*) 与选角图标表 (Shop/S_SelChara*)。

背景
----
`CShopStage_SelectBomber` (0x005CEA57) 在进入商城或切换角色时，通过
`unk_9E1160[sub_672024(CUserItemMan, slot, bomberId)]` 加载商城右上角角色主题图：
  - 原版表仅填到槽位 12，且 8/9 被硬编码为 "Dummy"，12 回退到 "Shop/S_Chara02"，
    13..31 全部为空字符串 ""，导致 C08(月野兔/Sue)、C09(小忽/HooU)、C13(皮蛋超人)、
    C18(超级月野兔/SuperSue)、C19(洋葱妹妹) 等角色在商城右上角不显示主题图。
  - `unk_9E0E60` (`Shop/S_SelChara*`) 同样将 8/9 填为 "Dummy"、13..31 留空。

补丁
----
利用 `.patch` 节空闲区（VA 0x00B94200 起，文件偏移 0x6E0200，预留至 0x6E1000）：
  1. 在 `sub_87F1C7` 尾部的 `call 0x71DC24; ret`（VA 0x0087F31F，6B）挂钩跳转到
     `trampoline_sel`，用 `std::string::assign` (`0x0044886E`) 补写 `unk_9E0E60`；
  2. 在 `sub_87F325` 尾部的 `call 0x71DC24; ret`（VA 0x0087F47D，6B）挂钩跳转到
     `trampoline_chara`，用 `std::string::assign` (`0x0044886E`) 补写 `unk_9E1160`；
  3. 两处跳板均在写完表后正常执行 `call 0x0071DC24; ret` 完成 SEH 收尾并返回。

需配合 `tools/data/extract_cn_shop_chara.py` 提取国服 `Shop/S_Chara*` / `Shop/S_SelChara*`
并重打包 `fx.idx` / `fx.idd` 使用。

用法
----
  python tools/client/patch_shop_chara_banner.py            # dry-run，只校验不写入
  python tools/client/patch_shop_chara_banner.py --apply    # 备份后写入
  python tools/client/patch_shop_chara_banner.py --verify   # 检查补丁状态
  python tools/client/patch_shop_chara_banner.py --revert   # 从 .scharabak 还原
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
BAK_SUFFIX = ".scharabak"

IMAGE_BASE = 0x00400000
PATCH_VA = 0x00B94200
PATCH_RAW = 0x006E0200
PATCH_AREA_LEN = 0x0300  # 0x6E0200..0x6E0500（0x6E0500 起由 patch_shop_char_dlg 等占用）

ADDR_STD_STRING_ASSIGN = 0x0044886E  # __thiscall std::string::assign(const char*) -> ret 4
ADDR_EH_EPILOG3 = 0x0071DC24
ADDR_SEL_ARRAY = 0x009E0E60          # Shop/S_SelChara* [32]
ADDR_CHARA_ARRAY = 0x009E1160        # Shop/S_Chara* [32]

HOOK_SEL_VA = 0x0087F31F
HOOK_SEL_ORIG = bytes.fromhex("e8 00 e9 e9 ff c3")  # call 0x71dc24; ret

HOOK_CHARA_VA = 0x0087F47D
HOOK_CHARA_ORIG = bytes.fromhex("e8 a2 e7 e9 ff c3")  # call 0x71dc24; ret

# BomberAttr 下标 (0..31) -> Shop/S_Chara*
# 注：0..7, 10, 11 原表已有正确路径；17/18/25/29 国服无独立横幅，回退对应基础角色横幅。
CHARA_BANNER_UPDATES: list[tuple[int, str]] = [
    (8, "Shop/S_Chara14"),   # C08 (Sue / 月野兔)
    (9, "Shop/S_Chara15"),   # C09 (HooU / 小忽)
    (12, "Shop/S_Chara19"),  # C12 (SuperUni / 超级小乖)
    (13, "Shop/S_Chara19"),  # C12 (SuperUni1)
    (14, "Shop/S_Chara13"),  # C13 (SuperDao / 皮蛋超人)
    (15, "Shop/S_Chara18"),  # C18 (SuperSue / 超级月野兔)
    (16, "Shop/S_Chara20"),  # C17 (SuperBoz / 超级宝宝)
    (17, "Shop/S_Chara03"),  # C20 (SuperMoss -> Moss 横幅回退)
    (18, "Shop/S_Chara01"),  # C21 (SuperDiz -> Diz 横幅回退)
    (25, "Shop/S_Chara15"),  # C25 (SuperHooU -> HooU 横幅回退)
    (30, "Shop/S_Chara16"),  # C19 (Erini / 洋葱妹妹)
    (31, "Shop/S_Chara16"),  # C29 (SuperErini -> Erini 横幅回退)
]

# BomberAttr 下标 (0..31) -> Shop/S_SelChara*
SEL_CHARA_UPDATES: list[tuple[int, str]] = [
    (8, "Shop/S_SelChara14"),
    (9, "Shop/S_SelChara15"),
    (12, "Shop/S_SelChara19"),
    (13, "Shop/S_SelChara19"),
    (14, "Shop/S_SelChara13"),
    (15, "Shop/S_SelChara18"),
    (16, "Shop/S_SelChara20"),
    (17, "Shop/S_SelChara21"),
    (18, "Shop/S_SelChara22"),
    (19, "Shop/S_SelChara23"),
    (25, "Shop/S_SelChara24"),
    (26, "Shop/S_SelChara26"),
    (27, "Shop/S_SelChara27"),
    (28, "Shop/S_SelChara28"),
    (30, "Shop/S_SelChara16"),
    (31, "Shop/S_SelChara29"),
]


def rel32(src_va: int, instr_len: int, dst_va: int) -> bytes:
    return struct.pack("<i", dst_va - (src_va + instr_len))


def build_patch_payload() -> tuple[bytes, bytes, bytes]:
    """构造 (.patch 载荷, 0x87F31F hook 6B, 0x87F47D hook 6B)。"""
    buf = bytearray()

    def cur_va() -> int:
        return PATCH_VA + len(buf)

    # 1. helper(esi=pairs_va, edi=array_base_va)
    helper_va = cur_va()
    loop_va = cur_va()
    buf += b"\x8B\x06"                      # mov eax, [esi]
    buf += b"\x83\xF8\xFF"                  # cmp eax, -1
    je_patch_off = len(buf)
    buf += b"\x74\x00"                      # je done (占位)
    buf += b"\x6B\xC0\x18"                  # imul eax, eax, 0x18
    buf += b"\x01\xF8"                      # add eax, edi
    buf += b"\xFF\x76\x04"                  # push dword ptr [esi + 4]
    buf += b"\x89\xC1"                      # mov ecx, eax
    call_assign_va = cur_va()
    buf += b"\xE8" + rel32(call_assign_va, 5, ADDR_STD_STRING_ASSIGN)
    buf += b"\x83\xC6\x08"                  # add esi, 8
    jmp_loop_va = cur_va()
    buf += b"\xEB" + struct.pack("<b", loop_va - (jmp_loop_va + 2))
    done_va = cur_va()
    buf[je_patch_off + 1] = done_va - (PATCH_VA + je_patch_off + 2)
    buf += b"\xC3"                          # ret

    # 2. 预留两个跳板位置，稍后回填 pairs_va
    def emit_trampoline(array_va: int) -> tuple[int, int]:
        t_va = cur_va()
        mov_esi_imm_off = len(buf) + 1
        buf.extend(b"\xBE\x00\x00\x00\x00")             # mov esi, pairs_va
        buf.extend(b"\xBF" + struct.pack("<I", array_va))  # mov edi, array_va
        c1 = cur_va()
        buf.extend(b"\xE8" + rel32(c1, 5, helper_va))   # call helper
        c2 = cur_va()
        buf.extend(b"\xE8" + rel32(c2, 5, ADDR_EH_EPILOG3))  # call __EH_epilog3
        buf.extend(b"\xC3")                             # ret
        return t_va, mov_esi_imm_off

    tramp_sel_va, sel_imm_off = emit_trampoline(ADDR_SEL_ARRAY)
    tramp_chara_va, chara_imm_off = emit_trampoline(ADDR_CHARA_ARRAY)

    # 4 字节对齐后放字符串池与 pair 表
    while len(buf) % 4 != 0:
        buf.append(0)

    str_va_map: dict[str, int] = {}
    for _, s in CHARA_BANNER_UPDATES + SEL_CHARA_UPDATES:
        if s not in str_va_map:
            str_va_map[s] = cur_va()
            buf.extend(s.encode("ascii") + b"\x00")

    while len(buf) % 4 != 0:
        buf.append(0)

    def emit_pairs(pairs: list[tuple[int, str]]) -> int:
        va = cur_va()
        for slot, s in pairs:
            buf.extend(struct.pack("<II", slot, str_va_map[s]))
        buf.extend(struct.pack("<I", 0xFFFFFFFF))
        return va

    sel_pairs_va = emit_pairs(SEL_CHARA_UPDATES)
    chara_pairs_va = emit_pairs(CHARA_BANNER_UPDATES)

    struct.pack_into("<I", buf, sel_imm_off, sel_pairs_va)
    struct.pack_into("<I", buf, chara_imm_off, chara_pairs_va)

    if len(buf) > PATCH_AREA_LEN:
        raise ValueError(f".patch 载荷超出预留区: {len(buf)} > {PATCH_AREA_LEN}")

    hook_sel_new = b"\xE9" + rel32(HOOK_SEL_VA, 5, tramp_sel_va) + b"\x90"
    hook_chara_new = b"\xE9" + rel32(HOOK_CHARA_VA, 5, tramp_chara_va) + b"\x90"
    return bytes(buf), hook_sel_new, hook_chara_new


def verify_pe_layout(data: bytes) -> None:
    if len(data) < PATCH_RAW + PATCH_AREA_LEN:
        raise SystemExit(
            f"[!] CA.exe 长度不足 ({len(data)} B)，缺少 .patch 节（请先确认基础补丁版 CA.exe）。"
        )
    # 校验 .patch 节头部存在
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
    payload, hook_sel_new, hook_chara_new = build_patch_payload()

    sel_off = HOOK_SEL_VA - IMAGE_BASE
    chara_off = HOOK_CHARA_VA - IMAGE_BASE
    cur_sel = data[sel_off:sel_off + 6]
    cur_chara = data[chara_off:chara_off + 6]
    cur_patch = data[PATCH_RAW:PATCH_RAW + len(payload)]

    def is_in_patch_jmp(hook_bytes: bytes, hook_va: int) -> bool:
        if len(hook_bytes) != 6 or hook_bytes[0] != 0xE9 or hook_bytes[5] != 0x90:
            return False
        dst = hook_va + 5 + struct.unpack_from("<i", hook_bytes, 1)[0]
        return PATCH_VA <= dst < PATCH_VA + PATCH_AREA_LEN

    patched = (cur_sel == hook_sel_new and cur_chara == hook_chara_new and cur_patch == payload)
    clean = (
        cur_sel == HOOK_SEL_ORIG
        and cur_chara == HOOK_CHARA_ORIG
        and data[PATCH_RAW:PATCH_RAW + PATCH_AREA_LEN] == b"\x00" * PATCH_AREA_LEN
    )
    updatable = is_in_patch_jmp(cur_sel, HOOK_SEL_VA) and is_in_patch_jmp(cur_chara, HOOK_CHARA_VA)

    if args.verify:
        state = "已打" if patched else ("未打" if clean else ("旧版已打" if updatable else "未知/冲突"))
        print(f"文件        : {exe}")
        print(f"状态        : {state}")
        print(f"  hook_sel  : {cur_sel.hex(' ')} (期望补丁 {hook_sel_new.hex(' ')})")
        print(f"  hook_chara: {cur_chara.hex(' ')} (期望补丁 {hook_chara_new.hex(' ')})")
        print(f"  .patch    : {len(payload)} B / {PATCH_AREA_LEN} B")
        return 0 if patched else 1

    print(f"文件        : {exe}")
    print(f".patch 载荷 : {len(payload)} B / {PATCH_AREA_LEN} B @ VA 0x{PATCH_VA:08X} (raw 0x{PATCH_RAW:X})")
    print(f"hook_sel    : 0x{HOOK_SEL_VA:08X}  {cur_sel.hex(' ')} -> {hook_sel_new.hex(' ')}")
    print(f"hook_chara  : 0x{HOOK_CHARA_VA:08X}  {cur_chara.hex(' ')} -> {hook_chara_new.hex(' ')}")

    if patched:
        print("[=] 补丁已是目标状态，无需修改")
        return 0
    if not clean and not updatable:
        print("[!] 指纹与原始字节/空白 .patch 区不符，已中止以避免误覆盖。")
        return 2
    if not args.apply:
        mode = "原地更新" if updatable else "首次打补丁"
        print(f"[dry-run] ({mode}) 未写入。确认无误后加 --apply")
        return 0

    if not bak.is_file():
        shutil.copy2(exe, bak)
        print(f"[ok] 已备份到 {bak}")
    else:
        print(f"[=] 备份已存在，保留不覆盖：{bak}")

    out = bytearray(data)
    out[sel_off:sel_off + 6] = hook_sel_new
    out[chara_off:chara_off + 6] = hook_chara_new
    out[PATCH_RAW:PATCH_RAW + PATCH_AREA_LEN] = b"\x00" * PATCH_AREA_LEN
    out[PATCH_RAW:PATCH_RAW + len(payload)] = payload
    exe.write_bytes(out)

    verify_data = exe.read_bytes()
    ok = (
        verify_data[sel_off:sel_off + 6] == hook_sel_new
        and verify_data[chara_off:chara_off + 6] == hook_chara_new
        and verify_data[PATCH_RAW:PATCH_RAW + len(payload)] == payload
    )
    print(f"[{'ok' if ok else '!!'}] 写入后校验：{'通过' if ok else '失败'}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
