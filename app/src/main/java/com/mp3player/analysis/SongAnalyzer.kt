package com.mp3player.analysis

import android.database.sqlite.SQLiteConstraintException
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.dao.SongAnalysisTier
import com.mp3player.data.entity.SongEntity
import com.mp3player.data.entity.SongSectionEntity
import com.mp3player.data.network.AnalyzeStructureRequestDto
import com.mp3player.data.network.ApiService
import com.mp3player.data.network.SongStructureResponseDto
import com.mp3player.queue.HopelessException
import com.mp3player.ui.viewmodel.MusicViewModel
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

/** Lets the server find the parts of a song. */
object SongAnalyzer {
    /**
     * Analyses [song] and saves its parts, if it is in the library. Throws when there is no real analysis,
     * so that nobody mistakes a guess for one; what was saved before then stays as it is.
     */
    suspend fun analyze(dao: MusicDao, service: ApiService, song: SongEntity, deep: Boolean): List<SongSectionEntity> {
        val response = request(service, song, deep)
        if (!response.is_ai_analyzed || response.sections.isEmpty()) throw IOException("The server could not analyse this song")
        val sections = toSections(song, response, deep)
        if (song.id <= 0) return sections // streams have no library row to attach to
        val existing = dao.getSectionsForSong(song.id)
        val numberingChanged = existing.isNotEmpty() && existing.map { it.startMs to it.endMs } != sections.map { it.startMs to it.endMs }
        try {
            dao.replaceSections(song.id, sections, clearRules = numberingChanged)
        } catch (e: SQLiteConstraintException) {
            // the song was deleted while it was being analysed
        }
        return sections
    }

    private suspend fun request(service: ApiService, song: SongEntity, deep: Boolean): SongStructureResponseDto {
        val isStream = song.filePath.startsWith("http")
        val file = File(song.filePath)
        if (!isStream && file.length() > 0) {
            // Only this exact recording will do: another one would put the parts in the wrong places
            val text = "text/plain".toMediaTypeOrNull()
            return service.analyzeStructureFile(
                MultipartBody.Part.createFormData("file", file.name, file.asRequestBody("audio/*".toMediaTypeOrNull())),
                "${song.title} ${song.artist}".trim().toRequestBody(text),
                song.durationMs.toString().toRequestBody(text),
                deepAnalysis = deep.toString().toRequestBody(text)
            )
        }
        val videoId = song.youtubeVideoId?.ifBlank { null }
            ?: song.filePath.substringAfter("/stream-audio/", "").substringBefore("?").ifBlank { null }
        if (!isStream && videoId == null) throw HopelessException("The audio file is missing")
        return service.analyzeStructure(
            AnalyzeStructureRequestDto(
                video_id = videoId,
                stream_url = song.filePath.takeIf { isStream },
                title = "${song.title} ${song.artist}".trim(),
                duration_ms = song.durationMs,
                deep_analysis = deep
            )
        )
    }

    private fun toSections(song: SongEntity, response: SongStructureResponseDto, deep: Boolean): List<SongSectionEntity> {
        val tier = response.tier_used ?: if (deep) MusicViewModel.TIER_GPU_LATEST else MusicViewModel.TIER_CPU_LATEST
        return response.sections.map { dto ->
            SongSectionEntity(
                songId = song.id,
                sectionIndex = dto.index,
                label = dto.label,
                startMs = dto.start_ms,
                endMs = dto.end_ms,
                type = dto.type,
                singerId = dto.singer_id,
                singerName = dto.singer_name,
                isAiAnalyzed = true,
                bpm = response.bpm,
                analysisTier = tier,
                voice = dto.voice
            )
        }
    }

    /** Whether the song already has the best analysis this app knows. */
    fun isUpToDate(tier: String?) = tier?.contains("gpu") == true && !MusicViewModel.isOutdatedAnalysis(tier)

    class Selection(val toAnalyze: List<SongEntity>, val withOwnChoices: Int)

    /** The songs worth analysing. Songs with parts chosen by the user are left out, as new parts would undo that choice. */
    fun select(songs: List<SongEntity>, tiers: List<SongAnalysisTier>, songIdsWithRules: Collection<Int>): Selection {
        val upToDate = tiers.filter { isUpToDate(it.analysisTier) }.map { it.songId }.toSet()
        val (chosen, open) = songs.filter { it.id > 0 && it.id !in upToDate }.partition { it.id in songIdsWithRules }
        return Selection(open, chosen.size)
    }
}
