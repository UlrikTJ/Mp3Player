package com.mp3player.playback

import android.content.Context
import android.media.AudioTrack
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.lang.reflect.Field
import java.nio.ByteBuffer

/**
 * Audio output of one player that knows to the sample which moment of the song it is playing.
 *
 * ExoPlayer's own position is an estimate that can be tens of milliseconds off after a player starts, by a
 * different amount every time. That is fine for a progress bar, but audible when two players must share a beat.
 * Counting the samples the system has taken from each player gives their exact distance.
 */
internal class PreciseAudioOutput(context: Context) : DefaultRenderersFactory(context) {

    private val skipper = SampleSkipper()

    @Volatile private var sink: CountingSink? = null

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
        val output = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessorChain(SkippingChain(skipper))
            .build()
        return CountingSink(output).also { sink = it }
    }

    /** The exact position in the song, or null while nothing is playing or it cannot be determined. */
    fun positionMs(): Double? = sink?.positionMs()

    /** Leaves out the next [ms] of the song, without the interruption a seek would cause. */
    fun skip(ms: Double) = skipper.skip(ms)

    /** Plays this much silence before the song, whenever playback starts at a new place. */
    fun setStartDelay(ms: Long) {
        skipper.startDelayMs = ms
    }

    private inner class CountingSink(private val output: DefaultAudioSink) : ForwardingAudioSink(output) {
        private var encoderDelayUs = 0L
        private var delayIsRemoved = false
        @Volatile private var firstSampleUs = C.TIME_UNSET

        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            super.configure(inputFormat, specifiedBufferSize, outputChannels)
            encoderDelayUs = if (inputFormat.sampleRate > 0) inputFormat.encoderDelay * 1_000_000L / inputFormat.sampleRate else 0L
            delayIsRemoved = true // only for the first samples after this call, so not after a later seek
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (firstSampleUs == C.TIME_UNSET) {
                firstSampleUs = presentationTimeUs - RENDERER_OFFSET_US - (if (delayIsRemoved) 0L else encoderDelayUs)
                delayIsRemoved = false
            }
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }

        override fun flush() {
            firstSampleUs = C.TIME_UNSET
            super.flush()
        }

        override fun reset() {
            firstSampleUs = C.TIME_UNSET
            super.reset()
        }

        fun positionMs(): Double? {
            val first = firstSampleUs
            if (first == C.TIME_UNSET) return null
            return try {
                val track = audioTrackField?.get(output) as? AudioTrack ?: return null
                val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (played == 0L) null else first / 1000.0 + (played + skipper.offsetAt(played)) * 1000.0 / track.sampleRate
            } catch (e: Exception) {
                null // the track was released in the meantime
            }
        }
    }

    /** Tells the player about skipped samples, so its own position stays right as well. */
    private class SkippingChain(private val skipper: SampleSkipper) : DefaultAudioSink.AudioProcessorChain {
        private val standard = DefaultAudioSink.DefaultAudioProcessorChain(skipper)
        override fun getAudioProcessors(): Array<AudioProcessor> = standard.audioProcessors
        override fun applyPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) =
            standard.applyPlaybackParameters(playbackParameters)
        override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = standard.applySkipSilenceEnabled(skipSilenceEnabled)
        override fun getMediaDuration(playoutDuration: Long) = standard.getMediaDuration(playoutDuration)
        override fun getSkippedOutputFrameCount() = standard.skippedOutputFrameCount + skipper.offsetAt(Long.MAX_VALUE)
    }

    companion object {
        /** ExoPlayer adds this to the timestamps of whatever is first in its playlist. */
        private const val RENDERER_OFFSET_US = 1_000_000_000_000L

        // The library offers no access to its AudioTrack. If an update renames the field, blends get less exact.
        internal val audioTrackField: Field? = try {
            DefaultAudioSink::class.java.getDeclaredField("audioTrack").apply { isAccessible = true }
        } catch (e: ReflectiveOperationException) {
            null
        }
    }
}

/** Passes audio through unchanged, except for samples it was asked to leave out and silence it was asked to add. */
internal class SampleSkipper : BaseAudioProcessor() {
    private class Skip(val afterFrame: Long, val frames: Long)

    @Volatile private var requestedMs = 0.0
    @Volatile private var done: Skip? = null
    @Volatile private var delayFrames = 0L
    private var delayFramesLeft = 0L
    private var framesToSkip = 0L
    private var framesPassed = 0L
    private var hasBegun = false

    @Volatile var startDelayMs = 0L

    fun skip(ms: Double) {
        requestedMs = ms
    }

    /** How far the song is ahead of the number of samples played, by the time [playedFrames] were played. */
    fun offsetAt(playedFrames: Long): Long = (done?.takeIf { playedFrames >= it.afterFrame }?.frames ?: 0L) - delayFrames

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat) = inputAudioFormat

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frameSize = inputAudioFormat.bytesPerFrame
        if (!hasBegun) {
            hasBegun = true
            delayFrames = startDelayMs * inputAudioFormat.sampleRate / 1000
            delayFramesLeft = delayFrames
        }
        if (requestedMs > 0.0) {
            framesToSkip = Math.round(requestedMs * inputAudioFormat.sampleRate / 1000.0)
            requestedMs = 0.0
        }
        if (delayFramesLeft > 0) {
            val shorter = minOf(framesToSkip, delayFramesLeft) // leaving out silence is as good as leaving out music
            framesToSkip -= shorter
            delayFramesLeft -= shorter
            delayFrames -= shorter
            val frames = minOf(delayFramesLeft, SILENCE_FRAMES)
            if (frames > 0) {
                delayFramesLeft -= frames
                framesPassed += frames
                val size = (frames * frameSize).toInt()
                replaceOutputBuffer(size).put(ByteArray(size)).flip()
                return // the input is offered again
            }
        }
        if (framesToSkip > 0) {
            val frames = minOf(framesToSkip, (inputBuffer.remaining() / frameSize).toLong())
            inputBuffer.position(inputBuffer.position() + (frames * frameSize).toInt())
            framesToSkip -= frames
            done = Skip(done?.afterFrame ?: framesPassed, (done?.frames ?: 0L) + frames)
        }
        val size = inputBuffer.remaining()
        if (size == 0) return
        framesPassed += size / frameSize
        replaceOutputBuffer(size).put(inputBuffer).flip()
    }

    override fun onFlush() = clear()

    override fun onReset() = clear()

    private fun clear() {
        requestedMs = 0.0
        framesToSkip = 0
        framesPassed = 0
        delayFrames = 0
        delayFramesLeft = 0
        hasBegun = false
        done = null
    }

    private companion object {
        const val SILENCE_FRAMES = 1024L
    }
}
