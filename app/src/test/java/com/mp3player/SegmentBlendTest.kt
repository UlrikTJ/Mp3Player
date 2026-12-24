package com.mp3player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.mp3player.playback.PreciseAudioOutput
import com.mp3player.playback.SampleSkipper
import com.mp3player.playback.SegmentBlend
import com.mp3player.playback.SegmentRange
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SegmentBlendTest {

    /** A blend from 60 s to 90 s whose incoming part has been measured [behindMs] behind the beat. */
    private fun measured(behindMs: Double, exact: Boolean = true, partMs: Long = 20_000L) =
        SegmentBlend(0, cutMs = 60_000L, targetMs = 90_000L, currentPartMs = partMs).apply {
            onStarted(0L)
            measure(this, behindMs, exact)
        }

    private fun measure(blend: SegmentBlend, behindMs: Double, exact: Boolean = true) = repeat(SegmentBlend.SAMPLES) {
        val outgoing = 58_000.0 + it * 10
        blend.addSample(SegmentBlend.SETTLE_MS + it * 10, outgoing, outgoing + 30_000 - behindMs, exact)
    }

    @Test
    fun ignoresPositionsUntilThePlayerHasSettled() {
        val blend = SegmentBlend(0, 60_000L, 90_000L, 20_000L)
        blend.onStarted(1_000L)
        repeat(50) { blend.addSample(1_000L + it, 58_000.0, 87_000.0, true) }
        assertNull(blend.behindMs)
    }

    @Test
    fun aSingleOddMeasurementDoesNotMatter() {
        val blend = measured(100.0)
        blend.addSample(5_000L, 58_000.0, 80_000.0, true)
        assertEquals(100.0, blend.behindMs!!, 0.001)
    }

    @Test
    fun skipsExactlyWhatItIsBehindAndOnlyOnce() {
        val blend = measured(123.4)
        assertEquals(123.4, blend.takeSkipMs(58_000.0)!!, 0.001)
        assertNull(blend.takeSkipMs(58_010.0))
    }

    @Test
    fun skipsOnlyWhenUsefulAndInTime() {
        assertNull("already in step", measured(1.0).takeSkipMs(58_000.0))
        assertNull("ahead of the beat", measured(-50.0).takeSkipMs(58_000.0))
        assertNull("too close to the cut", measured(100.0).takeSkipMs(59_000.0))
    }

    @Test
    fun fadesLongOnlyWhenTheBeatsAreKnownToMatch() {
        for (short in listOf(measured(60.0), measured(3.0, exact = false))) {
            assertFalse(short.startFadeIfDue(60_000.0 - SegmentBlend.FADE_MS))
            assertTrue(short.startFadeIfDue(60_000.0 - SegmentBlend.SHORT_FADE_MS))
        }
        val aligned = measured(150.0)
        measure(aligned, 0.5) // after the skip took effect
        assertFalse(aligned.startFadeIfDue(59_999.0 - SegmentBlend.FADE_MS))
        assertTrue(aligned.startFadeIfDue(60_000.0 - SegmentBlend.FADE_MS))
    }

    @Test
    fun fadeEndsExactlyAtTheCut() {
        val blend = measured(0.0)
        blend.startFadeIfDue(59_600.0)
        assertEquals(0f, blend.fadeRatio(59_600.0), 0.001f)
        assertEquals(0.5f, blend.fadeRatio(59_800.0), 0.001f)
        assertEquals(1f, blend.fadeRatio(60_000.0), 0.001f)
        assertEquals(1f, blend.fadeRatio(60_050.0), 0.001f)
    }

    @Test
    fun handlesVeryShortPartsAndTheStartOfTheSong() {
        val short = measured(0.0, partMs = 300L)
        assertTrue(short.startFadeIfDue(59_900.0))
        assertEquals(100L, short.fadeMs)
        // Silence takes the place of music that does not exist
        for ((target, start, delay) in listOf(Triple(0L, 0L, 2_500L), Triple(1_200L, 0L, 1_300L), Triple(90_000L, 87_500L, 0L))) {
            val blend = SegmentBlend(0, 60_000L, target, 20_000L)
            assertEquals(start, blend.startMs)
            assertEquals(delay, blend.startDelayMs)
        }
    }

    @Test
    fun startsLateSoThatItCanCatchUp() {
        val blend = SegmentBlend(0, 60_000L, 90_000L, 20_000L)
        assertFalse(blend.shouldStart(60_000.0 - SegmentBlend.LEAD_MS))
        assertTrue(blend.shouldStart(60_000.0 - SegmentBlend.LEAD_MS + SegmentBlend.START_MARGIN_MS))
        blend.onStarted(0L)
        assertFalse(blend.shouldStart(59_000.0))
    }

    @Test
    fun givesWayToAPlainJumpWhenTheNextPartIsNotReady() {
        assertFalse("still time", measured(900.0).isTooLate(59_000.0))
        assertTrue(measured(900.0).isTooLate(59_990.0))
        assertTrue("never measured", SegmentBlend(0, 60_000L, 90_000L, 20_000L).isTooLate(59_990.0))
        assertFalse("good enough", measured(100.0).isTooLate(59_990.0))
    }

    @Test
    fun onlySkippedOrReorderedPartsNeedABlend() {
        val first = SegmentRange(0L, 10_000L)
        assertTrue(SegmentBlend.isContiguous(first, SegmentRange(10_000L, 20_000L)))
        assertFalse(SegmentBlend.isContiguous(first, SegmentRange(20_000L, 30_000L)))
        assertFalse(SegmentBlend.isContiguous(SegmentRange(20_000L, 30_000L), first))
    }

    /** Feeds stereo samples numbered from [from] and returns the numbers that come out. */
    private fun SampleSkipper.feed(from: Int, count: Int): List<Int> {
        val result = mutableListOf<Int>()
        val input = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
        for (n in from until from + count) input.putShort(n.toShort()).putShort(n.toShort())
        input.flip()
        while (input.hasRemaining()) {
            queueInput(input)
            val output = output
            while (output.hasRemaining()) {
                result += output.short.toInt()
                output.short
            }
        }
        return result
    }

    private fun skipper() = SampleSkipper().apply {
        configure(AudioProcessor.AudioFormat(1000, 2, C.ENCODING_PCM_16BIT)) // 1 sample per ms
        flush()
    }

    @Test
    fun skipperLeavesOutExactlyTheRequestedSamples() {
        val skipper = skipper()
        assertEquals((0 until 100).toList(), skipper.feed(0, 100))
        skipper.skip(150.0)
        assertEquals("a skip can span several buffers", emptyList<Int>(), skipper.feed(100, 100))
        assertEquals((250 until 300).toList(), skipper.feed(200, 100))
        assertEquals((300 until 400).toList(), skipper.feed(300, 100))

        assertEquals("not heard yet", 0L, skipper.offsetAt(99))
        assertEquals(150L, skipper.offsetAt(100))
        skipper.flush()
        assertEquals("a seek starts afresh", 0L, skipper.offsetAt(1_000))
        assertEquals((0 until 10).toList(), skipper.feed(0, 10))
    }

    @Test
    fun skipperPlaysSilenceFirstAndShortensItBeforeTouchingTheMusic() {
        val skipper = skipper()
        skipper.startDelayMs = 2_000L
        assertEquals(List(2_000) { 0 } + (1..100), skipper.feed(1, 100))
        assertEquals(-2_000L, skipper.offsetAt(500))

        skipper.flush()
        skipper.skip(300.0)
        assertEquals(List(1_700) { 0 } + (1..100), skipper.feed(1, 100))
        assertEquals(-1_700L, skipper.offsetAt(5_000))

        skipper.startDelayMs = 0L
        skipper.flush()
        assertEquals((1..100).toList(), skipper.feed(1, 100))
        assertEquals(0L, skipper.offsetAt(100))
    }

    /** If a library update breaks this, the beats of two parts can no longer be matched exactly. */
    @Test
    fun playedSamplesCanStillBeCounted() = assertNotNull(PreciseAudioOutput.audioTrackField)
}
