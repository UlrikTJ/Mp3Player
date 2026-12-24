package com.mp3player

import android.content.Context
import androidx.room.Room
import com.mp3player.analysis.AnalysisQueue
import com.mp3player.analysis.SongAnalyzer
import com.mp3player.data.dao.SongAnalysisTier
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.entity.*
import com.mp3player.data.network.*
import com.mp3player.queue.RetryQueue
import com.mp3player.ui.viewmodel.MusicViewModel
import kotlinx.coroutines.runBlocking
import okhttp3.MultipartBody
import okhttp3.RequestBody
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
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AnalysisQueueTest {
    private lateinit var db: AppDatabase
    private val dao get() = db.musicDao()
    private var clock = 1_000_000L
    private val uploads = mutableListOf<String>()
    private var answer: () -> SongStructureResponseDto = { analysis(real = true) }

    private fun analysis(real: Boolean) = SongStructureResponseDto(
        title = "", duration_ms = 60_000, bpm = 120f, is_ai_analyzed = real, tier_used = if (real) MusicViewModel.TIER_GPU_LATEST else "procedural_fallback",
        sections = listOf(SongSectionDto(index = 0, label = "Verse 1", start_ms = 0, end_ms = 60_000, type = "VERSE"))
    )

    private val unused = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ApiService::class.java)) { _, m, _ -> error(m.name) } as ApiService
    private val server = object : ApiService by unused {
        override suspend fun ping(): Response<ResponseBody> = Response.success("ok".toResponseBody())
        override suspend fun analyzeStructureFile(
            file: MultipartBody.Part, title: RequestBody?, durationMs: RequestBody?, minSegmentSec: RequestBody?, deepAnalysis: RequestBody?
        ): SongStructureResponseDto {
            uploads += "upload"
            return answer()
        }
    }

    private fun queue() = AnalysisQueue(
        dao, { server }, { service, song -> SongAnalyzer.analyze(dao, service, song, deep = true) }, now = { clock }, pause = { clock += it }
    )

    private suspend fun addSong(title: String, hasFile: Boolean = true): Int {
        val file = File.createTempFile("song", ".mp3").apply { if (hasFile) writeText("audio") else delete() }
        return dao.insertSong(SongEntity(title = title, artist = "A", album = "", filePath = file.path, artworkPath = null,
            durationMs = 60_000, source = "LOCAL", youtubeVideoId = null)).toInt()
    }

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication() as Context, AppDatabase::class.java).build()
    }

    @After
    fun close() = db.close()

    @Test
    fun aFailedAnalysisIsRepeatedAndAGuessIsNeverSaved() = runBlocking {
        val id = addSong("a")
        dao.insertPendingAnalyses(listOf(PendingAnalysisEntity(id)))
        answer = {
            when (uploads.size) {
                1 -> throw IOException("busy")
                2 -> analysis(real = false).also { runBlocking { assertTrue(dao.getSectionsForSong(id).isEmpty()) } }
                else -> analysis(real = true)
            }
        }
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        assertEquals(3, uploads.size)
        assertTrue(dao.getSectionsForSong(id).single().isAiAnalyzed)
        assertTrue(dao.getPendingAnalyses().single().done)
    }

    @Test
    fun aSongWithoutItsFileFailsAtOnceAndTheOthersGoOn() = runBlocking {
        val missing = addSong("missing", hasFile = false)
        val fine = addSong("fine")
        val before = clock
        dao.insertPendingAnalyses(listOf(PendingAnalysisEntity(missing), PendingAnalysisEntity(fine)))
        assertEquals(RetryQueue.Outcome.FINISHED, queue().run())
        val (first, second) = dao.getPendingAnalyses()
        assertTrue(first.hasFailed)
        assertEquals("The audio file is missing", first.error)
        assertTrue(second.done)
        assertTrue("no waiting for something that cannot work", clock - before < 30_000)
    }

    @Test
    fun partsChosenByTheUserAreLeftAlone() = runBlocking {
        val id = addSong("mine")
        dao.insertPendingAnalyses(listOf(PendingAnalysisEntity(id)))
        dao.insertOrUpdatePartRule(SongPartRuleEntity(id, 0, "0"))
        queue().run()
        assertTrue(uploads.isEmpty())
        assertNotNull(dao.getPartRule(id, 0))
    }

    @Test
    fun onlySongsThatGainFromItAreSelected() {
        val songs = (1..5).map {
            SongEntity(id = it, title = "$it", artist = "", album = "", filePath = "", artworkPath = null, durationMs = 1, source = "LOCAL", youtubeVideoId = null)
        }
        val tiers = listOf(
            SongAnalysisTier(1, MusicViewModel.TIER_GPU_LATEST),
            SongAnalysisTier(2, "gpu_hdemucs_ecapa_v1"),
            SongAnalysisTier(3, MusicViewModel.TIER_CPU_LATEST)
        )
        val selection = SongAnalyzer.select(songs, tiers, listOf(1, 4))
        assertEquals(listOf(2, 3, 5), selection.toAnalyze.map { it.id })
        assertEquals("song 1 needs nothing anyway", 1, selection.withOwnChoices)
    }

    @Test
    fun theUserIsToldWhenALinkDoesNotGiveAllSongs() {
        fun import(songs: Int, total: Int?) =
            ImportPlaylistUrlResponseDto("Mix", track_count = songs, total_count = total, tracks = List(songs) { ImportTrackItemDto("t", "a") })
        val spotify = "https://open.spotify.com/playlist/x"
        assertTrue(import(100, 322).missingSongsWarning(spotify)!!.startsWith("Only 100 of the 322 songs"))
        assertNotNull("an older server does not know the total", import(100, null).missingSongsWarning(spotify))
        assertNull(import(100, 100).missingSongsWarning(spotify))
        assertNull(import(40, null).missingSongsWarning(spotify))
        assertNull(import(250, null).missingSongsWarning("https://youtube.com/playlist?list=x"))
    }
}
