package bnbemu.data.map

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.MapCatalog
import bnbemu.data.ObjectTableCatalog
import bnbemu.data.TileInfoCatalog
import bnbemu.data.TileKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TileInfoAndMapTemplateTest {

    @Test
    fun `ObjectTable and TileInfoList resolve Village10 tile categories accurately`() {
        assertTrue(ObjectTableCatalog.names.size > 2000)
        assertTrue(TileInfoCatalog.byName.size > 2000)

        assertEquals(TileKind.MOVABLE_BOX, TileInfoCatalog.ofObjectId(307)?.kind, "Tile00_Box/BoxGray 应为可推箱")
        assertEquals(TileKind.BOX, TileInfoCatalog.ofObjectId(308)?.kind, "Tile00_Box/BoxOrange 应为普通可炸箱")
        assertEquals(TileKind.BOX, TileInfoCatalog.ofObjectId(309)?.kind, "Tile00_Box/BoxRed 应为普通可炸箱")
        assertEquals(TileKind.PASSABLE_HIDE, TileInfoCatalog.ofObjectId(326)?.kind, "Tile00_Passable/Herb00 应为可穿行草丛")
        assertEquals(TileKind.WALL, TileInfoCatalog.ofObjectId(329)?.kind, "Tile00_Static/HouseBlue 应为不可破坏墙")
        assertEquals(TileKind.WALL, TileInfoCatalog.ofObjectId(332)?.kind, "Tile00_Static/Tree00 应为不可破坏墙")

        val village = MapCatalog.byName.getValue("Village10")
        assertEquals(village.width * village.height, village.initialTiles.size)
        val herbCells = village.initialTiles.indices.filter { village.initialTiles[it].kind == TileKind.PASSABLE_HIDE }
        assertTrue(herbCells.isNotEmpty(), "Village10 应包含可穿行草丛")
        for (idx in herbCells) {
            val row = idx / village.width
            val col = idx % village.width
            assertFalse(village.isInitiallyBlocked(row, col), "草丛格 ($row,$col) 必须可通行")
        }
        assertTrue(village.initialTiles.any { it.kind == TileKind.MOVABLE_BOX }, "Village10 应包含可推箱")
        assertTrue(village.initialTiles.any { it.kind == TileKind.BOX }, "Village10 应包含普通可炸箱")
        assertTrue(village.initialTiles.any { it.kind == TileKind.WALL }, "Village10 应包含不可破坏墙")
    }

    @Test
    fun `barbed wire tiles block walking but not flame`() {
        // kind=3 且 Data[1] 四向进入位全 0：铁丝网/实心建筑变体
        assertEquals(TileKind.BARBED_WIRE, TileInfoCatalog.ofName("Tile16_Passble/Line03")?.kind, "军营铁丝网应为实体阻挡")
        assertEquals(TileKind.BARBED_WIRE, TileInfoCatalog.ofName("Tile62_Passable/PoliceLine01")?.kind, "PoliceLine 应为实体阻挡")
        // 对照：草丛/帐篷仍可穿行
        assertEquals(TileKind.PASSABLE_HIDE, TileInfoCatalog.ofName("Tile16_Passble/Herb01")?.kind)
        assertEquals(TileKind.PASSABLE_HIDE, TileInfoCatalog.ofName("Tile16_Passble/ArmyTent01")?.kind)

        for (name in listOf("Camp07", "RetroCampN04")) {
            val tpl = MapCatalog.byName.getValue(name)
            val wireCells = tpl.initialTiles.indices.filter { tpl.initialTiles[it].kind == TileKind.BARBED_WIRE }
            assertTrue(wireCells.isNotEmpty(), "$name 应包含铁丝网")
            for (idx in wireCells) {
                val row = idx / tpl.width
                val col = idx % tpl.width
                assertTrue(tpl.isInitiallyBlocked(row, col), "$name ($row,$col) 铁丝网必须挡人")
                assertFalse(tpl.initialTileAt(row, col).blocksFlame, "$name ($row,$col) 铁丝网不得挡水柱")
            }
        }
    }

    @Test
    fun `pin ground tiles are parsed from groundTileId orthogonally to block layer`() {
        assertTrue(TileInfoCatalog.ofName("Tile16_Ground/PinGround01")?.isPinTile == true)
        assertTrue(TileInfoCatalog.ofName("Tile62_Ground/PinTile00")?.isPinTile == true)
        assertTrue(TileInfoCatalog.ofName("Tile62_Ground/PinTile01")?.isPinTile == true)
        assertFalse(TileInfoCatalog.ofName("Tile16_Passble/PinTile01")?.isPinTile == true)
        assertFalse(TileInfoCatalog.ofName("Tile16_Static/PinPillar01")?.isPinTile == true)

        val camp01 = MapCatalog.byName.getValue("Camp01")
        for ((r, c) in listOf(3 to 4, 3 to 10, 9 to 4, 9 to 10)) {
            val tile = camp01.initialTileAt(r, c)
            assertEquals(TileKind.EMPTY, tile.kind, "Camp01 ($r,$c) 为可走空地")
            assertTrue(tile.isPinTile, "Camp01 ($r,$c) 应识别为地面固定钉子")
            assertFalse(camp01.isInitiallyBlocked(r, c), "钉子格不得阻挡角色通行")
        }

        // Camp15 (1,1) 是 2 血可推强力箱盖在 PinGround01 上，必须同时保留 MOVABLE_BOX 与 isPinTile
        val camp15 = MapCatalog.byName.getValue("Camp15")
        val camp15Cell = camp15.initialTileAt(1, 1)
        assertEquals(TileKind.MOVABLE_BOX, camp15Cell.kind)
        assertEquals(2, camp15Cell.durability)
        assertTrue(camp15Cell.isPinTile)

        val retroCamp01 = MapCatalog.byName.getValue("RetroCampN01")
        assertTrue(retroCamp01.initialTileAt(0, 0).isPinTile)
        assertTrue(retroCamp01.initialTileAt(8, 5).isPinTile)
    }

    @Test
    fun `multi-cell static buildings expand upward and rightward from bottom-left anchor`() {
        // Aqua01 (row=0, col=0) 放有 Tile30_Static/Rock07 (w=2, h=1)，右侧 (0,1) 在 .bin 中为 -1
        val aqua = MapCatalog.byName["Aqua01"]
        assertNotNull(aqua)
        assertEquals(TileKind.WALL, aqua!!.initialTileAt(0, 0).kind)
        assertEquals(TileKind.WALL, aqua.initialTileAt(0, 1).kind, "2x1 静态岩石应向右展开覆盖 (0,1)")
        assertTrue(aqua.isInitiallyBlocked(0, 1))

        // Bonus08 (row=12, col=5) 放有 Tile07_Static/Island00 (w=2, h=2)，应覆盖 (11..12, 5..6)
        val bonus = MapCatalog.byName["Bonus08"]
        assertNotNull(bonus)
        for (r in 11..12) {
            for (c in 5..6) {
                assertEquals(TileKind.WALL, bonus!!.initialTileAt(r, c).kind, "2x2 建筑应覆盖 ($r,$c)")
            }
        }
    }

    @Test
    fun `all loaded maps parse initialTiles cleanly without blocking any spawn`() {
        assertTrue(MapCatalog.all.size > 200)
        for (tpl in MapCatalog.all) {
            assertEquals(tpl.width * tpl.height, tpl.initialTiles.size, "${tpl.name} initialTiles 长度不匹配")
            for (spawn in tpl.spawns) {
                assertTrue(tpl.containsCell(spawn.col, spawn.row), "${tpl.name} 出生点 $spawn 越界")
            }
        }
    }

    @Test
    fun `BomberAttr and ItemAttr catalogs parse core stats and item categories`() {
        assertTrue(BattleAttrCatalog.bomberStatsByIndex.size >= 15)
        val dao = BattleAttrCatalog.bomberStats(0)
        assertEquals(5, dao.initSpeed)
        assertEquals(7, dao.maxSpeed)
        assertEquals(1, dao.initBomb)
        assertEquals(10, dao.maxBomb)
        assertEquals(1, dao.initPower)
        assertEquals(7, dao.maxPower)

        assertEquals(143, BattleAttrCatalog.itemSpecs.size)
        assertEquals(BattleItemCategory.BOMB, BattleAttrCatalog.itemCategory(0))
        assertEquals(BattleItemCategory.POWER, BattleAttrCatalog.itemCategory(1))
        assertEquals(BattleItemCategory.SPEED, BattleAttrCatalog.itemCategory(2))
        assertEquals(BattleItemCategory.KICK, BattleAttrCatalog.itemCategory(3))
        assertEquals(BattleItemCategory.MAX_POWER, BattleAttrCatalog.itemCategory(5))
        assertEquals(BattleItemCategory.SUPERMAN, BattleAttrCatalog.itemCategory(10))
        assertEquals(BattleItemCategory.MAX_SPEED, BattleAttrCatalog.itemCategory(11))
    }
}
