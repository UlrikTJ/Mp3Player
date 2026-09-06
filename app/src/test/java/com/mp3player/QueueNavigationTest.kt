package com.mp3player

import com.mp3player.data.entity.SongEntity
import org.junit.Assert.*
import org.junit.Test

class QueueNavigationTest {

    private fun createDummySong(id: Int, title: String): SongEntity {
        return SongEntity(
            id = id,
            title = title,
            artist = "Artist",
            album = "Album",
            filePath = "/path/$id.mp3",
            artworkPath = null,
            durationMs = 180000L,
            source = "LOCAL",
            youtubeVideoId = null
        )
    }

    private fun computeUpcoming5Songs(
        queue: List<SongEntity>,
        currentIdx: Int,
        isLooping: Boolean
    ): List<SongEntity> {
        val result = mutableListOf<SongEntity>()
        if (currentIdx >= 0 && queue.isNotEmpty()) {
            for (offset in 1..5) {
                val targetIdx = currentIdx + offset
                if (targetIdx < queue.size) {
                    result.add(queue[targetIdx])
                } else if (isLooping && queue.size > 1) {
                    val wrappedIdx = targetIdx % queue.size
                    if (wrappedIdx != currentIdx) {
                        result.add(queue[wrappedIdx])
                    }
                }
            }
        } else {
            result.addAll(queue.take(5))
        }
        return result
    }

    private fun computeSequentialPreviousIndex(
        currentIndex: Int,
        queueSize: Int,
        isLooping: Boolean
    ): Int {
        val prevIndex = currentIndex - 1
        return if (prevIndex >= 0) {
            prevIndex
        } else if (isLooping && queueSize > 0) {
            queueSize - 1
        } else {
            0
        }
    }

    @Test
    fun testSequentialPreviousNavigationCanGoBackPastLoop() {
        val queueSize = 4 // songs: [0, 1, 2, 3]
        var currentIndex = 0 // Just looped back to the first song (0) after 3 played

        // 1st Previous press: must go to 3 (the song before the loop)
        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = true)
        assertEquals(3, currentIndex)

        // 2nd Previous press: must go to 2 (NOT get stuck on 3!)
        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = true)
        assertEquals(2, currentIndex)

        // 3rd Previous press: must go to 1
        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = true)
        assertEquals(1, currentIndex)

        // 4th Previous press: must go to 0
        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = true)
        assertEquals(0, currentIndex)

        // 5th Previous press: loops back to 3 again cleanly
        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = true)
        assertEquals(3, currentIndex)
    }

    @Test
    fun testSequentialPreviousNavigationWithoutLoopingStopsAtZero() {
        val queueSize = 4
        var currentIndex = 0

        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = false)
        assertEquals(0, currentIndex)

        currentIndex = 2
        currentIndex = computeSequentialPreviousIndex(currentIndex, queueSize, isLooping = false)
        assertEquals(1, currentIndex)
    }

    @Test
    fun testUpcoming5SongsWrapsAroundWhenLooping() {
        val songs = listOf(
            createDummySong(1, "A"),
            createDummySong(2, "B"),
            createDummySong(3, "C"),
            createDummySong(4, "D"),
            createDummySong(5, "E"),
            createDummySong(6, "F")
        )

        // At index 4 ("E"), next 5 in order should be: F (5), A (0), B (1), C (2), D (3)
        val upcomingFromE = computeUpcoming5Songs(songs, currentIdx = 4, isLooping = true)
        assertEquals(5, upcomingFromE.size)
        assertEquals(listOf("F", "A", "B", "C", "D"), upcomingFromE.map { it.title })

        // At index 0 ("A"), next 5 should be: B (1), C (2), D (3), E (4), F (5)
        val upcomingFromA = computeUpcoming5Songs(songs, currentIdx = 0, isLooping = true)
        assertEquals(5, upcomingFromA.size)
        assertEquals(listOf("B", "C", "D", "E", "F"), upcomingFromA.map { it.title })
    }

    @Test
    fun testUpcoming5SongsDoesNotWrapWhenLoopingIsFalse() {
        val songs = listOf(
            createDummySong(1, "A"),
            createDummySong(2, "B"),
            createDummySong(3, "C"),
            createDummySong(4, "D"),
            createDummySong(5, "E")
        )

        // At index 3 ("D"), only index 4 ("E") is remaining
        val upcoming = computeUpcoming5Songs(songs, currentIdx = 3, isLooping = false)
        assertEquals(1, upcoming.size)
        assertEquals("E", upcoming[0].title)
    }

    @Test
    fun testFindUpcomingSongAheadInQueue() {
        val songs = listOf(
            createDummySong(10, "Song 10"),
            createDummySong(20, "Song 20"),
            createDummySong(30, "Song 30"),
            createDummySong(40, "Song 40"),
            createDummySong(50, "Song 50")
        )

        val currentQueueIndex = 1 // Currently playing Song 20
        val targetSongId = 40 // Tapped Song 40 from widget upcoming slot

        val ahead = songs.drop(currentQueueIndex + 1).indexOfFirst { it.id == targetSongId }
        val foundIndex = if (ahead != -1) currentQueueIndex + 1 + ahead else songs.indexOfFirst { it.id == targetSongId }

        assertEquals(3, foundIndex)
        assertEquals(40, songs[foundIndex].id)
    }
}
