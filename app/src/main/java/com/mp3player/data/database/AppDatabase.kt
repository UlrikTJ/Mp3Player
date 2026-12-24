package com.mp3player.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.mp3player.data.dao.MusicDao
import com.mp3player.data.entity.*

@Database(
    entities = [
        SongEntity::class,
        PlaylistEntity::class,
        PlaylistSongCrossRef::class,
        PlaybackEventEntity::class,
        ChainSkipEventEntity::class,
        ChainSkipDetailEntity::class,
        IgnoredFileEntity::class,
        SongSectionEntity::class,
        SongPartRuleEntity::class,
        PendingDownloadEntity::class,
        PendingAnalysisEntity::class
    ],
    version = 11,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    
    abstract fun musicDao(): MusicDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        internal val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `ignored_files` (`filePath` TEXT NOT NULL, `dateIgnored` INTEGER NOT NULL, PRIMARY KEY(`filePath`))")
            }
        }

        internal val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_events_playlistId` ON `playback_events` (`playlistId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_events_sessionId` ON `playback_events` (`sessionId`)")
            }
        }

        internal val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `song_sections` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `songId` INTEGER NOT NULL,
                        `sectionIndex` INTEGER NOT NULL,
                        `label` TEXT NOT NULL,
                        `startMs` INTEGER NOT NULL,
                        `endMs` INTEGER NOT NULL,
                        `type` TEXT NOT NULL,
                        `singerId` INTEGER,
                        `singerName` TEXT,
                        FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_sections_songId` ON `song_sections` (`songId`)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `song_part_rules` (
                        `songId` INTEGER NOT NULL,
                        `playlistId` INTEGER NOT NULL,
                        `enabledSectionIndices` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`songId`, `playlistId`),
                        FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_part_rules_songId` ON `song_part_rules` (`songId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_part_rules_playlistId` ON `song_part_rules` (`playlistId`)")
            }
        }

        internal val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `song_sections` ADD COLUMN `isAiAnalyzed` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `song_sections` ADD COLUMN `bpm` REAL DEFAULT NULL")
            }
        }

        internal val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `song_sections` ADD COLUMN `analysisTier` TEXT DEFAULT NULL")
            }
        }

        internal val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `replayGainDb` REAL NOT NULL DEFAULT 0.0")
            }
        }

        internal val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `song_sections` ADD COLUMN `voice` TEXT DEFAULT NULL")
            }
        }

        internal val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_downloads` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`playlistId` INTEGER, `position` INTEGER NOT NULL, `listName` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`artist` TEXT NOT NULL, `searchQuery` TEXT, `videoId` TEXT, `album` TEXT, `thumbnail` TEXT, `folder` TEXT, " +
                        "`attempts` INTEGER NOT NULL, `nextTryAt` INTEGER NOT NULL, `error` TEXT, `done` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`playlistId`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_downloads_playlistId` ON `pending_downloads` (`playlistId`)")
            }
        }

        internal val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `pending_downloads` ADD COLUMN `songId` INTEGER DEFAULT NULL")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_analyses` (`songId` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, " +
                        "`nextTryAt` INTEGER NOT NULL, `error` TEXT, `done` INTEGER NOT NULL, PRIMARY KEY(`songId`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                // Parts that were only guessed from the length of the song; kept where the user already chose among them
                db.execSQL(
                    "DELETE FROM `song_sections` WHERE `isAiAnalyzed` = 0 AND `analysisTier` = 'procedural_fallback' " +
                        "AND `songId` NOT IN (SELECT `songId` FROM `song_part_rules`)"
                )
            }
        }

        internal val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `pending_downloads` ADD COLUMN `replaceAudio` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `pending_downloads` ADD COLUMN `urgent` INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE?.let { return it }
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "mp3player_database"
                )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
