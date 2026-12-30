package app.simple.felicity.repository.subsonic

import app.simple.felicity.repository.scrobbling.Scrobble
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.SAXException
import java.io.IOException

class PodcastTest {
    private val api = SubsonicClient(Server("https://server.invalid", "listener", "test"), "test.app")
    private val channel = Podcast("https://feed.invalid/rss?secret=token", "Show", "cover", "")

    private fun feed(items: String) = PodcastFeed().parse(
            """<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>$items</channel></rss>""".byteInputStream())

    @Test
    fun subscriptionsMayBeMissingOrContainInvalidEntries() {
        fun parse(json: String) = api.podcastList(JsonParser.parseString(json).asJsonObject)
        assertTrue(parse("{}").isEmpty())
        assertTrue(parse("""{"podcasts":{}}""").isEmpty())
        assertEquals(listOf(channel), parse("""{"podcasts":{"channel":[null,{},{"url":"file:///x"},
            {"id":"1","title":"Show","url":"https://feed.invalid/rss?secret=token","coverArt":"cover"}]}}"""))
    }

    @Test
    fun durations() {
        assertEquals(42L, durationSeconds("42"))
        assertEquals(3730L, durationSeconds("62:10"))
        assertEquals(3723L, durationSeconds("01:02:03"))
        listOf("", "-5", "1:60", "1:x", "2:3:4:5").forEach { assertEquals(0L, durationSeconds(it)) }
    }

    @Test
    fun newestFirstWithMissingMetadataAndBadItemsSkipped() {
        val items = feed("""
            <item><enclosure type="audio/mpeg" url="https://media.invalid/no-title"/></item>
            <item><title>No file</title></item>
            <item><title>Video</title><enclosure type="video/mp4" url="https://media.invalid/file.mp3"/></item>
            <item><title>Bad</title><enclosure type="audio/mpeg" url="file:///x"/></item>
            <item><title>Minimal</title><pubDate>bad</pubDate><enclosure url="https://media.invalid/f.mp3"/></item>
            <item><title>First</title><pubDate>1 Jan 2024 12:00:00 GMT</pubDate>
              <enclosure type="audio/ogg" url="https://media.invalid/first"/></item>
            <item><title><![CDATA[A & B]]></title><guid>two</guid>
              <pubDate>Tue, 02 Jan 2024 10:00:00 +0100</pubDate><itunes:duration>1:23</itunes:duration>
              <itunes:image href="https://media.invalid/pic"/>
              <enclosure type="image/png" url="https://media.invalid/image"/>
              <enclosure type="audio/mpeg" url="https://media.invalid/second?a=1&amp;b=2"/></item>""")
        assertEquals(listOf("A & B", "First", "Minimal"), items.map { it.title })
        assertEquals(83L, items.first().seconds)
        assertEquals("https://media.invalid/pic", items.first().image)
        assertEquals("https://media.invalid/second?a=1&b=2", items.first().url)
        assertEquals(0L, items.last().seconds)
        assertEquals(podcastKey(items.last().url), items.last().key)
    }

    @Test
    fun rejectsDtdAndOversizedInput() {
        assertThrows(SAXException::class.java) {
            PodcastFeed().parse("""<!DOCTYPE rss [<!ENTITY x "test">]><rss><channel/></rss>""".byteInputStream())
        }
        assertThrows(IOException::class.java) { LimitedInput("abcd".byteInputStream(), 3).readBytes() }
    }

    @Test
    fun guidSurvivesRedirectChangesWithoutExposingTokensOrScrobbling() {
        fun item(token: String) = feed("""<item><title>Talk</title><guid>stable</guid>
            <enclosure type="audio/mpeg" url="https://media.invalid/f?secret=$token"/></item>""").single()
        val song = api.episode(channel, item("a"))
        assertEquals(song.hash, api.episode(channel, item("b")).hash)
        assertNotEquals(song.hash, api.episode(channel.copy(url = "https://other.invalid/rss"), item("a")).hash)
        assertTrue(requireNotNull(SongUri.parse(song.uri, "test.app")).podcast)
        assertFalse(song.uri.contains("secret"))
        assertNull(Scrobble.from(song))
    }

    @Test
    fun resumeUnlessPlayedIncludingUnknownLength() {
        assertEquals(40_000L, PodcastProgress.resume(PodcastProgress.checkpoint(40_000, 100_000)))
        assertEquals(40_000L, PodcastProgress.checkpoint(40_000, -1))
        assertEquals(PodcastProgress.PLAYED, PodcastProgress.checkpoint(95_000, 100_000))
        assertEquals(0L, PodcastProgress.resume(PodcastProgress.checkpoint(40_000, -1, ended = true)))
        assertEquals(3_560_000L, PodcastProgress.checkpoint(3_560_000, 3_600_000))
    }
}
