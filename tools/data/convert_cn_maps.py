"""将国服新版地图与缺失瓦片资源无损/兼容转换并合并打包进 EN 2010 客户端 fx.idx / fx.idd。

从干净备份（默认 F:\\Games\\PopTag\\backup_20261112_013507\\fx.idx）解包基准，
筛除网格 (>51x51) 或人数 (>8 / <1) 超限的国服地图，对其余地图执行：
  1. 剔除国服 Map 头多出的 dw[11]（恒为 0），maxTeam=12 钳制为 8（适配 8 队 UI）；
  2. ver=1001/1003 转为 ver=1000（2-dword 瓦片步长），非 -1 的第 3 层装饰 t2 移入空置的 t1；
  3. 从国服 Fx*.idx/.idd 回填缺失的 ObjectTable 条目、TileInfoList（72B -> 52B，type 4/10 -> 3）、
     Tile*/Monster*/LobbySquare 贴图、Etc/*_mm 缩略图与 Theme/* 主题图标，并把瓦片 ID 重映射为新表下标；
  4. 通过 tools/data/idd_build.py 重新加密/校验生成 fx.idx / fx.idd，并可选同步服务端地图池与名单 JSON。
"""

import argparse
import glob
import json
import os
import re
import shutil
import struct
import subprocess
import sys

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

from idd_extract import (  # noqa: E402
    MANIFEST_NAME,
    decrypt_idx,
    parse_idx,
    read_entry_bytes,
    safe_relpath,
    sha256,
    u32,
)

MAX_GRID_DIM = 51
MAX_PLAYER_COUNT = 8
MAX_TEAM_COUNT = 8
OBJ_CATEGORY_MARKER = 0xFFFFFFFF

DEFAULT_BASE_IDX = r'F:\Games\PopTag\backup_20261112_013507\fx.idx'
DEFAULT_CN_DIR = r'reference\国服最新客户端'
DEFAULT_WORK_DIR = r'target\work_fx_cn'
DEFAULT_OUT_BASE = r'F:\Games\PopTag\fx'
DEFAULT_MAPS_DIR = r'src\main\resources\data\maps'
DEFAULT_KEPT_JSON = r'target\kept_new_cn_maps.json'
DEFAULT_REPORT_JSON = r'target\cn_map_import_report.json'

TILE_TAG_RE = re.compile(r'<Tile\s+Name="([^"]+)"\s+Data="([^"]+)"\s*/?>')
XML_PATH_RE = re.compile(r'([A-Za-z0-9_]+/[A-Za-z0-9_ \-\.]+)')

# EN 客户端代码硬编码加载、或怪物模式关联但未直接出现在地图 <mapscript> 中的国服资源
HARDCODED_EXTRA_REFS = (
    # 海龟/蓝怪/大怪过场与特效 (CA.exe 硬编码)
    'Game/SmallStarFishKickEffect',
    'Game/MonTurtleHitEffect',
    'Game/BlueMon',
    'Effect/StageChangeMonBig',
    'Effect/StageChangeMonGolem',
    'Effect/StageClearMonGolemDesc',
    'StageClear/StageChangeMonBig',
    'StageClear/StageChangeMonGolem',
    'StageClear/Guide_MonGolem',
    'Monster/SM11_WalkDown_WaterEffect',
    'Monster/SM11_WalkLeft_WaterEffect',
    'Monster/SM11_WalkRight_WaterEffect',
    'Monster/SM11_WalkUp_WaterEffect',
    # 机器人/石头人/大葫芦/复古模式额外变体与音效/BGM
    'Game/InstantGoalEffect',
    'Game/RobotHackingEffect',
    'Game/MonGolem_Angry',
    'Game/MiniGolem_RollingOnly02',
    'Game/RetroBug',
    'Game/RetroVirus',
    'Wave/M_GR_GameStart',
    'Wave/M_G_NpcBeforeRoll',
    'Wave/M_G_NpcDie',
    'Wave/M_G_NpcRoll',
    'Wave/M_G_bossAnger',
    'Wave/M_G_bossAttack',
    'Wave/M_G_bossBeforeAttack',
    'Wave/M_G_bossDamage',
    'Wave/M_G_bossDie',
    'Wave/M_G_bossHurrah',
    'Wave/M_G_bossLock',
    'Wave/M_G_bossMove',
    'Wave/M_G_bossRockDrop',
    'Wave/M_G2_NpcClashBomb',
    'Wave/M_G2_NpcKick',
    'Wave/M_G2_NpcLock',
    'Wave/M_G2_Npc_Stun',
    'Wave/M_G2_bossFury',
    'Wave/M_G2_bossHurrah',
    'Wave/M_G2_bossKickDamage',
    'Wave/Npc_M_BigGourdDamage',
    'Wave/Npc_M_BigGourdDie',
    'Wave/Npc_RetroBugCreate',
    'Wave/Npc_RetroBugKilled',
    'Wave/Npc_RetroBugReleased',
    'Wave/Npc_RetroVirusCreate',
    'Wave/Npc_RetroVirusKilled',
    'Wave/Npc_RetroVirusLockIn',
    'Wave/Npc_RetroVirusReleased',
    'Wave/Npc_RetroVirusSweeping',
    'MP3/Aqua',
    'MP3/RetroCamp',
    'MP3/RetroFactory',
    'MP3/RetroForest',
    'MP3/RetroPatrit',
    'MP3/RetroVillage',
    'MP3/RetroWriggle',
    # Clover 四叶草模式
    'MP3/Clover',
    'Wave/Cha_CloverBomberDie',
    'Wave/Cha_CloverBomberSpeedDown',
    'Wave/Cha_CloverBomberSpeedUp',
    'Wave/Cha_CloverEatBonusLucci',
    'Wave/Itm_EatClover',
    'Game/CloverEffect_Create',
    'Game/CloverEffect_Drop',
    'Game/CloverEffect_Eat',
    'Game/CloverEffect_Lucky',
    'Game/CloverTip',
    'Game/Clover_Image',
    'Item/CloverLucci01',
    'Item/ItemClover',
    'Item/ItemRainbowClover',
    'Etc/TreasureEventRainbowClover',
    'Dialog/DlgMissionClover',
    'Lobby/new_bigClover',
    'Lobby/new_smallClover',
    # Zombie 僵尸模式
    'Game/ZBoosterEffect',
    'Game/ZInfectionEffect',
    'Game/ZSeedEffect',
    'MP3/Zombie',
    'MP3/Zombie10s',
    'MP3/ZombieZ',
    'MP3/ZombieZ10s',
    'Wave/Cha_ChangeZombie',
    'Wave/Cha_DamageZombie',
    'Wave/Cha_ZombieBoostEnd',
    'Wave/Cha_ZombieBoostStart',
    'Wave/Cha_InfecteeBg',
    'Wave/Cha_Infection',
    'Wave/Itm_CreateMedicine',
    'Wave/Itm_DropMedicine',
    'Wave/Itm_EatMedicine',
    'Wave/Itm_UseMedicine',
    'Wave/Ntc_ZombieHelp',
    'Wave/Ntc_ZombieLose',
    'Wave/Ntc_ZombieWin',
    'Game/ZombieBoosterEffect',
    'Game/ZombieBoosterEffectEnd',
    'Game/ZombieGaugeBg',
    'Game/ZombieImg',
    'Game/ZombieInfectionEffect_Ing',
    'Game/ZombieInfectionEffect_Start',
    'Game/ZombieInfectionEffect_Transform',
    'Game/ZombieSeedEffect',
    'Item/LiquidMedicine',
    'Item/LiquidMedicine_AppearEffect',
    'Item/LiquidMedicine_EatEffect',
    'Item/LiquidMedicine_RescueEffect',
    'Item/LiquidMedicine_RescuerEffect',
    'Dialog/DlgMissionZombie',
    'Lobby/new_bigzombie',
    'Lobby/new_smallzombie',
    # Gumiho 九尾狐模式
    'Game/GBoosterEffect',
    'Game/GInfectionEffect',
    'Game/GSeedEffect',
    'MP3/Gumiho',
    'MP3/Gumiho10s',
    'MP3/GumihoZ',
    'MP3/GumihoZ10s',
    'Wave/Cha_ChangeGumiho',
    'Wave/Cha_DamageGumiho',
    'Wave/Cha_GumihoBoostEnd',
    'Wave/Cha_GumihoBoostStart',
    'Wave/Cha_GumihoInfecteeBg',
    'Wave/Cha_GumihoInfection',
    'Wave/Itm_GumihoCreateMedicine',
    'Wave/Itm_GumihoDropMedicine',
    'Wave/Itm_GumihoEatMedicine',
    'Wave/Itm_GumihoUseMedicine',
    'Wave/Ntc_GumihoHelp',
    'Wave/Ntc_GumihoLose',
    'Wave/Ntc_GumihoWin',
    'Game/GumihoGaugeBg',
    'Game/GumihoImg',
    'Game/GumihoInfectionBoosterEffect',
    'Game/GumihoInfectionBoosterEffectEnd',
    'Game/GumihoInfectionEffect_Ing',
    'Game/GumihoInfectionEffect_Start',
    'Game/GumihoInfectionEffect_Transform',
    'Game/GumihoInfectionSeedEffect',
    'Dialog/DlgMissionGumiho',
    'Item/itemGumihoBox',
    # Space / LovelyRoom / NewXmas / SnowyFields / BlackLucy
    'MP3/space',
    'MP3/Lovelyroom',
    'MP3/JingleBells',
    'MP3/M_Snow_NormalStage',
    'MP3/M_Snow_BossStage',
    'MP3/SnowBallFight',
    'Game/Effect_Lovely',
    'Game/Effect_Lovelypink',
    'Item/BlacklucyBox',
    'Game/Stalker_Blacklucy',
)


def load_idx_entries(idx_path):
    raw = open(idx_path, 'rb').read()
    key = u32(raw, 0)
    dec = decrypt_idx(raw, key)
    _v0, _v1, _cnt, entries, err = parse_idx(dec)
    if err:
        raise RuntimeError(f'解析 {idx_path} 失败: {err}')
    return entries


def load_cn_packs(cn_dir):
    packs = {}
    for idx_path in sorted(glob.glob(os.path.join(cn_dir, '*.idx'))):
        idd_path = idx_path[:-4] + '.idd'
        if not os.path.isfile(idd_path):
            continue
        entries = load_idx_entries(idx_path)
        packs[os.path.basename(idx_path)] = {
            'idx': idx_path,
            'idd': idd_path,
            'by_name': {e[0]: e for e in entries},
            'by_lower': {e[0].lower(): e for e in entries},
        }
    if 'FxMap.idx' not in packs or 'Fx.idx' not in packs:
        raise FileNotFoundError(f'{cn_dir} 缺少 FxMap.idx 或 Fx.idx')
    return packs


def read_from_pack(pack, name_or_entry, keep_compressed=False):
    entry = name_or_entry if isinstance(name_or_entry, tuple) else pack['by_name'][name_or_entry]
    with open(pack['idd'], 'rb') as fh:
        return read_entry_bytes(fh, entry, keep_compressed=keep_compressed)


def parse_object_table(buf):
    count = u32(buf, 0)
    at = 4
    headers = []
    for _ in range(count):
        name_len = u32(buf, at)
        at += 4
        name = buf[at:at + name_len].decode('latin1')
        at += name_len
        off = u32(buf, at)
        at += 4
        headers.append((name, off))

    blobs = {}
    max_end = at
    for name, off in headers:
        if off == OBJ_CATEGORY_MARKER:
            blobs[name] = None
            continue
        p = off
        sub_count = u32(buf, p)
        p += 4
        subs = []
        for _ in range(sub_count):
            act_len = u32(buf, p)
            p += 4
            act = buf[p:p + act_len].decode('latin1')
            p += act_len
            res_len = u32(buf, p)
            p += 4
            res = buf[p:p + res_len].decode('latin1')
            p += res_len
            frame_count = u32(buf, p)
            p += 4
            frames = buf[p:p + 8 * frame_count]
            p += 8 * frame_count
            subs.append((act, res, frames))
        blobs[name] = subs
        if p > max_end:
            max_end = p
    if max_end != len(buf):
        raise ValueError(f'ObjectTable 解析末尾不对齐: max_end={max_end} len={len(buf)}')
    return headers, blobs


def build_object_table(headers, blobs):
    """按 headers 顺序序列化 ObjectTable，保留 0xFFFFFFFF 分类节点并重算实体偏移。"""
    encoded_blobs = bytearray()
    header_parts = [struct.pack('<I', len(headers))]

    blob_start_table_size = 4 + sum(4 + len(name.encode('latin1')) + 4 for name, _ in headers)
    for name, orig_off in headers:
        name_b = name.encode('latin1')
        if orig_off == OBJ_CATEGORY_MARKER:
            header_parts.append(struct.pack('<I', len(name_b)) + name_b + struct.pack('<I', OBJ_CATEGORY_MARKER))
            continue
        subs = blobs[name]
        cur_off = blob_start_table_size + len(encoded_blobs)
        header_parts.append(struct.pack('<I', len(name_b)) + name_b + struct.pack('<I', cur_off))
        encoded_blobs.extend(struct.pack('<I', len(subs)))
        for act, res, frames in subs:
            act_b = act.encode('latin1')
            res_b = res.encode('latin1')
            if len(frames) % 8 != 0:
                raise ValueError(f'ObjectTable {name}/{act} 帧字节数非 8 的倍数: {len(frames)}')
            encoded_blobs.extend(struct.pack('<I', len(act_b)) + act_b)
            encoded_blobs.extend(struct.pack('<I', len(res_b)) + res_b)
            encoded_blobs.extend(struct.pack('<I', len(frames) // 8) + frames)

    out = b''.join(header_parts) + bytes(encoded_blobs)
    if len(header_parts[0]) == 0 or sum(len(x) for x in header_parts) != blob_start_table_size:
        raise AssertionError('ObjectTable 头长度计算不一致')
    return out


def parse_tile_info_list(buf):
    decl_len = u32(buf, 0)
    xml_bytes = buf[4:]
    if decl_len != len(xml_bytes):
        raise ValueError(f'TileInfoList 长度不匹配: header={decl_len}, actual={len(xml_bytes)}')
    xml_text = xml_bytes.decode('latin1')
    entries = {}
    for name, hex_data in TILE_TAG_RE.findall(xml_text):
        entries[name.lower()] = (name, bytes.fromhex(hex_data))
    return xml_text, entries


def convert_cn_tile_data_to_en(name, data_72):
    """国服 72B TileInfo Data 缩回 2010 EN 52B，并将 type=4/10 降级为 3 (Passable)。"""
    if len(data_72) == 52:
        data_52 = bytearray(data_72)
    elif len(data_72) == 72:
        if data_72[4:24] != b'\x00' * 20:
            raise ValueError(f'TileInfo {name} data[4:24] 非全零: {data_72[4:24].hex()}')
        data_52 = bytearray(data_72[:4] + data_72[24:72])
    else:
        raise ValueError(f'TileInfo {name} 异常长度: {len(data_72)}')

    tile_type = u32(data_52, 0)
    if tile_type in (4, 10):
        # EN 客户端 sub_565190 仅处理 1/2/3；4 (Deco 移入 t1) 与 10 (防炸通行层) 统一降级为 3 (Passable)
        struct.pack_into('<I', data_52, 0, 3)
    return bytes(data_52)


def update_tile_info_xml(base_xml_text, appended_items):
    """在 </TileInfo> 前追加转换后的 Tile 条目，并加 4 字节明文长度头。"""
    if not appended_items:
        raw = base_xml_text.encode('latin1')
        return struct.pack('<I', len(raw)) + raw

    close_tag = '</TileInfo>'
    idx = base_xml_text.rfind(close_tag)
    if idx == -1:
        raise ValueError('基准 TileInfoList XML 缺少 </TileInfo>')

    lines = []
    for name, data_52 in appended_items:
        if any(ch in name for ch in ('"', '&', '<', '>')):
            raise ValueError(f'TileInfo 名称包含非法 XML 字符: {name!r}')
        lines.append(f'    <Tile Name="{name}" Data="{data_52.hex()}" />\r\n')

    merged_xml = base_xml_text[:idx] + ''.join(lines) + base_xml_text[idx:]
    raw = merged_xml.encode('latin1')
    return struct.pack('<I', len(raw)) + raw


def parse_cn_map(buf, name):
    """按国服 20-dword 头与 ver=1001/1003 三层步长解析地图二进制，严格校验消费到字节末尾。"""
    if len(buf) < 80:
        raise ValueError(f'{name} 长度不足 80B: {len(buf)}')
    p = 0
    ver = struct.unpack_from('<i', buf, p)[0]
    p += 4
    hdr = list(struct.unpack_from('<19i', buf, p))
    p += 76
    max_team, old, w, h, max_player = hdr[0], hdr[1], hdr[2], hdr[3], hdr[4]

    if w <= 0 or h <= 0 or max_player < 0:
        raise ValueError(f'{name} 尺寸或人数异常: w={w}, h={h}, maxPlayer={max_player}')

    spawns_bytes = buf[p:p + 8 * max_player]
    p += 8 * max_player

    portal_count = struct.unpack_from('<i', buf, p)[0]
    p += 4
    portals_bytes = buf[p:p + 16 * portal_count]
    p += 16 * portal_count

    stride = 3 if ver in (1001, 1003) else 2
    tile_count = stride * w * h
    tiles = list(struct.unpack_from(f'<{tile_count}i', buf, p))
    p += 4 * tile_count

    tail_start = p
    c1 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c1):
        sl = struct.unpack_from('<i', buf, p)[0]
        p += 4 + sl + 4
    p += 4  # unk_after_items1
    c2 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c2):
        sl = struct.unpack_from('<i', buf, p)[0]
        p += 4 + sl + 3
    c3 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c3):
        nn = struct.unpack_from('<i', buf, p)[0]
        p += 4 + 8 * nn
    c4 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c4):
        sl = struct.unpack_from('<i', buf, p)[0]
        p += 4 + sl + 14
    xlen = struct.unpack_from('<i', buf, p)[0]
    p += 4 + xlen

    if p != len(buf):
        raise ValueError(f'{name} 解析未对齐末尾: parsed={p}, total={len(buf)}')

    return {
        'ver': ver,
        'hdr': hdr,
        'max_team': max_team,
        'w': w,
        'h': h,
        'max_player': max_player,
        'spawns_bytes': spawns_bytes,
        'portal_count': portal_count,
        'portals_bytes': portals_bytes,
        'stride': stride,
        'tiles': tiles,
        'tail_bytes': buf[tail_start:],
    }


def extract_xml_refs_from_tail(tail_bytes):
    """从地图二进制尾部 (c1..c4 + xml) 解析 <mapscript> XML，提取所有 Folder/Name 资源引用。"""
    p = 0
    c1 = struct.unpack_from('<i', tail_bytes, p)[0]
    p += 4
    for _ in range(c1):
        sl = struct.unpack_from('<i', tail_bytes, p)[0]
        p += 4 + sl + 4
    p += 4
    c2 = struct.unpack_from('<i', tail_bytes, p)[0]
    p += 4
    for _ in range(c2):
        sl = struct.unpack_from('<i', tail_bytes, p)[0]
        p += 4 + sl + 3
    c3 = struct.unpack_from('<i', tail_bytes, p)[0]
    p += 4
    for _ in range(c3):
        nn = struct.unpack_from('<i', tail_bytes, p)[0]
        p += 4 + 8 * nn
    c4 = struct.unpack_from('<i', tail_bytes, p)[0]
    p += 4
    for _ in range(c4):
        sl = struct.unpack_from('<i', tail_bytes, p)[0]
        p += 4 + sl + 14
    xlen = struct.unpack_from('<i', tail_bytes, p)[0]
    p += 4
    if xlen <= 0:
        return []
    xml_text = tail_bytes[p:p + xlen].decode('latin1', errors='replace')
    return XML_PATH_RE.findall(xml_text)


def extract_en_map_xml_refs(en_map_buf):
    """从 EN 2010 地图二进制 (18-dword hdr, 2-dword tile) 提取 <mapscript> XML 资源引用。"""
    p = 4
    hdr = struct.unpack_from('<18i', en_map_buf, p)
    p += 72
    w, h, max_player = hdr[2], hdr[3], hdr[4]
    p += 8 * max_player
    portal_count = struct.unpack_from('<i', en_map_buf, p)[0]
    p += 4 + 16 * portal_count
    p += 8 * w * h
    return extract_xml_refs_from_tail(en_map_buf[p:])


def verify_en_map_layout(buf, name, max_obj_count):
    """按 EN 2010 LoadMap / sub_567467 布局回读校验转换后地图二进制。"""
    p = 0
    ver = struct.unpack_from('<i', buf, p)[0]
    p += 4
    if ver != 1000:
        raise AssertionError(f'{name} 版本非 1000: {ver}')
    hdr = struct.unpack_from('<18i', buf, p)
    p += 72
    max_team, _old, w, h, max_player = hdr[0], hdr[1], hdr[2], hdr[3], hdr[4]
    if not (1 <= w <= MAX_GRID_DIM and 1 <= h <= MAX_GRID_DIM):
        raise AssertionError(f'{name} 网格超限: {w}x{h}')
    if not (1 <= max_player <= MAX_PLAYER_COUNT and 1 <= max_team <= MAX_TEAM_COUNT):
        raise AssertionError(f'{name} 人数/队伍超限: maxPlayer={max_player}, maxTeam={max_team}')
    p += 8 * max_player
    portal_count = struct.unpack_from('<i', buf, p)[0]
    p += 4 + 16 * portal_count
    tiles = struct.unpack_from(f'<{2 * w * h}i', buf, p)
    p += 8 * w * h
    for tid in tiles:
        if tid != -1 and not (0 <= tid < max_obj_count):
            raise AssertionError(f'{name} 瓦片下标越界: {tid} >= {max_obj_count}')
    c1 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c1):
        sl = struct.unpack_from('<i', buf, p)[0]
        p += 4 + sl + 4
    p += 4
    c2 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c2):
        sl = struct.unpack_from('<i', buf, p)[0]
        p += 4 + sl + 3
    c3 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c3):
        nn = struct.unpack_from('<i', buf, p)[0]
        p += 4 + 8 * nn
    c4 = struct.unpack_from('<i', buf, p)[0]
    p += 4
    for _ in range(c4):
        sl = struct.unpack_from('<i', buf, p)[0]
        p += 4 + sl + 14
    xlen = struct.unpack_from('<i', buf, p)[0]
    p += 4 + xlen
    if p != len(buf):
        raise AssertionError(f'{name} EN 格式回读末尾不匹配: {p} != {len(buf)}')


def convert_map_to_en(parsed, name, cn_names, target_obj_by_lower):
    hdr = list(parsed['hdr'])
    # 文件偏移 +44 (file dw[11] = hdr[10]) 为国服新增字段，在所有保留图上恒为 0
    if hdr[10] != 0:
        raise ValueError(f'{name} 文件 dw[11] (hdr[10]) 非 0 ({hdr[10]})，无法无损移除')

    # EN 2010 客户端仅有 8 队颜色按钮；maxPlayer<=8 时安全钳制到 8
    en_hdr = hdr[:10] + hdr[11:19]
    en_hdr[0] = min(en_hdr[0], MAX_TEAM_COUNT)

    stride = parsed['stride']
    tiles = parsed['tiles']
    cells = parsed['w'] * parsed['h']
    out_tiles = []
    t2_moved = 0

    for i in range(cells):
        base = stride * i
        t0 = tiles[base]
        t1 = tiles[base + 1]
        if stride == 3:
            t2 = tiles[base + 2]
            if t2 != -1:
                if t1 != -1:
                    raise ValueError(f'{name} 第 {i} 格 t1({t1}) 与 t2({t2}) 同时非空')
                t1 = t2
                t2_moved += 1
        for tid in (t0, t1):
            if tid == -1:
                out_tiles.append(-1)
            else:
                obj_name = cn_names[tid]
                out_tiles.append(target_obj_by_lower[obj_name.lower()])

    out = bytearray()
    out.extend(struct.pack('<i', 1000))
    out.extend(struct.pack('<18i', *en_hdr))
    out.extend(parsed['spawns_bytes'])
    out.extend(struct.pack('<i', parsed['portal_count']))
    out.extend(parsed['portals_bytes'])
    out.extend(struct.pack(f'<{2 * cells}i', *out_tiles))
    out.extend(parsed['tail_bytes'])
    return bytes(out), t2_moved


def find_cn_resource(res_name, cn_packs):
    rl = res_name.lower()
    # 优先顺序与常见资产分布一致
    order = ['FxTile.idx', 'FxDesktop.idx', 'FxMap.idx', 'FxMonster.idx', 'Fx.idx']
    other = [k for k in cn_packs if k not in order]
    for pack_name in order + sorted(other):
        pack = cn_packs.get(pack_name)
        if pack and rl in pack['by_lower']:
            return pack, pack['by_lower'][rl]
    return None, None


def run_cli_step(script_name, args):
    cmd = [sys.executable, os.path.join(SCRIPT_DIR, script_name)] + args
    print('>', ' '.join(cmd), flush=True)
    subprocess.run(cmd, check=True)


def extract_clean_baseline(base_idx, base_idd, work_dir):
    if os.path.exists(work_dir):
        shutil.rmtree(work_dir)
    run_cli_step('idd_extract.py', [
        '--idx', base_idx,
        '--idd', base_idd,
        '--out', work_dir,
        '--keep-compressed',
        '--force',
    ])


def write_workdir_entry(work_dir, entry_name, raw_bytes, index, used_relpaths):
    rel = safe_relpath(entry_name, index, used_relpaths)
    dst = os.path.join(work_dir, rel)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    with open(dst, 'wb') as fh:
        fh.write(raw_bytes)
    return rel


def sync_maps_dir(maps_dir, work_dir, map_entries_with_rel):
    os.makedirs(maps_dir, exist_ok=True)
    wanted = {name[4:].lower() + '.bin': (name[4:] + '.bin', rel) for name, rel in map_entries_with_rel}

    removed = 0
    for fn in os.listdir(maps_dir):
        if fn.lower() not in wanted:
            os.remove(os.path.join(maps_dir, fn))
            removed += 1

    copied = 0
    for dst_name, rel in wanted.values():
        src = os.path.join(work_dir, rel)
        dst = os.path.join(maps_dir, dst_name)
        shutil.copy2(src, dst)
        copied += 1
    return copied, removed


def main():
    ap = argparse.ArgumentParser(description='转换国服新版地图并回填缺图资源，重打包 fx.idx / fx.idd')
    ap.add_argument('--base-idx', default=DEFAULT_BASE_IDX, help='干净基准 .idx（默认 backup_20261112_013507\\fx.idx）')
    ap.add_argument('--base-idd', default=None, help='干净基准 .idd（默认与 --base-idx 同名）')
    ap.add_argument('--cn-dir', default=DEFAULT_CN_DIR, help='国服最新客户端目录')
    ap.add_argument('--work-dir', default=DEFAULT_WORK_DIR, help='解包与合成工作目录')
    ap.add_argument('--out', default=DEFAULT_OUT_BASE, help='输出 .idx/.idd 基名（不含扩展名）')
    ap.add_argument('--maps-dir', default=DEFAULT_MAPS_DIR, help='服务端 maps 目录（传空字符串则跳过同步）')
    ap.add_argument('--kept-json', default=DEFAULT_KEPT_JSON, help='输出保留的新增地图名 JSON（供 add_missing_maps.py 使用）')
    ap.add_argument('--report-json', default=DEFAULT_REPORT_JSON, help='输出转换统计报告 JSON')
    ap.add_argument('--skip-new-maps', action='store_true',
                    help='仅保留基准包已有地图，不从国服 FxMap.idx 引入新地图（仅补全缺失资源）')
    args = ap.parse_args()

    base_idx = os.path.abspath(args.base_idx)
    base_idd = os.path.abspath(args.base_idd or (base_idx[:-4] + '.idd'))
    cn_dir = os.path.abspath(args.cn_dir)
    work_dir = os.path.abspath(args.work_dir)
    out_base = os.path.abspath(args.out)

    extract_clean_baseline(base_idx, base_idd, work_dir)

    manifest_path = os.path.join(work_dir, MANIFEST_NAME)
    manifest = json.load(open(manifest_path, encoding='utf-8'))
    base_by_lower = {e['name'].lower(): e for e in manifest['entries']}
    base_maps_lower = {e['name'].lower(): e['name'] for e in manifest['entries'] if e['name'].startswith('Map/')}

    cn_packs = load_cn_packs(cn_dir)
    fx_map_pack = cn_packs['FxMap.idx']
    fx_core_pack = cn_packs['Fx.idx']

    bak_obj_path = os.path.join(work_dir, 'ObjectTable', 'ObjectTable.bin')
    bak_hdrs, bak_blobs = parse_object_table(open(bak_obj_path, 'rb').read())
    _, cn_obj_raw = read_from_pack(fx_core_pack, 'ObjectTable/ObjectTable', keep_compressed=False)
    cn_hdrs, cn_blobs = parse_object_table(cn_obj_raw)
    cn_obj_names = [n for n, _ in cn_hdrs]
    cn_obj_by_lower = {n.lower(): (n, cn_blobs.get(n)) for n, _ in cn_hdrs}

    bak_ti_path = os.path.join(work_dir, 'TileInfo', 'TileInfoList.bin')
    bak_ti_xml, bak_ti_entries = parse_tile_info_list(open(bak_ti_path, 'rb').read())
    _, cn_ti_raw = read_from_pack(fx_core_pack, 'TileInfo/TileInfoList', keep_compressed=False)
    _, cn_ti_entries = parse_tile_info_list(cn_ti_raw)

    bak_obj_by_lower = {n.lower(): idx for idx, (n, _) in enumerate(bak_hdrs)}
    needed_new_obj_ids = set()
    script_refs_lower = {r.lower() for r in HARDCODED_EXTRA_REFS}
    kept_new_parsed = []
    dropped = []
    clamped_maps = []

    for base_map_name in sorted(base_maps_lower.values()):
        rel = base_by_lower[base_map_name.lower()]['file'].replace('/', os.sep)
        raw_base = open(os.path.join(work_dir, rel), 'rb').read()
        for ref in extract_en_map_xml_refs(raw_base):
            script_refs_lower.add(ref.lower())

    if not args.skip_new_maps:
        with open(fx_map_pack['idd'], 'rb') as map_fh:
            for name in sorted(k for k in fx_map_pack['by_name'] if k.startswith('Map/')):
                if name.lower() in base_maps_lower:
                    continue
                cn_entry = fx_map_pack['by_name'][name]
                _, raw_buf = read_entry_bytes(map_fh, cn_entry, keep_compressed=False)
                parsed = parse_cn_map(raw_buf, name)
                w, h, mp, mt = parsed['w'], parsed['h'], parsed['max_player'], parsed['max_team']
                reasons = []
                if w > MAX_GRID_DIM or h > MAX_GRID_DIM:
                    reasons.append(f'grid>{MAX_GRID_DIM}({w}x{h})')
                if mp > MAX_PLAYER_COUNT or mp < 1:
                    reasons.append(f'maxPlayer({mp})')
                if reasons:
                    dropped.append({'name': name, 'w': w, 'h': h, 'maxPlayer': mp, 'maxTeam': mt, 'reasons': reasons})
                    continue
                if mt > MAX_TEAM_COUNT:
                    clamped_maps.append({'name': name, 'origMaxTeam': mt, 'maxPlayer': mp, 'w': w, 'h': h})

                stride = parsed['stride']
                tiles = parsed['tiles']
                for tid in tiles:
                    if tid != -1:
                        oname = cn_obj_names[tid]
                        if oname.lower() not in bak_obj_by_lower:
                            needed_new_obj_ids.add(tid)

                for ref in extract_xml_refs_from_tail(parsed['tail_bytes']):
                    script_refs_lower.add(ref.lower())

                kept_new_parsed.append((name, cn_entry, parsed))

    # 1. 合并 ObjectTable（保持原下标不变，新增瓦片对象与 <mapscript> 怪物/特效对象顺延追加）
    merged_hdrs = list(bak_hdrs)
    merged_blobs = dict(bak_blobs)
    appended_tile_names = []
    appended_script_obj_names = []
    target_obj_by_lower = dict(bak_obj_by_lower)

    for tid in sorted(needed_new_obj_ids):
        oname = cn_obj_names[tid]
        ol = oname.lower()
        if ol in target_obj_by_lower:
            continue
        subs = cn_blobs[oname]
        if subs is None:
            raise ValueError(f'瓦片引用了无实体分类条目: {oname}')
        target_obj_by_lower[ol] = len(merged_hdrs)
        merged_hdrs.append((oname, 0))
        merged_blobs[oname] = subs
        appended_tile_names.append(oname)

    for rl in sorted(script_refs_lower):
        if rl in target_obj_by_lower:
            continue
        cn_match = cn_obj_by_lower.get(rl)
        if cn_match is None or cn_match[1] is None:
            continue
        oname, subs = cn_match
        target_obj_by_lower[rl] = len(merged_hdrs)
        merged_hdrs.append((oname, 0))
        merged_blobs[oname] = subs
        appended_script_obj_names.append(oname)

    merged_obj_bytes = build_object_table(merged_hdrs, merged_blobs)
    parse_object_table(merged_obj_bytes)  # 回读自校验
    with open(bak_obj_path, 'wb') as fh:
        fh.write(merged_obj_bytes)

    # 2. 合并 TileInfoList（仅补充新加入且 EN 表尚未收录的瓦片）
    appended_ti_items = []
    for oname in appended_tile_names:
        ol = oname.lower()
        if ol in bak_ti_entries:
            continue
        if ol not in cn_ti_entries:
            raise KeyError(f'国服 TileInfoList 缺少瓦片定义: {oname}')
        orig_ti_name, cn_data = cn_ti_entries[ol]
        en_data = convert_cn_tile_data_to_en(orig_ti_name, cn_data)
        appended_ti_items.append((orig_ti_name, en_data))
        bak_ti_entries[ol] = (orig_ti_name, en_data)

    merged_ti_bytes = update_tile_info_xml(bak_ti_xml, appended_ti_items)
    parse_tile_info_list(merged_ti_bytes)  # 回读自校验
    with open(bak_ti_path, 'wb') as fh:
        fh.write(merged_ti_bytes)

    # 3. 收集并提取所有缺失资源（ObjectTable 引用贴图、脚本/硬编码直接资源、Etc/*_mm 缩略图、缺失 Theme/*）
    extra_assets = []  # [(pack, entry)]
    queued_lower = set(base_by_lower.keys())

    def queue_asset(pack, cn_entry):
        nl = cn_entry[0].lower()
        if nl not in queued_lower:
            queued_lower.add(nl)
            extra_assets.append((pack, cn_entry))

    missing_res_paths = []
    appended_set = set(appended_tile_names) | set(appended_script_obj_names)
    for oname, _ in merged_hdrs:
        if oname.startswith('Character/'):
            continue
        for _act, res_path, _frames in (merged_blobs.get(oname) or []):
            if not res_path:
                continue
            rl = res_path.lower()
            if rl in queued_lower:
                continue
            pack, cn_entry = find_cn_resource(res_path, cn_packs)
            if cn_entry is None:
                if oname in appended_set:
                    missing_res_paths.append((oname, res_path))
            else:
                queue_asset(pack, cn_entry)
    if missing_res_paths:
        raise FileNotFoundError(f'国服资源包中找不到以下贴图 ({len(missing_res_paths)}): {missing_res_paths[:10]}')

    for rl in sorted(script_refs_lower):
        if rl in queued_lower:
            continue
        pack, cn_entry = find_cn_resource(rl, cn_packs)
        if cn_entry is not None:
            queue_asset(pack, cn_entry)

    for name, _cn_entry, _parsed in kept_new_parsed:
        mm_name = f'Etc/{name[4:]}_mm'
        mm_entry = fx_map_pack['by_lower'].get(mm_name.lower())
        if mm_entry is None:
            raise FileNotFoundError(f'FxMap.idx 缺少缩略图: {mm_name}')
        queue_asset(fx_map_pack, mm_entry)

    if not args.skip_new_maps:
        for theme_name, theme_entry in sorted(fx_map_pack['by_name'].items()):
            if theme_name.startswith('Theme/'):
                queue_asset(fx_map_pack, theme_entry)

    # 按 pack 分组读取并写入工作目录，减少开关文件次数
    new_manifest_entries = []
    used_relpaths = {e['file'].replace('/', os.sep).casefold() for e in manifest['entries']}
    next_index = len(manifest['entries'])
    assets_by_pack = {}
    for pack, cn_entry in extra_assets:
        assets_by_pack.setdefault(pack['idd'], (pack, []))[1].append(cn_entry)

    added_asset_counts = {}
    for idd_path, (pack, entry_list) in assets_by_pack.items():
        pack_label = os.path.basename(pack['idx'])
        added_asset_counts[pack_label] = len(entry_list)
        with open(idd_path, 'rb') as fh:
            for cn_entry in entry_list:
                # 无 seed 的 _mm 条目保留原 zlib 容器（mmraw），减少 idd 体积膨胀
                keep_comp = (cn_entry[3] == 0)
                mode, blob = read_entry_bytes(fh, cn_entry, keep_compressed=keep_comp)
                if mode == 'mm':
                    mode = 'mmraw'
                rel = write_workdir_entry(work_dir, cn_entry[0], blob, next_index, used_relpaths)
                next_index += 1
                new_manifest_entries.append({
                    'index': next_index - 1,
                    'name': cn_entry[0],
                    'file': rel.replace(os.sep, '/'),
                    'mode': mode if mode in ('raw', 'mmraw') else 'raw',
                    'offset': 0,
                    'size': len(blob),
                    'seed': '0x00000000',
                    'aux': '0x00000000',
                    'sha256': sha256(blob),
                })

    # 4. 转换保留的 1241 张国服新图并写入工作目录 + manifest（保留国服 seed 做 seeded 加密）
    total_t2_moved = 0
    t2_moved_maps = []
    kept_new_short_names = []
    kept_all_map_entries = []

    for name, cn_entry, parsed in kept_new_parsed:
        en_map_bytes, moved = convert_map_to_en(parsed, name, cn_obj_names, target_obj_by_lower)
        verify_en_map_layout(en_map_bytes, name, len(merged_hdrs))
        if moved > 0:
            total_t2_moved += moved
            t2_moved_maps.append({'name': name, 'cellsMoved': moved})
        rel = write_workdir_entry(work_dir, name, en_map_bytes, next_index, used_relpaths)
        next_index += 1
        seed_val = cn_entry[3]
        new_manifest_entries.append({
            'index': next_index - 1,
            'name': name,
            'file': rel.replace(os.sep, '/'),
            'mode': 'seeded' if seed_val else 'raw',
            'offset': 0,
            'size': len(en_map_bytes),
            'seed': f'0x{seed_val:08X}',
            'aux': '0x00000000',
            'sha256': sha256(en_map_bytes),
        })
        kept_new_short_names.append(name[4:])
        kept_all_map_entries.append((name, rel))

    # 对原有 173 张基准 Map 也执行布局自检
    for base_map_name in sorted(base_maps_lower.values()):
        rel = base_by_lower[base_map_name.lower()]['file'].replace('/', os.sep)
        p = os.path.join(work_dir, rel)
        verify_en_map_layout(open(p, 'rb').read(), base_map_name, len(merged_hdrs))
        kept_all_map_entries.append((base_map_name, rel))

    manifest['entries'].extend(new_manifest_entries)
    with open(manifest_path, 'w', encoding='utf-8') as fh:
        json.dump(manifest, fh, ensure_ascii=False, indent=2)

    # 5. 调用 tools/data/idd_build.py 重打包并完成回读 + CRC 校验
    run_cli_step('idd_build.py', [
        '--dir', work_dir,
        '--out', out_base,
        '--force',
    ])

    # 6. 同步服务端 data/maps/*.bin 与输出名单 / 报告
    maps_synced = (0, 0)
    if args.maps_dir:
        maps_synced = sync_maps_dir(os.path.abspath(args.maps_dir), work_dir, kept_all_map_entries)

    if args.kept_json:
        kept_path = os.path.abspath(args.kept_json)
        os.makedirs(os.path.dirname(kept_path), exist_ok=True)
        with open(kept_path, 'w', encoding='utf-8') as fh:
            json.dump({'names': sorted(kept_new_short_names)}, fh, ensure_ascii=False, indent=2)

    if args.report_json:
        report_path = os.path.abspath(args.report_json)
        os.makedirs(os.path.dirname(report_path), exist_ok=True)
        report = {
            'baseline_entries': len(base_by_lower),
            'baseline_maps': len(base_maps_lower),
            'kept_new_maps': len(kept_new_parsed),
            'total_kept_maps': len(kept_all_map_entries),
            'dropped_maps_count': len(dropped),
            'dropped_maps': dropped,
            'clamped_max_team_count': len(clamped_maps),
            't2_moved_maps_count': len(t2_moved_maps),
            't2_moved_cells_total': total_t2_moved,
            'object_table_before': len(bak_hdrs),
            'object_table_after': len(merged_hdrs),
            'tile_info_appended': len(appended_ti_items),
            'added_assets_by_pack': added_asset_counts,
            'maps_dir_synced': {'copied': maps_synced[0], 'removed': maps_synced[1]},
        }
        with open(report_path, 'w', encoding='utf-8') as fh:
            json.dump(report, fh, ensure_ascii=False, indent=2)

    print(
        f'\n完成！基准图={len(base_maps_lower)}, 新增保留={len(kept_new_parsed)}, 丢弃={len(dropped)}, '
        f'总地图={len(kept_all_map_entries)}, ObjectTable {len(bak_hdrs)}->{len(merged_hdrs)}, '
        f'TileInfo +{len(appended_ti_items)}, 资产回填={added_asset_counts}, '
        f't2迁移={total_t2_moved}格/{len(t2_moved_maps)}图'
    )


if __name__ == '__main__':
    main()
