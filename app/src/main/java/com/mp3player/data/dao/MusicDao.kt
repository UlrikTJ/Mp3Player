package com.mp3player.data.dao

import androidx.room.*
import com.mp3player.data.entity.*
import kotlinx.coroutines.flow.Flow

@Dao
abstract class MusicDao {

    // --- Song Queries ---
    @Query("SELECT * FROM songs ORDER BY dateAdded DESC")
    abstract fun getAllSongsFlow(): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs")
    abstract suspend fun getAllSongsSync(): List<SongEntity>

    @Query("SELECT filePath FROM songs")
    abstract suspend fun getAllSongFilePaths(): List<String>

    @Query("SELECT * FROM songs WHERE id = :songId")
    abstract suspend fun getSongById(songId: Int): SongEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertSong(song: SongEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertSongs(songs: List<SongEntity>): List<Long>

    @Update
    abstract suspend fun updateSong(song: SongEntity)

    @Update
    abstract suspend fun updateSongs(songs: List<SongEntity>)

    @Query("UPDATE songs SET baseWeight = :weight WHERE id = :songId")
    abstract suspend fun updateSongWeight(songId: Int, weight: Float)

    @Query("UPDATE songs SET title = :title WHERE id = :songId")
    abstract suspend fun updateSongTitle(songId: Int, title: String)

    @Query("UPDATE songs SET artworkPath = :artworkPath WHERE id = :songId AND (artworkPath IS NULL OR artworkPath = '')")
    abstract suspend fun setMissingArtwork(songId: Int, artworkPath: String)

    @Query("UPDATE songs SET baseWeight = 1.0 WHERE id IN (SELECT songId FROM playlist_songs WHERE playlistId = :playlistId)")
    abstract suspend fun resetPlaylistSongWeights(playlistId: Int)

    @Delete
    abstract suspend fun deleteSong(song: SongEntity)

    // --- Playlist Queries ---
    @Query("SELECT * FROM playlists ORDER BY name ASC")
    abstract fun getAllPlaylistsFlow(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists WHERE id = :playlistId LIMIT 1")
    abstract suspend fun getPlaylistById(playlistId: Int): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertPlaylist(playlist: PlaylistEntity): Long

    @Delete
    abstract suspend fun deletePlaylist(playlist: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    abstract suspend fun deletePlaylistById(playlistId: Int)

    @Query("UPDATE playlists SET name = :newName WHERE id = :playlistId")
    abstract suspend fun renamePlaylist(playlistId: Int, newName: String)

    // --- PlaylistSong Junction Queries ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertPlaylistSongCrossRef(crossRef: PlaylistSongCrossRef)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertPlaylistSongCrossRefs(crossRefs: List<PlaylistSongCrossRef>)

    @Query("SELECT COALESCE(MAX(position), 0) FROM playlist_songs WHERE playlistId = :playlistId")
    abstract suspend fun getLastPlaylistPosition(playlistId: Int): Int

    @Query("SELECT COUNT(*) FROM playlist_songs WHERE playlistId = :playlistId AND songId = :songId")
    abstract suspend fun countInPlaylist(playlistId: Int, songId: Int): Int

    /** Adds the song at the end; does nothing when it is already in the playlist. */
    @Transaction
    open suspend fun appendSongToPlaylist(playlistId: Int, songId: Int) {
        if (countInPlaylist(playlistId, songId) > 0) return
        insertPlaylistSongCrossRef(PlaylistSongCrossRef(playlistId, songId, getLastPlaylistPosition(playlistId) + 1))
    }

    // --- Download Queue ---
    @Insert
    abstract suspend fun insertPendingDownloads(downloads: List<PendingDownloadEntity>)

    @Query("SELECT * FROM pending_downloads ORDER BY id")
    abstract fun getPendingDownloadsFlow(): Flow<List<PendingDownloadEntity>>

    @Query("SELECT * FROM pending_downloads ORDER BY id")
    abstract suspend fun getPendingDownloads(): List<PendingDownloadEntity>

    /** The next song to try: urgent ones first, then new ones, then those that failed the fewest times. */
    @Query("SELECT * FROM pending_downloads WHERE done = 0 AND attempts < ${PendingDownloadEntity.MAX_ATTEMPTS} AND nextTryAt <= :now ORDER BY urgent DESC, attempts, id LIMIT 1")
    abstract suspend fun nextPendingDownload(now: Long): PendingDownloadEntity?

    @Query("SELECT MIN(nextTryAt) FROM pending_downloads WHERE done = 0 AND attempts < ${PendingDownloadEntity.MAX_ATTEMPTS}")
    abstract suspend fun nextDownloadRetryAt(): Long?

    @Query("UPDATE pending_downloads SET attempts = :attempts, nextTryAt = :nextTryAt, error = :error WHERE id = :id")
    abstract suspend fun markDownloadFailed(id: Int, attempts: Int, nextTryAt: Long, error: String)

    @Query("UPDATE pending_downloads SET done = 1, error = NULL WHERE id = :id")
    abstract suspend fun markDownloadDone(id: Int)

    @Query("UPDATE pending_downloads SET attempts = 0, nextTryAt = 0 WHERE done = 0")
    abstract suspend fun retryAllDownloads()

    @Query("DELETE FROM pending_downloads WHERE done = 1")
    abstract suspend fun deleteFinishedDownloads()

    @Query("DELETE FROM pending_downloads")
    abstract suspend fun clearDownloads()

    @Query("DELETE FROM pending_downloads WHERE urgent = 1 AND (done = 1 OR attempts >= ${PendingDownloadEntity.MAX_ATTEMPTS}) AND ((:videoId IS NOT NULL AND videoId = :videoId) OR (:songId IS NOT NULL AND songId = :songId))")
    abstract suspend fun forgetEndedDownload(videoId: String?, songId: Int?)

    /** Gives a song other audio. Its parts, and the choice among them, described the audio before. */
    @Transaction
    open suspend fun replaceSongAudio(song: SongEntity) {
        updateSong(song)
        deletePartRulesForSong(song.id)
        deleteSectionsForSong(song.id)
    }

    /** Gives a library song its audio file back; everything else about the song stays. */
    @Query("UPDATE songs SET filePath = :filePath, durationMs = :durationMs, replayGainDb = :replayGainDb WHERE id = :songId")
    abstract suspend fun updateSongFile(songId: Int, filePath: String, durationMs: Long, replayGainDb: Float)

    // --- Songs waiting for an analysis of their parts ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertPendingAnalyses(songs: List<PendingAnalysisEntity>)

    @Query("SELECT p.*, s.title, s.artist FROM pending_analyses p INNER JOIN songs s ON s.id = p.songId ORDER BY p.rowid")
    abstract fun getPendingAnalysesFlow(): Flow<List<QueuedAnalysis>>

    @Query("SELECT p.*, s.title, s.artist FROM pending_analyses p INNER JOIN songs s ON s.id = p.songId ORDER BY p.rowid")
    abstract suspend fun getPendingAnalyses(): List<QueuedAnalysis>

    @Query("SELECT p.*, s.title, s.artist FROM pending_analyses p INNER JOIN songs s ON s.id = p.songId WHERE p.done = 0 AND p.attempts < ${PendingDownloadEntity.MAX_ATTEMPTS} AND p.nextTryAt <= :now ORDER BY p.attempts, p.rowid LIMIT 1")
    abstract suspend fun nextPendingAnalysis(now: Long): QueuedAnalysis?

    @Query("SELECT MIN(nextTryAt) FROM pending_analyses WHERE done = 0 AND attempts < ${PendingDownloadEntity.MAX_ATTEMPTS}")
    abstract suspend fun nextAnalysisRetryAt(): Long?

    @Query("UPDATE pending_analyses SET attempts = :attempts, nextTryAt = :nextTryAt, error = :error WHERE songId = :songId")
    abstract suspend fun markAnalysisFailed(songId: Int, attempts: Int, nextTryAt: Long, error: String)

    @Query("UPDATE pending_analyses SET done = 1, error = NULL WHERE songId = :songId")
    abstract suspend fun markAnalysisDone(songId: Int)

    @Query("UPDATE pending_analyses SET attempts = 0, nextTryAt = 0 WHERE done = 0")
    abstract suspend fun retryAllAnalyses()

    @Query("DELETE FROM pending_analyses WHERE done = 1")
    abstract suspend fun deleteFinishedAnalyses()

    @Query("DELETE FROM pending_analyses")
    abstract suspend fun clearAnalyses()

    @Query("SELECT DISTINCT songId, analysisTier FROM song_sections WHERE isAiAnalyzed = 1")
    abstract suspend fun getAnalysisTiers(): List<SongAnalysisTier>

    @Query("SELECT DISTINCT songId FROM song_part_rules")
    abstract suspend fun getSongIdsWithPartRules(): List<Int>

    // --- Everything, for a backup ---
    @Query("SELECT * FROM playlist_songs ORDER BY playlistId, position")
    abstract suspend fun getAllPlaylistSongs(): List<PlaylistSongCrossRef>

    @Query("SELECT * FROM playback_events ORDER BY id")
    abstract suspend fun getAllPlaybackEvents(): List<PlaybackEventEntity>

    @Query("SELECT * FROM chain_skip_events ORDER BY id")
    abstract suspend fun getAllChainSkipEvents(): List<ChainSkipEventEntity>

    @Query("SELECT * FROM chain_skip_details ORDER BY id")
    abstract suspend fun getAllChainSkipDetails(): List<ChainSkipDetailEntity>

    @Query("SELECT * FROM song_sections ORDER BY songId, sectionIndex")
    abstract suspend fun getAllSections(): List<SongSectionEntity>

    @Query("SELECT * FROM song_part_rules")
    abstract suspend fun getAllPartRules(): List<SongPartRuleEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertPlaybackEvents(events: List<PlaybackEventEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertPartRules(rules: List<SongPartRuleEntity>)

    @Query("SELECT COUNT(*) FROM playlists WHERE id = :playlistId")
    abstract suspend fun countPlaylists(playlistId: Int): Int

    /** Puts the song at its place in the playlist, unless the playlist was deleted in the meantime. */
    @Transaction
    open suspend fun completeDownload(download: PendingDownloadEntity, songId: Int) {
        val playlistId = download.playlistId
        if (playlistId != null && countPlaylists(playlistId) > 0 && countInPlaylist(playlistId, songId) == 0) {
            val position = if (download.position > 0) download.position else getLastPlaylistPosition(playlistId) + 1
            insertPlaylistSongCrossRef(PlaylistSongCrossRef(playlistId, songId, position))
        }
        markDownloadDone(download.id)
    }

    @Query("DELETE FROM playlist_songs WHERE playlistId = :playlistId")
    abstract suspend fun clearPlaylistSongs(playlistId: Int)

    @Transaction
    open suspend fun updatePlaylistOrder(playlistId: Int, crossRefs: List<PlaylistSongCrossRef>) {
        clearPlaylistSongs(playlistId)
        insertPlaylistSongCrossRefs(crossRefs)
    }

    @Query("""
        SELECT * FROM songs 
        WHERE id NOT IN (SELECT songId FROM playlist_songs WHERE playlistId = :playlistId)
        ORDER BY title ASC
    """)
    abstract fun getSongsNotInPlaylistFlow(playlistId: Int): Flow<List<SongEntity>>

    @Query("""
        SELECT s.* FROM songs s
        INNER JOIN playlist_songs ps ON s.id = ps.songId
        WHERE ps.playlistId = :playlistId
        ORDER BY ps.position ASC
    """)
    abstract fun getSongsForPlaylistFlow(playlistId: Int): Flow<List<SongEntity>>

    @Query("""
        SELECT s.* FROM songs s
        INNER JOIN playlist_songs ps ON s.id = ps.songId
        WHERE ps.playlistId = :playlistId
        ORDER BY ps.position ASC
    """)
    abstract suspend fun getSongsForPlaylist(playlistId: Int): List<SongEntity>

    @Query("DELETE FROM playlist_songs WHERE playlistId = :playlistId AND songId = :songId")
    abstract suspend fun removeSongFromPlaylist(playlistId: Int, songId: Int)

    @Query("DELETE FROM playback_events WHERE playlistId = :playlistId")
    abstract suspend fun deletePlaybackEventsForPlaylist(playlistId: Int)

    @Query("DELETE FROM playback_events WHERE playlistId = :playlistId AND outcome IN ('SKIPPED', 'CHAIN_SKIPPED')")
    abstract suspend fun deleteSkipEventsForPlaylist(playlistId: Int)

    // Same scope as getPlaylistKeepersLeaderboardFlow: only sessions that played this playlist
    @Query("""
        DELETE FROM chain_skip_events
        WHERE keeperSongId IN (SELECT songId FROM playlist_songs WHERE playlistId = :playlistId)
        AND sessionId IN (SELECT DISTINCT sessionId FROM playback_events WHERE playlistId = :playlistId)
    """)
    abstract suspend fun deleteKeeperEventsForPlaylist(playlistId: Int)

    // --- Stats & History Logging ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertPlaybackEvent(event: PlaybackEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertChainSkipEvent(event: ChainSkipEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertChainSkipDetails(details: List<ChainSkipDetailEntity>)

    @Transaction
    open suspend fun logChainSkip(keeperEvent: ChainSkipEventEntity, skippedSongs: List<Int>): Long {
        val eventId = insertChainSkipEvent(keeperEvent)
        val details = skippedSongs.mapIndexed { index, skippedId ->
            ChainSkipDetailEntity(
                chainSkipEventId = eventId,
                skippedSongId = skippedId,
                positionInChain = index + 1
            )
        }
        insertChainSkipDetails(details)
        return eventId
    }

    // --- Stats Calculation Models ---
    @Query("""
        SELECT 
            s.id as songId,
            s.title,
            s.artist,
            s.baseWeight,
            COALESCE(pe_stats.playCount, 0) as playCount,
            COALESCE(pe_stats.skipCount, 0) as skipCount,
            COALESCE(cse_stats.keeperCount, 0) as keeperCount
        FROM songs s
        LEFT JOIN (
            SELECT songId,
                   SUM(CASE WHEN outcome = 'COMPLETED' THEN 1 ELSE 0 END) as playCount,
                   SUM(CASE WHEN outcome IN ('SKIPPED', 'CHAIN_SKIPPED') THEN 1 ELSE 0 END) as skipCount
            FROM playback_events
            GROUP BY songId
        ) pe_stats ON s.id = pe_stats.songId
        LEFT JOIN (
            SELECT keeperSongId, COUNT(*) as keeperCount
            FROM chain_skip_events
            GROUP BY keeperSongId
        ) cse_stats ON s.id = cse_stats.keeperSongId
    """)
    abstract fun getSongStatsFlow(): Flow<List<SongStats>>

    @Query("""
        SELECT 
            s.id as songId,
            s.title,
            s.artist,
            s.baseWeight,
            COALESCE(pe_stats.playCount, 0) as playCount,
            COALESCE(pe_stats.skipCount, 0) as skipCount,
            COALESCE(cse_stats.keeperCount, 0) as keeperCount
        FROM songs s
        LEFT JOIN (
            SELECT songId,
                   SUM(CASE WHEN outcome = 'COMPLETED' THEN 1 ELSE 0 END) as playCount,
                   SUM(CASE WHEN outcome IN ('SKIPPED', 'CHAIN_SKIPPED') THEN 1 ELSE 0 END) as skipCount
            FROM playback_events
            GROUP BY songId
        ) pe_stats ON s.id = pe_stats.songId
        LEFT JOIN (
            SELECT keeperSongId, COUNT(*) as keeperCount
            FROM chain_skip_events
            GROUP BY keeperSongId
        ) cse_stats ON s.id = cse_stats.keeperSongId
    """)
    abstract suspend fun getSongStatsSync(): List<SongStats>

    @Query("SELECT * FROM playlists ORDER BY name ASC")
    abstract suspend fun getAllPlaylistsSync(): List<PlaylistEntity>

    @Query("""
        SELECT s.* FROM songs s
        INNER JOIN playlist_songs ps ON s.id = ps.songId
        WHERE ps.playlistId = :playlistId
        ORDER BY ps.position ASC
    """)
    abstract suspend fun getSongsForPlaylistSync(playlistId: Int): List<SongEntity>

    @Query("""
        SELECT 
            s.id as songId,
            s.title,
            s.artist,
            s.baseWeight,
            COALESCE(pe_playlist.playCount, pe_global.playCount, 0) as playCount,
            COALESCE(pe_playlist.skipCount, pe_global.skipCount, 0) as skipCount,
            COALESCE(cse_stats.keeperCount, 0) as keeperCount
        FROM songs s
        INNER JOIN playlist_songs ps ON s.id = ps.songId
        LEFT JOIN (
            SELECT songId,
                   SUM(CASE WHEN outcome = 'COMPLETED' THEN 1 ELSE 0 END) as playCount,
                   SUM(CASE WHEN outcome IN ('SKIPPED', 'CHAIN_SKIPPED') THEN 1 ELSE 0 END) as skipCount
            FROM playback_events
            WHERE playlistId = :playlistId
            GROUP BY songId
        ) pe_playlist ON s.id = pe_playlist.songId
        LEFT JOIN (
            SELECT songId,
                   SUM(CASE WHEN outcome = 'COMPLETED' THEN 1 ELSE 0 END) as playCount,
                   SUM(CASE WHEN outcome IN ('SKIPPED', 'CHAIN_SKIPPED') THEN 1 ELSE 0 END) as skipCount
            FROM playback_events
            GROUP BY songId
        ) pe_global ON s.id = pe_global.songId
        LEFT JOIN (
            SELECT cse.keeperSongId, COUNT(*) as keeperCount
            FROM chain_skip_events cse
            WHERE cse.sessionId IN (SELECT DISTINCT pe2.sessionId FROM playback_events pe2 WHERE pe2.playlistId = :playlistId)
            GROUP BY cse.keeperSongId
        ) cse_stats ON s.id = cse_stats.keeperSongId
        WHERE ps.playlistId = :playlistId
    """)
    abstract suspend fun getPlaylistSongStatsSync(playlistId: Int): List<SongStats>

    @Query("""
        SELECT 
            s.id as songId,
            s.title,
            s.artist,
            s.baseWeight,
            COALESCE(pe_playlist.playCount, pe_global.playCount, 0) as playCount,
            COALESCE(pe_playlist.skipCount, pe_global.skipCount, 0) as skipCount,
            COALESCE(cse_stats.keeperCount, 0) as keeperCount
        FROM songs s
        INNER JOIN playlist_songs ps ON s.id = ps.songId
        LEFT JOIN (
            SELECT songId,
                   SUM(CASE WHEN outcome = 'COMPLETED' THEN 1 ELSE 0 END) as playCount,
                   SUM(CASE WHEN outcome IN ('SKIPPED', 'CHAIN_SKIPPED') THEN 1 ELSE 0 END) as skipCount
            FROM playback_events
            WHERE playlistId = :playlistId
            GROUP BY songId
        ) pe_playlist ON s.id = pe_playlist.songId
        LEFT JOIN (
            SELECT songId,
                   SUM(CASE WHEN outcome = 'COMPLETED' THEN 1 ELSE 0 END) as playCount,
                   SUM(CASE WHEN outcome IN ('SKIPPED', 'CHAIN_SKIPPED') THEN 1 ELSE 0 END) as skipCount
            FROM playback_events
            GROUP BY songId
        ) pe_global ON s.id = pe_global.songId
        LEFT JOIN (
            SELECT cse.keeperSongId, COUNT(*) as keeperCount
            FROM chain_skip_events cse
            WHERE cse.sessionId IN (SELECT DISTINCT pe2.sessionId FROM playback_events pe2 WHERE pe2.playlistId = :playlistId)
            GROUP BY cse.keeperSongId
        ) cse_stats ON s.id = cse_stats.keeperSongId
        WHERE ps.playlistId = :playlistId
    """)
    abstract fun getPlaylistSongStatsFlow(playlistId: Int): Flow<List<SongStats>>

    @Query("""
        SELECT 
            s.id as songId,
            s.title,
            s.artist,
            COUNT(cse.id) as count
        FROM chain_skip_events cse
        INNER JOIN songs s ON cse.keeperSongId = s.id
        GROUP BY s.id
        ORDER BY count DESC
    """)
    abstract fun getKeepersLeaderboardFlow(): Flow<List<KeeperLeaderboardEntry>>

    @Query("""
        SELECT 
            s.id as songId,
            s.title,
            s.artist,
            COUNT(cse.id) as count
        FROM chain_skip_events cse
        INNER JOIN songs s ON cse.keeperSongId = s.id
        WHERE cse.sessionId IN (SELECT DISTINCT pe.sessionId FROM playback_events pe WHERE pe.playlistId = :playlistId)
        GROUP BY s.id
        ORDER BY count DESC
    """)
    abstract fun getPlaylistKeepersLeaderboardFlow(playlistId: Int): Flow<List<KeeperLeaderboardEntry>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertIgnoredFile(ignored: IgnoredFileEntity)

    @Query("SELECT filePath FROM ignored_files")
    abstract suspend fun getAllIgnoredFilePaths(): List<String>

    @Query("DELETE FROM ignored_files")
    abstract suspend fun clearAllIgnoredFiles()

    // Song Sections
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertSongSections(sections: List<SongSectionEntity>)

    @Query("SELECT * FROM song_sections WHERE songId = :songId ORDER BY sectionIndex ASC")
    abstract suspend fun getSectionsForSong(songId: Int): List<SongSectionEntity>

    @Query("SELECT * FROM song_sections WHERE songId = :songId ORDER BY sectionIndex ASC")
    abstract fun getSectionsForSongFlow(songId: Int): Flow<List<SongSectionEntity>>

    @Query("DELETE FROM song_sections WHERE songId = :songId")
    abstract suspend fun deleteSectionsForSong(songId: Int)

    // Song Part Rules (Global vs Playlist-specific)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertOrUpdatePartRule(rule: SongPartRuleEntity)

    @Query("SELECT * FROM song_part_rules WHERE songId = :songId AND playlistId = :playlistId")
    abstract suspend fun getPartRule(songId: Int, playlistId: Int): SongPartRuleEntity?

    @Query("SELECT * FROM song_part_rules WHERE songId = :songId AND playlistId = :playlistId")
    abstract fun getPartRuleFlow(songId: Int, playlistId: Int): Flow<SongPartRuleEntity?>

    @Query("SELECT * FROM song_part_rules WHERE songId = :songId")
    abstract fun getPartRulesForSongFlow(songId: Int): Flow<List<SongPartRuleEntity>>

    @Query("SELECT * FROM song_part_rules WHERE songId = :songId")
    abstract suspend fun getPartRulesForSong(songId: Int): List<SongPartRuleEntity>

    @Query("DELETE FROM song_part_rules WHERE songId = :songId AND playlistId = :playlistId")
    abstract suspend fun deletePartRule(songId: Int, playlistId: Int)

    @Query("DELETE FROM song_part_rules WHERE songId = :songId")
    abstract suspend fun deletePartRulesForSong(songId: Int)

    /** Part rules refer to section numbers, so they only survive when the old numbering still applies. */
    @Transaction
    open suspend fun replaceSections(songId: Int, sections: List<SongSectionEntity>, clearRules: Boolean) {
        if (clearRules) deletePartRulesForSong(songId)
        deleteSectionsForSong(songId)
        insertSongSections(sections)
    }
}

data class QueuedAnalysis(
    val songId: Int,
    val title: String,
    val artist: String,
    val attempts: Int,
    val nextTryAt: Long,
    val error: String?,
    val done: Boolean
) {
    val hasFailed: Boolean get() = !done && attempts >= PendingDownloadEntity.MAX_ATTEMPTS
}

data class SongAnalysisTier(val songId: Int, val analysisTier: String?)

data class SongStats(
    val songId: Int,
    val title: String,
    val artist: String,
    val baseWeight: Float,
    val playCount: Int,
    val skipCount: Int,
    val keeperCount: Int
) {
    val totalPlays: Int get() = playCount + skipCount
    val skipRate: Float get() = if (totalPlays > 0) skipCount.toFloat() / totalPlays else 0f
}

data class KeeperLeaderboardEntry(
    val songId: Int,
    val title: String,
    val artist: String,
    val count: Int
)
