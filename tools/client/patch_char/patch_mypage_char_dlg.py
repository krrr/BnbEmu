#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""将 CA.exe 个人信息页面（My Page）选角下拉面板改造成 3×5 布局（13 名非升级版角色 + 2 个空槽占位）。

背景
----
原版 EN 客户端 `CMyPageDialog` 角色选择下拉框（`sub_5E07A1` @ `0x005E07A1`）存在与商城
改造前相同的错配与空间限制：
  1. `CBomberAttr_GetNormalBomberLimit` (0x004D65D3) 返回 11 (0..10)，而按钮坐标表
     `unk_984E38` (.data 0x00984E38) 仅填了前 8 项，且 CRT 启动初始化器 `0x0087FCE7`
     会将 `[8..31]` 清零为 (0, 0)，导致下标 8/9/10 被叠画在 (0, 0) 且 10(蓝妹妹)重复；
  2. 左侧下拉框 `MyInfo/MP_BarSelCha` 宽度仅 202 px（净宽 198 px，x=23..221），原版使用
     98×65 大头像 `Etc/SelChara*` 排 2×4，若直接排 2×7 (13 人) 会爆出窗口与 800×600 屏幕底边；
     若横向加宽又会越过右侧栏 `x=259` 引发背包格子 Z-Order 遮挡。

方案（3×5 紧凑布局 + 商城同款 "X" 占位底板）
--------------------------------------------
配合 `tools/data/build_mypage_dlg_3x5.py` 生成的 202×240 整图底板 `MyInfo/MP_BarSelCha_3x5`
（铺设 15 个商城同款 65×43 "X" 槽底，最后一行右侧 2 个空位自然露出占位图标），复用
`patch_shop_chara_banner.py` 已在进程启动阶段补全的 `unk_9E0E60` (`Shop/S_SelChara*`，
普通态 65×43、高亮外框 69×47)，排成 **3 列 × 5 行**（填入 13 名非升级版角色）：
  - 槽位 0..7   ：基础 8 角色（保留 `sub_672024` 升级卡映射）
  - 槽位 8..12  ：8(Sue/月野兔) / 9(HooU/小忽) / 30(Erini/洋葱妹妹) / 19(Ray/雷) / 26(Lucy/露西)
  - 坐标：`x = 22 / 88 / 154`（本体落在 `24..89 / 90..155 / 156..221`，列间留 1px 缝），
          `y = 80 / 126 / 172 / 218 / 264`（行距 46px、行间净距 3px，与商城 4×4 一致；
          底板 `y = 73..312`，收起按钮 `MP_BtSelChaUp` 上移至 `y = 313`，整体缩小 40px）；
  - `sub_5DD496` 跳过原 Frame 1 拉伸绘制，仅单次绘制整图底板 `Frame 0` 与 `CTabList`。
  - 按钮 ID 仍保持 `4600 + bomberId`（利用 `CTabList` 红黑树稀疏键），打开高亮
    `sub_5E1471`、点击回调 `sub_5E2D0F`、Tooltip（按钮自带 `sub_4D72AC`）与关闭同步 op 73
    全部零改动生效。

修改点
------
  1. `.patch` (VA 0x00B94900, raw 0x6E0900, 预留 0x100 B)：
     - 字符串 `"MyInfo/MP_BarSelCha_3x5\\0"`；
     - 13 字节角色表 `[0..7, 8, 9, 30, 19, 26]`；
     - `tramp_map`：将 `sub_5E07A1` 循环下标 `[ebp - 0x2c]` 查表映射为真实 `esi = bomberId`，
       并补回 `mov ecx, dword ptr [0x00993e68]`。
  2. `CMyPageDialog` 构造 (`0x005E57CD`)：底板路径改向 `"MyInfo/MP_BarSelCha_3x5"`
     （不影响个人交易市场继续使用原版 `Myinfo/MP_BarSelCha`）。
  3. `unk_984E38` (VA 0x00984E38, raw 0x584E38)：写入 3×5 前 13 格坐标。
  4. `0x0087FCE7` (raw 0x47FCE7)：CRT 动态清零起点由 `[8]` (24 项) 延后至 `[13]` (19 项)。
  5. `sub_5E07A1`：
     - `0x005E081D` / `0x005E0905`：循环上限改为 `13`；
     - `0x005E0831`：调用 `tramp_map` 将循环下标映射为真实 `bomberId`；
     - `0x005E0846`：头像路径查找由 `CCharacterNameMan::sub_4D71B7` (`Etc/SelChara*`)
       原地替换为 `&unk_9E0E60[displayBomberId]` (`Shop/S_SelChara*`)，与商城 `sub_5CF58A` 一致。
  6. `sub_5DD496` (`0x005DD4BD`)：去掉原 Frame 1 拉伸绘制（整图底板已由 Frame 0 绘完）。
  7. `sub_5DE008` (`0x005DE0D9` / `0x005DE0EF`)：展开态收起按钮相对/绝对 Y 坐标 `353 → 313`。

前置依赖
--------
  - 已生成 `MyInfo/MP_BarSelCha_3x5.bin` 并打包入 `fx.idd` / `fx.idx`（`tools/data/build_mypage_dlg_3x5.py`）
  - 已打基础 `.patch` 节补丁与 `patch_shop_chara_banner.py`（补全 `unk_9E0E60`）
  - 建议配合 `patch_char_mask.py`、`patch_normalize_bomber.py`、`patch_upgrade_card_all.py` 使用

用法
----
  python tools/client/patch_mypage_char_dlg.py            # dry-run，只校验不写入
  python tools/client/patch_mypage_char_dlg.py --apply    # 备份后写入
  python tools/client/patch_mypage_char_dlg.py --verify   # 检查补丁状态
  python tools/client/patch_mypage_char_dlg.py --revert   # 从 .mpchardlgbak 还原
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
BAK_SUFFIX = ".mpchardlgbak"

IMAGE_BASE = 0x00400000

# .patch 节分配区: 0x00B94900..0x00B949FF (256B)
# 已占用参考:
#   0x00B94000..0x00B940BF  基础补丁
#   0x00B940C0..0x00B940FF  patch_normalize_bomber.py
#   0x00B94100..0x00B941FF  基础补丁查表
#   0x00B94200..0x00B944FF  patch_shop_chara_banner.py
#   0x00B94500..0x00B945FF  patch_shop_char_dlg.py
#   0x00B94600..0x00B946FF  patch_avatar_deco_compat.py
#   0x00B94700..0x00B948FF  patch_upgrade_card_all.py
PATCH_AREA_VA = 0x00B94900
PATCH_AREA_RAW = 0x006E0900
PATCH_AREA_LEN = 0x0100

ADDR_INV_MAN_PTR = 0x00993E68    # CUserInventoryMan* g_pUserInventoryMan
ADDR_SHOP_SEL_ARRAY = 0x009E0E60 # std::string[32] Shop/S_SelChara* (由 sub_87F1C7 + patch_shop_chara_banner 填充)

# 前置校验: patch_shop_chara_banner.py 在 sub_87F1C7 尾部挂钩填充 unk_9E0E60
PREREQ_SHOP_SEL_HOOK_RAW = 0x0047F31F  # VA 0x0087F31F
PREREQ_SHOP_SEL_ORIG = bytes.fromhex("e8 00 e9 e9 ff c3")

DLG_PATH_STR = b"MyInfo/MP_BarSelCha_3x5\x00"
EXPAND_BTN_Y = 313  # 0x139 (= 73 + 240, 紧凑匹配 3×5 底板高度 240px)

# 与商城 patch_shop_char_dlg.py 保持完全一致的 13 名非升级版角色顺序
MYPAGE_CHAR_LIST: tuple[int, ...] = (0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 30, 19, 26)

OLD_COORDS = (
    (24, 79), (119, 79),
    (24, 145), (119, 145),
    (24, 211), (119, 211),
    (24, 277), (119, 277),
    (0, 0), (0, 0), (0, 0), (0, 0), (0, 0),
)
NEW_COORDS = (
    (22, 80), (88, 80), (154, 80),
    (22, 126), (88, 126), (154, 126),
    (22, 172), (88, 172), (154, 172),
    (22, 218), (88, 218), (154, 218),
    (22, 264),
)
assert len(OLD_COORDS) == len(NEW_COORDS) == len(MYPAGE_CHAR_LIST)


def pack_points(pts: tuple[tuple[int, int], ...]) -> bytes:
    return b"".join(struct.pack("<ii", x, y) for x, y in pts)


def rel32(src_va: int, instr_len: int, dst_va: int) -> bytes:
    return struct.pack("<i", dst_va - (src_va + instr_len))


def build_patch_area() -> tuple[bytes, int, int, int]:
    """构造 .patch 载荷，返回 (payload, str_va, list_va, tramp_map_va)。"""
    buf = bytearray()

    def cur_va() -> int:
        return PATCH_AREA_VA + len(buf)

    # 1. 新底板路径字符串 "MyInfo/MP_BarSelCha_3x5\0"
    str_va = cur_va()
    buf.extend(DLG_PATH_STR)

    # 2. 13 字节角色 ID 映射表
    list_va = cur_va()
    buf.extend(bytes(MYPAGE_CHAR_LIST))

    while len(buf) % 4 != 0:
        buf.append(0)

    # 3. tramp_map: 将循环索引 [ebp - 0x2c] 查表映射为 esi=bomberId，并补回 mov ecx, [0x993e68]
    tramp_map_va = cur_va()
    buf.extend(b"\x8B\x45\xD4")                                      # mov eax, dword ptr [ebp - 0x2c]
    buf.extend(b"\x0F\xB6\xB0" + struct.pack("<I", list_va))         # movzx esi, byte ptr [eax + list_va]
    buf.extend(b"\x8B\x0D" + struct.pack("<I", ADDR_INV_MAN_PTR))    # mov ecx, dword ptr [0x00993e68]
    buf.extend(b"\xC3")                                              # ret

    if len(buf) > PATCH_AREA_LEN:
        raise ValueError(f".patch 载荷超出预留区: {len(buf)} > {PATCH_AREA_LEN}")

    return bytes(buf), str_va, list_va, tramp_map_va


def build_patches() -> tuple[list[tuple[str, int, bytes, bytes]], dict[str, int]]:
    payload, str_va, list_va, tramp_map_va = build_patch_area()
    sym = {
        "dlg_path": str_va,
        "char_list": list_va,
        "tramp_map": tramp_map_va,
    }

    # sub_5E07A1 @ 0x005E0846 (15B):
    # 原: mov ecx, [0x99548c]; push eax; mov [ebp-0x30], eax; call sub_4D71B7 (Etc/SelChara*)
    # 新: mov [ebp-0x30], eax; imul eax, eax, 0x18; add eax, 0x009e0e60 (Shop/S_SelChara*); nop*4
    sprite_lookup_orig = bytes.fromhex("8b 0d 8c 54 99 00 50 89 45 d0 e8 62 69 ef ff")
    sprite_lookup_new = (
        b"\x89\x45\xD0"                                      # mov dword ptr [ebp - 0x30], eax
        + b"\x6B\xC0\x18"                                    # imul eax, eax, 0x18
        + b"\x05" + struct.pack("<I", ADDR_SHOP_SEL_ARRAY)   # add eax, 0x009e0e60
        + b"\x90" * 4
    )
    assert len(sprite_lookup_orig) == len(sprite_lookup_new) == 15

    # sub_5DD496 @ 0x005DD4BD..0x005DD4D6 (25B):
    # 0x5DD4A8..0x5DD4BD 已画完整张 Frame 0 (MP_BarSelCha_3x5 202×240)，直接 NOP 掉原 Frame 1 拉伸绘制。
    draw_panel_orig = bytes.fromhex(
        "6a 01 ff 36 8b cb 68 13 01 00 00 68 ca 00 00 00 6a 4e 6a 15 e8 9a 0c 18 00"
    )
    draw_panel_new = b"\x90" * 25
    assert len(draw_panel_orig) == len(draw_panel_new) == 25

    patches: list[tuple[str, int, bytes, bytes]] = [
        (
            ".patch 区域 (底板路径/13 角色表/下标映射跳板)",
            PATCH_AREA_RAW,
            b"\x00" * len(payload),
            payload,
        ),
        (
            "CMyPageDialog 构造底板路径 -> MyInfo/MP_BarSelCha_3x5",
            0x1E57CD,
            bytes.fromhex("68 14 ff 8a 00"),
            b"\x68" + struct.pack("<I", str_va),
        ),
        (
            "unk_984E38 选角按钮 3x5 坐标表 (13 格, 46px 行距)",
            0x584E38,
            pack_points(OLD_COORDS),
            pack_points(NEW_COORDS),
        ),
        (
            "unk_984E38 CRT 清零起点延后至 [13]",
            0x47FCE7,
            bytes.fromhex("6a 17 b8 78 4e 98 00"),
            bytes.fromhex("6a 12 b8 a0 4e 98 00"),
        ),
        (
            "sub_5E07A1 按钮循环初始上限=13",
            0x1E081D,
            bytes.fromhex("e8 b1 5d ef ff"),
            struct.pack("<BI", 0xB8, len(MYPAGE_CHAR_LIST)),
        ),
        (
            "sub_5E07A1 循环下标查表映射为真实 bomberId",
            0x1E0831,
            bytes.fromhex("8b 75 d4 8b 0d 68 3e 99 00"),
            b"\xE8" + rel32(0x005E0831, 5, tramp_map_va) + b"\x90" * 4,
        ),
        (
            "sub_5E07A1 头像路径表改用 unk_9E0E60 (Shop/S_SelChara*)",
            0x1E0846,
            sprite_lookup_orig,
            sprite_lookup_new,
        ),
        (
            "sub_5E07A1 按钮循环步进上限=13",
            0x1E0905,
            bytes.fromhex("e8 c9 5c ef ff"),
            struct.pack("<BI", 0xB8, len(MYPAGE_CHAR_LIST)),
        ),
        (
            "sub_5DD496 去掉原 Frame 1 拉伸绘制 (由 Frame 0 整图替代)",
            0x1DD4BD,
            draw_panel_orig,
            draw_panel_new,
        ),
        (
            f"sub_5DE008 展开态收起按钮相对 Y={EXPAND_BTN_Y}",
            0x1DE0D9,
            bytes.fromhex("c7 40 04 61 01 00 00"),
            b"\xC7\x40\x04" + struct.pack("<I", EXPAND_BTN_Y),
        ),
        (
            f"sub_5DE008 展开态收起按钮点击框绝对 Y={EXPAND_BTN_Y}",
            0x1DE0EF,
            bytes.fromhex("81 c1 61 01 00 00"),
            b"\x81\xC1" + struct.pack("<I", EXPAND_BTN_Y),
        ),
    ]
    return patches, sym


def verify_prereq(data: bytes) -> None:
    if len(data) < PATCH_AREA_RAW + PATCH_AREA_LEN or b".patch\x00\x00" not in data[:0x500]:
        raise SystemExit(
            "[!] CA.exe 长度不足或缺少 .patch 节（请先确认基础补丁版 CA.exe）。"
        )
    cur_sel_hook = data[PREREQ_SHOP_SEL_HOOK_RAW:PREREQ_SHOP_SEL_HOOK_RAW + len(PREREQ_SHOP_SEL_ORIG)]
    if cur_sel_hook == PREREQ_SHOP_SEL_ORIG:
        raise SystemExit(
            "[!] 检测到尚未应用 patch_shop_chara_banner.py（0x0087F31F 未挂钩），"
            "unk_9E0E60 中 8/9/19/26/30 头像路径为空或 Dummy。\n"
            "    请先运行: python tools/client/patch_shop_chara_banner.py --apply"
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
    print(f".patch 载荷 : {len(patches[0][3])} B / {PATCH_AREA_LEN} B @ VA 0x{PATCH_AREA_VA:08X}")
    for k, va in sym.items():
        print(f"  sym {k:16s} = 0x{va:08X}")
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
