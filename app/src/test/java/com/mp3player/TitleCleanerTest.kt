package com.mp3player

import com.mp3player.util.TitleCleaner
import org.junit.Assert.assertEquals
import org.junit.Test

class TitleCleanerTest {

    @Test
    fun keepsWordsThatBelongToTheTitle() {
        listOf(
            "Live Forever" to "Oasis",
            "99 Problems" to "JAY-Z",
            "7 rings" to "Ariana Grande",
            "Heroes - 2017 Remaster" to "David Bowie",
            "Stayin (Alive)" to "Bee Gees",
            "Video Killed the Radio Star" to "The Buggles",
            "Oliver (Olive Mix)" to "Someone",
            "1979" to "The Smashing Pumpkins"
        ).forEach { (title, artist) -> assertEquals(title, TitleCleaner.clean(title, artist)) }
    }

    @Test
    fun removesUploadNoise() {
        assertEquals("Creep", TitleCleaner.clean("Radiohead - Creep (Official Video)", "Radiohead"))
        assertEquals("Creep", TitleCleaner.clean("Creep [Official Music Video] [HD]", "Radiohead"))
        assertEquals("Creep", TitleCleaner.clean("Creep Official Video", "Radiohead"))
        assertEquals("Creep", TitleCleaner.clean("Creep (Live at Glastonbury)", "Radiohead"))
        assertEquals("Creep", TitleCleaner.clean("01 - Creep.mp3", "Radiohead"))
        assertEquals("Creep", TitleCleaner.clean("Radiohead - Creep", "Unknown Artist"))
    }

    @Test
    fun neverReturnsAnEmptyTitle() {
        assertEquals("(Official Video)", TitleCleaner.clean("(Official Video)", "Someone"))
    }

    @Test
    fun searchQueryKeepsWholeWords() {
        assertEquals("Alive", TitleCleaner.searchQuery("Alive"))
        assertEquals("Oliver", TitleCleaner.searchQuery("Oliver"))
        assertEquals("Pearl Jam - Alive", TitleCleaner.searchQuery("Pearl Jam - Alive (Official Video).mp3"))
    }
}
