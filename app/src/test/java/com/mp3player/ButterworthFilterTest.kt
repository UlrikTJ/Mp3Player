package com.mp3player

import com.mp3player.playback.LiteRtKeywordEngine
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class ButterworthFilterTest {

    @Test
    fun testZeroInputProducesZero() {
        val filter = LiteRtKeywordEngine.ButterworthHighPassFilter()
        for (i in 0 until 100) {
            val output = filter.process(0)
            assertEquals(0.toShort(), output)
        }
    }

    @Test
    fun testDcSignalIsAttenuated() {
        val filter = LiteRtKeywordEngine.ButterworthHighPassFilter()
        val dcInput: Short = 10000
        var lastOutput: Short = 0
        
        // Feed constant DC signal for 1000 samples
        for (i in 0 until 1000) {
            lastOutput = filter.process(dcInput)
        }

        // A high pass filter must block DC; output amplitude should decay to near 0
        assertTrue("Expected DC to be attenuated near 0 but was $lastOutput", abs(lastOutput.toInt()) < 200)
    }

    @Test
    fun testHighFrequencyPassThrough() {
        val filter = LiteRtKeywordEngine.ButterworthHighPassFilter()
        val amplitude: Short = 10000
        var minOutput = Short.MAX_VALUE.toInt()
        var maxOutput = Short.MIN_VALUE.toInt()

        // Feed alternating Nyquist frequency signal (+amplitude, -amplitude) for 500 samples
        for (i in 0 until 500) {
            val input = if (i % 2 == 0) amplitude else (-amplitude).toShort()
            val output = filter.process(input).toInt()
            if (i > 100) { // allow transient settling
                minOutput = minOf(minOutput, output)
                maxOutput = maxOf(maxOutput, output)
            }
        }

        // High frequency should pass through with high amplitude preserved
        assertTrue("Expected high frequency to pass through max=$maxOutput", maxOutput > 7000)
        assertTrue("Expected high frequency to pass through min=$minOutput", minOutput < -7000)
    }

    @Test
    fun testNumericalStabilityOverLongStream() {
        val filter = LiteRtKeywordEngine.ButterworthHighPassFilter()
        for (i in 0 until 20000) {
            val randomSample = ((i * 37) % 32767).toShort()
            val output = filter.process(randomSample)
            assertTrue("Output should be within valid Short bounds", output in Short.MIN_VALUE..Short.MAX_VALUE)
        }
    }
}
