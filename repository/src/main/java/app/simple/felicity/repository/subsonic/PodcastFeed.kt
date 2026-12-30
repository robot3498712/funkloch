package app.simple.felicity.repository.subsonic

import androidx.annotation.Keep
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.parsers.SAXParserFactory

@Keep
data class Podcast(val url: String, val title: String, val cover: String, val image: String) {
    val key get() = "pod-" + podcastKey(url)
    fun album() = AlbumItem(key, title, "", "", cover.ifBlank { key }, 0)
}

@Keep
data class Episode(val key: String, val title: String, val url: String, val mime: String,
                   val date: Long, val seconds: Long, val image: String)

internal fun durationSeconds(text: String): Long {
    val parts = text.trim().split(':')
    if (parts.size !in 1..3) return 0
    var total = 0L
    for ((index, part) in parts.withIndex()) {
        val n = part.toIntOrNull() ?: return 0
        if (n < 0 || index > 0 && n >= 60) return 0
        total = total * 60 + n
    }
    return total
}

// Count decompressed bytes, including chunked responses without Content-Length.
internal class LimitedInput(input: InputStream, private var left: Int) : FilterInputStream(input) {
    private fun count(n: Int): Int {
        if (n > 0 && n > left) throw IOException("Podcast data too large")
        if (n > 0) left -= n
        return n
    }

    override fun read() = super.read().also { if (it >= 0) count(1) }
    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        count(super.read(buffer, offset, minOf(length, left + 1)))
}

internal class PodcastFeed : DefaultHandler2() {
    private val episodes = mutableListOf<Episode>()
    private val text = StringBuilder()
    private var depth = 0
    private var channel = false
    private var item = false
    private var field = ""
    private var title = ""
    private var guid = ""
    private var date = 0L
    private var seconds = 0L
    private var url = ""
    private var mime = ""
    private var image = ""
    var channelImage = ""
        private set

    fun parse(input: InputStream): List<Episode> {
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.contentHandler = this
        reader.entityResolver = this
        reader.errorHandler = this
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", this)
        reader.parse(InputSource(LimitedInput(input, 16 * 1024 * 1024)))
        if (!channel) throw IOException("Missing podcast channel")
        return episodes.sortedByDescending { it.date }.distinctBy { it.key }
    }

    override fun startDTD(name: String?, publicId: String?, systemId: String?) {
        throw SAXException("DTD not allowed")
    }

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        throw SAXException("External entity not allowed")

    override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource =
        throw SAXException("External entity not allowed")

    override fun startElement(uri: String, local: String, qName: String, attrs: Attributes) {
        if (++depth > 64) throw SAXException("Excessive nesting")
        val itunes = uri.contains("itunes", true) || qName.startsWith("itunes:")
        when (depth) {
            1 -> if (local != "rss") throw SAXException("Expected RSS")
            2 -> if (local == "channel") channel = true
            3 -> if (channel && local == "item") {
                item = true
                title = ""
                guid = ""
                date = 0
                seconds = 0
                url = ""
                mime = ""
                image = ""
            } else if (itunes && local == "image") channelImage = attrs.getValue("href").orEmpty()
            4 -> if (item) {
                text.clear()
                field = when {
                    itunes && local == "duration" -> local
                    uri.isEmpty() && local in listOf("title", "guid", "pubDate") -> local
                    else -> ""
                }
                if (itunes && local == "image") image = attrs.getValue("href").orEmpty()
                if (local == "enclosure" && url.isEmpty()) {
                    val link = attrs.getValue("url")?.trim()?.toHttpUrlOrNull() ?: return
                    val type = attrs.getValue("type").orEmpty().substringBefore(';').trim().lowercase()
                    val ext = link.encodedPath.substringAfterLast('.').lowercase()
                    if (type.startsWith("audio/") || (type.isEmpty() || type == "application/octet-stream") &&
                            ext in listOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")) {
                        url = link.toString()
                        mime = type.ifEmpty { "audio/$ext" }
                    }
                }
            }
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (field.isNotEmpty() && text.length < 8192) text.append(ch, start, minOf(length, 8192 - text.length))
    }

    override fun endElement(uri: String, local: String, qName: String) {
        if (depth == 4 && field.isNotEmpty()) {
            val value = text.toString().trim()
            when (field) {
                "title" -> title = value
                "guid" -> guid = value
                "duration" -> seconds = durationSeconds(value)
                "pubDate" -> date = runCatching {
                    ZonedDateTime.parse(value.substringAfter(',').trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli()
                }.getOrDefault(0)
            }
            field = ""
        }
        if (depth == 3 && item) {
            if (title.isNotBlank() && url.isNotEmpty()) {
                episodes.add(Episode(podcastKey(guid.ifBlank { url }), title, url, mime, date, seconds, image))
            }
            item = false
        }
        depth--
    }
}
