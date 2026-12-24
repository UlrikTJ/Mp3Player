package com.mp3player.data.network

import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Query
import retrofit2.http.Streaming

interface ApiService {

    /** Any answer means that the server is there. */
    @GET(".")
    suspend fun ping(): retrofit2.Response<ResponseBody>

    @GET("search")
    suspend fun search(
        @Query("q") query: String,
        @Query("filter") filter: String? = "songs"
    ): List<SearchTrackDto>

    @GET("search/artists")
    suspend fun searchArtists(
        @Query("q") query: String
    ): List<ArtistSearchResultDto>

    @GET("artist/{browse_id}")
    suspend fun getArtistDetail(
        @retrofit2.http.Path("browse_id") browseId: String
    ): ArtistDetailDto

    @GET("album/{browse_id}")
    suspend fun getAlbumDetail(
        @retrofit2.http.Path("browse_id") browseId: String
    ): AlbumDetailDto

    @POST("playlist/import-url")
    suspend fun importPlaylistFromUrl(
        @Body request: ImportPlaylistUrlRequestDto
    ): ImportPlaylistUrlResponseDto

    @GET("lyrics")
    suspend fun getLyrics(
        @Query("title") title: String,
        @Query("artist") artist: String? = null,
        @Query("duration") duration: Int? = null,
        @Query("video_id") videoId: String? = null
    ): LyricsResponseDto

    @GET("radio/{video_id}")
    suspend fun getSongRadio(
        @retrofit2.http.Path("video_id") videoId: String
    ): List<SearchTrackDto>

    @POST("stream")
    suspend fun getStreamUrl(
        @Body request: StreamRequestDto
    ): StreamResponseDto

    @POST("download")
    @Streaming
    suspend fun downloadTrack(
        @Body request: DownloadRequestDto
    ): retrofit2.Response<ResponseBody>

    @POST("analyze-structure")
    suspend fun analyzeStructure(
        @Body request: AnalyzeStructureRequestDto
    ): SongStructureResponseDto

    @Multipart
    @POST("analyze-structure-file")
    suspend fun analyzeStructureFile(
        @Part file: MultipartBody.Part,
        @Part("title") title: RequestBody?,
        @Part("duration_ms") durationMs: RequestBody?,
        @Part("min_segment_sec") minSegmentSec: RequestBody? = null,
        @Part("deep_analysis") deepAnalysis: RequestBody? = null
    ): SongStructureResponseDto

    companion object {
        private var INSTANCE: ApiService? = null
        private var currentBaseUrl: String? = null

        fun getInstance(baseUrl: String): ApiService? {
            if (baseUrl.isBlank() || !baseUrl.startsWith("http")) return INSTANCE

            val formattedUrl = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            
            if (INSTANCE != null && currentBaseUrl == formattedUrl) {
                return INSTANCE
            }

            return try {
                val okHttpClient = okhttp3.OkHttpClient.Builder()
                    .addInterceptor(ServerAccessInterceptor())
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
                    .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .build()

                Retrofit.Builder()
                    .baseUrl(formattedUrl)
                    .client(okHttpClient)
                    .addConverterFactory(GsonConverterFactory.create())
                    .build()
                    .create(ApiService::class.java).also {
                        INSTANCE = it
                        currentBaseUrl = formattedUrl
                    }
            } catch (e: Exception) {
                e.printStackTrace()
                INSTANCE
            }
        }
    }
}

data class SearchTrackDto(
    val id: String = "",
    val title: String,
    val uploader: String,
    val duration: Int,
    val thumbnail: String,
    val is_likely_music_video: Boolean = false,
    val album: String? = null,
    val is_studio_audio: Boolean = true
)

data class ArtistSearchResultDto(
    val id: String = "",
    val name: String,
    val thumbnail: String? = null,
    val subscribers: String? = null
)

data class AlbumSummaryDto(
    val id: String = "",
    val title: String,
    val year: String? = null,
    val thumbnail: String? = null,
    val track_count: Int? = null
)

data class ArtistDetailDto(
    val id: String = "",
    val name: String,
    val description: String? = null,
    val thumbnail: String? = null,
    val top_songs: List<SearchTrackDto> = emptyList(),
    val albums: List<AlbumSummaryDto> = emptyList(),
    val singles: List<AlbumSummaryDto> = emptyList()
)

data class AlbumDetailDto(
    val id: String = "",
    val title: String,
    val artist: String? = null,
    val year: String? = null,
    val thumbnail: String? = null,
    val track_count: Int = 0,
    val tracks: List<SearchTrackDto> = emptyList()
)

data class StreamRequestDto(
    val video_id: String
)

data class StreamResponseDto(
    val stream_url: String,
    val title: String,
    val duration: Int
)

data class DownloadRequestDto(
    val video_id: String,
    val title: String?,
    val artist: String?,
    val album: String = "YouTube Downloads",
    val thumbnail_url: String?
)

data class AnalyzeStructureRequestDto(
    val video_id: String? = null,
    val stream_url: String? = null,
    val title: String? = null,
    val duration_ms: Long? = null,
    val min_segment_sec: Float? = null,
    val deep_analysis: Boolean? = null
)

data class SongSectionDto(
    val index: Int,
    val label: String,
    val start_ms: Long,
    val end_ms: Long,
    val type: String,
    val singer_id: Int? = null,
    val singer_name: String? = null,
    val voice: String? = null // see SongSectionEntity; missing from older servers
)

data class SongStructureResponseDto(
    val title: String,
    val duration_ms: Long,
    val bpm: Float,
    val sections: List<SongSectionDto>,
    val is_ai_analyzed: Boolean = true,
    val tier_used: String? = null
)

data class ImportPlaylistUrlRequestDto(
    val url: String
)

data class ImportTrackItemDto(
    val title: String,
    val artist: String,
    val album: String? = null,
    val duration_sec: Int? = null,
    val thumbnail: String? = null
)

data class ImportPlaylistUrlResponseDto(
    val title: String,
    val author: String? = null,
    val thumbnail: String? = null,
    val track_count: Int,
    val total_count: Int? = null, // songs in the playlist itself; null when unknown
    val tracks: List<ImportTrackItemDto> = emptyList()
) {
    /** What to tell the user when the link did not give all songs; null when the list is complete. */
    fun missingSongsWarning(url: String): String? {
        val found = tracks.size
        val total = total_count
        val start = when {
            total != null && total > found -> "Only $found of the $total songs can be imported from this link."
            total == null && found >= 100 && url.contains("spotify", ignoreCase = true) ->
                "Spotify links give at most 100 songs, so some may be missing."
            else -> return null
        }
        return "$start To get them all, export the playlist as a CSV file (for example with Exportify) and import it under the File tab."
    }
}

data class LyricLineDto(
    val time_ms: Long,
    val text: String
)

data class LyricsResponseDto(
    val is_synced: Boolean,
    val lines: List<LyricLineDto> = emptyList(),
    val source: String
)


