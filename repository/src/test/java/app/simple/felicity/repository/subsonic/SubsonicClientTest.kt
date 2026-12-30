package app.simple.felicity.repository.subsonic

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SubsonicClientTest {
    private val server = Server("https://example.invalid:8443/music/", "listener", "test")
    private val client = SubsonicClient(server, "test.app")

    @Test
    fun searchFallbackOnlyForMultiwordMissesOnFirstPage() {
        val words = listOf("pink", "floyd")
        val album = AlbumItem("1", "album", "artist", "2000", "cover", 1)
        val song = client.song(JsonParser.parseString("""{"id":"s"}""").asJsonObject)
        assertTrue(client.fallbackWords(words, 0, Results(albums = listOf(album))).isEmpty())
        assertTrue(client.fallbackWords(words, 0, Results(songs = listOf(song))).isEmpty())
        assertTrue(client.fallbackWords(words, 1, Results()).isEmpty())
        assertTrue(client.fallbackWords(listOf("pink"), 0, Results()).isEmpty())
        assertEquals(listOf("floyd", "pink"), client.fallbackWords(words, 0, Results()))
    }

    @Test
    fun tokenUsesPasswordThenSalt() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", SubsonicClient.token("a", "bc"))
    }

    @Test
    fun normalizeKeepsPortAndPath() {
        assertEquals("https://example.invalid:8443/music", server.base)
        assertEquals("http://example.invalid", Server.normalize(" http://EXAMPLE.INVALID/// "))
        assertEquals(server.key, Server(server.base, server.user, "changed").key)
        assertNotEquals(server.key, Server(server.base, "other", "test").key)
        assertThrows(IllegalArgumentException::class.java) { Server.normalize("file:///music") }
        assertThrows(IllegalArgumentException::class.java) { Server.normalize("https://example.invalid/?q=1") }
    }

    @Test
    fun uriRoundTrip() {
        val song = SongUri(server.key, "../a+b/# %?雪", "al/1. &+%", "flac")
        assertEquals(song, SongUri.parse(song.uri("test.app"), "test.app"))
        assertNull(SongUri.parse(song.uri("test.app"), "other.app"))
        assertFalse(song.filename.contains('/'))
        val noArt = song.copy(cover = "")
        assertEquals(noArt, SongUri.parse(noArt.uri("test.app")))
        assertNull(SongUri.parse("content://test.app.subsonic/song/../abc/a.flac"))
    }

    @Test
    fun stableIdentityIgnoresCoverAndExtension() {
        val ref = SongUri("0123456789abcdef", "tr-456", "al-123", "mp3")
        assertEquals(-2926680895546139511L, ref.hash)
        assertEquals(ref.hash, ref.copy(cover = "other", suffix = "flac").hash)
        assertNotEquals(ref.hash, ref.copy(server = "fedcba9876543210").hash)
    }

    @Test
    fun missingFieldsAndEmptyAlbumList() {
        val data = SubsonicClient.parse("""{"subsonic-response":{"status":"ok","albumList2":{}}}""")
        assertTrue(client.albumList(data).isEmpty())
        val song = client.song(JsonParser.parseString("""{"id":"tr-1","replayGain":null}""").asJsonObject)
        assertEquals("tr-1", song.title)
        assertEquals(0L, song.duration)
        assertNull(song.replayGainTrackGain)
        assertFalse(song.isAvailable)
    }

    @Test
    fun songMapping() {
        val data = JsonParser.parseString("""{"id":"tr-456","albumId":"al-123","title":"Été",
            "duration":86,"size":4000000000,"bitRate":960,"suffix":"flac","discNumber":2,
            "samplingRate":48000,"bitDepth":24,"genres":[{"name":"Rock"}],"replayGain":{"trackGain":-3.5}}""")
        val song = client.song(data.asJsonObject)
        assertEquals(86000L, song.duration)
        assertEquals(4000000000L, song.size)
        assertEquals("ete", song.titleNormalized)
        assertEquals("rock", song.genreNormalized)
        assertEquals("al-123", SongUri.parse(song.uri)?.cover)
        assertEquals("2", song.discNumber)
        assertEquals(48000L, song.sampleRate)
        assertEquals(24L, song.bitPerSample)
        assertEquals("-3.5", song.replayGainTrackGain)
    }

    @Test
    fun protocolErrors() {
        val error = assertThrows(IOException::class.java) {
            SubsonicClient.parse("""{"subsonic-response":{"status":"failed","error":{"code":40,"message":"Denied"}}}""")
        }
        assertTrue(error.message!!.contains("40 Denied"))
        assertThrows(IOException::class.java) { SubsonicClient.parse("<html/>") }
    }

    @Test
    fun keywords() {
        assertNull(AlbumFilter.parse("ordinary query"))
        assertNull(AlbumFilter.parse("y:19"))
        assertEquals(1979..1979, AlbumFilter.parse("y:1979")?.years)
        assertEquals(1975..1985, AlbumFilter.parse("year:1985-1975")?.years)
        assertEquals(1990..9999, AlbumFilter.parse("y:1990-")?.years)
        assertEquals(0..1969, AlbumFilter.parse("y:-1969")?.years)
        assertEquals(1990..1999, AlbumFilter.parse("Y:90s")?.years)
        assertEquals(2000..2009, AlbumFilter.parse("y:00s")?.years)
        val filter = checkNotNull(AlbumFilter.parse("""blue genre:"Jazz Fusion" band"""))
        assertEquals("Jazz Fusion", filter.genre)
        assertEquals(listOf("blue", "band"), filter.words)
        assertTrue(filter.matches(AlbumItem("1", "Blue", "Band", "", "", 1)))
        assertFalse(filter.matches(AlbumItem("2", "Red", "Band", "", "", 1)))
    }

    @Test
    fun starredAlbums() {
        val data = SubsonicClient.parse("""{"subsonic-response":{"status":"ok","albumList2":{"album":[
            {"id":"al-1","name":"A","starred":"2026-01-01T00:00:00Z"},{"id":"al-2","name":"B"}]}}}""")
        val albums = SubsonicClient(Server("https://example.org", "u", "p"), "app").albumList(data)
        assertEquals(listOf(true, false), albums.map { it.starred })
    }

    @Test
    fun radioStations() {
        val client = SubsonicClient(Server("https://example.com", "u", "p"), "app.test")
        val data = SubsonicClient.parse("""{"subsonic-response":{"status":"ok","internetRadioStations":{"internetRadioStation":[
            {"id":"ir-1","name":"fm4","streamUrl":"http://a.example:80/fm4?x=1&y=2"},{"id":"ir-2","name":"bad","streamUrl":"file:///x"}]}}}""")
        val station = client.stationList(data).single()
        val ref = checkNotNull(SongUri.parse(station.uri, "app.test"))
        assertEquals("fm4", station.title)
        assertEquals("http://a.example:80/fm4?x=1&y=2", ref.id)
        assertTrue(ref.radio)
        assertTrue(client.stationList(SubsonicClient.parse("""{"subsonic-response":{"status":"ok","internetRadioStations":{}}}""")).isEmpty())
    }

    @Test
    fun wordsAcrossFields() {
        assertTrue(SubsonicClient.containsAll(listOf("floyd", "Echoes"), "Pink Floyd", "Echoes"))
        assertTrue(SubsonicClient.containsAll(listOf("motley", "feelgood"), "M\u00f6tley Cr\u00fce", null, "Dr. Feelgood"))
        assertFalse(SubsonicClient.containsAll(listOf("floyd", "wall"), "Pink Floyd", "Echoes"))
    }

    @Test
    fun combinedKeywords() {
        val filter = checkNotNull(AlbumFilter.parse("y:70s g:rock"))
        assertEquals(1970..1979, filter.years)
        assertEquals("rock", filter.genre)
        assertTrue(filter.words.isEmpty())
        assertTrue(filter.matches(AlbumItem("1", "A", "B", "1975", "", 1, listOf("Prog Rock"))))
        assertFalse(filter.matches(AlbumItem("2", "A", "B", "1975", "", 1, listOf("Jazz"))))
    }
}
