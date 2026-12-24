package com.mp3player

import com.mp3player.data.entity.SongEntity
import com.mp3player.playback.QueueNavigator
import org.junit.Assert.*
import org.junit.Test

class QueueNavigatorTest {

    private fun song(id: Int, videoId: String? = null) = SongEntity(
        id = id, title = "Song", artist = "Artist", album = "", filePath = "/$id-$videoId",
        artworkPath = null, durationMs = 180_000L, source = "LOCAL", youtubeVideoId = videoId
    )

    @Test
    fun streamsWithTheSamePlaceholderIdAreDifferentTracks() {
        assertFalse(QueueNavigator.isSameTrack(song(-1, "a"), song(-1, "b")))
        assertTrue(QueueNavigator.isSameTrack(song(-1, "a"), song(-1, "a")))
        assertFalse(QueueNavigator.isSameTrack(song(5, "a"), song(-1, "a")))
        assertFalse(QueueNavigator.isSameTrack(song(5), null))
    }

    @Test
    fun advancingToASongQueuedTwiceDoesNotJumpBack() {
        val queue = listOf(song(1), song(2), song(3), song(1), song(4))
        assertEquals(3, QueueNavigator.resolveAdvancedIndex(queue, 2, song(1)))
    }

    @Test
    fun advancingThroughRadioMovesOneStepAtATime() {
        val queue = listOf(song(-1, "a"), song(-1, "b"), song(-1, "c"))
        assertEquals(1, QueueNavigator.resolveAdvancedIndex(queue, 0, song(-1, "b")))
        assertEquals(2, QueueNavigator.resolveAdvancedIndex(queue, 1, song(-1, "c")))
    }

    @Test
    fun advancingWrapsAroundAndIgnoresUnknownSongs() {
        val queue = listOf(song(1), song(2))
        assertEquals(0, QueueNavigator.resolveAdvancedIndex(queue, 1, song(1)))
        assertEquals(1, QueueNavigator.resolveAdvancedIndex(queue, 1, song(9)))
        assertEquals(-1, QueueNavigator.resolveAdvancedIndex(emptyList(), -1, song(9)))
    }

    @Test
    fun persistedIndexStillPointsAtTheSameSongWithoutStreams() {
        val queue = listOf(song(-1, "a"), song(1), song(-1, "b"), song(2), song(3))
        assertEquals(listOf(1, 2, 3) to 1, QueueNavigator.persistable(queue, 3))
        assertEquals(listOf(1, 2, 3) to 0, QueueNavigator.persistable(queue, 0))
        assertEquals(emptyList<Int>() to 0, QueueNavigator.persistable(listOf(song(-1, "a")), 0))
    }
}
