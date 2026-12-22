package bnbemu.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class CharacterRulesTest {

    @Test
    fun `CharacterType covers playable and hidden bomber ids excluding AI NPCs`() {
        val expected = ((0..19) + (25..31)).toSet()
        assertEquals(expected, CharacterType.entries.map { it.value }.toSet())
        assertEquals(30, CharacterType.Lodumani.value)
        assertEquals(31, CharacterType.Santa.value)
    }

    @Test
    fun `bomberModelName maps 8 to 31 excluding AI NPCs`() {
        assertEquals("Dao", CharacterRules.bomberModelName(0))
        assertEquals("Marid", CharacterRules.bomberModelName(4))
        assertEquals("Marid", CharacterRules.bomberModelName(10))
        assertEquals("Sue", CharacterRules.bomberModelName(8))
        assertEquals("HooU", CharacterRules.bomberModelName(9))
        assertEquals("LuxuryKephi", CharacterRules.bomberModelName(11))
        assertEquals("SuperUni", CharacterRules.bomberModelName(12))
        assertEquals("SuperUni", CharacterRules.bomberModelName(13))
        assertEquals("SuperDao", CharacterRules.bomberModelName(14))
        assertEquals("SuperSue", CharacterRules.bomberModelName(15))
        assertEquals("Erini", CharacterRules.bomberModelName(16))
        assertEquals("SuperMoss", CharacterRules.bomberModelName(17))
        assertEquals("SuperDiz", CharacterRules.bomberModelName(18))
        assertEquals("Ray", CharacterRules.bomberModelName(19))
        assertEquals("SuperHooU", CharacterRules.bomberModelName(25))
        assertEquals("Lucy", CharacterRules.bomberModelName(26))
        assertEquals("SuperRay", CharacterRules.bomberModelName(27))
        assertEquals("SuperLucy", CharacterRules.bomberModelName(28))
        assertEquals("SuperErini", CharacterRules.bomberModelName(29))
        assertEquals("Lodumani", CharacterRules.bomberModelName(30))
        assertEquals("Santa", CharacterRules.bomberModelName(31))

        // AI 专用 NPC (20..24) 及未知 ID 回退至 Dao
        for (npcId in 20..24) {
            assertEquals("Dao", CharacterRules.bomberModelName(npcId))
        }
        assertEquals("Dao", CharacterRules.bomberModelName(99))
    }

    @Test
    fun `rollRandomBomber follows native 1-in-30 rare pool with 1-to-2 hidden weights`() {
        val rng = Random(2026)
        val total = 90_000
        val counts = mutableMapOf<Int, Int>()
        repeat(total) {
            val id = CharacterRules.rollRandomBomber(rng)
            counts[id] = (counts[id] ?: 0) + 1
        }
        val allowed = ((0..7) + listOf(CharacterType.Lodumani.value, CharacterType.Santa.value)).toSet()
        assertEquals(allowed, counts.keys)

        val lodumani = counts.getValue(CharacterType.Lodumani.value)
        val santa = counts.getValue(CharacterType.Santa.value)
        // 期望: lodumani ≈ 1000 (1/90), santa ≈ 2000 (2/90)
        assertTrue(lodumani in 800..1200, "Lodumani 命中次数偏离 1/90: $lodumani")
        assertTrue(santa in 1750..2250, "Santa 命中次数偏离 2/90: $santa")
        assertTrue(santa > lodumani, "Santa 权重应为 Lodumani 的 2 倍: santa=$santa, lodumani=$lodumani")
    }
}
