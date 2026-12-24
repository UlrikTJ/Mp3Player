package com.mp3player

import android.content.Context
import androidx.room.Room
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.entity.PendingDownloadEntity
import com.mp3player.data.entity.PlaylistEntity
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.entity.SongSectionEntity
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.SearchTrackDto
import com.mp3player.data.network.WrongPasswordException
import com.mp3player.download.DownloadQueue
import com.mp3player.queue.RetryQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Response
import java.io.IOException
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DownloadQueueTest {
    private lateinit var db: AppDatabase
    private val dao get() = db.musicDao()
    private var clock = 1_000_000L
    private var online = true
    private var refusal: () -> Exception? = { null }
    private val statuses = mutableListOf<RetryQueue.Status>()
    private var onPause: () -> Unit = {}
    private val tried = mutableListOf<String>()
    private var problem: (title: String, attempt: Int) -> Exception? = { _, _ -> null }

    private val unused = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ApiService::class.java)) { _, m, _ -> error(m.name) } as ApiService
    private val server = object : ApiService by unused {
        override suspend fun ping(): Response<ResponseBody> =
            refusal()?.let { throw it } ?: if (online) Response.success("ok".toResponseBody()) else throw IOException("offline")

        override suspend fun search(query: String, filter: String?): List<SearchTrackDto> {
            refusal()?.let { throw it }
            if (!online) throw IOException("offline")
            return if (query == "unknown") emptyList() else listOf(SearchTrackDto("id-$query", query, "Artist", 200, ""))
        }
    }

    private fun queue() = DownloadQueue(
        dao, { server },
        download = { _, track, album, _, into ->
            tried += track.title
            if (!online) throw IOException("offline")
            problem(track.title, tried.count { it == track.title })?.let { throw it }
            val song = SongEntity(title = track.title, artist = track.uploader, album = album, filePath = "/${track.title}.mp3",
                artworkPath = null, durationMs = 1, source = "LOCAL", youtubeVideoId = track.id)
            if (into != null) into.also { dao.updateSongFile(it.id, song.filePath, 1, 0f) } else song.copy(id = dao.insertSong(song).toInt())
        },
        replaceAudio = { _, song, track ->
            tried += track.title
            problem(track.title, tried.count { it == track.title })?.let { throw it }
            dao.replaceSongAudio(song.copy(title = track.title, filePath = "/${track.id}.mp3", youtubeVideoId = track.id))
        },
        onStatus = { statuses += it },
        now = { clock },
        pause = { clock += it; onPause() }
    )

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication() as Context, AppDatabase::class.java).build()
    }

    @After
    fun close() = db.close()

    private suspend fun import(vararg titles: String): Int {
        val playlist = dao.insertPlaylist(PlaylistEntity(name = "List")).toInt()
        dao.insertPendingDownloads(titles.mapIndexed { i, t ->
            PendingDownloadEntity(playlistId = playlist, position = i + 1, listName = "List", title = t, artist = "Artist", searchQuery = t)
        })
        return playlist
    }

    private suspend fun titles(playlist: Int) = dao.getSongsForPlaylist(playlist).map { it.title }

    @Test
    fun aSongThatFailsIsTriedAgainAndKeepsItsPlace() = runBlocking {
        val playlist = import("a", "b", "c")
        problem = { title, attempt -> IOException("Server answered 500").takeIf { title == "b" && attempt < 3 } }
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertEquals("the others do not wait for it", listOf("a", "b", "c", "b", "b"), tried)
        assertEquals(listOf("a", "b", "c"), titles(playlist))
        assertTrue(dao.getPendingDownloads().all { it.done })
    }

    @Test
    fun aHopelessSongIsReportedInsteadOfForgotten() = runBlocking {
        val playlist = import("a", "unknown", "c")
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertEquals(listOf("a", "c"), titles(playlist))
        val failed = dao.getPendingDownloads().single { it.hasFailed }
        assertEquals("unknown", failed.title)
        assertEquals("Not found on YouTube Music", failed.error)

        dao.retryAllDownloads()
        assertFalse(dao.getPendingDownloads().any { it.hasFailed })
    }

    @Test
    fun aLostConnectionCostsNoSongAnAttempt() = runBlocking {
        val playlist = import("a", "b")
        online = false
        var pauses = 0
        onPause = { if (++pauses == 20) online = true }
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertEquals(listOf("a", "b"), titles(playlist))
        assertTrue(dao.getPendingDownloads().all { it.attempts == 0 })
    }

    @Test
    fun aWrongPasswordIsNamedAndCostsNoAttempt() = runBlocking {
        val playlist = import("a")
        var refused = true
        refusal = { WrongPasswordException().takeIf { refused } }
        onPause = { if (statuses.last().waitingFor != null) refused = false }
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertTrue(statuses.mapNotNull { it.waitingFor }.single().contains("password"))
        assertEquals(listOf("a"), titles(playlist))
        assertEquals(0, dao.getPendingDownloads().single().attempts)
    }

    @Test
    fun givesUpForNowWhenTheServerStaysAway() = runBlocking {
        import("a")
        online = false
        assertEquals(RetryQueue.Outcome.SERVER_UNREACHABLE, queue().run())
        val waiting = dao.getPendingDownloads().single()
        assertFalse(waiting.done || waiting.hasFailed)
    }

    @Test
    fun goesOnWhereItWasStopped() = runBlocking {
        val playlist = import("a", "b", "c")
        problem = { title, attempt -> CancellationException("stopped").takeIf { title == "b" && attempt == 1 } }
        try { queue().run(); fail("should have been stopped") } catch (e: CancellationException) { }
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertEquals(listOf("a", "b", "b", "c"), tried)
        assertEquals(listOf("a", "b", "c"), titles(playlist))
        assertTrue(dao.getPendingDownloads().all { it.attempts == 0 })
    }

    @Test
    fun songsInTheLibraryAreNotDownloadedAgain() = runBlocking {
        import("a", "b"); queue().run(); tried.clear()
        val again = import("b", "a", "c")
        queue().run()
        assertEquals(listOf("c"), tried)
        assertEquals(listOf("b", "a", "c"), titles(again))
    }

    @Test
    fun deletingThePlaylistAlsoDropsItsWaitingSongs() = runBlocking {
        val playlist = import("a", "b")
        dao.deletePlaylistById(playlist)
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertTrue(tried.isEmpty())
    }

    private fun single(title: String, playlistId: Int? = null) = PendingDownloadEntity(playlistId = playlistId, position = 0,
        listName = "Songs", title = title, artist = "Artist", searchQuery = null, videoId = "video-$title", urgent = true)

    @Test
    fun aSingleSongGoesFirstAndLandsAtTheEndOfItsPlaylist() = runBlocking {
        val playlist = import("a", "b")
        dao.insertPendingDownloads(listOf(single("now", playlist), single("alone")))
        problem = { title, attempt -> IOException("Server answered 500").takeIf { title == "alone" && attempt == 1 } }
        queue().run()
        assertEquals(listOf("now", "alone"), tried.take(2))
        assertEquals("retried", 2, tried.count { it == "alone" })
        assertEquals("now is the first one there, so it gets place 1 before the others take theirs", setOf("a", "b", "now"), titles(playlist).toSet())
        assertEquals(4, dao.getAllSongsSync().size)

        dao.insertPendingDownloads(listOf(single("late", playlist)))
        queue().run()
        assertEquals("late", titles(playlist).last())
    }

    @Test
    fun aNewTryForgetsOnlyTheEndedSingleDownload() = runBlocking {
        import("unknown")
        dao.insertPendingDownloads(listOf(single("x"), single("y")))
        queue().run()
        dao.forgetEndedDownload("video-x", null)
        assertEquals(listOf("unknown", "y"), dao.getPendingDownloads().map { it.title })
        dao.forgetEndedDownload(null, null)
        assertEquals(2, dao.getPendingDownloads().size)
    }

    @Test
    fun replacedAudioKeepsTheSongButNotItsParts() = runBlocking {
        val id = dao.insertSong(SongEntity(title = "Clip", artist = "Artist", album = "A", filePath = "/old.mp3", artworkPath = null,
            durationMs = 5, baseWeight = 2f, source = "LOCAL", youtubeVideoId = "clip")).toInt()
        dao.insertSongSections(listOf(SongSectionEntity(songId = id, sectionIndex = 0, label = "Verse 1", startMs = 0, endMs = 9, type = "VERSE")))
        problem = { _, attempt -> IOException("Server answered 500").takeIf { attempt == 1 } }
        dao.insertPendingDownloads(listOf(PendingDownloadEntity(playlistId = null, position = 0, listName = "Better audio", title = "Clip",
            artist = "Artist", searchQuery = "studio", songId = id, replaceAudio = true, urgent = true)))
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        val song = dao.getAllSongsSync().single()
        assertEquals(listOf<Any?>(id, "studio", "/id-studio.mp3", 2f), listOf(song.id, song.title, song.filePath, song.baseWeight))
        assertTrue(dao.getSectionsForSong(id).isEmpty())
        assertEquals("found, failed once, found again", listOf("studio", "studio"), tried)
    }

    @Test
    fun aRestoredSongGetsItsFileBackAndNothingElseChanges() = runBlocking {
        val song = SongEntity(title = "Mine", artist = "Artist", album = "A", filePath = "/gone.mp3", artworkPath = "art", durationMs = 5,
            baseWeight = 2f, source = "LOCAL", youtubeVideoId = "video")
        val id = dao.insertSong(song).toInt()
        dao.insertPendingDownloads(listOf(PendingDownloadEntity(playlistId = null, position = 0, listName = "Restored songs",
            title = "Mine", artist = "Artist", searchQuery = null, videoId = "video", songId = id)))
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        val restored = dao.getAllSongsSync().single()
        assertEquals("/Mine.mp3", restored.filePath)
        assertEquals(listOf<Any?>(id, 2f, "art", "video"), listOf(restored.id, restored.baseWeight, restored.artworkPath, restored.youtubeVideoId))
    }
}
