package com.mp3player

import com.mp3player.data.entity.SongEntity
import com.mp3player.data.entity.SongPartRuleEntity
import com.mp3player.data.entity.SongSectionEntity
import org.junit.Assert.*
import org.junit.Test

class SongPartHierarchyTest {

    @Test
    fun testSongPartRuleEntitySetParsing() {
        val rule = SongPartRuleEntity(
            songId = 1,
            playlistId = 0,
            enabledSectionIndices = "0,1,3,5"
        )
        val set = rule.getEnabledIndicesSet()
        assertEquals(setOf(0, 1, 3, 5), set)
    }

    @Test
    fun testSongPartRuleEntitySetParsingWithWhitespace() {
        val rule = SongPartRuleEntity(
            songId = 1,
            playlistId = 10,
            enabledSectionIndices = " 0 , 2 , 4 "
        )
        val set = rule.getEnabledIndicesSet()
        assertEquals(setOf(0, 2, 4), set)
    }

    @Test
    fun testSongPartRuleEntitySetParsingEmpty() {
        val rule = SongPartRuleEntity(
            songId = 1,
            playlistId = 0,
            enabledSectionIndices = ""
        )
        assertTrue(rule.getEnabledIndicesSet().isEmpty())
        assertTrue(rule.getEnabledIndicesList().isEmpty())
    }

    @Test
    fun testSongPartRuleEntityListParsingPreservesCustomOrder() {
        // e.g. user reordered: Chorus 1 (index 2), Intro (index 0), Verse 1 (index 1)
        val rule = SongPartRuleEntity(
            songId = 1,
            playlistId = 5,
            enabledSectionIndices = "2,0,1"
        )
        val list = rule.getEnabledIndicesList()
        assertEquals(listOf(2, 0, 1), list)

        // LinkedHashSet also preserves insertion order
        val set = rule.getEnabledIndicesSet()
        assertEquals(listOf(2, 0, 1), set.toList())
    }

    @Test
    fun testOverrideHierarchyResolution() {
        // Mock rules repository / database simulation
        val rules = mutableMapOf<Pair<Int, Int>, SongPartRuleEntity>()

        fun resolveEffectiveRule(songId: Int, playlistId: Int?): SongPartRuleEntity? {
            if (playlistId != null && playlistId > 0) {
                val playlistSpecific = rules[Pair(songId, playlistId)]
                if (playlistSpecific != null) return playlistSpecific
            }
            return rules[Pair(songId, 0)]
        }

        val songId = 42
        val playlistA = 101
        val playlistB = 102

        // Initially: No rules anywhere
        assertNull(resolveEffectiveRule(songId, playlistA))
        assertNull(resolveEffectiveRule(songId, 0))

        // Set global rule: enable sections 0, 1, 2
        val globalRule = SongPartRuleEntity(songId = songId, playlistId = 0, enabledSectionIndices = "0,1,2")
        rules[Pair(songId, 0)] = globalRule

        // Both playlistA, playlistB, and global resolve to the global rule
        assertEquals(setOf(0, 1, 2), resolveEffectiveRule(songId, playlistA)?.getEnabledIndicesSet())
        assertEquals(setOf(0, 1, 2), resolveEffectiveRule(songId, playlistB)?.getEnabledIndicesSet())
        assertEquals(setOf(0, 1, 2), resolveEffectiveRule(songId, null)?.getEnabledIndicesSet())

        // Set playlistA specific override: enable sections 2, 4 (e.g. Chorus only)
        val playlistARule = SongPartRuleEntity(songId = songId, playlistId = playlistA, enabledSectionIndices = "2,4")
        rules[Pair(songId, playlistA)] = playlistARule

        // In playlistA, the specific override MUST win over global rule
        assertEquals(setOf(2, 4), resolveEffectiveRule(songId, playlistA)?.getEnabledIndicesSet())

        // In playlistB (which has no override), global rule MUST still apply
        assertEquals(setOf(0, 1, 2), resolveEffectiveRule(songId, playlistB)?.getEnabledIndicesSet())

        // When played outside any playlist, global rule MUST still apply
        assertEquals(setOf(0, 1, 2), resolveEffectiveRule(songId, null)?.getEnabledIndicesSet())

        // Deleting playlistA rule reverts playlistA back to global rule
        rules.remove(Pair(songId, playlistA))
        assertEquals(setOf(0, 1, 2), resolveEffectiveRule(songId, playlistA)?.getEnabledIndicesSet())

        // Deleting global rule reverts everyone to null (default full playback)
        rules.remove(Pair(songId, 0))
        assertNull(resolveEffectiveRule(songId, playlistA))
        assertNull(resolveEffectiveRule(songId, null))
    }
}
