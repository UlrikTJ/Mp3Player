package com.mp3player

import com.mp3player.data.network.ServerAccess
import okhttp3.Credentials
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ServerAccessTest {
    @After
    fun reset() = ServerAccess.set("", "")

    @Test
    fun thePasswordOnlyGoesToTheServer() {
        ServerAccess.set("192.168.1.5", " sæsom ")
        val expected = Credentials.basic("mp3player", "sæsom", Charsets.UTF_8)
        assertEquals(expected, ServerAccess.authorizationFor("http://192.168.1.5:8000/stream-audio/abc"))
        for (other in listOf("http://192.168.1.5:9000/x", "https://192.168.1.5:8000/x", "http://192.168.1.50:8000/x",
            "https://i.ytimg.com/a.jpg", "http://192.168.1.5:8000@evil.example/x", "/storage/song.mp3", "content://media/1")) {
            assertNull(other, ServerAccess.authorizationFor(other))
        }
    }

    @Test
    fun nothingIsSentWithoutAPassword() {
        ServerAccess.set("192.168.1.5", "  ")
        assertNull(ServerAccess.authorizationFor("http://192.168.1.5:8000/"))
    }
}
