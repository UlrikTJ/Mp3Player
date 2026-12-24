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

    private var prefs: android.content.SharedPreferences? = null

    private fun loadSettings(context: Context) {
        appContext = context.applicationContext
        if (prefs != null) return
        val saved = context.applicationContext.getSharedPreferences("equalizer", Context.MODE_PRIVATE)
        prefs = saved
        isEnabled = saved.getBoolean("enabled", true)
        bassStrength = saved.getInt("bass", 0).toShort()
        virtualizerStrength = saved.getInt("virtualizer", 0).toShort()
        savedLevels = saved.getString("levels", null)?.split(",")?.mapNotNull { it.toShortOrNull() } ?: emptyList()
    }

    /** Applies settings that were changed from outside, by restoring a backup. */
    fun reloadSettings(context: Context) {
        prefs = null
        loadSettings(context)
        setEnabled(isEnabled)
        try {
            for (eq in listOfNotNull(equalizerA, equalizerB)) {
                savedLevels.take(eq.numberOfBands.toInt()).forEachIndexed { band, level -> eq.setBandLevel(band.toShort(), level) }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        setBassBoostStrength(bassStrength)
        setVirtualizerStrength(virtualizerStrength)
    }

    private fun announceSession(context: Context, sessionId: Int) {
        context.sendBroadcast(Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
            putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
        })
    }

    // Each effect is created on its own: devices often support only some of them
    private fun <T> createEffect(create: () -> T): T? = try {
        create()
    } catch (e: Exception) {
        e.printStackTrace()
        null
    }

    private fun createEqualizer(sessionId: Int): Equalizer? = createEffect {
        Equalizer(0, sessionId).apply {
            savedLevels.take(numberOfBands.toInt()).forEachIndexed { band, level -> setBandLevel(band.toShort(), level) }
            enabled = isEnabled
        }
    }

    private fun createBassBoost(sessionId: Int) = createEffect {
        android.media.audiofx.BassBoost(0, sessionId).apply {
            if (bassStrength > 0) setStrength(bassStrength)
            enabled = isEnabled
        }
    }

    private fun createVirtualizer(sessionId: Int) = createEffect {
        android.media.audiofx.Virtualizer(0, sessionId).apply {
            if (virtualizerStrength > 0) setStrength(virtualizerStrength)
            enabled = isEnabled
        }
    }

    private fun saveLevels() {
        savedLevels = getBands().map { it.level }
        prefs?.edit()?.putString("levels", savedLevels.joinToString(","))?.apply()
    }

    fun updateSessionA(context: Context, sessionId: Int) {
        if (sessionId == 0 || sessionId == lastSessionA) return
        loadSettings(context)
        try {
            bassBoostA?.release()
            virtualizerA?.release()
            equalizerA?.release()
        } catch (e: Exception) {}
        lastSessionA = sessionId
        announceSession(context, sessionId)
        equalizerA = createEqualizer(sessionId)
        bassBoostA = createBassBoost(sessionId)
        virtualizerA = createVirtualizer(sessionId)
    }

    fun updateSessionB(context: Context, sessionId: Int) {
        if (sessionId == 0 || sessionId == lastSessionB) return
        loadSettings(context)
        try {
            bassBoostB?.release()
            virtualizerB?.release()
            equalizerB?.release()
        } catch (e: Exception) {}
        lastSessionB = sessionId
        announceSession(context, sessionId)
        equalizerB = createEqualizer(sessionId)
        bassBoostB = createBassBoost(sessionId)
        virtualizerB = createVirtualizer(sessionId)
    }

    fun setEnabled(enabled: Boolean) {
        isEnabled = enabled
        prefs?.edit()?.putBoolean("enabled", enabled)?.apply()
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
            saveLevels()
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
            saveLevels()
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

    private var savedLevels: List<Short> = emptyList()
    private var bassStrength: Short = 0
    private var virtualizerStrength: Short = 0

    fun getBassBoostStrength(): Short = bassStrength
    fun getVirtualizerStrength(): Short = virtualizerStrength

    fun setBassBoostStrength(strength: Short) {
        bassStrength = strength
        prefs?.edit()?.putInt("bass", strength.toInt())?.apply()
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
        prefs?.edit()?.putInt("virtualizer", strength.toInt())?.apply()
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
