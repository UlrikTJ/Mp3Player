package com.mp3player

import com.mp3player.data.entity.SongSectionEntity
import com.mp3player.playback.SegmentRange
import com.mp3player.playback.SmoothCuts
import org.junit.Assert.*
import org.junit.Test

class SmoothCutsTest {

    /** Five parts of 20 s each, with someone singing at full voice during [singing] and nobody otherwise. */
    private fun song(vararg singing: LongRange, known: Boolean = true) =
        song(CharArray(2_000) { step -> if (singing.any { step * 50L in it.first until it.last }) '9' else '0' }, known)

    private fun song(levels: CharArray, known: Boolean = true) = (0 until 5).map { i ->
        SongSectionEntity(
            songId = 1, sectionIndex = i, label = "Part $i", startMs = i * 20_000L, endMs = (i + 1) * 20_000L,
            voice = if (known) String(levels, i * 400, 400) else null
        )
    }

    private fun List<SongSectionEntity>.play(vararg indices: Int) = SmoothCuts.segments(this, indices.map { this[it] })

    private fun List<SegmentRange>.times() = map { it.startMs to it.endMs }

    @Test
    fun leavesCutsAloneWithoutSingingOrWithoutKnowingAboutIt() {
        val plain = listOf(0L to 20_000L, 60_000L to 80_000L)
        assertEquals(plain, song().play(0, 3).times())
        assertEquals(plain, song(5_000L..25_000L, known = false).play(0, 3).times())
        assertEquals("the pause is already at the cut", plain, song(5_000L..19_900L, 60_100L..70_000L).play(0, 3).times())
    }

    @Test
    fun letsASingerFinishTheWord() {
        val cut = song(15_000L..20_400L).play(0, 3)
        val shift = cut[0].endMs - 20_000L
        assertTrue("shift was $shift", shift in 400L..500L)
        assertEquals("both sides move together, or the beat is lost", 60_000L + shift, cut[1].startMs)
        assertEquals("the end of the last part stays", 80_000L, cut[1].endMs)
    }

    @Test
    fun includesWordsThatLeadIntoTheNextPart() {
        // "And I..." starts half a second before the chorus at 60 s
        val cut = song(59_400L..70_000L).play(0, 3)
        assertTrue("starts at ${cut[1].startMs}", cut[1].startMs in 59_400L..59_700L)
        assertEquals(cut[1].startMs - 60_000L, cut[0].endMs - 20_000L)
    }

    @Test
    fun findsAMomentThatSuitsBothSides() {
        // The first voice stops at 20.3 s; the second pauses from 60.5 s to 60.9 s
        val cut = song(15_000L..20_300L, 50_000L..60_500L, 60_900L..70_000L).play(0, 3)
        val shift = cut[1].startMs - 60_000L
        assertTrue("shift was $shift", shift in 750L..1_300L)
        assertEquals(shift, cut[0].endMs - 20_000L)
    }

    @Test
    fun usesTheQuietestMomentWhenNobodyPauses() {
        val levels = CharArray(2_000) { '9' }
        for (step in 412..415) levels[step] = '4' // 20.6 s to 20.8 s: between two words
        assertEquals("50 ms after the last word", 660L, song(levels).play(0, 3)[0].endMs - 20_000L)
        levels.fill('8', 412, 416) // hardly quieter, so not worth moving
        assertEquals(20_000L, song(levels).play(0, 3)[0].endMs)
    }

    @Test
    fun partsMayBeginBetweenTwoSteps() {
        val levels = "9".repeat(406) + "0".repeat(1_594) // someone sings until 20.3 s
        val sections = listOf(0L to 20_010L, 20_010L to 60_030L, 60_030L to 100_000L).mapIndexed { i, (start, end) ->
            val steps = ((start + 49) / 50).toInt() until ((end + 49) / 50).toInt()
            SongSectionEntity(songId = 1, sectionIndex = i, label = "", startMs = start, endMs = end, voice = levels.substring(steps))
        }
        assertEquals(20_010L + 340L, sections.play(0, 2)[0].endMs)
    }

    @Test
    fun damagedVoiceDataDoesNoHarm() {
        val broken = song(15_000L..20_400L).mapIndexed { i, s -> s.copy(voice = listOf("", "x9?", "9".repeat(5_000), null, "0")[i]) }
        assertEquals(2, broken.play(0, 3).size)
        assertEquals(emptyList<SegmentRange>(), broken.play())
    }

    @Test
    fun staysOnTheOriginalCutWhenNobodyPauses() {
        assertEquals(listOf(0L to 20_000L, 60_000L to 80_000L), song(1_000L..99_000L).play(0, 3).times())
    }

    @Test
    fun partsThatFollowEachOtherAreNeverMoved() {
        assertEquals(listOf(0L to 20_000L, 20_000L to 40_000L), song(15_000L..20_400L).play(0, 1).times())
    }

    @Test
    fun staysInsideTheSong() {
        // From the last part back to the first one: there is nothing after 100 s or before 0 s
        val cut = song(95_000L..100_000L, 0L..5_000L).play(4, 0)
        assertTrue(cut[0].endMs <= 100_000L)
        assertTrue(cut[1].startMs >= 0L)
        assertEquals(100_000L - cut[0].endMs, 0L - cut[1].startMs)
    }

    @Test
    fun knowsWhichPartsAreSung() {
        fun part(type: String, voice: String?, singerId: Int?) =
            SongSectionEntity(songId = 1, sectionIndex = 0, label = "", startMs = 0L, endMs = 200L, type = type, singerId = singerId, voice = voice)
        assertTrue(part("INTRO", "9999", 1).isSung())
        assertFalse(part("CHORUS", "0900", null).isSung())
        assertTrue("older analyses only know the type", part("VERSE", null, null).isSung())
        assertFalse(part("INTRO", null, null).isSung())
    }
}
