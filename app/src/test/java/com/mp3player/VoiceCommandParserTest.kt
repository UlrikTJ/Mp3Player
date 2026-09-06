package com.mp3player

import com.mp3player.playback.VoiceCommand
import org.junit.Assert.*
import org.junit.Test

class VoiceCommandParserTest {

    private val commandKeywords = mapOf(
        "skip" to VoiceCommand.SKIP,
        "next" to VoiceCommand.SKIP,
        "play" to VoiceCommand.PLAY,
        "resume" to VoiceCommand.PLAY,
        "start" to VoiceCommand.PLAY,
        "pause" to VoiceCommand.PAUSE,
        "stop" to VoiceCommand.PAUSE,
        "previous" to VoiceCommand.PREVIOUS,
        "back" to VoiceCommand.PREVIOUS,
    )

    private fun parseCommand(spokenText: String): VoiceCommand {
        val words = spokenText.lowercase().trim().split("\\s+".toRegex())
        for (word in words) {
            commandKeywords[word]?.let { return it }
        }
        return VoiceCommand.UNKNOWN
    }

    @Test
    fun testExactCommands() {
        assertEquals(VoiceCommand.PLAY, parseCommand("play"))
        assertEquals(VoiceCommand.PAUSE, parseCommand("pause"))
        assertEquals(VoiceCommand.SKIP, parseCommand("skip"))
        assertEquals(VoiceCommand.SKIP, parseCommand("next"))
        assertEquals(VoiceCommand.PREVIOUS, parseCommand("previous"))
        assertEquals(VoiceCommand.PREVIOUS, parseCommand("back"))
    }

    @Test
    fun testPhrasesWithNoise() {
        assertEquals(VoiceCommand.PLAY, parseCommand("hey please play this song"))
        assertEquals(VoiceCommand.PAUSE, parseCommand("could you pause for a second"))
        assertEquals(VoiceCommand.SKIP, parseCommand("please skip to next track"))
        assertEquals(VoiceCommand.PREVIOUS, parseCommand("go back please"))
    }

    @Test
    fun testCaseAndWhitespaceInsensitivity() {
        assertEquals(VoiceCommand.PLAY, parseCommand("   PLAY   "))
        assertEquals(VoiceCommand.PAUSE, parseCommand("PAUSE NOW"))
        assertEquals(VoiceCommand.SKIP, parseCommand("\n\tskip\t"))
    }

    @Test
    fun testUnknownPhrases() {
        assertEquals(VoiceCommand.UNKNOWN, parseCommand("hello world"))
        assertEquals(VoiceCommand.UNKNOWN, parseCommand("what is the weather today"))
        assertEquals(VoiceCommand.UNKNOWN, parseCommand(""))
    }
}
