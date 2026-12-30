package app.simple.felicity.engine.subsonic

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import app.simple.felicity.shared.constants.AppConstants
import java.io.EOFException
import java.io.IOException

/** The first stream address in an M3U or PLS playlist. */
internal fun playlistTarget(text: String): String? = text.lineSequence()
    .map { it.trim() }
    .map { if (it.startsWith("File", true)) it.substringAfter('=').trim() else it }
    .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }

/** A live station, directly or through the small playlist file many stations publish. Never cached. */
@UnstableApi
internal class RadioDataSource private constructor(private val http: DefaultHttpDataSource) : DataSource by http {
    constructor() : this(DefaultHttpDataSource.Factory().setUserAgent(AppConstants.HTTP_USER_AGENT).setAllowCrossProtocolRedirects(true).createDataSource())

    override fun open(dataSpec: DataSpec): Long {
        val length = http.open(dataSpec)
        val type = responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value?.firstOrNull().orEmpty().lowercase()
        if (!type.contains("mpegurl") && !type.contains("scpls")) return length
        val buffer = ByteArray(16 * 1024)
        var size = 0
        while (size < buffer.size) {
            val count = http.read(buffer, size, buffer.size - size)
            if (count < 0) break
            size += count
        }
        http.close()
        val text = String(buffer, 0, size)
        if (text.contains("#EXT-X-")) throw IOException("HLS stations are not supported")
        val target = playlistTarget(text) ?: throw IOException("Empty station playlist")
        return http.open(dataSpec.withUri(Uri.parse(target)))
    }

    override fun getResponseHeaders(): Map<String, List<String>> = http.responseHeaders

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = http.read(buffer, offset, length)
        // A station has no end: reconnect instead of moving on to the next one.
        if (count == C.RESULT_END_OF_INPUT) throw EOFException()
        return count
    }
}
