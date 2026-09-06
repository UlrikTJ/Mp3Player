package com.mp3player

import com.mp3player.playback.SegmentRange
import org.junit.Assert.*
import org.junit.Test

class VirtualEditListTest {

    @Test
    fun testSegmentFilteringAndSorting() {
        val rawSegments = listOf(
            SegmentRange(startMs = 60000L, endMs = 90000L, label = "Chorus 1"),
            SegmentRange(startMs = 30000L, endMs = 30000L, label = "Zero-length Invalid"),
            SegmentRange(startMs = 120000L, endMs = 100000L, label = "Negative Invalid"),
            SegmentRange(startMs = 0L, endMs = 30000L, label = "Intro")
        )

        val validSorted = rawSegments.filter { it.endMs > it.startMs }.sortedBy { it.startMs }

        assertEquals(2, validSorted.size)
        assertEquals("Intro", validSorted[0].label)
        assertEquals("Chorus 1", validSorted[1].label)
        assertEquals(0L, validSorted[0].startMs)
        assertEquals(60000L, validSorted[1].startMs)
    }

    @Test
    fun testSeekSnappingForwardIntoNextEnabledSegment() {
        // Segments: 0-30s (Intro), 60-90s (Chorus 1), 120-150s (Chorus 2)
        val segments = listOf(
            SegmentRange(startMs = 0L, endMs = 30000L, label = "Intro"),
            SegmentRange(startMs = 60000L, endMs = 90000L, label = "Chorus 1"),
            SegmentRange(startMs = 120000L, endMs = 150000L, label = "Chorus 2")
        )

        fun resolveSeekPosition(requestedMs: Long): Long {
            val inSeg = segments.find { requestedMs in it.startMs..it.endMs }
            if (inSeg != null) {
                return requestedMs
            }
            val nextSeg = segments.firstOrNull { it.startMs > requestedMs }
            return nextSeg?.startMs ?: segments.last().endMs
        }

        // Seeking inside enabled segment -> preserves exact requested position
        assertEquals(15000L, resolveSeekPosition(15000L))
        assertEquals(75000L, resolveSeekPosition(75000L))

        // Seeking into disabled region (e.g. 45s, between 30s and 60s) -> snaps forward to 60s
        assertEquals(60000L, resolveSeekPosition(45000L))
        assertEquals(60000L, resolveSeekPosition(31000L))

        // Seeking into disabled region between Chorus 1 and Chorus 2 (e.g. 105s) -> snaps forward to 120s
        assertEquals(120000L, resolveSeekPosition(105000L))

        // Seeking beyond all enabled segments (e.g. 160s) -> snaps to end of last segment (150s)
        assertEquals(150000L, resolveSeekPosition(160000L))
    }

    @Test
    fun testVirtualEditListBoundaryProgression() {
        val segments = listOf(
            SegmentRange(startMs = 10000L, endMs = 25000L, label = "Verse 1"),
            SegmentRange(startMs = 40000L, endMs = 60000L, label = "Chorus 1")
        )

        var currentSegmentIndex = 0
        var simulatedPlaybackPosition = 10000L
        var trackEndedCalled = false

        fun onPlaybackTick(currentPosition: Long) {
            val currentSeg = segments.getOrNull(currentSegmentIndex) ?: return
            if (currentPosition >= currentSeg.endMs) {
                if (currentSegmentIndex < segments.size - 1) {
                    currentSegmentIndex++
                    simulatedPlaybackPosition = segments[currentSegmentIndex].startMs
                } else {
                    trackEndedCalled = true
                }
            }
        }

        // Initially at 10s of Verse 1
        assertEquals(0, currentSegmentIndex)

        // Advance to 24s (still within Verse 1)
        onPlaybackTick(24000L)
        assertEquals(0, currentSegmentIndex)
        assertFalse(trackEndedCalled)

        // Hit 25s (end of Verse 1) -> should immediately leap to 40s (Chorus 1)
        onPlaybackTick(25000L)
        assertEquals(1, currentSegmentIndex)
        assertEquals(40000L, simulatedPlaybackPosition)
        assertFalse(trackEndedCalled)

        // Advance within Chorus 1
        onPlaybackTick(50000L)
        assertEquals(1, currentSegmentIndex)
        assertFalse(trackEndedCalled)

        // Hit 60s (end of Chorus 1, last segment) -> triggers track ended
        onPlaybackTick(60000L)
        assertTrue(trackEndedCalled)
    }

    @Test
    fun testCrossfadeTriggerWithVirtualEditList() {
        val segments = listOf(
            SegmentRange(startMs = 0L, endMs = 30000L, label = "Intro"),
            SegmentRange(startMs = 60000L, endMs = 100000L, label = "Chorus")
        )

        val crossfadeDurationMs = 5000L
        val effectiveEndMs = segments.last().endMs // 100000L

        fun shouldTriggerCrossfade(currentPosition: Long, segmentIndex: Int): Boolean {
            val isLastSegment = segmentIndex == segments.size - 1
            val timeRemaining = effectiveEndMs - currentPosition
            return isLastSegment && timeRemaining in 1..crossfadeDurationMs
        }

        // During Intro (even near end of Intro), should NOT crossfade to next song
        assertFalse(shouldTriggerCrossfade(28000L, 0))

        // During Chorus at 80s (20s left), should NOT crossfade yet
        assertFalse(shouldTriggerCrossfade(80000L, 1))

        // During Chorus at 96s (4s left <= 5s crossfade), MUST trigger crossfade!
        assertTrue(shouldTriggerCrossfade(96000L, 1))
        assertTrue(shouldTriggerCrossfade(98000L, 1))
    }

    @Test
    fun testNonChronologicalSegmentProgression() {
        // Rearranged arrangement: Chorus 1 (60s-90s) -> Intro (0s-20s) -> Outro (120s-140s)
        val customOrderSegments = listOf(
            SegmentRange(startMs = 60000L, endMs = 90000L, label = "Chorus 1"),
            SegmentRange(startMs = 0L, endMs = 20000L, label = "Intro"),
            SegmentRange(startMs = 120000L, endMs = 140000L, label = "Outro")
        )

        var currentSegmentIndex = 0
        var simulatedPlaybackPosition = 60000L
        var trackEndedCalled = false
        val indexHistory = mutableListOf<Int>()

        fun onPlaybackTick(currentPosition: Long) {
            val currentSeg = customOrderSegments.getOrNull(currentSegmentIndex) ?: return
            if (currentPosition >= currentSeg.endMs) {
                if (currentSegmentIndex < customOrderSegments.size - 1) {
                    currentSegmentIndex++
                    simulatedPlaybackPosition = customOrderSegments[currentSegmentIndex].startMs
                    indexHistory.add(currentSegmentIndex)
                } else {
                    trackEndedCalled = true
                }
            }
        }

        // Start at Chorus 1
        indexHistory.add(currentSegmentIndex)
        assertEquals(0, currentSegmentIndex)
        assertEquals("Chorus 1", customOrderSegments[currentSegmentIndex].label)

        // Reach end of Chorus 1 (90s) -> leaps backward to start of Intro (0s)
        onPlaybackTick(90000L)
        assertEquals(1, currentSegmentIndex)
        assertEquals(0L, simulatedPlaybackPosition)
        assertEquals("Intro", customOrderSegments[currentSegmentIndex].label)
        assertFalse(trackEndedCalled)

        // Reach end of Intro (20s) -> leaps forward to start of Outro (120s)
        onPlaybackTick(20000L)
        assertEquals(2, currentSegmentIndex)
        assertEquals(120000L, simulatedPlaybackPosition)
        assertEquals("Outro", customOrderSegments[currentSegmentIndex].label)
        assertFalse(trackEndedCalled)

        // Reach end of Outro (140s) -> ends track
        onPlaybackTick(140000L)
        assertTrue(trackEndedCalled)

        assertEquals(listOf(0, 1, 2), indexHistory)
    }

    @Test
    fun testContiguousSegmentsDoNotSeekAndPlayThroughNaturally() {
        val segments = listOf(
            SegmentRange(startMs = 0L, endMs = 15000L, label = "Intro"),
            SegmentRange(startMs = 15000L, endMs = 45000L, label = "Verse 1"),     // Contiguous with Intro
            SegmentRange(startMs = 45000L, endMs = 75000L, label = "Chorus 1"),    // Contiguous with Verse 1
            SegmentRange(startMs = 105000L, endMs = 135000L, label = "Chorus 2")   // Gap: Verse 2 (75s-105s) skipped!
        )

        var currentSegmentIndex = 0
        var isTransitioning = false
        val seekCalls = mutableListOf<Long>()
        var trackEnded = false

        fun onTick(position: Long) {
            val currentSeg = segments.getOrNull(currentSegmentIndex) ?: return
            if (isTransitioning) {
                if (position >= currentSeg.startMs - 250L && position < currentSeg.endMs) {
                    isTransitioning = false
                }
            }

            if (!isTransitioning && position >= currentSeg.endMs) {
                var segIndex = currentSegmentIndex
                var targetSeg = segments.getOrNull(segIndex)
                while (targetSeg != null && position >= targetSeg.endMs) {
                    if (segIndex < segments.size - 1) {
                        val nextSeg = segments[segIndex + 1]
                        val isContiguous = Math.abs(targetSeg.endMs - nextSeg.startMs) <= 150L && nextSeg.startMs >= targetSeg.startMs
                        segIndex++
                        currentSegmentIndex = segIndex
                        targetSeg = nextSeg
                        if (!isContiguous) {
                            isTransitioning = true
                            seekCalls.add(nextSeg.startMs)
                            break
                        } else {
                            isTransitioning = false
                        }
                    } else {
                        trackEnded = true
                        break
                    }
                }
            }
        }

        // 1. Play within Intro
        onTick(5000L)
        assertEquals(0, currentSegmentIndex)
        assertTrue(seekCalls.isEmpty())

        // 2. Cross Intro -> Verse 1 boundary at 15050ms
        // Because Intro and Verse 1 are naturally contiguous, NO seek should be called!
        onTick(15050L)
        assertEquals(1, currentSegmentIndex)
        assertTrue("Contiguous boundary should NOT trigger seekTo", seekCalls.isEmpty())
        assertFalse(isTransitioning)

        // 3. Cross Verse 1 -> Chorus 1 boundary at 45020ms
        // Because Verse 1 and Chorus 1 are naturally contiguous, NO seek should be called!
        onTick(45020L)
        assertEquals(2, currentSegmentIndex)
        assertTrue("Contiguous boundary should NOT trigger seekTo", seekCalls.isEmpty())
        assertFalse(isTransitioning)

        // 4. Cross Chorus 1 -> Chorus 2 boundary at 75050ms
        // Because Verse 2 was skipped (75s -> 105s is a 30s gap), MUST trigger seek to 105,000ms!
        onTick(75050L)
        assertEquals(3, currentSegmentIndex)
        assertEquals(listOf(105000L), seekCalls)
        assertTrue(isTransitioning)

        // Simulate ExoPlayer arriving at 105000ms after seek
        onTick(105000L)
        assertFalse(isTransitioning)

        // 5. Reach end of Chorus 2 (135000ms, final segment)
        onTick(135000L)
        assertTrue(trackEnded)
    }

    @Test
    fun testContiguousToleranceEvaluation() {
        fun isContiguous(endMs: Long, nextStartMs: Long): Boolean {
            return Math.abs(endMs - nextStartMs) <= 150L && nextStartMs >= 0L
        }

        // Exact match (0ms gap)
        assertTrue(isContiguous(30000L, 30000L))

        // Small DSP beat alignment rounding (+25ms)
        assertTrue(isContiguous(30000L, 30025L))

        // Small overlap (-30ms)
        assertTrue(isContiguous(30030L, 30000L))

        // Large gap (e.g. 500ms or 10s skipped section)
        assertFalse(isContiguous(30000L, 30500L))
        assertFalse(isContiguous(30000L, 60000L))
    }
}
