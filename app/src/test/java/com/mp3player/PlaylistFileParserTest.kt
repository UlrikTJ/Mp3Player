package com.mp3player

import com.mp3player.util.PlaylistFileParser
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistFileParserTest {
    private fun parse(text: String) = PlaylistFileParser.parse(text.lineSequence())

    @Test
    fun readsM3uTitlesInsteadOfTags() {
        val m3u = "#EXTM3U\n#EXTINF:200,Queen - Under Pressure\n/music/a.mp3\n#EXTGRP:x\nC:\\Music\\David_Bowie - Heroes.mp3"
        assertEquals(listOf("Queen - Under Pressure", "David Bowie - Heroes"), parse(m3u))
    }

    @Test
    fun readsSpotifyCsvByColumnName() {
        val csv = "\uFEFF\"Track URI\",\"Track Name\",\"Artist Name(s)\"\nspotify:track:1,\"Hello, Goodbye\",The Beatles;Someone"
        assertEquals(listOf("The Beatles, Someone - Hello, Goodbye"), parse(csv))
    }

    @Test
    fun readsPlainTextEvenWhenTheFirstSongLooksLikeAHeader() {
        assertEquals(listOf("Artist - Song", "Queen - Bicycle Race"), parse("Artist - Song\n\nQueen - Bicycle Race"))
        assertEquals(listOf("Queen - Bicycle Race"), parse("Queen,Bicycle Race"))
    }
}
