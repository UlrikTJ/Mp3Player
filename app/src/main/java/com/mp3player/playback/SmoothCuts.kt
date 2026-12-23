package com.mp3player.playback

import com.mp3player.data.entity.SongSectionEntity
import kotlin.math.abs

/**
 * Turns the chosen parts of a song into what the player plays, with the cuts placed where they interrupt nobody.
 *
 * Moving both sides of a cut by the same amount leaves the rhythm intact, so a cut can slide a little to a moment
 * where the voice pauses in the part that ends as well as in the part that begins.
 */
internal object SmoothCuts {
    private const val MAX_SHIFT_MS = 1200L
    private const val STEP_MS = 20L

    /** The voice should pause for this long before and after a cut. */
    private const val PAUSE_MS = 50L

    /** While the next part fades in, a word that began earlier is heard from about here on, counted back from the cut. */
    private const val HEARD_FROM_MS = 300L
    private const val HEARD_UNTIL_MS = 150L

    /** Moving a cut this far has to make the voice at least one level (3 dB) quieter. */
    private const val MS_PER_LEVEL = 600L

    /** [chosen] are the parts to play, in that order; [sections] are all parts of the song. */
    fun segments(sections: List<SongSectionEntity>, chosen: List<SongSectionEntity>): List<SegmentRange> {
        val segments = chosen.map { SegmentRange(startMs = it.startMs, endMs = it.endMs, label = it.label) }.toMutableList()
        if (sections.none { it.voice != null }) return segments
        val voice = Voice(sections)
        val songEndMs = sections.maxOf { it.endMs }
        for (i in 0 until segments.size - 1) {
            val current = chosen[i]
            val next = chosen[i + 1]
            if (SegmentBlend.isContiguous(SegmentRange(current.startMs, current.endMs), SegmentRange(next.startMs, next.endMs))) continue
            val longest = minOf(MAX_SHIFT_MS, (current.endMs - current.startMs) / 4, (next.endMs - next.startMs) / 4)
            val allowed = -minOf(longest, next.startMs)..minOf(longest, songEndMs - current.endMs)
            val shift = (-MAX_SHIFT_MS..MAX_SHIFT_MS step STEP_MS)
                .filter { it == 0L || it in allowed }
                .minBy { voice.interruptedBy(current.endMs + it, next.startMs + it) * MS_PER_LEVEL + abs(it) }
            segments[i] = segments[i].copy(endMs = current.endMs + shift)
            segments[i + 1] = segments[i + 1].copy(startMs = next.startMs + shift)
        }
        return segments
    }

    /** How loud the voice is over the whole song, put together from its [sections]. */
    private class Voice(sections: List<SongSectionEntity>) {
        private val levels = IntArray((sections.maxOf { it.endMs } / SongSectionEntity.VOICE_STEP_MS).toInt() + 1)

        init {
            for (section in sections) {
                // The first digit belongs to the first step that begins inside the section
                val first = ((section.startMs + SongSectionEntity.VOICE_STEP_MS - 1) / SongSectionEntity.VOICE_STEP_MS).toInt()
                section.voice?.forEachIndexed { i, digit -> if (first + i in levels.indices) levels[first + i] = digit.digitToIntOrNull() ?: 0 }
            }
        }

        fun interruptedBy(cutMs: Long, targetMs: Long): Int =
            loudest(cutMs - PAUSE_MS, cutMs + PAUSE_MS) + loudest(targetMs - HEARD_FROM_MS, targetMs - HEARD_UNTIL_MS)

        private fun loudest(fromMs: Long, untilMs: Long): Int {
            if (untilMs <= 0) return 0
            val steps = maxOf(0L, fromMs) / SongSectionEntity.VOICE_STEP_MS..(untilMs - 1) / SongSectionEntity.VOICE_STEP_MS
            return steps.maxOf { levels.getOrElse(it.toInt()) { 0 } }
        }
    }
}
