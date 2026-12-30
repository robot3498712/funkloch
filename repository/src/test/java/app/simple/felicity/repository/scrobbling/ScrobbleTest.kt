package app.simple.felicity.repository.scrobbling

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScrobbleTest {
    @get:Rule val folder = TemporaryFolder()
    private val track = Scrobble("Artist", "Title", " ", null, 180_001L)

    @Test fun threshold() {
        assertNull(scrobbleThreshold(-1))
        assertNull(scrobbleThreshold(30_000))
        assertEquals(15_001L, scrobbleThreshold(30_001))
        assertEquals(90_000L, scrobbleThreshold(180_000))
        assertEquals(240_000L, scrobbleThreshold(900_000))
    }

    @Test fun payload() {
        val single = JsonParser.parseString(body(listOf(track.json(1234567)))).asJsonObject
        assertEquals("single", single["listen_type"].asString)
        val item = single.getAsJsonArray("payload")[0].asJsonObject
        assertEquals("1234", item["listened_at"].toString())
        val metadata = item.getAsJsonObject("track_metadata")
        assertFalse(metadata.has("release_name"))
        assertEquals("Artist", metadata["artist_name"].asString)
        assertEquals("Title", metadata["track_name"].asString)
        val info = metadata.getAsJsonObject("additional_info")
        assertFalse(info.has("albumartist"))
        assertEquals("180001", info["duration_ms"].toString())
        assertEquals("Funkloch", info["submission_client"].asString)
        assertEquals("Funkloch", info["media_player"].asString)
        val now = body(listOf(Scrobble("A", "B", "C", "D", 0).json(null)), now = true)
        assertTrue(now.contains("playing_now"))
        assertFalse(now.contains("listened_at"))
        assertFalse(now.contains("duration_ms"))
        assertTrue(now.contains("albumartist"))
        assertTrue(now.contains("release_name"))
    }

    @Test fun restartAfterTruncatedTail() {
        val file = folder.newFile()
        val entry = track.json(1000)
        ScrobbleQueue(file).add(entry)
        file.appendText("{\"listened_at\":")
        val queue = ScrobbleQueue(file)
        assertEquals(listOf(entry), queue.batch())
        queue.add(track.json(2000))
        assertEquals(queue.batch(), ScrobbleQueue(file).batch())
    }

    @Test fun importFallbackAndRetry() {
        for (error in listOf(400, 413, 422)) {
            val file = folder.newFile()
            val queue = ScrobbleQueue(file)
            val entries = (1..3).map { track.json(it * 1000L) }
            entries.forEach(queue::add)
            assertTrue(body(queue.batch()).contains("import"))
            for (code in listOf(0, 401, 429, 500, 503)) {
                assertFalse(queue.accept(queue.batch(), code))
                assertEquals(entries, ScrobbleQueue(file).batch())
            }
            assertTrue(queue.accept(queue.batch(), error))
            assertEquals(entries.take(1), queue.batch())
            assertTrue(queue.accept(queue.batch(), 200))
            assertEquals(entries.subList(1, 2), queue.batch())
            assertTrue(queue.accept(queue.batch(), error))
            assertEquals(entries.takeLast(1), queue.batch())
            assertTrue(queue.accept(queue.batch(), 200))
            assertEquals(0, ScrobbleQueue(file).size)
        }
    }

    @Test fun importLimitAndConcurrentAppend() {
        val file = folder.newFile()
        file.writeText((1..101).joinToString("\n") { track.json(it * 1000L) })
        val queue = ScrobbleQueue(file)
        val batch = queue.batch()
        assertEquals(100, batch.size)
        queue.add(track.json(102000))
        queue.accept(batch, 200)
        assertEquals(listOf(track.json(101000), track.json(102000)), ScrobbleQueue(file).batch())
    }

    @Test fun transportPolicy() {
        assertEquals("http://localhost:9000/music", ScrobbleSettings(false, "http://localhost:9000/music///", "").base)
        assertThrows(IllegalArgumentException::class.java) { ScrobbleSettings(false, "http://example.invalid", "") }
        assertThrows(IllegalArgumentException::class.java) { ScrobbleSettings(false, "https://example.invalid/?query", "") }
        assertEquals(45_000L, retryDelay("45"))
        assertEquals(0L, retryDelay("invalid"))
    }
}
