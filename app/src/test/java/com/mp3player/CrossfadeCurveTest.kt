package com.mp3player

import com.mp3player.playback.CrossfadePlayerManager
import org.junit.Assert.*
import org.junit.Test

class CrossfadeCurveTest {

    @Test
    fun testBoundaryConditions() {
        // At start of crossfade: incoming is silent, outgoing is full volume
        assertEquals(0.0f, CrossfadePlayerManager.equalPowerFadeIn(0.0f), 0.001f)
        assertEquals(1.0f, CrossfadePlayerManager.equalPowerFadeOut(0.0f), 0.001f)

        // At end of crossfade: incoming is full volume, outgoing is silent
        assertEquals(1.0f, CrossfadePlayerManager.equalPowerFadeIn(1.0f), 0.001f)
        assertEquals(0.0f, CrossfadePlayerManager.equalPowerFadeOut(1.0f), 0.001f)
    }

    @Test
    fun testMidpointEqualPower() {
        val inVol = CrossfadePlayerManager.equalPowerFadeIn(0.5f)
        val outVol = CrossfadePlayerManager.equalPowerFadeOut(0.5f)

        // At midpoint, both channels should be ~0.7071 (sqrt(0.5))
        val expected = kotlin.math.sqrt(0.5).toFloat()
        assertEquals(expected, inVol, 0.005f)
        assertEquals(expected, outVol, 0.005f)

        // Sum of powers (Vin^2 + Vout^2) must equal 1.0 (0 dB power dip)
        val totalPower = (inVol * inVol) + (outVol * outVol)
        assertEquals(1.0f, totalPower, 0.001f)
    }

    @Test
    fun testEqualPowerAcrossEntireTransition() {
        // Sample across 100 steps from 0.0 to 1.0
        for (step in 0..100) {
            val ratio = step / 100.0f
            val inVol = CrossfadePlayerManager.equalPowerFadeIn(ratio)
            val outVol = CrossfadePlayerManager.equalPowerFadeOut(ratio)

            val totalPower = (inVol * inVol) + (outVol * outVol)
            assertEquals(1.0f, totalPower, 0.002f)
        }
    }

    @Test
    fun testClampingOutsideUnitInterval() {
        assertEquals(0.0f, CrossfadePlayerManager.equalPowerFadeIn(-0.5f), 0.001f)
        assertEquals(1.0f, CrossfadePlayerManager.equalPowerFadeOut(-0.5f), 0.001f)

        assertEquals(1.0f, CrossfadePlayerManager.equalPowerFadeIn(1.5f), 0.001f)
        assertEquals(0.0f, CrossfadePlayerManager.equalPowerFadeOut(1.5f), 0.001f)
    }
}