package com.mp3player.backup

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.ExclusionStrategy
import com.google.gson.FieldAttributes
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.mp3player.data.database.AppDatabase
import com.mp3player.data.entity.*
import com.mp3player.download.TrackDownloader
import java.io.File
import java.io.Reader
import java.io.Writer

/** Everything in the app except the audio files, which are downloaded again when a backup is restored. */
class BackupFile(
    val app: String? = null,
    val format: Int = 0,
    val createdAt: Long = 0,
    val settings: Map<String, Map<String, String>>? = null, // file -> key -> value
    val songs: List<SongEntity>? = null,
    val playlists: List<PlaylistEntity>? = null,
    val playlistSongs: List<PlaylistSongCrossRef>? = null,
    val playbackEvents: List<PlaybackEventEntity>? = null,
    val chainSkipEvents: List<ChainSkipEventEntity>? = null,
    val chainSkipDetails: List<ChainSkipDetailEntity>? = null,
    val sections: List<SongSectionEntity>? = null,
    val partRules: List<SongPartRuleEntity>? = null,
    val ignoredFiles: List<String>? = null,
    val pendingDownloads: List<PendingDownloadEntity>? = null
) {
    val contents: String get() = "${counted(playlists.orEmpty().size, "playlist")} and ${counted(songs.orEmpty().size, "song")}"
}

fun counted(count: Int, what: String) = if (count == 1) "1 $what" else "$count ${what}s"

object LibraryBackup {
    private const val APP = "Mp3Player"
    private const val FORMAT = 1

    /** [toDownload] songs get their file back from the server; [withoutFile] cannot, as they never came from there. */
    class RestoreResult(val newSongs: Int, val newPlaylists: Int, val toDownload: Int, val withoutFile: Int)

    private enum class Type { TEXT, NUMBER, SWITCH }

    // Only known settings with a known type: the app would crash on reading a value of another type
    private val settings = mapOf(
        "Mp3PlayerPrefs" to mapOf(
            "server_ip" to Type.TEXT, "cooldown_formula" to Type.TEXT, "library_view_mode" to Type.TEXT, "voice_engine_mode" to Type.TEXT,
            "crossfade_seconds" to Type.NUMBER, "repeat_mode" to Type.NUMBER,
            "weighted_shuffle" to Type.SWITCH, "skip_penalty" to Type.SWITCH, "keeper_bonus" to Type.SWITCH, "is_looping" to Type.SWITCH,
            "volume_normalization" to Type.SWITCH, "sponsor_block" to Type.SWITCH, "autoplay_radio" to Type.SWITCH
        ),
        "equalizer" to mapOf(
            "enabled" to Type.SWITCH, "bass" to Type.NUMBER, "virtualizer" to Type.NUMBER, "levels" to Type.TEXT
        )
    )

    private val gson = GsonBuilder().addSerializationExclusionStrategy(object : ExclusionStrategy {
        override fun shouldSkipClass(type: Class<*>) = false
        override fun shouldSkipField(field: FieldAttributes) =
            field.declaringClass == SongEntity::class.java && field.name == "instanceId" // only means something while the app runs
    }).create()

    suspend fun create(context: Context, db: AppDatabase): BackupFile = db.withTransaction {
        val dao = db.musicDao()
        BackupFile(
            app = APP,
            format = FORMAT,
            createdAt = System.currentTimeMillis(),
            settings = readSettings(context),
            songs = dao.getAllSongsSync(),
            playlists = dao.getAllPlaylistsSync(),
            playlistSongs = dao.getAllPlaylistSongs(),
            playbackEvents = dao.getAllPlaybackEvents(),
            chainSkipEvents = dao.getAllChainSkipEvents(),
            chainSkipDetails = dao.getAllChainSkipDetails(),
            sections = dao.getAllSections(),
            partRules = dao.getAllPartRules(),
            ignoredFiles = dao.getAllIgnoredFilePaths(),
            pendingDownloads = dao.getPendingDownloads().filter { !it.done }
        )
    }

    fun write(backup: BackupFile, writer: Writer) = gson.toJson(backup, writer)

    /** Throws an [IllegalArgumentException] with a message for the user when this is not a usable backup. */
    fun read(reader: Reader): BackupFile {
        val backup = try {
            gson.fromJson(reader, BackupFile::class.java)
        } catch (e: JsonParseException) {
            null
        }
        require(backup != null && backup.app == APP && backup.songs != null) { "This file is not a backup of this app" }
        require(backup.format <= FORMAT) { "This backup was made by a newer version of the app" }
        return backup
    }

    /**
     * Adds the backup to the library. Nothing that is already there is removed, and restoring twice changes nothing.
     * Either everything is added or, if something is wrong, nothing.
     */
    suspend fun restore(
        db: AppDatabase,
        backup: BackupFile,
        fileExists: (String) -> Boolean = { File(it).exists() }
    ): RestoreResult = db.withTransaction {
        val dao = db.musicDao()
        val saved = backup.songs.orEmpty()

        // Songs
        val library = dao.getAllSongsSync()
        val byVideo = library.filter { !it.youtubeVideoId.isNullOrBlank() }.associateBy { it.youtubeVideoId }
        val byPath = library.associateBy { it.filePath }
        fun nameKey(song: SongEntity) = "${song.title}\n${song.artist}".lowercase()
        val byName = library.associateBy(::nameKey)
        val songIds = HashMap<Int, Int>() // id in the backup -> id in the library
        val songsWithNewData = HashSet<Int>() // ids in the backup of songs whose parts may be taken over
        val sameAudio = HashSet<Int>()
        for (song in saved) {
            val sameRecording = byVideo[song.youtubeVideoId?.ifBlank { null }] ?: byPath[song.filePath]
            val known = sameRecording ?: byName[nameKey(song)]
            if (known == null) {
                songIds[song.id] = dao.insertSong(song.copy(id = 0, artworkPath = song.artworkPath?.takeIf { isUsable(it, fileExists) })).toInt()
                songsWithNewData += song.id
            } else {
                songIds[song.id] = known.id
                if (known.baseWeight == 1.0f && song.baseWeight != 1.0f) dao.updateSongWeight(known.id, song.baseWeight)
                if (sameRecording != null) sameAudio += song.id
            }
        }

        // Playlists: one with the same name is filled up, others are added
        val present = dao.getAllPlaylistsSync().toMutableList()
        val playlistIds = HashMap<Int, Int>()
        var newPlaylists = 0
        for (playlist in backup.playlists.orEmpty()) {
            val known = present.firstOrNull { it.name == playlist.name }
            if (known != null) present.remove(known) else newPlaylists++
            playlistIds[playlist.id] = known?.id ?: dao.insertPlaylist(playlist.copy(id = 0)).toInt()
        }
        val songsInPlaylist = dao.getAllPlaylistSongs().groupBy { it.playlistId }
        for ((savedId, refs) in backup.playlistSongs.orEmpty().groupBy { it.playlistId }) {
            val playlistId = playlistIds[savedId] ?: continue
            val before = songsInPlaylist[playlistId].orEmpty()
            val inside = before.map { it.songId }.toMutableSet()
            val offset = before.maxOfOrNull { it.position } ?: 0
            dao.insertPlaylistSongCrossRefs(refs.sortedBy { it.position }.mapNotNull { ref ->
                songIds[ref.songId]?.takeIf { inside.add(it) }?.let { PlaylistSongCrossRef(playlistId, it, offset + ref.position) }
            })
        }

        // Statistics
        val knownEvents = dao.getAllPlaybackEvents().map { Triple(it.songId, it.timestamp, it.outcome) }.toHashSet()
        dao.insertPlaybackEvents(backup.playbackEvents.orEmpty().mapNotNull { event ->
            val songId = songIds[event.songId] ?: return@mapNotNull null
            if (!knownEvents.add(Triple(songId, event.timestamp, event.outcome))) return@mapNotNull null
            event.copy(id = 0, songId = songId, playlistId = event.playlistId?.let { playlistIds[it] })
        })
        val knownChains = dao.getAllChainSkipEvents().map { it.keeperSongId to it.timestamp }.toHashSet()
        val details = backup.chainSkipDetails.orEmpty().groupBy { it.chainSkipEventId }
        for (chain in backup.chainSkipEvents.orEmpty()) {
            val songId = songIds[chain.keeperSongId] ?: continue
            if (!knownChains.add(songId to chain.timestamp)) continue
            val chainId = dao.insertChainSkipEvent(chain.copy(id = 0, keeperSongId = songId))
            dao.insertChainSkipDetails(details[chain.id].orEmpty().mapNotNull { detail ->
                songIds[detail.skippedSongId]?.let { detail.copy(id = 0, chainSkipEventId = chainId, skippedSongId = it) }
            })
        }

        // Parts, and the choice of parts, which refers to their numbers
        val rules = backup.partRules.orEmpty().groupBy { it.songId }
        for ((savedId, sections) in backup.sections.orEmpty().groupBy { it.songId }) {
            val songId = songIds[savedId] ?: continue
            if (savedId !in songsWithNewData && savedId !in sameAudio) continue
            val existing = dao.getSectionsForSong(songId)
            if (existing.isEmpty()) {
                dao.insertSongSections(sections.map { it.copy(id = 0, songId = songId) })
            } else if (existing.map { it.startMs to it.endMs } != sections.sortedBy { it.sectionIndex }.map { it.startMs to it.endMs }) {
                continue
            }
            dao.insertPartRules(rules[savedId].orEmpty().mapNotNull { rule ->
                val playlistId = if (rule.playlistId == 0) 0 else playlistIds[rule.playlistId] ?: return@mapNotNull null
                rule.copy(songId = songId, playlistId = playlistId)
            })
        }
        backup.ignoredFiles.orEmpty().forEach { dao.insertIgnoredFile(IgnoredFileEntity(it)) }

        // Downloads that were still waiting, and songs whose file is not on this phone
        val queued = dao.getPendingDownloads().filter { !it.done }
        val knownDownloads = queued.map { Triple(it.playlistId, it.title, it.artist) }.toHashSet()
        val downloads = backup.pendingDownloads.orEmpty().filter { it.songId == null }.mapNotNull { item ->
            val playlistId = item.playlistId?.let { playlistIds[it] ?: return@mapNotNull null }
            if (!knownDownloads.add(Triple(playlistId, item.title, item.artist))) return@mapNotNull null
            item.copy(id = 0, playlistId = playlistId, attempts = 0, nextTryAt = 0, error = null)
        }
        val filesQueued = queued.mapNotNull { it.songId }.toSet()
        val missing = songIds.values.distinct().mapNotNull { dao.getSongById(it) }.filter { !isUsable(it.filePath, fileExists) }
        val (fromServer, ownFiles) = missing.partition { !it.youtubeVideoId.isNullOrBlank() }
        val files = fromServer.filter { it.id !in filesQueued }.map { song ->
            PendingDownloadEntity(
                playlistId = null, position = 0, listName = "Restored songs", title = song.title, artist = song.artist,
                searchQuery = null, videoId = song.youtubeVideoId, album = song.album,
                thumbnail = song.artworkPath?.takeIf { it.startsWith("http") },
                folder = File(song.filePath).parentFile?.name?.takeIf { it != "Music" && it != "files" }?.let(TrackDownloader::folderName),
                songId = song.id
            )
        }
        dao.insertPendingDownloads(files + downloads)

        RestoreResult(songsWithNewData.size, newPlaylists, files.size + downloads.size, ownFiles.size)
    }

    private fun isUsable(path: String, fileExists: (String) -> Boolean) = path.startsWith("http") || fileExists(path)

    private fun readSettings(context: Context) = settings.mapValues { (file, types) ->
        val values = context.getSharedPreferences(file, Context.MODE_PRIVATE).all
        types.keys.mapNotNull { key -> values[key]?.let { key to it.toString() } }.toMap()
    }

    fun restoreSettings(context: Context, backup: BackupFile) {
        for ((file, types) in settings) {
            val saved = backup.settings?.get(file) ?: continue
            context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().apply {
                for ((key, type) in types) {
                    val value = saved[key] ?: continue
                    when (type) {
                        Type.TEXT -> putString(key, value)
                        Type.NUMBER -> value.toIntOrNull()?.let { putInt(key, it) }
                        Type.SWITCH -> value.toBooleanStrictOrNull()?.let { putBoolean(key, it) }
                    }
                }
            }.apply()
        }
    }
}
