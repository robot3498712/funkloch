package app.simple.felicity.engine.subsonic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import app.simple.felicity.repository.subsonic.playlistTarget

class PlaylistTargetTest {
    @Test
    fun findsTheStream() {
        assertEquals("http://radio.example:80/2", playlistTarget("http://radio.example:80/2\r\n"))
        assertEquals("https://a.example/x", playlistTarget("#EXTM3U\n#EXTINF:-1,Name\nhttps://a.example/x\nhttps://b.example/y"))
        assertEquals("http://a.example/;?id=1", playlistTarget("[playlist]\nNumberOfEntries=1\nFile1=http://a.example/;?id=1\nTitle1=A"))
        assertNull(playlistTarget("#EXTM3U\nfile:///etc/hosts\n"))
    }
}
