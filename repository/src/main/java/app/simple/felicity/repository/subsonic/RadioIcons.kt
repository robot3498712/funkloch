package app.simple.felicity.repository.subsonic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import app.simple.felicity.shared.R
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Called on artwork workers only. A zero-byte entry records an unsuccessful search. */
internal object RadioIcons {
    private const val IMAGE_LIMIT = 1024 * 1024
    private const val RETRY_MS = 6 * 60 * 60 * 1000L
    private const val OFFLINE_RETRY_MS = 60 * 1000L
    private const val DARK = 0xff202020.toInt() // as in funkloch_cover
    private const val LIGHT = 0xffdedede.toInt()
    private val slots = Semaphore(2)
    private val locks = Array(32) { Any() }
    private val client by lazy {
        PodcastStore.publisher.newBuilder().callTimeout(4, TimeUnit.SECONDS)
            .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
    }

    private fun cached(context: Context, ref: SongUri): ByteArray {
        val key = podcastKey("3\n" + ref.key + "\n" + ref.cover)
        val file = File(context.cacheDir, "station-icons/$key")
        return synchronized(locks[key.hashCode() and 31]) {
            when {
                file.length() in 1..IMAGE_LIMIT.toLong() -> runCatching { file.readBytes() }.getOrNull()
                file.exists() && System.currentTimeMillis() - file.lastModified() in 0 until RETRY_MS -> null
                else -> {
                    slots.acquire()
                    try {
                        val search = Search()
                        val icon = runCatching { search.find(context, ref) }.getOrNull()
                        runCatching { save(file, icon ?: ByteArray(0)) }
                        // Without a network this says nothing about the station, so look again soon.
                        if (icon == null && !search.answered) file.setLastModified(System.currentTimeMillis() - RETRY_MS + OFFLINE_RETRY_MS)
                        icon
                    } finally {
                        slots.release()
                    }
                }
            }
        } ?: placeholder(context)
    }

    fun open(context: Context, ref: SongUri, thumbnail: Boolean, onLength: (Long) -> Unit): InputStream {
        val data = cached(context, ref)
        val bytes = if (thumbnail) sampled(data, 256)?.png() ?: data else data
        onLength(bytes.size.toLong())
        return bytes.inputStream()
    }

    fun bitmap(context: Context, ref: SongUri, target: Int): Bitmap? {
        val data = cached(context, ref)
        return sampled(data, target) ?: BitmapFactory.decodeByteArray(data, 0, data.size)
    }

    private fun sampled(data: ByteArray, target: Int): Bitmap? {
        if (target !in 1..256) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        val edge = maxOf(opts.outWidth, opts.outHeight)
        if (edge <= 256 && edge < 2 * target) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 2
        while (edge / (opts.inSampleSize * 2) >= target) opts.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }

    @Synchronized
    private fun save(file: File, bytes: ByteArray) {
        val dir = checkNotNull(file.parentFile)
        dir.mkdirs()
        val tmp = File.createTempFile("icon", ".tmp", dir)
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
        var total = 0L
        dir.listFiles()?.map { it to it.lastModified() }?.sortedByDescending { it.second }?.forEachIndexed { index, (entry, _) ->
            total += entry.length()
            if (index >= 512 || total > 12 * 1024 * 1024) entry.delete()
        }
    }

    @Volatile private var fallback: ByteArray? = null

    private fun placeholder(context: Context): ByteArray {
        fallback?.let { return it }
        val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(DARK)
        context.getDrawable(R.drawable.ic_radio)?.apply {
            setBounds(40, 40, 152, 152)
            draw(Canvas(bitmap))
        }
        return bitmap.png().also { fallback = it }
    }

    private fun Bitmap.png() = ByteArrayOutputStream().use {
        check(compress(Bitmap.CompressFormat.PNG, 100, it))
        recycle()
        it.toByteArray()
    }

    private fun decode(input: InputStream, square: Boolean = false): Bitmap? {
        val data = LimitedInput(input, IMAGE_LIMIT).readBytes()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        val edge = maxOf(opts.outWidth, opts.outHeight)
        if (minOf(opts.outWidth, opts.outHeight) < 48 || edge > 4096) return null
        if (square && !squareEnough(opts.outWidth, opts.outHeight)) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (edge > 512 * opts.inSampleSize) {
            opts.inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }

    private fun Bitmap.onTile(): Bitmap {
        val small = maxOf(width, height) < 160 && squareEnough(width, height)
        if (!small && !hasAlpha()) return this
        val pixels = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }
        val border = pixels[0]
        val pad = small && pixels.indices.all { i ->
            i in width until pixels.size - width && i % width != 0 && i % width != width - 1 ||
                    pixels[i] == border || Color.alpha(border) < 16 && Color.alpha(pixels[i]) < 16
        }
        if (!pad && !hasAlpha()) return this
        var light = 0L
        var weight = 0L
        for (pixel in pixels) {
            val alpha = Color.alpha(pixel)
            light += alpha * (Color.red(pixel) * 3L + Color.green(pixel) * 6L + Color.blue(pixel)) / 10
            weight += alpha
        }
        val tile = Bitmap.createBitmap(if (pad) 256 else width, if (pad) 256 else height, Bitmap.Config.ARGB_8888)
        tile.eraseColor(when {
            pad && Color.alpha(border) == 255 -> border
            weight > 0 && light / weight < 64 -> LIGHT
            else -> DARK
        })
        val scale = if (pad) minOf(2f, 208f / maxOf(width, height)) else 1f
        val x = (tile.width - width * scale).toInt() / 2
        val y = (tile.height - height * scale).toInt() / 2
        Canvas(tile).drawBitmap(this, null, Rect(x, y, tile.width - x, tile.height - y), Paint(Paint.FILTER_BITMAP_FLAG))
        recycle()
        return tile
    }

    private class Search {
        private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(16)
        private val visited = mutableSetOf<HttpUrl>()
        var answered = false
            private set

        private val choice = IconChoice<Bitmap>()

        private fun offer(bitmap: Bitmap?): Boolean {
            if (bitmap == null) return false
            val old = choice.best
            val done = choice.offer(minOf(bitmap.width, bitmap.height), bitmap)
            if (choice.best === bitmap) old?.recycle() else bitmap.recycle()
            return done
        }

        fun find(context: Context, ref: SongUri): ByteArray? {
            val art = ref.cover.substringBefore('\n')
            val supplied = if (art.isBlank()) null else runCatching {
                SubsonicStore.client(context, ref).stationCover(art).use { decode(it) }
            }.getOrNull()
            if (!offer(supplied)) stationSite(ref.cover.substringAfter('\n', ""))?.let { website(it) }
            if (choice.best == null) ref.id.toHttpUrlOrNull()?.safeSite()?.let { icySite(it) }?.let { website(it) }
            return choice.best?.onTile()?.png()
        }

        private fun <T> fetch(url: HttpUrl, read: (HttpUrl, InputStream) -> T?): T? = runCatching {
            if (visited.size >= 24 || !visited.add(url) || System.nanoTime() >= deadline) return null
            client.newCall(Request.Builder().url(url).build()).execute().use {
                answered = true
                if (it.isSuccessful) read(it.request.url, it.body.byteStream()) else null
            }
        }.getOrNull()

        private fun website(site: HttpUrl) {
            for (url in sites(site).take(4)) {
                var finalUrl = url
                val page = fetch(url) { location, input ->
                    finalUrl = location
                    val head = ByteArray(256 * 1024)
                    var size = 0
                    while (size < head.size) {
                        val n = input.read(head, size, head.size - size)
                        if (n < 0) break
                        size += n
                    }
                    iconPage(location, String(head, 0, size))
                }
                fun tryImage(image: HttpUrl, square: Boolean = false) =
                        offer(fetch(image) { _, input -> decode(input, square) })

                page?.candidates {
                    page.manifest?.let { manifest ->
                        fetch(manifest) { location, input ->
                            manifestIcons(location, String(LimitedInput(input, 128 * 1024).readBytes()))
                        }
                    }.orEmpty()
                }?.forEach { if (tryImage(it)) return }
                for ((image, square) in page.picturesAt(site, finalUrl, url == site)) {
                    if (tryImage(image, square)) return
                }
                if (choice.best != null) return
            }
        }

        private fun icySite(stream: HttpUrl, allowPlaylist: Boolean = true): HttpUrl? = runCatching {
            if (System.nanoTime() >= deadline) return null
            val call = client.newCall(Request.Builder().url(stream).header("Icy-MetaData", "1").build())
            val target = call.execute().use { response ->
                answered = true
                val type = response.header("Content-Type").orEmpty()
                val path = response.request.url.encodedPath.lowercase()
                val site = stationSite(response.header("icy-url"))
                if (!response.isSuccessful || site != null || !allowPlaylist ||
                        !(isRadioPlaylist(type) || path.endsWith(".m3u") || path.endsWith(".pls"))) {
                    // Cancel before close so OkHttp won't drain a live stream for connection reuse.
                    call.cancel()
                    return site.takeIf { response.isSuccessful }
                }
                val text = String(LimitedInput(response.body.byteStream(), 16 * 1024).readBytes())
                if (text.contains("#EXT-X-")) return null
                playlistTarget(text)?.toHttpUrlOrNull()?.safeSite()
            }
            target?.let { icySite(it, false) }
        }.getOrNull()
    }
}
