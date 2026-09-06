package com.mp3player.playback

import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import android.media.audiofx.Equalizer

data class EqualizerBand(
    val band: Short,
    val centerFreqHz: Int,
    var level: Short,
    val minLevel: Short,
    val maxLevel: Short
)

object EqualizerManager {
    private var equalizerA: Equalizer? = null
    private var equalizerB: Equalizer? = null
    private var appContext: Context? = null
    private var lastSessionA: Int = 0
    private var lastSessionB: Int = 0

    var isEnabled: Boolean = true
        private set

    fun init(context: Context, sessionA: Int, sessionB: Int) {
        release()
        appContext = context.applicationContext
        lastSessionA = sessionA
        lastSessionB = sessionB

        try {
            // Broadcast open session so system/third-party EQ apps detect it
            if (sessionA != 0) {
                val intentA = Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                intentA.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionA)
                intentA.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                context.sendBroadcast(intentA)

                try {
                    equalizerA = Equalizer(0, sessionA).apply { enabled = isEnabled }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (sessionB != 0) {
                val intentB = Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                intentB.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionB)
                intentB.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                context.sendBroadcast(intentB)

                try {
                    equalizerB = Equalizer(0, sessionB).apply { enabled = isEnabled }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun updateSessionA(context: Context, sessionId: Int) {
        if (sessionId == 0 || sessionId == lastSessionA) return
        appContext = context.applicationContext
        try {
            bassBoostA?.release()
            virtualizerA?.release()
            equalizerA?.release()
        } catch (e: Exception) {}
        lastSessionA = sessionId

        val intent = Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
            putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
        }
        context.sendBroadcast(intent)

        try {
            equalizerA = Equalizer(0, sessionId).apply { enabled = isEnabled }
            bassBoostA = android.media.audiofx.BassBoost(0, sessionId).apply { 
                enabled = isEnabled
                if (bassStrength > 0) setStrength(bassStrength)
            }
            virtualizerA = android.media.audiofx.Virtualizer(0, sessionId).apply { 
                enabled = isEnabled 
                if (virtualizerStrength > 0) setStrength(virtualizerStrength)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun updateSessionB(context: Context, sessionId: Int) {
        if (sessionId == 0 || sessionId == lastSessionB) return
        appContext = context.applicationContext
        try {
            bassBoostB?.release()
            virtualizerB?.release()
            equalizerB?.release()
        } catch (e: Exception) {}
        lastSessionB = sessionId

        val intent = Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
            putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
        }
        context.sendBroadcast(intent)

        try {
            equalizerB = Equalizer(0, sessionId).apply { enabled = isEnabled }
            bassBoostB = android.media.audiofx.BassBoost(0, sessionId).apply { 
                enabled = isEnabled 
                if (bassStrength > 0) setStrength(bassStrength)
            }
            virtualizerB = android.media.audiofx.Virtualizer(0, sessionId).apply { 
                enabled = isEnabled 
                if (virtualizerStrength > 0) setStrength(virtualizerStrength)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun setEnabled(enabled: Boolean) {
        isEnabled = enabled
        try {
            equalizerA?.enabled = enabled
            equalizerB?.enabled = enabled
            bassBoostA?.enabled = enabled
            bassBoostB?.enabled = enabled
            virtualizerA?.enabled = enabled
            virtualizerB?.enabled = enabled
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getBands(): List<EqualizerBand> {
        val eq = equalizerA ?: equalizerB ?: return emptyList()
        return try {
            val numBands = eq.numberOfBands
            val range = eq.bandLevelRange
            val result = mutableListOf<EqualizerBand>()
            for (i in 0 until numBands) {
                val band = i.toShort()
                val freqHz = eq.getCenterFreq(band) / 1000
                val level = eq.getBandLevel(band)
                result.add(EqualizerBand(band, freqHz, level, range[0], range[1]))
            }
            result
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    fun setBandLevel(band: Short, level: Short) {
        try {
            equalizerA?.setBandLevel(band, level)
            equalizerB?.setBandLevel(band, level)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getPresets(): List<String> {
        val eq = equalizerA ?: equalizerB ?: return emptyList()
        return try {
            val numPresets = eq.numberOfPresets
            val presets = mutableListOf<String>()
            for (i in 0 until numPresets) {
                presets.add(eq.getPresetName(i.toShort()))
            }
            presets
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    fun usePreset(presetIndex: Short) {
        try {
            equalizerA?.usePreset(presetIndex)
            equalizerB?.usePreset(presetIndex)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun release() {
        val context = appContext
        if (context != null) {
            if (lastSessionA != 0) {
                try {
                    val intentA = Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
                    intentA.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, lastSessionA)
                    intentA.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                    context.sendBroadcast(intentA)
                } catch (e: Exception) { e.printStackTrace() }
            }
            if (lastSessionB != 0) {
                try {
                    val intentB = Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
                    intentB.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, lastSessionB)
                    intentB.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
                    context.sendBroadcast(intentB)
                } catch (e: Exception) { e.printStackTrace() }
            }
        }
        
        try {
            equalizerA?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            equalizerB?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        equalizerA = null
        equalizerB = null
        try { bassBoostA?.release() } catch (e: Exception) {}
        try { bassBoostB?.release() } catch (e: Exception) {}
        try { virtualizerA?.release() } catch (e: Exception) {}
        try { virtualizerB?.release() } catch (e: Exception) {}
        bassBoostA = null
        bassBoostB = null
        virtualizerA = null
        virtualizerB = null
        lastSessionA = 0
        lastSessionB = 0
        appContext = null
    }

    private var bassBoostA: android.media.audiofx.BassBoost? = null
    private var bassBoostB: android.media.audiofx.BassBoost? = null
    private var virtualizerA: android.media.audiofx.Virtualizer? = null
    private var virtualizerB: android.media.audiofx.Virtualizer? = null

    private var bassStrength: Short = 0
    private var virtualizerStrength: Short = 0

    fun getBassBoostStrength(): Short = bassStrength
    fun getVirtualizerStrength(): Short = virtualizerStrength

    fun setBassBoostStrength(strength: Short) {
        bassStrength = strength
        try {
            if (bassBoostA == null && lastSessionA != 0) {
                bassBoostA = android.media.audiofx.BassBoost(0, lastSessionA).apply { enabled = isEnabled }
            }
            if (bassBoostB == null && lastSessionB != 0) {
                bassBoostB = android.media.audiofx.BassBoost(0, lastSessionB).apply { enabled = isEnabled }
            }
            bassBoostA?.setStrength(strength)
            bassBoostB?.setStrength(strength)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun setVirtualizerStrength(strength: Short) {
        virtualizerStrength = strength
        try {
            if (virtualizerA == null && lastSessionA != 0) {
                virtualizerA = android.media.audiofx.Virtualizer(0, lastSessionA).apply { enabled = isEnabled }
            }
            if (virtualizerB == null && lastSessionB != 0) {
                virtualizerB = android.media.audiofx.Virtualizer(0, lastSessionB).apply { enabled = isEnabled }
            }
            virtualizerA?.setStrength(strength)
            virtualizerB?.setStrength(strength)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
