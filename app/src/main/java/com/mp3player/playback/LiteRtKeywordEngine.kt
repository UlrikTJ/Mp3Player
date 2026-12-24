package com.mp3player.playback

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.tensorflow.lite.Interpreter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Offline Keyword Spotting Engine powered by Google LiteRT (TensorFlow Lite successor).
 * Uses Google's Speech Commands conv_actions model recognizing "go", "stop", "right", "left".
 * Features hardware Acoustic Echo Cancellation (AEC) to eliminate speaker feedback.
 */
class LiteRtKeywordEngine(
    private val context: Context,
    private val onCommandDetected: (VoiceCommand) -> Unit
) {
    companion object {
        private const val TAG = "LiteRtKeywordEngine"
        private const val SAMPLE_RATE = 16000
        private const val MODEL_FILENAME = "speech_commands.tflite"
        private const val LABELS_FILENAME = "speech_commands_labels.txt"
        private const val CONFIDENCE_THRESHOLD = 0.65f
        private const val COOLDOWN_MS = 1500L
    }

    private var interpreter: Interpreter? = null
    private var labels = listOf<String>()
    @Volatile
    private var isListening = false
    private var audioRecord: AudioRecord? = null
    private var isReleased = false
    private var acousticEchoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var workerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastTriggerTime = 0L
    private var lastDebugLogTime = 0L

    // Pre-allocated direct native ByteBuffers (reused every 200ms)
    private val inputBuffer: ByteBuffer = ByteBuffer.allocateDirect(16000 * 4).apply {
        order(ByteOrder.nativeOrder())
    }
    private val sampleRateBuffer: ByteBuffer = ByteBuffer.allocateDirect(4).apply {
        order(ByteOrder.nativeOrder())
        asIntBuffer().put(SAMPLE_RATE)
    }

    init {
        loadModelAndLabels()
    }

    private fun loadModelAndLabels() {
        try {
            val assetManager = context.assets
            assetManager.open(LABELS_FILENAME).bufferedReader().useLines { lines ->
                labels = lines.toList()
            }

            val fileDescriptor = assetManager.openFd(MODEL_FILENAME)
            val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
            val fileChannel = inputStream.channel
            val startOffset = fileDescriptor.startOffset
            val declaredLength = fileDescriptor.declaredLength
            val modelBuffer = fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)

            interpreter = Interpreter(modelBuffer)
            Log.i(TAG, "LiteRT Speech Commands Model successfully loaded. Labels: $labels")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load LiteRT Speech Commands model: ${e.message}", e)
        }
    }

    fun startListening() {
        if (isListening) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Cannot start listening: RECORD_AUDIO permission not granted.")
            return
        }

        try {
            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(SAMPLE_RATE * 2)

            // Use VOICE_COMMUNICATION source which engages Android OS VoIP pipeline with hardware Acoustic Echo Cancellation
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufferSize
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                try { audioRecord?.release() } catch (e: Exception) {}
                // Fallback to VOICE_RECOGNITION if VOICE_COMMUNICATION fails on specific hardware
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufferSize
                )
            }

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                try { audioRecord?.release() } catch (e: Exception) {}
                audioRecord = null
                Log.e(TAG, "AudioRecord failed to initialize.")
                return
            }

            // Enable Hardware Acoustic Echo Cancellation (AEC) to cancel speaker output from microphone input
            val sessionId = audioRecord?.audioSessionId ?: 0
            if (sessionId != 0) {
                if (AcousticEchoCanceler.isAvailable()) {
                    try {
                        acousticEchoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                            enabled = true
                        }
                        Log.d(TAG, "Hardware AcousticEchoCanceler enabled.")
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to enable AcousticEchoCanceler: ${e.message}")
                    }
                }
                if (NoiseSuppressor.isAvailable()) {
                    try {
                        noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                            enabled = true
                        }
                        Log.d(TAG, "Hardware NoiseSuppressor enabled.")
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to enable NoiseSuppressor: ${e.message}")
                    }
                }
            }

            audioRecord?.startRecording()
            isListening = true

            // Acquire a partial wake lock with a 10-minute timeout so the CPU stays on
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Mp3Player::VoiceCommandWakeLock"
                ).apply { acquire(10 * 60 * 1000L) }
                Log.d(TAG, "PARTIAL_WAKE_LOCK acquired for voice control (10m timeout).")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire wake lock: ${e.message}")
            }

            val record = audioRecord ?: return
            val effects = listOfNotNull(acousticEchoCanceler, noiseSuppressor)
            val previousWorker = workerJob
            workerJob = CoroutineScope(Dispatchers.IO).launch {
                // The worker owns the recorder: releasing it from another thread during read() crashes natively
                try {
                    previousWorker?.join()
                    processAudioStream(record)
                } finally {
                    effects.forEach { effect -> try { effect.release() } catch (e: Exception) {} }
                    try { record.stop() } catch (e: Exception) {}
                    record.release()
                    if (audioRecord === record) isListening = false // allows a restart after a read error
                }
            }
            Log.d(TAG, "LiteRtKeywordEngine started listening with AEC.")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting LiteRtKeywordEngine: ${e.message}", e)
            stopListening()
        }
    }

    fun stopListening() {
        isListening = false

        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            wakeLock = null
            Log.d(TAG, "PARTIAL_WAKE_LOCK released.")
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing wake lock: ${e.message}")
        }
        acousticEchoCanceler = null
        noiseSuppressor = null
        val worker = workerJob
        if (worker == null || worker.isCompleted) {
            try { audioRecord?.release() } catch (e: Exception) {}
        } else {
            worker.cancel()
        }
        audioRecord = null
        Log.d(TAG, "LiteRtKeywordEngine stopped listening.")
    }

    private suspend fun processAudioStream(record: AudioRecord) {
        val samplesPerSec = SAMPLE_RATE
        val strideSamples = (SAMPLE_RATE * 0.20).toInt() // 200ms stride = 3200 samples
        val audioWindow = ShortArray(samplesPerSec) // 1 second sliding buffer
        val tempBuffer = ShortArray(strideSamples)
        val hpf = ButterworthHighPassFilter()

        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val readCount = record.read(tempBuffer, 0, strideSamples)
            if (readCount < 0) {
                Log.e(TAG, "AudioRecord read error: $readCount")
                break
            }
            if (readCount == 0) continue

            // Apply 4th-order Butterworth High-Pass Filter (fc = 150Hz) to cut wind rumble
            for (i in 0 until readCount) {
                tempBuffer[i] = hpf.process(tempBuffer[i])
            }

            // Shift sliding 1s window
            System.arraycopy(audioWindow, strideSamples, audioWindow, 0, samplesPerSec - strideSamples)
            System.arraycopy(tempBuffer, 0, audioWindow, samplesPerSec - strideSamples, strideSamples)

            val now = SystemClock.elapsedRealtime()
            if (now - lastTriggerTime < COOLDOWN_MS) continue

            // Reuse pre-allocated float buffer for model input (16000 float samples normalized)
            inputBuffer.rewind()
            val floatBuffer = inputBuffer.asFloatBuffer()
            for (sample in audioWindow) {
                floatBuffer.put(sample / 32768.0f)
            }

            // Reuse pre-allocated INT32 sample rate buffer
            sampleRateBuffer.rewind()

            val inputs = arrayOf<Any>(inputBuffer, sampleRateBuffer)
            val outputs = mutableMapOf<Int, Any>()
            val outputScores = Array(1) { FloatArray(labels.size.coerceAtLeast(12)) }
            outputs[0] = outputScores

                val interp = interpreter ?: continue
                try {
                    interp.runForMultipleInputsOutputs(inputs, outputs)
                    val probabilities = outputScores[0]

                    // ── Diagnostic: dump full probability distribution every ~2s ──
                    val debugInterval = 2000L
                    if (now - lastDebugLogTime >= debugInterval) {
                        lastDebugLogTime = now
                        val sb = StringBuilder("LiteRT scores (${probabilities.size} outputs, ${labels.size} labels):")
                        for (i in probabilities.indices) {
                            val lbl = if (i < labels.size) labels[i] else "?idx$i"
                            sb.append(" [$lbl=${String.format("%.3f", probabilities[i])}]")
                        }
                        Log.d(TAG, sb.toString())
                    }

                    var bestLabel: String? = null
                    var maxProb = 0.0f

                    for (i in probabilities.indices) {
                        if (i < labels.size) {
                            val label = labels[i]
                            if (label == "go" || label == "stop" || label == "right" || label == "left" || label == "up") {
                                if (probabilities[i] > maxProb) {
                                    maxProb = probabilities[i]
                                    bestLabel = label
                                }
                            }
                        }
                    }

                    if (bestLabel != null) {
                        val requiredThreshold = 0.50f

                        val silenceIdx = labels.indexOf("_silence_")
                        val silenceScore = if (silenceIdx != -1 && silenceIdx < probabilities.size) probabilities[silenceIdx] else 0f

                        val unknownIdx = labels.indexOf("_unknown_")
                        val unknownScore = if (unknownIdx != -1 && unknownIdx < probabilities.size) probabilities[unknownIdx] else 0f

                        if (maxProb >= requiredThreshold && maxProb > silenceScore && maxProb > unknownScore) {
                            val command = when (bestLabel) {
                                "go" -> VoiceCommand.PLAY
                                "stop", "up" -> VoiceCommand.PAUSE
                                "right" -> VoiceCommand.SKIP
                                "left" -> VoiceCommand.PREVIOUS
                                else -> VoiceCommand.UNKNOWN
                            }

                            if (command != VoiceCommand.UNKNOWN) {
                                lastTriggerTime = now
                                Log.i(TAG, "LiteRT Keyword Detected: $bestLabel -> $command (Confidence: ${(maxProb * 100).toInt()}%, threshold: ${(requiredThreshold * 100).toInt()}%)")
                                onCommandDetected(command)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error during LiteRT inference: ${e.message}")
                }
            }
        }

    fun release() {
        if (isReleased) return
        isReleased = true
        val worker = workerJob
        stopListening()
        // Close the model only once the worker can no longer be running inference on it
        CoroutineScope(Dispatchers.IO).launch {
            worker?.join()
            interpreter?.close()
            interpreter = null
        }
    }

    /**
     * 4th-order Butterworth High-Pass Filter (fc = 150 Hz, fs = 16000 Hz).
     * Attenuates low-frequency wind rumble (<150 Hz) by -24 dB/octave.
     */
    internal class ButterworthHighPassFilter {
        private val b01 = 0.977111f
        private val b11 = -1.954222f
        private val b21 = 0.977111f
        private val a11 = -1.952525f
        private val a21 = 0.955921f

        private val b02 = 0.947579f
        private val b12 = -1.895159f
        private val b22 = 0.947579f
        private val a12 = -1.893512f
        private val a22 = 0.896805f

        private var w11 = 0f
        private var w21 = 0f
        private var w12 = 0f
        private var w22 = 0f

        fun process(sample: Short): Short {
            val s = sample / 32768.0f

            val w1 = s - a11 * w11 - a21 * w21
            val y1 = b01 * w1 + b11 * w11 + b21 * w21
            w21 = w11
            w11 = w1

            val w2 = y1 - a12 * w12 - a22 * w22
            val y2 = b02 * w2 + b12 * w12 + b22 * w22
            w22 = w12
            w12 = w2

            val clamped = y2.coerceIn(-1.0f, 1.0f)
            return (clamped * 32767.0f).toInt().toShort()
        }
    }
}
