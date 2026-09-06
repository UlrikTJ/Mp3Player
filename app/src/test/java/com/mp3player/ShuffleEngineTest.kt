package com.mp3player

import com.mp3player.data.dao.SongStats
import com.mp3player.data.entity.SongEntity
import com.mp3player.playback.ShuffleEngine
import org.junit.Assert.*
import org.junit.Test

class ShuffleEngineTest {

    @Test
    fun testCooldownFormulaEvaluation() {
        assertEquals(0, ShuffleEngine.evaluateCooldownFormula("n/3", 0))
        assertEquals(0, ShuffleEngine.evaluateCooldownFormula("n/3", 1))
        assertEquals(4, ShuffleEngine.evaluateCooldownFormula("n/3", 10))
        assertEquals(5, ShuffleEngine.evaluateCooldownFormula("n/2", 10))
        assertEquals(9, ShuffleEngine.evaluateCooldownFormula("n-1", 10))
        assertEquals(6, ShuffleEngine.evaluateCooldownFormula("3*log(n)", 100))
        assertEquals(4, ShuffleEngine.evaluateCooldownFormula("invalid_formula_xyz", 10))
    }

    @Test
    fun testEmptyAndSingleSongSelection() {
        assertNull(ShuffleEngine.selectNextSong(emptyList(), emptyMap(), emptyList()))
        val singleSong = SongEntity(
            id = 1,
            title = "Solo Track",
            artist = "Artist",
            album = "Album",
            filePath = "/path/1.mp3",
            artworkPath = null,
            durationMs = 180000L,
            source = "LOCAL",
            youtubeVideoId = null
        )
        val selected = ShuffleEngine.selectNextSong(listOf(singleSong), emptyMap(), emptyList())
        assertEquals(singleSong, selected)
    }

    @Test
    fun testCooldownExcludesRecentHistory() {
        val song1 = SongEntity(id = 1, title = "Track 1", artist = "Artist", album = "Album", filePath = "/1.mp3", artworkPath = null, durationMs = 100000L, source = "LOCAL", youtubeVideoId = null)
        val song2 = SongEntity(id = 2, title = "Track 2", artist = "Artist", album = "Album", filePath = "/2.mp3", artworkPath = null, durationMs = 100000L, source = "LOCAL", youtubeVideoId = null)
        val song3 = SongEntity(id = 3, title = "Track 3", artist = "Artist", album = "Album", filePath = "/3.mp3", artworkPath = null, durationMs = 100000L, source = "LOCAL", youtubeVideoId = null)
        val song4 = SongEntity(id = 4, title = "Track 4", artist = "Artist", album = "Album", filePath = "/4.mp3", artworkPath = null, durationMs = 100000L, source = "LOCAL", youtubeVideoId = null)
        val songs = listOf(song1, song2, song3, song4)
        val history = listOf(song1.id, song2.id, song3.id)
        val selected = ShuffleEngine.selectNextSong(
            songs = songs,
            statsMap = emptyMap(),
            history = history,
            cooldownFormula = "n-1"
        )
        assertNotNull(selected)
        assertEquals(song4.id, selected?.id)
    }

    @Test
    fun testSkipPenaltyAndKeeperBonusInfluence() {
        val normalSong = SongEntity(id = 1, title = "Normal", artist = "A", album = "Alb", filePath = "/1.mp3", artworkPath = null, durationMs = 100000L, baseWeight = 1.0f, source = "LOCAL", youtubeVideoId = null)
        val keeperSong = SongEntity(id = 2, title = "Keeper", artist = "B", album = "Alb", filePath = "/2.mp3", artworkPath = null, durationMs = 100000L, baseWeight = 1.0f, source = "LOCAL", youtubeVideoId = null)

        val statsMap = mapOf(
            keeperSong.id to SongStats(
                songId = keeperSong.id,
                title = "Keeper",
                artist = "B",
                baseWeight = 1.0f,
                playCount = 10,
                skipCount = 1,
                keeperCount = 50
            )
        )

        var keeperChosenCount = 0
        for (i in 0 until 100) {
            val pick = ShuffleEngine.selectNextSong(
                songs = listOf(normalSong, keeperSong),
                statsMap = statsMap,
                history = emptyList(),
                cooldownFormula = "0",
                useKeeperBonus = true
            )
            if (pick?.id == keeperSong.id) keeperChosenCount++
        }

        assertTrue("Keeper should be chosen majority of time, got $keeperChosenCount/100", keeperChosenCount > 60)
    }
}
