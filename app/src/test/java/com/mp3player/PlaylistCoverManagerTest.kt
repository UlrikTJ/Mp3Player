package com.mp3player

import com.mp3player.data.dao.SongStats
import com.mp3player.data.entity.SongEntity
import com.mp3player.util.PlaylistCoverManager
import org.junit.Assert.*
import org.junit.Test

class PlaylistCoverManagerTest {

    private fun createSong(id: Int, title: String, artwork: String? = null, filePath: String = "/storage/$id.mp3"): SongEntity {
        return SongEntity(
            id = id,
            title = title,
            artist = "Artist",
            album = "Album",
            filePath = filePath,
            artworkPath = artwork,
            durationMs = 180000L,
            source = "LOCAL",
            youtubeVideoId = null
        )
    }

    private fun createStat(songId: Int, plays: Int): SongStats {
        return SongStats(
            songId = songId,
            title = "Title $songId",
            artist = "Artist",
            baseWeight = 1.0f,
            playCount = plays,
            skipCount = 0,
            keeperCount = 0
        )
    }

    @Test
    fun testEmptySongsReturnEmptyHash() {
        val hash = PlaylistCoverManager.computeCoverHash(emptyList(), emptyList())
        assertEquals("", hash)
    }

    @Test
    fun testTop9SongsPreservedWhenSharingArtwork() {
        // 12 songs, top 5 all share the same album art "albumA.jpg"
        val songs = (1..12).map { id ->
            val art = if (id <= 5) "albumA.jpg" else "album$id.jpg"
            createSong(id, "Song $id", art)
        }
        val stats = (1..12).map { id ->
            createStat(id, plays = 100 - id)
        }

        val hash = PlaylistCoverManager.computeCoverHash(songs, stats)
        val tokens = hash.split("|")
        assertEquals("Must contain exactly 9 song tokens", 9, tokens.size)

        // Ensure all top 5 songs with albumA.jpg are present and NOT collapsed
        for (i in 0 until 5) {
            assertTrue("Token $i should belong to song ${i + 1}", tokens[i].startsWith("${i + 1}_"))
            assertTrue("Token $i should have art albumA.jpg", tokens[i].endsWith("albumA.jpg"))
        }

        // Songs 6 to 9 should be tokens 5 to 8
        for (i in 5 until 9) {
            val expectedSongId = i + 1
            assertTrue("Token $i should belong to song $expectedSongId", tokens[i].startsWith("${expectedSongId}_"))
            assertTrue("Token $i should have art album$expectedSongId.jpg", tokens[i].endsWith("album$expectedSongId.jpg"))
        }

        // Song 10, 11, 12 should NOT be in the top 9
        assertFalse("Song 10 must not be in top 9", tokens.any { it.startsWith("10_") })
        assertFalse("Song 11 must not be in top 9", tokens.any { it.startsWith("11_") })
    }

    @Test
    fun testPlayCountIncrementInvalidatesHash() {
        val songs = (1..9).map { id -> createSong(id, "Song $id", "art$id.png") }
        val initialStats = (1..9).map { id -> createStat(id, plays = 10) }

        val initialHash = PlaylistCoverManager.computeCoverHash(songs, initialStats)

        // Increment play count of song 1
        val updatedStats = initialStats.map { stat ->
            if (stat.songId == 1) stat.copy(playCount = 11) else stat
        }
        val updatedHash = PlaylistCoverManager.computeCoverHash(songs, updatedStats)

        assertNotEquals("Hash must change when play count changes", initialHash, updatedHash)
    }

    @Test
    fun testSongOvertakingTop9InvalidatesHash() {
        val songs = (1..10).map { id -> createSong(id, "Song $id", "art$id.png") }
        // Songs 1..9 have 10 plays, song 10 has 5 plays
        val initialStats = (1..10).map { id ->
            createStat(id, plays = if (id == 10) 5 else 10)
        }
        val initialHash = PlaylistCoverManager.computeCoverHash(songs, initialStats)
        val initialTokens = initialHash.split("|")
        assertFalse("Song 10 should not be in initial top 9", initialTokens.any { it.startsWith("10_") })

        // Song 10 gets played to 20 plays, enters top 9
        val updatedStats = initialStats.map { stat ->
            if (stat.songId == 10) stat.copy(playCount = 20) else stat
        }
        val updatedHash = PlaylistCoverManager.computeCoverHash(songs, updatedStats)
        val updatedTokens = updatedHash.split("|")

        assertNotEquals(initialHash, updatedHash)
        assertTrue("Updated hash must now include song 10", updatedTokens.any { it.startsWith("10_20_") })
    }

    @Test
    fun testOutsiderSongPlayDoesNotInvalidateTop9Hash() {
        val songs = (1..12).map { id -> createSong(id, "Song $id", "art$id.png") }
        // Songs 1..9 have 50 plays, Song 10 has 5 plays, Song 11 has 2 plays
        val stats1 = (1..12).map { id ->
            createStat(id, plays = if (id <= 9) 50 else (13 - id))
        }
        val hash1 = PlaylistCoverManager.computeCoverHash(songs, stats1)

        // Song 11 goes from 2 to 3 plays (still well below 50)
        val stats2 = stats1.map { stat ->
            if (stat.songId == 11) stat.copy(playCount = 3) else stat
        }
        val hash2 = PlaylistCoverManager.computeCoverHash(songs, stats2)

        assertEquals("Hash should not change if an outsider changes play count without entering top 9", hash1, hash2)
    }

    @Test
    fun testArtworkFallbackToFilePath() {
        val songWithoutArt = createSong(id = 1, title = "No Art Song", artwork = null, filePath = "/music/rock.mp3")
        val hash = PlaylistCoverManager.computeCoverHash(listOf(songWithoutArt), listOf(createStat(1, 5)))
        assertTrue("Hash should fallback to filePath when artworkPath is null", hash.contains("/music/rock.mp3"))
    }
}
