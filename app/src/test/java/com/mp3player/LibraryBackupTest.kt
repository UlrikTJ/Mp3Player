package com.mp3player

import android.content.Context
import androidx.room.Room
import com.mp3player.backup.LibraryBackup
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.entity.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.StringWriter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LibraryBackupTest {
    private val context = RuntimeEnvironment.getApplication() as Context
    private val open = mutableListOf<AppDatabase>()

    private fun database() = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also { open += it }

    @After
    fun close() = open.forEach { it.close() }

    private fun song(title: String, video: String?, path: String = "/Music/Keld2020/$title.mp3") = SongEntity(
        title = title, artist = "Artist", album = "Album", filePath = path, artworkPath = "https://art/$title", durationMs = 1000,
        baseWeight = 1.5f, source = "LOCAL", youtubeVideoId = video, dateAdded = 77, replayGainDb = -3f
    )

    /** Three songs, two playlists with the same name, statistics, parts and a download that still waits. */
    private suspend fun filledLibrary(): AppDatabase = database().also { db ->
        val dao = db.musicDao()
        dao.insertSong(song("deleted", "x")).let { dao.deleteSong(dao.getSongById(it.toInt())!!) } // so that ids differ after restoring
        val a = dao.insertSong(song("a", "va")).toInt()
        val b = dao.insertSong(song("b", "vb")).toInt()
        val own = dao.insertSong(song("own", null, "/sdcard/own.mp3")).toInt()
        val first = dao.insertPlaylist(PlaylistEntity(name = "Keld2020", createdAt = 5)).toInt()
        val second = dao.insertPlaylist(PlaylistEntity(name = "Keld2020", createdAt = 6)).toInt()
        dao.insertPlaylistSongCrossRefs(listOf(
            PlaylistSongCrossRef(first, b, 1), PlaylistSongCrossRef(first, a, 2), PlaylistSongCrossRef(second, own, 1)
        ))
        dao.insertPlaybackEvent(PlaybackEventEntity(songId = a, playlistId = first, timestamp = 10, durationPlayedMs = 9, totalDurationMs = 10, outcome = "COMPLETED", sessionId = "s"))
        dao.logChainSkip(ChainSkipEventEntity(keeperSongId = a, chainLength = 1, timestamp = 11, sessionId = "s"), listOf(b))
        dao.insertSongSections(listOf(0, 1).map {
            SongSectionEntity(songId = a, sectionIndex = it, label = "Part $it", startMs = it * 500L, endMs = it * 500L + 500, isAiAnalyzed = true, voice = "0123")
        })
        dao.insertPartRules(listOf(SongPartRuleEntity(a, 0, "1"), SongPartRuleEntity(a, first, "1,0")))
        dao.insertPendingDownloads(listOf(PendingDownloadEntity(playlistId = second, position = 2, listName = "Keld2020", title = "later", artist = "Artist", searchQuery = "later", attempts = 6)))
    }

    private suspend fun text(db: AppDatabase) = StringWriter().also { LibraryBackup.write(LibraryBackup.create(context, db), it) }.toString()

    private suspend fun counts(db: AppDatabase) = db.musicDao().run {
        listOf(getAllSongsSync(), getAllPlaylistsSync(), getAllPlaylistSongs(), getAllPlaybackEvents(), getAllChainSkipEvents(),
            getAllChainSkipDetails(), getAllSections(), getAllPartRules(), getPendingDownloads()).map { it.size }
    }

    @Test
    fun everythingComesBackInAnEmptyApp() = runBlocking {
        val backup = LibraryBackup.read(text(filledLibrary()).reader())
        val db = database()
        val dao = db.musicDao()
        val result = LibraryBackup.restore(db, backup) { false }

        assertEquals(listOf(3, 2, 3, 1, 1, 1, 2, 2, 3), counts(db))
        assertEquals(listOf(3, 2, 3, 1), listOf(result.newSongs, result.newPlaylists, result.toDownload, result.withoutFile))
        val (first, second) = dao.getAllPlaylistsSync().sortedBy { it.createdAt }
        assertEquals(listOf("b", "a"), dao.getSongsForPlaylist(first.id).map { it.title })
        assertEquals(listOf("own"), dao.getSongsForPlaylist(second.id).map { it.title })
        val a = dao.getAllSongsSync().first { it.title == "a" }
        assertEquals(listOf<Any?>(1.5f, 77L, -3f, "va"), listOf(a.baseWeight, a.dateAdded, a.replayGainDb, a.youtubeVideoId))
        assertEquals("0123", dao.getSectionsForSong(a.id).first().voice)
        assertEquals("1", dao.getPartRule(a.id, 0)?.enabledSectionIndices)
        assertEquals("1,0", dao.getPartRule(a.id, first.id)?.enabledSectionIndices)
        assertEquals(a.id to first.id, dao.getAllPlaybackEvents().single().let { it.songId to it.playlistId })
        val downloads = dao.getPendingDownloads()
        assertEquals(setOf("va", "vb"), downloads.filter { it.songId != null }.map { it.videoId }.toSet())
        assertEquals("Keld2020", downloads.first { it.videoId == "va" }.folder)
        assertEquals(listOf(second.id, 0), downloads.first { it.title == "later" }.let { listOf(it.playlistId, it.attempts) })
    }

    @Test
    fun restoringAgainOrIntoTheSameLibraryChangesNothing() = runBlocking {
        val original = filledLibrary()
        val backup = LibraryBackup.read(text(original).reader())
        val before = counts(original)
        LibraryBackup.restore(original, backup) { true }
        assertEquals(before, counts(original))

        val other = database()
        LibraryBackup.restore(other, backup) { false }
        val once = counts(other)
        val again = LibraryBackup.restore(other, backup) { false }
        assertEquals(once, counts(other))
        assertEquals(listOf(0, 0, 0), listOf(again.newSongs, again.newPlaylists, again.toDownload))
    }

    @Test
    fun whatIsAlreadyThereStays() = runBlocking {
        val backup = LibraryBackup.read(text(filledLibrary()).reader())
        val db = database()
        val dao = db.musicDao()
        val known = dao.insertSong(song("a", "va", "/here/a.mp3").copy(baseWeight = 3f)).toInt()
        val extra = dao.insertSong(song("new", "vn", "/here/new.mp3")).toInt()
        val playlist = dao.insertPlaylist(PlaylistEntity(name = "Keld2020")).toInt()
        dao.insertPlaylistSongCrossRefs(listOf(PlaylistSongCrossRef(playlist, extra, 1)))
        dao.insertSongSections(listOf(SongSectionEntity(songId = known, sectionIndex = 0, label = "Newer", startMs = 0, endMs = 1000, isAiAnalyzed = true)))
        LibraryBackup.restore(db, backup) { it.startsWith("/here") }
        assertEquals(listOf("/here/a.mp3", 3f), dao.getSongById(known)!!.let { listOf(it.filePath, it.baseWeight) })
        assertEquals(listOf("new", "b", "a"), dao.getSongsForPlaylist(playlist).map { it.title })
        assertEquals("the choice of parts belongs to other parts", listOf("Newer"), dao.getSectionsForSong(known).map { it.label })
        assertNull(dao.getPartRule(known, 0))
    }

    @Test
    fun settingsComeBackWithTheRightType() = runBlocking {
        val prefs = context.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE)
        prefs.edit().putString("server_ip", "100.1.2.3").putInt("crossfade_seconds", 9).putBoolean("skip_penalty", false).putLong("last_backup_at", 4).commit()
        val written = text(database())
        assertFalse(written.contains("last_backup_at"))
        prefs.edit().clear().commit()
        LibraryBackup.restoreSettings(context, LibraryBackup.read(written.reader()))
        assertEquals(listOf<Any?>("100.1.2.3", 9, false), listOf(prefs.getString("server_ip", null), prefs.getInt("crossfade_seconds", 0), prefs.getBoolean("skip_penalty", true)))
        LibraryBackup.restoreSettings(context, LibraryBackup.read(written.replace("\"9\"", "\"nine\"").reader()))
        assertEquals("nonsense is ignored", 9, prefs.getInt("crossfade_seconds", 0))
    }

    @Test
    fun otherFilesAreRefusedAndABrokenBackupChangesNothing() = runBlocking {
        for (other in listOf("", "hello", "[1,2]", "{}", "{\"songs\":[]}", "{\"app\":\"Mp3Player\",\"format\":99,\"songs\":[]}", text(filledLibrary()).dropLast(200))) {
            assertThrows(other.take(20), IllegalArgumentException::class.java) { LibraryBackup.read(other.reader()) }
        }
        val db = database()
        val broken = text(filledLibrary()).replace("\"outcome\":\"COMPLETED\",", "")
        assertTrue(runCatching { LibraryBackup.restore(db, LibraryBackup.read(broken.reader())) { false } }.isFailure)
        assertEquals(List(9) { 0 }, counts(db))
    }
}
