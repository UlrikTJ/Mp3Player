package com.mp3player

import com.mp3player.data.network.ServerAddress.toBaseUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerAddressTest {
    @Test
    fun acceptsWhatPeopleType() {
        assertEquals("http://192.168.1.5:8000", toBaseUrl("192.168.1.5"))
        assertEquals("http://192.168.1.5:9000", toBaseUrl(" 192.168.1.5:9000 "))
        assertEquals("http://100.1.2.3:8000", toBaseUrl("http://100.1.2.3:8000/"))
        assertEquals("http://my-server.local:8000", toBaseUrl("my-server.local"))
        assertEquals("https://music.example.com", toBaseUrl("https://music.example.com/"))
    }

    @Test
    fun rejectsUnusableInput() {
        listOf("", "   ", "http://", "ftp://host", "my server").forEach { assertNull(it, toBaseUrl(it)) }
    }
}
