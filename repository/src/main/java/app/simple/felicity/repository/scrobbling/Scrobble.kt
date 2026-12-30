package app.simple.felicity.repository.scrobbling

import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.subsonic.SongUri
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

fun scrobbleThreshold(durationMs: Long): Long? =
    if (durationMs <= 30_000) null else minOf(240_000L, durationMs / 2 + durationMs % 2)

private fun String?.tag() = this?.trim()?.takeUnless {
    it.isEmpty() || it.lowercase() in setOf("unknown", "<unknown>", "unknown artist", "unknown title", "unknown album")
}

class Scrobble internal constructor(
    private val artist: String, private val title: String, private val album: String?,
    private val albumArtist: String?, val durationMs: Long
) {
    companion object {
        fun from(audio: Audio): Scrobble? {
            val ref = SongUri.parse(audio.uri)
            if (ref != null && (ref.radio || ref.podcast)) return null
            val artist = audio.artist.tag() ?: return null
            val title = audio.title.tag() ?: return null
            if (title == audio.name || title == ref?.id) return null
            return Scrobble(artist, title, audio.album.tag(), audio.albumArtist.tag(), audio.duration)
        }
    }

    fun withKnownDuration(ms: Long) =
        if (durationMs <= 0 && ms > 0) Scrobble(artist, title, album, albumArtist, ms) else this

    internal fun json(epochMs: Long?): String = JsonObject().apply {
        if (epochMs != null) addProperty("listened_at", epochMs / 1000)
        add("track_metadata", JsonObject().apply {
            addProperty("artist_name", artist)
            addProperty("track_name", title)
            album.tag()?.let { addProperty("release_name", it) }
            add("additional_info", JsonObject().apply {
                if (durationMs > 0) addProperty("duration_ms", durationMs)
                albumArtist.tag()?.let { addProperty("albumartist", it) }
                addProperty("media_player", "Funkloch")
                addProperty("submission_client", "Funkloch")
            })
        })
    }.toString()
}

internal fun body(entries: List<String>, now: Boolean = false): String {
    val type = if (now) "playing_now" else if (entries.size == 1) "single" else "import"
    return """{"listen_type":"$type","payload":${entries.joinToString(",", "[", "]")}}"""
}

internal data class Reply(val code: Int, val retryMs: Long = 0)

internal class ScrobbleQueue(private val file: File) {
    private var entries = if (!file.exists()) emptyList() else file.useLines { lines ->
        lines.filter { line ->
            runCatching {
                val item = JsonParser.parseString(line).asJsonObject
                item["listened_at"].asLong > 0 && item["track_metadata"].isJsonObject
            }.getOrDefault(false)
        }.toList().takeLast(LIMIT)
    }
    private var singles = 0
    val size get() = entries.size

    fun add(entry: String) = replace((entries + entry).takeLast(LIMIT))

    private fun replace(next: List<String>) {
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.outputStream().use { stream ->
            val writer = stream.bufferedWriter()
            next.forEach { writer.appendLine(it) }
            writer.flush()
            stream.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE)
        entries = next
    }

    fun batch() = entries.take(if (singles > 0) 1 else 100)

    // Keep an invalid import in place and isolate the offending entries one at a time.
    fun accept(batch: List<String>, code: Int): Boolean {
        when (code) {
            200 -> Unit
            400, 413, 422 -> if (batch.size > 1) {
                singles = batch.size
                return true
            }
            else -> return false
        }
        // Appending at capacity can evict a prefix while the request is in flight.
        val removed = batch.indices.firstOrNull { entries.firstOrNull() === batch[it] } ?: return true
        replace(entries.drop(batch.size - removed))
        singles = (singles - batch.size).coerceAtLeast(0)
        return true
    }

    private companion object {
        const val LIMIT = 10_000
    }
}
