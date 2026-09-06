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

    @Test
    fun testProceduralSectionGenerationStructure() {
        val totalMs = 210000L // 3 minutes 30 seconds
        val song = SongEntity(
            id = 1,
            title = "Test Track",
            artist = "Featured Artists",
            album = "Test Album",
            filePath = "/sdcard/Music/test.mp3",
            artworkPath = null,
            durationMs = totalMs,
            source = "LOCAL",
            youtubeVideoId = null
        )

        // Procedural generator formula
        val introEnd = minOf(totalMs * 10 / 100, 20000L)
        val v1End = totalMs * 28 / 100
        val c1End = totalMs * 44 / 100
        val v2End = totalMs * 62 / 100
        val c2End = totalMs * 78 / 100
        val bridgeEnd = totalMs * 88 / 100
        val outroEnd = totalMs

        val sections = listOf(
            SongSectionEntity(songId = song.id, sectionIndex = 0, label = "Intro", startMs = 0L, endMs = introEnd, type = "INTRO", singerId = null, singerName = null),
            SongSectionEntity(songId = song.id, sectionIndex = 1, label = "Verse 1", startMs = introEnd, endMs = v1End, type = "VERSE", singerId = 1, singerName = "Singer 1"),
            SongSectionEntity(songId = song.id, sectionIndex = 2, label = "Chorus 1", startMs = v1End, endMs = c1End, type = "CHORUS", singerId = 1, singerName = "Singer 1"),
            SongSectionEntity(songId = song.id, sectionIndex = 3, label = "Verse 2", startMs = c1End, endMs = v2End, type = "VERSE", singerId = 2, singerName = "Singer 2"),
            SongSectionEntity(songId = song.id, sectionIndex = 4, label = "Chorus 2", startMs = v2End, endMs = c2End, type = "CHORUS", singerId = 1, singerName = "Singer 1"),
            SongSectionEntity(songId = song.id, sectionIndex = 5, label = "Bridge", startMs = c2End, endMs = bridgeEnd, type = "BRIDGE", singerId = 2, singerName = "Singer 2"),
            SongSectionEntity(songId = song.id, sectionIndex = 6, label = "Outro", startMs = bridgeEnd, endMs = outroEnd, type = "OUTRO", singerId = null, singerName = null)
        )

        assertEquals(7, sections.size)
        assertEquals(0L, sections.first().startMs)
        assertEquals(totalMs, sections.last().endMs)

        // Verify continuity: each section begins precisely where previous ended
        for (i in 0 until sections.size - 1) {
            assertEquals(
                "Section ${sections[i].label} end should equal Section ${sections[i+1].label} start",
                sections[i].endMs,
                sections[i + 1].startMs
            )
            assertTrue(sections[i].endMs > sections[i].startMs)
        }

        // Verify singer distribution
        val singers = sections.mapNotNull { it.singerId }.distinct()
        assertTrue(singers.contains(1))
        assertTrue(singers.contains(2))
    }
}
