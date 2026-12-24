package com.mp3player

import android.database.sqlite.SQLiteDatabase
import com.mp3player.data.database.AppDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppDatabaseMigrationTest {

    /** Room compares the upgraded tables with what the app expects and refuses to open the database otherwise. */
    @Test
    fun aDatabaseFromVersion7KeepsItsPartsAndOpens() {
        val app = RuntimeEnvironment.getApplication()
        val schema = JSONObject(File("schemas/com.mp3player.data.database.AppDatabase/7.json").readText()).getJSONObject("database")
        val file = app.getDatabasePath("mp3player_database").apply { parentFile!!.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                fun sql(o: JSONObject) = o.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName"))
                db.execSQL(sql(entity))
                val indices = entity.optJSONArray("indices") ?: continue
                for (k in 0 until indices.length()) db.execSQL(sql(indices.getJSONObject(k)))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO song_sections (songId, sectionIndex, label, startMs, endMs, type, isAiAnalyzed) VALUES (5, 0, 'Verse 1', 0, 9000, 'VERSE', 1)")
            val guess = "INSERT INTO song_sections (songId, sectionIndex, label, startMs, endMs, type, isAiAnalyzed, analysisTier) VALUES "
            db.execSQL("$guess (6, 0, 'Intro', 0, 9000, 'INTRO', 0, 'procedural_fallback'), (7, 0, 'Intro', 0, 9000, 'INTRO', 0, 'procedural_fallback')")
            db.execSQL("INSERT INTO song_part_rules (songId, playlistId, enabledSectionIndices, updatedAt) VALUES (7, 0, '0', 1)")
            db.version = 7
        }
        AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        val database = AppDatabase.getDatabase(app)
        try {
            val section = runBlocking { database.musicDao().getSectionsForSong(5) }.single()
            assertEquals("Verse 1", section.label)
            assertNull("unknown until the song is analysed again", section.voice)
            assertTrue(runBlocking { database.musicDao().getPendingDownloads() }.isEmpty())
            assertTrue(runBlocking { database.musicDao().getPendingAnalyses() }.isEmpty())
            assertTrue("guessed parts are gone", runBlocking { database.musicDao().getSectionsForSong(6) }.isEmpty())
            assertEquals("the user chose among these", 1, runBlocking { database.musicDao().getSectionsForSong(7) }.size)
        } finally {
            database.close()
            AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
    }

    @Test
    fun testMigration1To2SqlHasDateIgnored() {
        val migration12 = AppDatabase.MIGRATION_1_2
        assertEquals(1, migration12.startVersion)
        assertEquals(2, migration12.endVersion)

        val migration23 = AppDatabase.MIGRATION_2_3
        assertEquals(2, migration23.startVersion)
        assertEquals(3, migration23.endVersion)

        val migration34 = AppDatabase.MIGRATION_3_4
        assertEquals(3, migration34.startVersion)
        assertEquals(4, migration34.endVersion)

        val migration45 = AppDatabase.MIGRATION_4_5
        assertEquals(4, migration45.startVersion)
        assertEquals(5, migration45.endVersion)

        val migration56 = AppDatabase.MIGRATION_5_6
        assertEquals(5, migration56.startVersion)
        assertEquals(6, migration56.endVersion)

        val migration67 = AppDatabase.MIGRATION_6_7
        assertEquals(6, migration67.startVersion)
        assertEquals(7, migration67.endVersion)

        assertEquals(7, AppDatabase.MIGRATION_7_8.startVersion)
        assertEquals(8, AppDatabase.MIGRATION_7_8.endVersion)
        assertEquals(9, AppDatabase.MIGRATION_8_9.endVersion)
        assertEquals(10, AppDatabase.MIGRATION_9_10.endVersion)
        assertEquals(11, AppDatabase.MIGRATION_10_11.endVersion)
    }
}
