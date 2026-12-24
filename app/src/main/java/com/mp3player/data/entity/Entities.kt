package com.mp3player.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(tableName = "songs")
data class SongEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val title: String,
    val artist: String,
    val album: String,
    val filePath: String,
    val artworkPath: String?,
    val durationMs: Long,
    val baseWeight: Float = 1.0f,
    val source: String, // "LOCAL" or "YOUTUBE"
    val youtubeVideoId: String?,
    val dateAdded: Long = System.currentTimeMillis(),
    val replayGainDb: Float = 0.0f
) {
    companion object {
        private val instanceCounter = java.util.concurrent.atomic.AtomicLong(1L)
        fun nextInstanceId(): Long = instanceCounter.getAndIncrement()
    }

    // Unique ID for transient UI operations like queueing
    @androidx.room.Ignore
    var instanceId: Long = nextInstanceId()
}

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "playlist_songs",
    primaryKeys = ["playlistId", "songId"],
    foreignKeys = [
        ForeignKey(entity = PlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["songId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("songId")]
)
data class PlaylistSongCrossRef(
    val playlistId: Int,
    val songId: Int,
    val position: Int
)

@Entity(
    tableName = "playback_events",
    foreignKeys = [
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["songId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("songId"), Index("playlistId"), Index("sessionId")]
)
data class PlaybackEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songId: Int,
    val playlistId: Int?,
    val timestamp: Long = System.currentTimeMillis(),
    val durationPlayedMs: Long,
    val totalDurationMs: Long,
    val outcome: String, // "COMPLETED", "SKIPPED", "CHAIN_SKIPPED"
    val sessionId: String
)

@Entity(
    tableName = "chain_skip_events",
    foreignKeys = [
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["keeperSongId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("keeperSongId")]
)
data class ChainSkipEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val keeperSongId: Int,
    val chainLength: Int,
    val timestamp: Long = System.currentTimeMillis(),
    val sessionId: String
)

@Entity(
    tableName = "chain_skip_details",
    foreignKeys = [
        ForeignKey(entity = ChainSkipEventEntity::class, parentColumns = ["id"], childColumns = ["chainSkipEventId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["skippedSongId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("chainSkipEventId"), Index("skippedSongId")]
)
data class ChainSkipDetailEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val chainSkipEventId: Long,
    val skippedSongId: Int,
    val positionInChain: Int
)

@Entity(tableName = "ignored_files")
data class IgnoredFileEntity(
    @PrimaryKey val filePath: String,
    val dateIgnored: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "song_sections",
    foreignKeys = [
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["songId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("songId")]
)
data class SongSectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songId: Int,
    val sectionIndex: Int,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val type: String = "SECTION",
    val singerId: Int? = null,
    val singerName: String? = null,
    val isAiAnalyzed: Boolean = false,
    val bpm: Float? = null,
    val analysisTier: String? = null,
    val voice: String? = null // how loud the voice is, one digit (0-9) for every 50 ms; null = unknown
) {
    /** Whether this part is mostly there for the singing. Without an analysis of the voice, the type has to do. */
    fun isSung(): Boolean =
        if (voice == null) type.uppercase() in listOf("VERSE", "CHORUS") else singerId != null

    companion object {
        const val VOICE_STEP_MS = 50L
    }
}

@Entity(
    tableName = "song_part_rules",
    primaryKeys = ["songId", "playlistId"],
    foreignKeys = [
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["songId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("songId"), Index("playlistId")]
)
data class SongPartRuleEntity(
    val songId: Int,
    val playlistId: Int, // 0 = Global (library/all playlists), >0 = Specific playlist override
    val enabledSectionIndices: String, // e.g. "0,1,2,4"
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun getEnabledIndicesList(): List<Int> {
        if (enabledSectionIndices.isBlank()) return emptyList()
        return enabledSectionIndices.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
    }

    fun getEnabledIndicesSet(): Set<Int> {
        if (enabledSectionIndices.isBlank()) return emptySet()
        return LinkedHashSet(getEnabledIndicesList())
    }
}

/** A song waiting to be downloaded. Kept in the database so that nothing is forgotten when the app is closed. */
@Entity(
    tableName = "pending_downloads",
    foreignKeys = [
        ForeignKey(entity = PlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("playlistId")]
)
data class PendingDownloadEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val playlistId: Int?, // the playlist to add the song to, if any
    val position: Int, // its place in that playlist; 0 = at the end
    val listName: String, // playlist or album
    val title: String,
    val artist: String,
    val searchQuery: String?, // null when the video is already known
    val videoId: String? = null,
    val album: String? = null,
    val thumbnail: String? = null,
    val folder: String? = null,
    val songId: Int? = null, // a library song that needs its file again after restoring a backup, or other audio
    val replaceAudio: Boolean = false, // whether [songId] gets other audio
    val urgent: Boolean = false, // asked for by itself, so it goes before whole playlists
    val attempts: Int = 0,
    val nextTryAt: Long = 0,
    val error: String? = null,
    val done: Boolean = false
) {
    val hasFailed: Boolean get() = !done && attempts >= MAX_ATTEMPTS

    companion object {
        const val MAX_ATTEMPTS = 6
    }
}

/** A song waiting for its parts to be found by the server. */
@Entity(
    tableName = "pending_analyses",
    foreignKeys = [
        ForeignKey(entity = SongEntity::class, parentColumns = ["id"], childColumns = ["songId"], onDelete = ForeignKey.CASCADE)
    ]
)
data class PendingAnalysisEntity(
    @PrimaryKey val songId: Int,
    val attempts: Int = 0,
    val nextTryAt: Long = 0,
    val error: String? = null,
    val done: Boolean = false
)
