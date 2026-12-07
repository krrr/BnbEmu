package bnbemu.data

import bnbemu.domain.MAX_SESSION_SLOTS

// ============================================================================
// Map/*.bin —— 单张地图的元数据（真端 CGameMapTmpl）
// ============================================================================
//
// 文件头是紧挨着的 little-endian int32 序列，没有魔数也没有长度前缀；
// v < 1000 的老格式没有 maxTeam/old/arg40 三个字段，直接用常量补（真端同样这么干）。
// 全部 173 张现役地图都是 v=1000，老格式分支只为兼容留档。
// ============================================================================

/** 低于此版本的地图走老格式（maxTeam 固定 MAX_SESSION_SLOTS）。 */
private const val MAP_VERSION_MIN = 1000

/**
 * Map/ 下的 .bin 头字段，顺序与真端 CGameMapTmpl::LoadMap 的读取顺序一一对应。
 *
 * 括号里的偏移是 v1000 格式的文件内字节偏移，便于对着 hex 看。
 */
data class MapHeader(
    val version: Int,           // +0
    val maxTeam: Int,           // +4   队伍/颜色组数（1=单人图 / 2 / 3 / 4 / 8=混战）
    val old: Int,               // +8
    val width: Int,             // +12  171 张图恒为 15
    val height: Int,             // +16  171 张图恒为 13
    val maxPlayer: Int,         // +20  房间总人数上限（实测只有 1 / 4 / 6 / 8）
    val levelLimit: Int,        // +24  进图等级门槛（500 = 常规玩法够不到的锁图）
    val premiumOnly: Int,       // +28  1 = 会员专属
    val ghostStart: Int,        // +32
    val ghostFreq: Int,         // +36
    val arg68: Int,             // +40
    // --- 飞机空投时间轴（S→C op 175 的前两个 dword，客户端 CGameStage+0x30FC / +0x3108）---
    // 单位混用是地图数据本来的样子：600 张图写 60000/22000（毫秒），几十张写 30/30（秒）——
    // 客户端 `S2C_Op175_SetDynamicItemTable` 见到 <1000 的值会 ×1000 统一成毫秒。原值直传即可。
    // 两个值只要有一个是 0，客户端 `sub_551626` 就直接 return（64 张图是 0/0，本来就没有飞机）。
    val airplaneFirstDrop: Int, // +44  首次投弹时刻
    val airplaneInterval: Int,  // +48  投弹间隔
    val missionType: Int,       // +52  > 0 即任务图
    val lapTileCount: Int,      // +56
    val lapTime: Int,           // +60
    val lapBonus: Int,          // +64
    val syncGameObjCount: Int,  // +68
) {
    /** 本局可用的出生点数量：真端 LaunchGameStage 的 min(maxPlayer, MAX_SESSION_SLOTS)。 */
    val spawnCount: Int get() = maxPlayer.coerceIn(1, MAX_SESSION_SLOTS)
}

/** 棋盘格坐标（显式区分行/列，避免 `(row, col)` 与 `(col, row)` 写反）。 */
data class MapCell(val row: Int, val col: Int) {
    /** 对应 CA.exe `CBomber` 格对齐像素坐标 `(40 * col, 40 * row + 39)`。 */
    fun toBomberPixel(): Pair<Int, Int> = (col * 40) to (row * 40 + 39)
}

/** 地图开局静态单格语义（由地图 `.bin` + `ObjectTable` + `TileInfoList` 联合解析）。 */
data class InitialCellTile(
    val kind: TileKind = TileKind.EMPTY,
    val durability: Int = 0,
    val blockTileId: Int = -1,
    val isPinTile: Boolean = false,
) {
    val walkable: Boolean get() = kind.walkable
    val destructible: Boolean get() = kind.destructible
    val blocksFlame: Boolean get() = kind.blocksFlame

    companion object {
        val EMPTY = InitialCellTile(kind = TileKind.EMPTY, durability = 0, blockTileId = -1, isPinTile = false)
    }
}

/** 地图 `.bin` 尾部单图道具权重覆盖条目（对应 `CA.exe sub_65F184` 第一段）。 */
data class MapItemWeightOverride(
    val itemName: String,
    val count: Int,
)

/** 地图 `.bin` 尾部定点道具条目（对应 `CA.exe sub_65F184` 第二段 `CFixedItemAttr`）。 */
data class MapFixedItemSpawn(
    val itemName: String,
    val row: Int,
    val col: Int,
    /** 触发概率 `0..100`（`100` 为必定生成，`1..99` 消耗一次 LCG 判定）。 */
    val probability: Int,
)

/** 地图 `.bin` 尾部道具生成配置。 */
data class MapItemTable(
    /** 全局道具掉落权重倍率百分比（对应 `CA.exe` `CItemMan+157204`；如 `100` / `60` / `70` / `150`）。 */
    val itemSpawnProb: Int = 100,
    val weightOverrides: List<MapItemWeightOverride> = emptyList(),
    val fixedItems: List<MapFixedItemSpawn> = emptyList(),
)

/**
 * 一张地图的完整模板：文件名 + 头字段 + 出生点与初始地形格网。
 *
 * [name] 是不带前缀和扩展名的图名（"Bula00"），与本项目 data/maps/Bula00.bin、
 * 以及 fxdynmapinfo.json 里的 name 字段完全同形。
 */
data class MapTemplate(
    val name: String,
    val themeName: String?,     // null = "Map/_xxx" 这类无主题图
    val header: MapHeader,
    /**
     * 该图 `.bin` 尾部的 `<mapscript>` 里是否含 `<bomb .../>` 动作（地图脚本炮台 / 金银岛炮台）。
     *
     * 只有含它的地图才会在局内由客户端发 C→S op 133 上报炮击格子；服务端据此在开局
     * op 100 里给 0 号槽补「地图脚本控制权」（bit1，见 `SetPlayer.mapScriptController`）。
     * 扫描的是 `<mapscript>` 里的 `<bomb>` 节点，30 张图命中（PangLand00~16 / Clover01~06 /
     * SnowyFields15~16 / Monster19~21,36 / MonSeal99）。
     */
    val hasMapScriptBombs: Boolean = false,
    /**
     * 怪物模式（StageClear / Mode 14）关卡脚本元数据，直接从 `.bin` 尾部 `<StageClearScript>` XML 解析。
     * 非怪物图返回 null。
     */
    val monsterStage: MonsterStageSpec? = null,
    /** 地图内各出生点编号 `0 until maxPlayer` 对应的棋盘格 `(row, col)`。 */
    val spawns: List<MapCell> = emptyList(),
    /** 行主序 `width * height` 精细地形表；已展开多格静态建筑并识别可穿行躲藏块（如草丛）。 */
    val initialTiles: List<InitialCellTile> = emptyList(),
    /** 地图 `.bin` 尾部的道具生成权重覆盖、全局倍率与定点道具配置。 */
    val itemTable: MapItemTable = MapItemTable(),
) {
    /** 真端数据包里的条目名（无扩展名）："Map/Bula00"。 */
    val entry: String get() = "Map/$name"

    val maxPlayer: Int get() = header.spawnCount
    val maxTeam: Int get() = header.maxTeam
    val levelLimit: Int get() = header.levelLimit
    val premiumOnly: Boolean get() = header.premiumOnly == 1
    val isMissionMap: Boolean get() = header.missionType > 0

    /** 棋盘列数 (宽)。743/746 张图恒为 15，个别奖励图更大。 */
    val width: Int get() = header.width.coerceIn(1, 64)

    /** 棋盘行数 (高)。743/746 张图恒为 13。 */
    val height: Int get() = header.height.coerceIn(1, 64)

    /** 格子是否落在本图棋盘内（注意参数顺序: 先列后行, 与协议 `(row, col)` 相反）。 */
    fun containsCell(col: Int, row: Int): Boolean = col in 0 until width && row in 0 until height

    /** 按出生点编号取棋盘格（越界返回 null）。 */
    fun spawnCell(spawnIndex: Int): MapCell? = spawns.getOrNull(spawnIndex)

    /** 按出生点编号取 CA.exe 格对齐像素坐标 `(40 * col, 40 * row + 39)`。 */
    fun spawnPixel(spawnIndex: Int): Pair<Int, Int>? = spawnCell(spawnIndex)?.toBomberPixel()

    /** 查询指定格的开局静态地形（越界返回不可破坏墙）。 */
    fun initialTileAt(row: Int, col: Int): InitialCellTile {
        if (!containsCell(col, row)) return InitialCellTile(TileKind.WALL)
        return initialTiles.getOrElse(row * width + col) { InitialCellTile.EMPTY }
    }

    /** 该格开局时是否不可通行（墙体 / 普通箱 / 可推箱；草丛等 [TileKind.PASSABLE_HIDE] 返回 false）。 */
    fun isInitiallyBlocked(row: Int, col: Int): Boolean = !initialTileAt(row, col).walkable

    /** 复制一份精细初始地形数组（行主序 `row * width + col`），供 [bnbemu.server.sim.SimBoard] 初始化。 */
    fun copyInitialTileGrid(): Array<InitialCellTile> {
        val total = width * height
        return if (initialTiles.size == total) initialTiles.toTypedArray() else Array(total) { InitialCellTile.EMPTY }
    }

    /** 与真端 GetRandomMapIdx 相同的初筛条件：人数与队伍数都得装得下。 */
    fun canHost(players: Int, teams: Int): Boolean = players in 1..maxPlayer && teams <= maxTeam

    companion object {
        /**
         * 与真端 CGameMapTmplList::CheckGetThemeIdx 一致：去掉末尾两位编号
         * （"Cemetery01" → "Theme/Cemetery"）；"Map/_xxx" 没有主题。
         */
        fun themeNameOf(name: String): String? =
            if (name.startsWith('_')) null else "Theme/" + name.dropLast(2)

        /** 解析一个 Map/ 下的 .bin。数据损坏时抛异常，由调用方补上文件名上下文。 */
        fun parse(
            name: String,
            data: ByteArray,
            tileInfoResolver: (Int) -> TileInfoSpec? = TileInfoCatalog::ofObjectId,
        ): MapTemplate {
            val r = MapBinReader(data)
            val version = r.int()
            val maxTeam: Int
            val old: Int
            val width: Int
            if (version < MAP_VERSION_MIN) {
                maxTeam = MAX_SESSION_SLOTS
                old = 1
                width = version
            } else {
                maxTeam = r.int()
                old = r.int()
                width = r.int()
            }
            // 两种格式都先吃掉 +44 再读 +48 的人数（真端 0040C2B5 同一段代码）。
            val height = r.int()
            val header = MapHeader(
                version = version,
                maxTeam = maxTeam,
                old = old,
                width = width,
                height = height,
                maxPlayer = r.int(),
                levelLimit = r.int(),
                premiumOnly = r.int(),
                ghostStart = r.int(),
                ghostFreq = r.int(),
                arg68 = r.int(),
                airplaneFirstDrop = r.int(),
                airplaneInterval = r.int(),
                missionType = r.int(),
                lapTileCount = r.int(),
                lapTime = r.int(),
                lapBonus = r.int(),
                syncGameObjCount = r.int(),
            )
            val safeWidth = header.width.coerceIn(1, 64)
            val safeHeight = header.height.coerceIn(1, 64)
            val rawSpawnCount = header.maxPlayer.coerceAtLeast(0)
            val spawns = mutableListOf<MapCell>()
            val tiles = Array(safeWidth * safeHeight) { InitialCellTile.EMPTY }
            var itemTable = MapItemTable()

            // v1000 布局（746/746 地图实测通过）：
            //   +72: 1×int32 额外标志
            //   +76: maxPlayer × (int32 col, int32 row) 出生点表
            //   +76+maxPlayer*8: 1×int32 teleportLinkCount + N×16B
            //   其后: width*height × (int32 groundTileId, int32 blockTileId)，行主序 row*width+col
            if (version >= MAP_VERSION_MIN && r.remaining >= 4 + rawSpawnCount * 8) {
                r.int() // extra/flag
                repeat(rawSpawnCount) {
                    val col = r.int()
                    val row = r.int()
                    spawns += MapCell(row = row, col = col)
                }
                val tileBytes = safeWidth * safeHeight * 8
                if (r.remaining >= 4) {
                    val linkCount = r.int().coerceAtLeast(0)
                    if (linkCount > 0 && r.remaining >= linkCount * 16) {
                        r.bytes(linkCount * 16)
                    }
                    if (r.remaining >= tileBytes) {
                        val rawGroundIds = IntArray(safeWidth * safeHeight) { -1 }
                        val rawBlockIds = IntArray(safeWidth * safeHeight) { -1 }
                        for (row in 0 until safeHeight) {
                            for (col in 0 until safeWidth) {
                                val cellIdx = row * safeWidth + col
                                rawGroundIds[cellIdx] = r.int()
                                rawBlockIds[cellIdx] = r.int()
                            }
                        }
                        // 结合 ObjectTable + TileInfoList 解析精细地形：
                        // - type=1 多格静态建筑锚点在左下角 (row, col)，向 [row-(h-1)..row] × [col..col+w-1] 展开；
                        // - type=3 且四向进入位全 0 的实心变体（铁丝网）判为 BARBED_WIRE（挡人不挡火）；
                        //   其余 type=3（Herb / Tent / IceHouse 等）标记为 PASSABLE_HIDE，可正常穿行。
                        for (row in 0 until safeHeight) {
                            for (col in 0 until safeWidth) {
                                val blockTileId = rawBlockIds[row * safeWidth + col]
                                if (blockTileId == -1) continue
                                val spec = tileInfoResolver(blockTileId)
                                if (spec == null) {
                                    tiles[row * safeWidth + col] = InitialCellTile(
                                        kind = TileKind.WALL,
                                        durability = 0,
                                        blockTileId = blockTileId,
                                    )
                                    continue
                                }
                                if (spec.kind == TileKind.WALL && (spec.widthCells > 1 || spec.heightCells > 1)) {
                                    val minR = (row - spec.heightCells + 1).coerceAtLeast(0)
                                    val maxC = (col + spec.widthCells - 1).coerceAtMost(safeWidth - 1)
                                    val wallTile = InitialCellTile(
                                        kind = TileKind.WALL,
                                        durability = 0,
                                        blockTileId = blockTileId,
                                    )
                                    for (er in minR..row) {
                                        for (ec in col..maxC) {
                                            tiles[er * safeWidth + ec] = wallTile
                                        }
                                    }
                                } else {
                                    tiles[row * safeWidth + col] = InitialCellTile(
                                        kind = spec.kind,
                                        durability = if (spec.kind.destructible) spec.durability else 0,
                                        blockTileId = blockTileId,
                                    )
                                }
                            }
                        }
                        // 叠加 ground 层固定钉子属性（与 block 层正交，如 Camp15 强力箱下埋设的 PinGround01）
                        for (cellIdx in 0 until safeWidth * safeHeight) {
                            val groundId = rawGroundIds[cellIdx]
                            if (groundId >= 0 && tileInfoResolver(groundId)?.isPinTile == true) {
                                tiles[cellIdx] = tiles[cellIdx].copy(isPinTile = true)
                            }
                        }
                        itemTable = parseTrailingItemTable(r)
                    }
                }
            }

            return MapTemplate(
                name = name,
                themeName = themeNameOf(name),
                header = header,
                hasMapScriptBombs = containsMapScriptBomb(data),
                monsterStage = MonsterStageSpec.parseFromMapBin(name, data),
                spawns = spawns,
                initialTiles = tiles.toList(),
                itemTable = itemTable,
            )
        }

        private fun parseTrailingItemTable(r: MapBinReader): MapItemTable {
            if (r.remaining < 4) return MapItemTable()
            val overrideCount = r.int()
            if (overrideCount < 0 || overrideCount > 1000) return MapItemTable()
            val overrides = ArrayList<MapItemWeightOverride>(overrideCount)
            repeat(overrideCount) {
                if (r.remaining < 8) return MapItemTable()
                val name = r.cString() ?: return MapItemTable()
                if (r.remaining < 4) return MapItemTable()
                val count = r.int()
                overrides += MapItemWeightOverride(itemName = name, count = count)
            }
            if (r.remaining < 8) return MapItemTable(weightOverrides = overrides)
            val itemSpawnProb = r.int()
            val fixedCount = r.int()
            if (fixedCount <= 0 || fixedCount > 1000) {
                return MapItemTable(itemSpawnProb = itemSpawnProb, weightOverrides = overrides)
            }
            val fixedItems = ArrayList<MapFixedItemSpawn>(fixedCount)
            repeat(fixedCount) {
                if (r.remaining < 4) return@repeat
                val name = r.cString() ?: return@repeat
                if (r.remaining < 3) return@repeat
                val col = r.byte()
                val row = r.byte()
                val prob = r.byte()
                fixedItems += MapFixedItemSpawn(itemName = name, row = row, col = col, probability = prob)
            }
            return MapItemTable(
                itemSpawnProb = itemSpawnProb,
                weightOverrides = overrides,
                fixedItems = fixedItems,
            )
        }

        /**
         * 有没有 `<mapscript>` 里的 `<bomb .../>` 动作。
         *
         * 全文扫（地图 .bin 最大 ~140KB，载入时一次即可）：脚本段在文件末尾，但
         * `<bomb>` 节点可能散布得很开，只看尾部窗口会漏掉 PangLand11/12/16 这类长脚本。
         */
        private fun containsMapScriptBomb(data: ByteArray): Boolean {
            for (i in 0..data.size - 5) {
                if (data[i] == '<'.code.toByte() &&
                    data[i + 1] == 'b'.code.toByte() &&
                    data[i + 2] == 'o'.code.toByte() &&
                    data[i + 3] == 'm'.code.toByte() &&
                    data[i + 4] == 'b'.code.toByte()
                ) return true
            }
            return false
        }
    }
}

/**
 * 带越界检查的 LE 读取器，等价于真端 MapDataReader.ReadInt。
 *
 * 地图头部很短，不做流式抽象，读满即止；越界一律抛出（数据文件损坏必须立刻暴露）。
 */
internal class MapBinReader(private val data: ByteArray) {
    private var at = 0

    val remaining: Int get() = data.size - at

    fun int(): Int {
        require(remaining >= 4) { "地图文件截断：偏移 $at 处不足 4 字节（总长 ${data.size}）" }
        val v = (data[at].toInt() and 0xFF) or
                ((data[at + 1].toInt() and 0xFF) shl 8) or
                ((data[at + 2].toInt() and 0xFF) shl 16) or
                ((data[at + 3].toInt() and 0xFF) shl 24)
        at += 4
        return v
    }

    fun byte(): Int {
        require(remaining >= 1) { "地图文件截断：偏移 $at 处不足 1 字节（总长 ${data.size}）" }
        return data[at++].toInt() and 0xFF
    }

    fun bytes(count: Int): ByteArray {
        require(count >= 0 && remaining >= count) { "二进制流截断：偏移 $at 处不足 $count 字节（剩余 $remaining）" }
        val slice = data.copyOfRange(at, at + count)
        at += count
        return slice
    }

    fun cString(): String? {
        if (remaining < 4) return null
        val len = int()
        if (len <= 0 || len >= 256 || remaining < len) return null
        return String(bytes(len), java.nio.charset.StandardCharsets.ISO_8859_1).substringBefore('\u0000')
    }
}
