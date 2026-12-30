#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""解除 CA.exe 全部 11 张角色升级卡（含 Sue/HooU/Ray/Lucy/Erini）的客户端硬编码限制。

背景
----
原版 EN 客户端仅围绕 0..7 基础角色与旧版 6 张升级卡（唯一共享装扮特例 SuperUni 12->6）硬编码，
导致 Sue(8->15)、HooU(9->25)、Ray(19->27)、Lucy(26->28)、Erini(30->31) 在商城/背包/穿戴中存在 5 层阻塞：

  1. `sub_672024` (0x00672024) 写死 `a3 <= 7`，`a3 >= 8` 直接跳过查表返回原 ID；
     其读取的缓存表 `CUserInventoryMan + 133276` (`sub_671C3A`) 仅预留 2×8×12B，无法原地扩容。
  2. `sub_65975C` (0x0065975C) 要求 `CBomberAttr_IsNormalBomber(a2)` 为真（当前上限 11，即 0..10），
     拦截了 `Ray(19)`、`Lucy(26)`、`Erini(30)`。
  3. `CUserInventory` 的 group 6 (`cat=16`) 为定长 24 槽 (`0..23`)，紧邻 group 7 (`BanReflex`/`Premium`)，
     `sub_65C81A` 拒绝 `a4 >= 24`，导致 `Lucy(26)`、`Erini(30)` 无法入槽。
  4. `CShopStage_SelectBomber` (0x005CEA57) 入口只在 `IsNormalBomber(a2)` 时调 `sub_672024`
     （跳过 `19/26/30`），且末尾两处反查基础角色的循环写死 `IsSkinBomber(v3)` 与 `v4 < 8`，
     导致新升级角色选角后丢失下拉按钮高亮（`6000 + base`）与热刷新失配。
  5. `sub_6779A3` (0x006779A3) 在已升级分支写死 `if (v11 != 12) return false;`（仅放行 SuperUni 12），
     一旦 `sub_672024` 对 Sue/HooU/Ray/Lucy/Erini 生效，商城服装筛选与背包可用性会把这些共享装扮角色的
     原版装扮全部隐藏/置灰。
  6. `CUserDynamicInfo_GetBomber` (0x006E50F0) 读取的是 CUDI 存值；旧 6 张升级卡经 `NormalizeBomberId`
     归一化为基础角色，而新 5 张（15/25/27/28/31）退出商城后仍以升级 ID 存入 CUDI。再次进商城时
     `CShopStage_OnEnter`（`0x005D119F`）以及每次重拉缓存的 `sub_670965`/`sub_670A9D`/`sub_670BD6`
     都会直接拿升级 ID 去高亮按钮（`6000 + id` 找不到）和筛商品（`28` 空表、`15` 误命中 `IsSkinBomber`
     展示全部升级装扮）。

补丁布局（.patch 空闲区 VA 0x00B94700..0x00B948FF，raw 0x6E0700，512B）
-------------------------------------------------------------------------
  1. `GROUP6_SLOT_TABLE` (32B @ 0x00B94700) + `map_group6_slot`:
     将 `0..21` 恒等映射、`26(Lucy) -> 22`、`30(Erini) -> 23`，其余（含 `22/23` 避免 NPC 冲突）返回 `-1`。
     挂钩写入端 `sub_659793` `case 6` (`0x00659800`) 与读取端 `sub_6589EF` `group 6` (`0x00658A5C`)，
     与服务端 `CharacterRules.kt` 的 `subSlot` (Lucy=22 / Erini=23) 严格对齐，零越界风险。
  2. `tramp_672024`:
     挂钩 `sub_672024` (`0x00672024`)，绕开 2×8 缓存表，直接对 `0..31` 委托 O(1) 的
     `sub_65975C(sub_6711E5(this, playerIdx), bomberId)`。
  3. `sub_65975C` (`0x00659764`):
     将 `CBomberAttr_IsNormalBomber(a2)` 原地替换为 `(unsigned int)a2 < 32`。
  4. `CShopStage_SelectBomber` (`0x005CEA7A` / `0x005CEAFD` / `0x005CEB55`):
     - 入口改为 `edi < 32` 全走 `sub_672024`（不碰 `0x005CEAA0`，与 `patch_shop_char.py` 完全兼容）；
     - 两处反查循环重定向到 `tramp_selectbomber_rev`（遍历 `0..31` 反查，Block 2 先 `add esp, 4` 平衡栈）。
  5. `sub_6779A3` (`0x00677A20`):
     将 `cmp [ebp+0x10], 12; jne ret_false` 重定向到 `tramp_6779A3_compat`，直接调用 `sub_6B42A2(a4, v11)`
     复用 `patch_avatar_deco_compat.py` 的 `COMPAT_PAIRS` 唯一真源（共享角色继续共享，Diz 等非共享角色不受影响）。
  6. `CUserDynamicInfo_GetBomber` (`0x006E5115`):
     不改动 `patch_char_mask.py` 校验区（`0x006E510C..0x006E5114`），在死代码段 `0x006E5115..0x006E511A`
     跳转至 `tramp_getbomber_base`：若当前玩家已装备可将某基础角色升级为该值的升级卡，则返回基础角色 ID
     （未持有升级卡时如 GM `/char 28` 仍原样返回），根治再次进入商城/名片/背包的初始状态错配。

用法
----
  python tools/client/patch_upgrade_card_all.py            # dry-run，只校验不写入
  python tools/client/patch_upgrade_card_all.py --apply    # 备份后写入
  python tools/client/patch_upgrade_card_all.py --verify   # 检查补丁状态
  python tools/client/patch_upgrade_card_all.py --revert   # 从 .upgradecardbak 还原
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
BAK_SUFFIX = ".upgradecardbak"

IMAGE_BASE = 0x00400000

# .patch 节分配区: 0x00B94700..0x00B948FF (512B)
# 已占用参考:
#   0x00B94000..0x00B940BF  基础补丁
#   0x00B940C0..0x00B940FF  patch_normalize_bomber.py
#   0x00B94100..0x00B941FF  基础补丁查表
#   0x00B94200..0x00B94493  patch_shop_chara_banner.py
#   0x00B94500..0x00B94574  patch_shop_char_dlg.py
#   0x00B94600..0x00B9467F  patch_avatar_deco_compat.py
PATCH_VA = 0x00B94700
PATCH_RAW = 0x006E0700
PATCH_AREA_LEN = 0x0200

# 客户端已有函数/全局变量地址
ADDR_INV_MAN_PTR = 0x00993E68       # CUserInventoryMan* g_pUserInventoryMan
ADDR_SUB_6711E5 = 0x006711E5        # __thiscall CUserInventory* GetUserInventory(uint playerIdx) -> ret 4
ADDR_SUB_65975C = 0x0065975C        # __thiscall int GetUpgradedBomber(int bomberId) -> ret 4
ADDR_SUB_672024 = 0x00672024        # __thiscall int GetUpgradedBomberCached(uint playerIdx, uint bomberId) -> ret 8
ADDR_SUB_6B42A2 = 0x006B42A2        # __cdecl BOOL IsAvatarDecoCompat(int itemSkinId, int currentBomberId)

# Group 6 (cat=16) 子槽位重映射表 (charId 0..31 -> group6 subSlot 0..23, -1 表示非法/不可映射)
# 0..21 恒等映射；26(Lucy)->22, 30(Erini)->23；22/23 置 -1 避免与 NPC 角色冲突。
GROUP6_SLOT_REMAP: dict[int, int] = {
    **{i: i for i in range(22)},
    26: 22,  # Lucy  -> group 6 subSlot 22 (composite 166 = 0xA6)
    30: 23,  # Erini -> group 6 subSlot 23 (composite 167 = 0xA7)
}

# .text hook 点原始字节指纹
HOOK_672024_VA = 0x00672024
HOOK_672024_ORIG = bytes.fromhex(
    "8b 44 24 08 83 f8 07 77 16 8b 54 24 04 8d 04 d0 "
    "6b c0 0c 8d 8c 08 9c 08 02 00 e8 4d 97 dd ff c2 08 00"
)

HOOK_65975C_VA = 0x00659764
HOOK_65975C_ORIG = bytes.fromhex("8b 0d 4c 3c 99 00 56 e8 10 ff eb ff 85 c0 74 18")

HOOK_659793_CASE6_VA = 0x00659800
HOOK_659793_CASE6_ORIG = bytes.fromhex("8b 7d 28 eb 4c")
ADDR_659793_CLEANUP = 0x00659851

HOOK_6589EF_GRP6_VA = 0x00658A5C
HOOK_6589EF_GRP6_ORIG = bytes.fromhex(
    "8b 45 0c 69 c0 c8 00 00 00 8d b4 30 a0 70 00 00 eb 22"
)
ADDR_6589EF_VALIDATE = 0x00658A90
ADDR_6589EF_RET_NULL = 0x00658A18

HOOK_SEL_ENTRY_VA = 0x005CEA7A
HOOK_SEL_ENTRY_ORIG = bytes.fromhex("8b 0d 4c 3c 99 00 57 e8 fa ab f4 ff 85 c0 57 74 15")

HOOK_SEL_REV1_VA = 0x005CEAFD
HOOK_SEL_REV1_ORIG = bytes.fromhex("8b 0d 4c 3c 99 00 57 e8 77 ab f4 ff")

HOOK_SEL_REV2_VA = 0x005CEB55
HOOK_SEL_REV2_ORIG = bytes.fromhex("8b 0d 4c 3c 99 00 e8 20 ab f4 ff 85 c0 75 42")
ADDR_SEL_AFTER_REV = 0x005CEBA6

HOOK_6779A3_VA = 0x00677A20
HOOK_6779A3_ORIG = bytes.fromhex("83 7d 10 0c 75 18")
ADDR_6779A3_ALLOW_BASE = 0x00677A26
ADDR_6779A3_RET_FALSE = 0x00677A3E

# CUserDynamicInfo_GetBomber 尾部 (0x006E5115..0x006E511A, 6B)，紧接 patch_char_mask.py 的 0x6E510C..0x6E5114
# 原字节: (79) 05 [jns +5] | 48 83 c8 f8 40 [dead signed-mod fixup]
HOOK_GETBOMBER_VA = 0x006E5115
HOOK_GETBOMBER_ORIG = bytes.fromhex("05 48 83 c8 f8 40")


def rel32(src_va: int, instr_len: int, dst_va: int) -> bytes:
    return struct.pack("<i", dst_va - (src_va + instr_len))


def build_group6_table() -> bytes:
    return bytes((GROUP6_SLOT_REMAP.get(i, -1) & 0xFF) for i in range(32))


def build_patch_payload() -> tuple[bytes, dict[str, int]]:
    """构造 .patch 载荷并返回 (payload, symbols)。"""
    buf = bytearray()
    sym: dict[str, int] = {}

    def cur_va() -> int:
        return PATCH_VA + len(buf)

    def align(n: int = 4) -> None:
        while len(buf) % n != 0:
            buf.append(0x90 if sym else 0x00)

    # 0. GROUP6_SLOT_TABLE (32B @ PATCH_VA)
    sym["group6_table"] = cur_va()
    buf.extend(build_group6_table())

    # 1. map_group6_slot: in eax=charId, out eax=subSlot (0..23) or -1, clobbers only eax+flags
    sym["map_group6_slot"] = cur_va()
    buf += b"\x83\xF8\x20"                              # cmp eax, 0x20
    jae_pos = len(buf)
    buf += b"\x73\x00"                                  # jae .invalid
    buf += b"\x0F\xBE\x80" + struct.pack("<I", sym["group6_table"])  # movsx eax, byte ptr [eax + table]
    buf += b"\xC3"                                      # ret
    invalid_va = cur_va()
    buf[jae_pos + 1] = invalid_va - (PATCH_VA + jae_pos + 2)
    buf += b"\x83\xC8\xFF"                              # or eax, -1
    buf += b"\xC3"                                      # ret

    align(4)

    # 2. tramp_672024: __thiscall(ecx=CUserInventoryMan*, [esp+4]=playerIdx, [esp+8]=bomberId) -> ret 8
    sym["tramp_672024"] = cur_va()
    buf += b"\x8B\x44\x24\x08"                          # mov eax, dword ptr [esp+8]  ; bomberId
    buf += b"\x83\xF8\x20"                              # cmp eax, 0x20
    jae_ret = len(buf)
    buf += b"\x73\x00"                                  # jae .ret_self
    buf += b"\x85\xC9"                                  # test ecx, ecx
    jz_ret = len(buf)
    buf += b"\x74\x00"                                  # jz  .ret_self
    buf += b"\xFF\x74\x24\x04"                          # push dword ptr [esp+4]      ; playerIdx
    buf += b"\xE8" + rel32(cur_va(), 5, ADDR_SUB_6711E5)  # call sub_6711E5 (ret 4)
    buf += b"\x85\xC0"                                  # test eax, eax
    jz_reload = len(buf)
    buf += b"\x74\x00"                                  # jz  .ret_self_reload
    buf += b"\x89\xC1"                                  # mov ecx, eax                ; CUserInventory*
    buf += b"\xFF\x74\x24\x08"                          # push dword ptr [esp+8]      ; bomberId
    buf += b"\xE8" + rel32(cur_va(), 5, ADDR_SUB_65975C)  # call sub_65975C (ret 4)
    buf += b"\xC2\x08\x00"                              # ret 8
    reload_va = cur_va()
    buf += b"\x8B\x44\x24\x08"                          # .ret_self_reload: mov eax, dword ptr [esp+8]
    ret_self_va = cur_va()
    buf += b"\xC2\x08\x00"                              # .ret_self: ret 8
    buf[jae_ret + 1] = ret_self_va - (PATCH_VA + jae_ret + 2)
    buf[jz_ret + 1] = ret_self_va - (PATCH_VA + jz_ret + 2)
    buf[jz_reload + 1] = reload_va - (PATCH_VA + jz_reload + 2)

    align(4)

    # 3. tramp_659793_case6: map [ebp+0x28] (target_char_id) -> edi, jmp 0x00659851
    sym["tramp_659793_case6"] = cur_va()
    buf += b"\x8B\x45\x28"                              # mov eax, dword ptr [ebp+0x28]
    buf += b"\xE8" + rel32(cur_va(), 5, sym["map_group6_slot"])  # call map_group6_slot
    buf += b"\x89\xC7"                                  # mov edi, eax
    buf += b"\xE9" + rel32(cur_va(), 5, ADDR_659793_CLEANUP)     # jmp 0x00659851

    align(4)

    # 4. tramp_6589EF_grp6: map [ebp+0xc] (charId) -> slot, if <0 jmp 0x00658A18 else lea esi & jmp 0x00658A90
    sym["tramp_6589EF_grp6"] = cur_va()
    buf += b"\x8B\x45\x0C"                              # mov eax, dword ptr [ebp+0xc]
    buf += b"\xE8" + rel32(cur_va(), 5, sym["map_group6_slot"])  # call map_group6_slot
    buf += b"\x85\xC0"                                  # test eax, eax
    jl_null = len(buf)
    buf += b"\x7C\x00"                                  # jl  .ret_null
    buf += b"\x69\xC0\xC8\x00\x00\x00"                  # imul eax, eax, 0xc8
    buf += b"\x8D\xB4\x30\xA0\x70\x00\x00"              # lea esi, [eax + esi + 0x70a0]
    buf += b"\xE9" + rel32(cur_va(), 5, ADDR_6589EF_VALIDATE)    # jmp 0x00658A90
    null_va = cur_va()
    buf[jl_null + 1] = null_va - (PATCH_VA + jl_null + 2)
    buf += b"\xE9" + rel32(cur_va(), 5, ADDR_6589EF_RET_NULL)    # jmp 0x00658A18

    align(4)

    # 5. tramp_selectbomber_rev: in esi=CShopStageNew*, edi=bomberId; out edi=baseCharId if upgraded else edi
    sym["tramp_selectbomber_rev"] = cur_va()
    buf += b"\x33\xDB"                                  # xor ebx, ebx
    loop_va = cur_va()
    buf += b"\x3B\xDF"                                  # cmp ebx, edi
    je_next = len(buf)
    buf += b"\x74\x00"                                  # je  .next
    buf += b"\x53"                                      # push ebx
    buf += b"\xFF\xB6\x38\x7B\x00\x00"                  # push dword ptr [esi + 0x7b38]
    buf += b"\x8B\x0D" + struct.pack("<I", ADDR_INV_MAN_PTR)  # mov ecx, dword ptr [0x00993e68]
    buf += b"\xE8" + rel32(cur_va(), 5, ADDR_SUB_672024)      # call sub_672024 (ret 8)
    buf += b"\x3B\xC7"                                  # cmp eax, edi
    je_found = len(buf)
    buf += b"\x74\x00"                                  # je  .found
    next_va = cur_va()
    buf[je_next + 1] = next_va - (PATCH_VA + je_next + 2)
    buf += b"\x43"                                      # inc ebx
    buf += b"\x83\xFB\x20"                              # cmp ebx, 0x20
    jl_loop_va = cur_va()
    buf += b"\x7C" + struct.pack("<b", loop_va - (jl_loop_va + 2))  # jl .loop
    buf += b"\xC3"                                      # ret
    found_va = cur_va()
    buf[je_found + 1] = found_va - (PATCH_VA + je_found + 2)
    buf += b"\x8B\xFB"                                  # mov edi, ebx
    buf += b"\xC3"                                      # ret

    align(4)

    # 6. tramp_6779A3_compat: check sub_6B42A2(ebx=baseCharId, [ebp+0x10]=upgradedBomberId)
    sym["tramp_6779A3_compat"] = cur_va()
    buf += b"\xFF\x75\x10"                              # push dword ptr [ebp + 0x10] (a2 = currentBomberId)
    buf += b"\x53"                                      # push ebx                    (a1 = itemSkinId = baseCharId)
    buf += b"\xE8" + rel32(cur_va(), 5, ADDR_SUB_6B42A2)  # call sub_6B42A2 (__cdecl)
    buf += b"\x83\xC4\x08"                              # add esp, 8
    buf += b"\x85\xC0"                                  # test eax, eax
    jz_false = len(buf)
    buf += b"\x74\x00"                                  # jz  .not_compat
    buf += b"\xE9" + rel32(cur_va(), 5, ADDR_6779A3_ALLOW_BASE)  # jmp 0x00677A26
    false_va = cur_va()
    buf[jz_false + 1] = false_va - (PATCH_VA + jz_false + 2)
    buf += b"\xE9" + rel32(cur_va(), 5, ADDR_6779A3_RET_FALSE)   # jmp 0x00677A3E

    align(4)

    # 7. tramp_getbomber_base: 接管 CUserDynamicInfo_GetBomber 尾部
    #    入口栈: [esp]=saved esi, [esp+4]=retaddr, [esp+8]=playerIdx; eax=raw bomberId (0..31)
    #    若当前玩家已装备 base -> raw 的升级卡，则返回 base；否则原样返回 raw（pop esi; ret 4）。
    sym["tramp_getbomber_base"] = cur_va()
    buf += b"\x8B\x0D" + struct.pack("<I", ADDR_INV_MAN_PTR)  # mov ecx, dword ptr [0x00993e68]
    buf += b"\x85\xC9"                                  # test ecx, ecx
    jz_done = len(buf)
    buf += b"\x74\x00"                                  # jz  .done
    buf += b"\x53"                                      # push ebx
    buf += b"\x57"                                      # push edi  ; 此时 [esp+0x10]=playerIdx
    buf += b"\x89\xC7"                                  # mov edi, eax (raw bomberId)
    buf += b"\x33\xDB"                                  # xor ebx, ebx (base = 0)
    gb_loop_va = cur_va()
    buf += b"\x3B\xDF"                                  # cmp ebx, edi
    gb_je_next = len(buf)
    buf += b"\x74\x00"                                  # je  .next
    buf += b"\x53"                                      # push ebx (arg2=base; 此时 [esp+0x14]=playerIdx)
    buf += b"\xFF\x74\x24\x14"                          # push dword ptr [esp + 0x14] (arg1=playerIdx)
    buf += b"\x8B\x0D" + struct.pack("<I", ADDR_INV_MAN_PTR)  # mov ecx, dword ptr [0x00993e68]
    buf += b"\xE8" + rel32(cur_va(), 5, ADDR_SUB_672024)      # call sub_672024 (ret 8)
    buf += b"\x3B\xC7"                                  # cmp eax, edi
    gb_je_found = len(buf)
    buf += b"\x74\x00"                                  # je  .found
    gb_next_va = cur_va()
    buf[gb_je_next + 1] = gb_next_va - (PATCH_VA + gb_je_next + 2)
    buf += b"\x43"                                      # inc ebx
    buf += b"\x83\xFB\x20"                              # cmp ebx, 0x20
    gb_jl_va = cur_va()
    buf += b"\x7C" + struct.pack("<b", gb_loop_va - (gb_jl_va + 2))  # jl .loop
    buf += b"\x89\xF8"                                  # mov eax, edi (未命中，返回 raw)
    buf += b"\x5F\x5B"                                  # pop edi; pop ebx
    gb_done_va = cur_va()
    buf[jz_done + 1] = gb_done_va - (PATCH_VA + jz_done + 2)
    buf += b"\x5E\xC2\x04\x00"                          # .done: pop esi; ret 4
    gb_found_va = cur_va()
    buf[gb_je_found + 1] = gb_found_va - (PATCH_VA + gb_je_found + 2)
    buf += b"\x89\xD8"                                  # .found: mov eax, ebx (返回基础角色 base)
    buf += b"\x5F\x5B\x5E\xC2\x04\x00"                  # pop edi; pop ebx; pop esi; ret 4

    if len(buf) > PATCH_AREA_LEN:
        raise ValueError(f".patch 载荷超出预留区: {len(buf)} > {PATCH_AREA_LEN}")

    return bytes(buf), sym


def build_patches() -> tuple[list[tuple[str, int, bytes, bytes]], dict[str, int]]:
    payload, sym = build_patch_payload()

    hook_672024_new = (
        b"\xE9" + rel32(HOOK_672024_VA, 5, sym["tramp_672024"])
        + b"\x90" * (len(HOOK_672024_ORIG) - 5)
    )
    # 0x00659764: cmp esi, 0x20; jae 0x65978c (+0x23); nop * 11
    hook_65975c_new = bytes.fromhex("83 fe 20 73 23") + b"\x90" * (len(HOOK_65975C_ORIG) - 5)

    hook_659793_new = b"\xE9" + rel32(HOOK_659793_CASE6_VA, 5, sym["tramp_659793_case6"])

    hook_6589ef_new = (
        b"\xE9" + rel32(HOOK_6589EF_GRP6_VA, 5, sym["tramp_6589EF_grp6"])
        + b"\x90" * (len(HOOK_6589EF_GRP6_ORIG) - 5)
    )

    # 0x005CEA7A: cmp edi, 0x20; push edi; jae 0x5ceaa0 (+0x20); nop * 11
    hook_sel_entry_new = bytes.fromhex("83 ff 20 57 73 20") + b"\x90" * (len(HOOK_SEL_ENTRY_ORIG) - 6)

    # 0x005CEAFD: call tramp_selectbomber_rev; jmp 0x005CEBA6; nop * 2
    hook_sel_rev1_new = (
        b"\xE8" + rel32(HOOK_SEL_REV1_VA, 5, sym["tramp_selectbomber_rev"])
        + b"\xE9" + rel32(HOOK_SEL_REV1_VA + 5, 5, ADDR_SEL_AFTER_REV)
        + b"\x90\x90"
    )

    # 0x005CEB55: add esp, 4 (平衡 0x5CEACA 的 push edi); call tramp_selectbomber_rev; jmp 0x005CEBA6; nop * 5
    hook_sel_rev2_new = (
        b"\x83\xC4\x04"
        + b"\xE8" + rel32(HOOK_SEL_REV2_VA + 3, 5, sym["tramp_selectbomber_rev"])
        + b"\xEB" + struct.pack("<b", ADDR_SEL_AFTER_REV - (HOOK_SEL_REV2_VA + 8 + 2))
        + b"\x90" * 5
    )

    # 0x00677A20: jmp tramp_6779A3_compat; nop
    hook_6779a3_new = b"\xE9" + rel32(HOOK_6779A3_VA, 5, sym["tramp_6779A3_compat"]) + b"\x90"

    # 0x006E5115: (79) 00 [jns +0 -> 0x6E5116] + jmp tramp_getbomber_base
    hook_getbomber_new = b"\x00\xE9" + rel32(HOOK_GETBOMBER_VA + 1, 5, sym["tramp_getbomber_base"])

    patches: list[tuple[str, int, bytes, bytes]] = [
        (
            ".patch 区域 (槽位映射表与全部跳板)",
            PATCH_RAW,
            b"\x00" * len(payload),
            payload,
        ),
        (
            "sub_672024 绕开 2x8 缓存表直接委托 sub_65975C",
            HOOK_672024_VA - IMAGE_BASE,
            HOOK_672024_ORIG,
            hook_672024_new,
        ),
        (
            "sub_65975C 角色范围放宽至 0..31",
            HOOK_65975C_VA - IMAGE_BASE,
            HOOK_65975C_ORIG,
            hook_65975c_new,
        ),
        (
            "sub_659793 case 6 Group6 槽位重映射 (Lucy->22, Erini->23)",
            HOOK_659793_CASE6_VA - IMAGE_BASE,
            HOOK_659793_CASE6_ORIG,
            hook_659793_new,
        ),
        (
            "sub_6589EF group 6 槽位重映射读取",
            HOOK_6589EF_GRP6_VA - IMAGE_BASE,
            HOOK_6589EF_GRP6_ORIG,
            hook_6589ef_new,
        ),
        (
            "CShopStage_SelectBomber 入口放宽 0..31 查 sub_672024",
            HOOK_SEL_ENTRY_VA - IMAGE_BASE,
            HOOK_SEL_ENTRY_ORIG,
            hook_sel_entry_new,
        ),
        (
            "CShopStage_SelectBomber 反查基础角色 Block 1 (0..31)",
            HOOK_SEL_REV1_VA - IMAGE_BASE,
            HOOK_SEL_REV1_ORIG,
            hook_sel_rev1_new,
        ),
        (
            "CShopStage_SelectBomber 反查基础角色 Block 2 (含栈平衡)",
            HOOK_SEL_REV2_VA - IMAGE_BASE,
            HOOK_SEL_REV2_ORIG,
            hook_sel_rev2_new,
        ),
        (
            "sub_6779A3 共享装扮复用 sub_6B42A2 兼容表",
            HOOK_6779A3_VA - IMAGE_BASE,
            HOOK_6779A3_ORIG,
            hook_6779a3_new,
        ),
        (
            "CUserDynamicInfo_GetBomber 持卡升级 ID 归回基础角色",
            HOOK_GETBOMBER_VA - IMAGE_BASE,
            HOOK_GETBOMBER_ORIG,
            hook_getbomber_new,
        ),
    ]
    return patches, sym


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
    patches, sym = build_patches()

    statuses: list[tuple[str, str]] = []
    all_patched = True
    all_clean = True
    has_conflict = False
    for name, off, old, new in patches:
        assert len(old) == len(new), f"长度不一致: {name} ({len(old)} != {len(new)})"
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
    print(f".patch 载荷 : {len(patches[0][3])} B / {PATCH_AREA_LEN} B @ VA 0x{PATCH_VA:08X}")
    for k, va in sym.items():
        print(f"  sym {k:24s} = 0x{va:08X}")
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
