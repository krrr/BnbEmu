package bnbemu.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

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
}
