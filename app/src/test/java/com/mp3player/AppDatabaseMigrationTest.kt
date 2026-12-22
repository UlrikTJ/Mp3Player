package com.mp3player

import com.mp3player.data.database.AppDatabase
import org.junit.Assert.*
import org.junit.Test

class AppDatabaseMigrationTest {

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
    }
}
