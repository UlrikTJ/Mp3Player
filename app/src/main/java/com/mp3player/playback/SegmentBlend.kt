package com.mp3player.playback

import kotlin.math.abs

/**
 * Lets one part of a song flow into another part that does not directly follow it.
 *
 * A second player starts silently a little before the cut, on the same song. While it is still silent it leaves
 * out exactly as much as it is behind, so its beat falls on the beat of the part that is playing, and then the
 * two are crossfaded.
 */
internal class SegmentBlend(
    val fromIndex: Int,
    /** Where the current part ends. */
    val cutMs: Long,
    /** Where the next part starts. */
    val targetMs: Long,
    currentPartMs: Long
) {
    /** Where the silent player starts, and the silence before it when the song has too little before the next part. */
    val startMs: Long = maxOf(0L, targetMs - LEAD_MS)
    val startDelayMs: Long = LEAD_MS - (targetMs - startMs)

    private val longestFadeMs = minOf(FADE_MS, currentPartMs / 3).coerceAtLeast(1)
    private val recentDelays = ArrayDeque<Double>()
    private var measureFromMs = Long.MAX_VALUE
    private var hasSkipped = false
    private var isExact = false

    var started = false
        private set
    var fadeMs = 0L
        private set
    val isFading: Boolean get() = fadeMs > 0

    /** Slightly late on purpose: a part that is behind can catch up, one that is ahead cannot wait. */
    fun shouldStart(outgoingMs: Double): Boolean = !started && outgoingMs >= cutMs - LEAD_MS + START_MARGIN_MS

    fun onStarted(nowMs: Long) {
        started = true
        measureFromMs = nowMs + SETTLE_MS
    }

    /** [exact] tells whether the positions were counted or only estimated. */
    fun addSample(nowMs: Long, outgoingMs: Double, incomingMs: Double, exact: Boolean) {
        if (nowMs < measureFromMs) return
        if (exact != isExact) recentDelays.clear()
        isExact = exact
        recentDelays.addLast((outgoingMs - cutMs) - (incomingMs - targetMs))
        if (recentDelays.size > SAMPLES) recentDelays.removeFirst()
    }

    /** How far the incoming part is behind the beat (negative: ahead), or null while that is unknown. */
    val behindMs: Double? get() = if (recentDelays.size < SAMPLES) null else recentDelays.sorted()[SAMPLES / 2]

    /** What the incoming part has to leave out to be in step. Returned once, and only if it can still take effect. */
    fun takeSkipMs(outgoingMs: Double): Double? {
        val behind = behindMs ?: return null
        val timeLeft = cutMs - longestFadeMs - outgoingMs
        if (hasSkipped || behind < IN_STEP_MS || timeLeft < SKIP_TAKES_EFFECT_MS) return null
        hasSkipped = true
        return behind
    }

    /**
     * Starts the fade when it is time. Parts that are in step may sound together for a while; otherwise two
     * beats would be heard, so the change is kept short. The fade ends exactly at the cut, which gives the next
     * part full volume on its first beat.
     */
    fun startFadeIfDue(outgoingMs: Double): Boolean {
        val inStep = isExact && behindMs?.let { abs(it) <= CLOSE_MS } == true
        val fade = if (inStep) longestFadeMs else minOf(SHORT_FADE_MS, longestFadeMs)
        if (outgoingMs < cutMs - fade) return false
        fadeMs = fade
        return true
    }

    /** True when the next part is nowhere near ready at the cut, so a plain jump is the better choice. */
    fun isTooLate(outgoingMs: Double): Boolean =
        !isFading && outgoingMs >= cutMs - SHORT_FADE_MS && behindMs.let { it == null || abs(it) > MAX_BEHIND_MS }

    /** 0 at the start of the fade, 1 at the cut. */
    fun fadeRatio(outgoingMs: Double): Float =
        if (!isFading) 0f else (1.0 - (cutMs - outgoingMs) / fadeMs).toFloat().coerceIn(0f, 1f)

    companion object {
        const val LEAD_MS = 2500L
        const val FADE_MS = 400L
        const val SHORT_FADE_MS = 60L
        const val START_MARGIN_MS = 80L
        const val SETTLE_MS = 200L
        const val SAMPLES = 15
        const val IN_STEP_MS = 2.0
        const val CLOSE_MS = 12.0
        const val MAX_BEHIND_MS = 250.0

        /** Audio that is already buffered still plays before a skip is heard: up to 750 ms, plus time to measure. */
        const val SKIP_TAKES_EFFECT_MS = 1000L

        /** Parts that already follow each other in the song need no transition at all. */
        fun isContiguous(current: SegmentRange, next: SegmentRange): Boolean =
            abs(current.endMs - next.startMs) <= 150L && next.startMs >= current.startMs
    }
}
