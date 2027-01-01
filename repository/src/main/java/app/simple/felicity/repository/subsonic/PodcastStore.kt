package app.simple.felicity.repository.subsonic

import android.content.Context
import androidx.annotation.Keep
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.TimeUnit

@Keep
private data class FeedCache(val episodes: List<Episode>, val image: String, val etag: String?,
                             val modified: String?, val links: Map<String, String>)

class PodcastStore(context: Context, server: String) {
    // Publisher URLs can include private tokens. Keep them out of Room, backups and media metadata.
    private val dir = File(context.noBackupFilesDir, "podcasts/$server")
    private val subscriptions = File(dir, "channels.json")

    private fun feed(key: String): File {
        require(key.matches(Regex("pod-[a-f0-9]{32}")))
        return File(dir, "$key.json")
    }

    private fun <T> read(file: File, type: Class<T>): T? = runCatching {
        file.bufferedReader().use { gson.fromJson(it, type) }
    }.getOrNull()

    private fun write(file: File, value: Any) {
        dir.mkdirs()
        val tmp = File.createTempFile("podcast", ".tmp", dir)
        try {
            tmp.bufferedWriter().use { gson.toJson(value, it) }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }

    fun channels(api: SubsonicClient? = null): List<Podcast>? =
        if (api == null) read(subscriptions, Array<Podcast>::class.java)?.toList()
        else api.podcasts().also { write(subscriptions, it) }

    fun episodes(channel: Podcast, refresh: Boolean): List<Episode>? {
        val file = feed(channel.key)
        val old = read(file, FeedCache::class.java)
        if (!refresh) return old?.episodes
        val request = Request.Builder().url(channel.url)
        old?.etag?.let { request.header("If-None-Match", it) }
        old?.modified?.let { request.header("If-Modified-Since", it) }
        feeds.newCall(request.build()).execute().use { response ->
            if (response.code == 304 && old != null) return old.episodes
            if (!response.isSuccessful) throw IOException("Podcast feed unavailable")
            val parser = PodcastFeed()
            val items = parser.parse(response.body.byteStream())
            // A rolling feed can drop an episode that is still in a saved queue.
            val links = old?.links.orEmpty().toMutableMap()
            items.forEach { links[it.key] = it.url }
            write(file, FeedCache(items, parser.channelImage, response.header("ETag"),
                    response.header("Last-Modified"), links))
            return items
        }
    }

    private fun cover(ref: SongUri, onLength: (Long) -> Unit): InputStream {
        val key = ref.cover
        val url = channels()?.find { it.key == key }?.image?.takeIf { it.isNotBlank() }
            ?: read(feed(key), FeedCache::class.java)?.let { cache ->
                cache.image.ifBlank { cache.episodes.firstOrNull { it.image.isNotBlank() }?.image.orEmpty() }
            }
        return LimitedInput(open(url, 0, -1, onLength), 5 * 1024 * 1024)
    }

    private fun open(url: String?, start: Long, length: Long, onLength: (Long) -> Unit): InputStream {
        val request = Request.Builder().url(requireNotNull(url)).header("Accept-Encoding", "identity")
        if (start > 0 || length >= 0) {
            request.header("Range", "bytes=$start-" + if (length < 0) "" else (start + length - 1).toString())
        }
        val response = publisher.newCall(request.build()).execute()
        if (!response.isSuccessful || (start > 0 || length >= 0) && (response.code != 206 ||
                response.header("Content-Range")?.startsWith("bytes $start-", true) != true)) {
            response.close()
            throw IOException("Episode request failed")
        }
        onLength(response.body.contentLength())
        return response.body.byteStream()
    }

    companion object {
        private val gson = Gson()
        // Separate client, no server parameters, cookies, authentication or logging interceptors.
        internal val publisher by lazy { OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build() }
        private val feeds by lazy { publisher.newBuilder().callTimeout(60, TimeUnit.SECONDS).build() }

        fun stream(context: Context, ref: SongUri, start: Long, length: Long, onLength: (Long) -> Unit): InputStream {
            try {
                val store = PodcastStore(context, ref.server)
                val file = store.feed(ref.id.substringBeforeLast('-'))
                val url = store.read(file, FeedCache::class.java)?.links?.get(ref.id.substringAfterLast('-'))
                return store.open(url, start, length, onLength)
            } catch (_: Exception) {
                throw IOException("Podcast stream unavailable")
            }
        }

        fun artwork(context: Context, ref: SongUri, thumbnail: Boolean = false, onLength: (Long) -> Unit = {}): InputStream {
            if (ref.radio) return RadioIcons.open(context, ref, thumbnail, onLength)
            if (!ref.podcast || ref.cover != ref.id && ref.cover != ref.id.substringBeforeLast('-')) {
                return SubsonicStore.client(context, ref).cover(ref.cover, onLength)
            }
            try {
                return PodcastStore(context, ref.server).cover(ref, onLength)
            } catch (_: Exception) {
                throw IOException("Podcast artwork unavailable")
            }
        }
    }
}

object PodcastProgress {
    const val PLAYED = -1L
    private val updates = MutableSharedFlow<Long>(extraBufferCapacity = 16)
    val changes = updates.asSharedFlow()

    fun checkpoint(position: Long, duration: Long, ended: Boolean = false): Long =
        if (ended || duration > 0 && duration - position <= minOf(30_000L, duration / 20)) PLAYED
        else position.coerceAtLeast(0)

    fun resume(value: Long) = value.coerceAtLeast(0)

    private fun prefs(context: Context) = context.getSharedPreferences("podcast_progress", Context.MODE_PRIVATE)

    fun read(context: Context, hash: Long) = prefs(context).getLong(hash.toString(), 0L)

    fun save(context: Context, hash: Long, value: Long) {
        if (read(context, hash) == value) return
        prefs(context).edit().putLong(hash.toString(), value).apply()
        updates.tryEmit(hash)
    }
}
