package com.mp3player

import android.content.Intent
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.entity.SongEntity
import com.mp3player.playback.AudioService
import com.mp3player.playback.PlaybackStateManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Starts the real view model and service, which plain unit tests and the compiler cannot check. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Mp3PlayerApp::class)
class PlaybackStartupTest {

    private val app: Mp3PlayerApp get() = RuntimeEnvironment.getApplication() as Mp3PlayerApp
    private val dao get() = AppDatabase.getDatabase(app).musicDao()

    @Before
    fun freshDatabase() {
        // The singleton would otherwise keep pointing at the previous test's deleted file
        AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        PlaybackStateManager.init(app)
        PlaybackStateManager.clear()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting until $what")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun addSongs(count: Int): List<Int> = runBlocking {
        (1..count).map { n ->
            val file = File(app.filesDir, "$n.mp3").apply { writeText("not really audio") }
            dao.insertSong(
                SongEntity(title = "Song $n", artist = "Artist", album = "", filePath = file.path,
                    artworkPath = null, durationMs = 180_000L, source = "LOCAL", youtubeVideoId = null)
            ).toInt()
        }
    }

    @Test
    fun startsWithoutAnySavedState() {
        val viewModel = app.musicViewModel
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(viewModel.activeQueue.isEmpty())
        val service = Robolectric.buildService(AudioService::class.java).create()
        assertNotNull(viewModel.playerManager.value)
        service.destroy()
        assertNull(viewModel.playerManager.value)
    }

    @Test
    fun restoresQueueAndSongPaused() {
        val ids = addSongs(3)
        PlaybackStateManager.saveCurrentSong(ids[1], "Song 2", "Artist", null, 180_000L, "")
        PlaybackStateManager.saveQueue(listOf(999) + ids, 2) // 999 was deleted since
        PlaybackStateManager.saveSeekPosition(42_000L)

        val service = Robolectric.buildService(AudioService::class.java).create()
        val viewModel = app.musicViewModel
        waitUntil("the song is loaded") { viewModel.playerManager.value?.currentPlayingSong?.value != null }

        assertEquals(ids, viewModel.activeQueue.map { it.id })
        assertEquals(1, viewModel.activeQueueIndex)
        val manager = viewModel.playerManager.value!!
        assertEquals("Song 2", manager.currentPlayingSong.value?.title)
        assertFalse(manager.isPlaying.value)
        assertEquals(42_000L, manager.playbackProgress.value)
        service.destroy()
    }

    @Test
    fun widgetSkipWaitsForTheRestoredQueue() {
        val ids = addSongs(3)
        PlaybackStateManager.saveCurrentSong(ids[0], "Song 1", "Artist", null, 180_000L, "")
        PlaybackStateManager.saveQueue(ids, 0)
        app.musicViewModel.setShuffleEnabled(false)

        val intent = Intent(app, AudioService::class.java).setAction(AudioService.ACTION_SKIP_NEXT)
        val service = Robolectric.buildService(AudioService::class.java, intent).create().startCommand(0, 1)
        val viewModel = app.musicViewModel
        waitUntil("the second song is loaded") { viewModel.playerManager.value?.currentPlayingSong?.value?.id == ids[1] }
        service.destroy()
    }

    @Test
    fun shuffledQueueContainsEverySongOnceAndSupportsQueueEdits() {
        val ids = addSongs(60)
        val service = Robolectric.buildService(AudioService::class.java).create()
        val viewModel = app.musicViewModel
        viewModel.playAllShuffled()
        waitUntil("the queue is filled") { viewModel.activeQueue.size == 60 }
        assertEquals(ids.toSet(), viewModel.activeQueue.map { it.id }.toSet())

        val song = viewModel.activeQueue[10]
        viewModel.addToQueue(song)
        viewModel.addToQueue(viewModel.activeQueue[20])
        val index = viewModel.activeQueueIndex
        assertEquals("songs play in the order they were queued", song.id, viewModel.activeQueue[index + 1].id)
        assertEquals("every entry needs its own key", 62, viewModel.activeQueue.map { it.instanceId }.distinct().size)

        viewModel.removeFromQueueAt(index + 1)
        assertEquals(61, viewModel.activeQueue.size)
        assertEquals("removing one entry keeps the other copy", 1, viewModel.activeQueue.count { it.id == song.id })
        service.destroy()
    }

    @Test
    fun playlistKeepsOrderWithoutDuplicates() = runBlocking {
        val ids = addSongs(3)
        val playlistId = dao.insertPlaylist(com.mp3player.data.entity.PlaylistEntity(name = "Mix")).toInt()
        (ids + ids[0]).forEach { dao.appendSongToPlaylist(playlistId, it) }
        assertEquals(ids, dao.getSongsForPlaylistFlow(playlistId).first().map { it.id })
    }
}
