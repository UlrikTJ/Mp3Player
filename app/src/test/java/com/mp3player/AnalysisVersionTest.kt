package com.mp3player

import com.mp3player.ui.viewmodel.MusicViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisVersionTest {

    @Test
    fun olderAnalysesAreOfferedAnUpdate() {
        listOf("gpu_hdemucs_ecapa", "gpu_hdemucs_ecapa_v3", "cpu_laplacian_spectral", "cpu_laplacian_spectral_v3", null)
            .forEach { assertTrue("$it", MusicViewModel.isOutdatedAnalysis(it)) }
    }

    @Test
    fun currentNewerAndEstimatedSectionsAreNot() {
        val newer = "cpu_laplacian_spectral_v${MusicViewModel.CURRENT_ALGORITHM_VERSION + 1}"
        listOf(MusicViewModel.TIER_GPU_LATEST, MusicViewModel.TIER_CPU_LATEST, newer, "procedural_fallback")
            .forEach { assertFalse(it, MusicViewModel.isOutdatedAnalysis(it)) }
    }
}
