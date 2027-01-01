package app.simple.felicity.repository.subsonic

import app.simple.felicity.core.utils.StringUtils.normalizeForSearch
import app.simple.felicity.repository.models.Audio
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

private fun digest(value: String, algorithm: String = "SHA-256") =
    MessageDigest.getInstance(algorithm).digest(value.toByteArray())

private fun ByteArray.hex() = buildString(size * 2) {
    val digits = "0123456789abcdef"
    for (byte in this@hex) {
        append(digits[(byte.toInt() ushr 4) and 15])
        append(digits[byte.toInt() and 15])
    }
}

internal fun podcastKey(value: String) = digest(value).hex().take(32)

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
private fun decode(value: String) = URLDecoder.decode(value, "UTF-8")

data class SongUri(val server: String, val id: String, val cover: String, val suffix: String) {
    val key get() = "$server/$id"
    val hash get() = ByteBuffer.wrap(digest(key)).long.takeUnless { it == 0L } ?: 1L
    val filename get() = encode(id) + "." + suffix

    /** An internet radio station. Its ID is the stream's address. */
    val radio get() = suffix == RADIO
    val podcast get() = suffix == PODCAST && id.startsWith("pod-")

    fun uri(app: String) = "content://$app.subsonic/song/$server/" + encode(id) + "/" + encode(cover) + "." + suffix

    companion object {
        const val RADIO = "radio"
        const val PODCAST = "podcast"

        fun parse(value: String?, app: String? = null): SongUri? {
            if (value == null || !value.startsWith("content://") || !value.contains(".subsonic/song/")) return null
            return runCatching {
                val uri = URI(value)
                if (app != null && uri.rawAuthority != "$app.subsonic") return null
                val parts = uri.rawPath.split('/')
                require(parts.size == 5 && parts[1] == "song" && parts[2].matches(Regex("[a-f0-9]{16}")))
                val suffix = parts[4].substringAfterLast('.', "")
                require(suffix.matches(Regex("[a-zA-Z0-9]{1,12}")) && parts[3].isNotEmpty())
                SongUri(parts[2], decode(parts[3]), decode(parts[4].substringBeforeLast('.')), suffix)
            }.getOrNull()
        }
    }
}

class Server(url: String, val user: String, val password: String) {
    val base = normalize(url)
    val key = digest("$base\n$user").hex().take(16)

    init {
        require(user.isNotBlank() && password.isNotEmpty()) { "Enter username and password" }
    }

    companion object {
        fun normalize(value: String): String {
            val url = value.trim().toHttpUrlOrNull()
            require(url != null && url.username.isEmpty() && url.password.isEmpty() &&
                    url.query == null && url.fragment == null) { "Enter an HTTP or HTTPS server URL" }
            return url.toString().trimEnd('/')
        }
    }
}

data class AlbumItem(val id: String, val name: String, val artist: String, val year: String, val cover: String, val count: Int,
                     val genres: List<String> = emptyList(), val starred: Boolean = false)
data class ArtistItem(val id: String, val name: String)
data class Results(val albums: List<AlbumItem> = emptyList(), val songs: List<Audio> = emptyList(),
                   val artists: List<ArtistItem> = emptyList(), val more: Boolean = false)

private fun JsonObject.string(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
private fun JsonObject.number(key: String) = string(key)?.toLongOrNull() ?: 0L
private fun JsonObject.items(key: String) = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
    ?.map { it.asJsonObject }.orEmpty()
private fun JsonObject.album() = AlbumItem(get("id").asString, string("name").orEmpty(),
        string("artist").orEmpty(), string("year").orEmpty(), string("coverArt") ?: get("id").asString, number("songCount").toInt(),
        items("genres").mapNotNull { it.string("name") }.ifEmpty { listOfNotNull(string("genre")) },
        !string("starred").isNullOrEmpty())
private fun JsonObject.artist() = ArtistItem(get("id").asString, string("name").orEmpty())

class SubsonicClient(val server: Server, private val app: String) {
    private fun request(method: String, params: Map<String, String>, range: String? = null, head: Boolean = false, icon: Boolean = false,
                        onCall: (Call) -> Unit = {}, onLength: (Long) -> Unit = {}): InputStream {
        val salt = ByteArray(16).also(random::nextBytes).hex()
        val url = checkNotNull(server.base.toHttpUrlOrNull()).newBuilder()
            .addPathSegments("rest/$method.view")
            .addQueryParameter("u", server.user)
            .addQueryParameter("s", salt)
            .addQueryParameter("t", token(server.password, salt))
            .addQueryParameter("v", "1.15.0")
            // Keep the client name tied to the existing gonic transcoding profile.
            .addQueryParameter("c", "Felicity")
            .addQueryParameter("f", "json")
        params.forEach { (name, value) -> url.addQueryParameter(name, value) }
        val builder = Request.Builder().url(url.build())
        if (range != null) builder.header("Range", range)
        if (head) builder.head()
        val response = try {
            (if (icon) icons else if (head) patient else http).newCall(builder.build()).also(onCall).execute()
        } catch (_: IOException) {
            throw IOException("Cannot reach Subsonic. Check the connection and server URL.")
        }
        try {
            if (!response.isSuccessful) throw IOException("Subsonic HTTP " + response.code)
            if (method == "stream" || method == "getCoverArt") {
                if (!icon && response.body.contentType()?.subtype == "json") {
                    parse(response.body.string())
                    throw IOException("Missing media")
                }
                if (range != null && (response.code != 206 ||
                        response.header("Content-Range")?.startsWith("bytes " + range.substringAfter('=').substringBefore('-') + "-") != true)) {
                    throw IOException("Server did not return the requested range")
                }
            }
            onLength(response.body.contentLength())
            return response.body.byteStream()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun json(method: String, params: Map<String, String> = emptyMap()) =
        request(method, params).bufferedReader().use { parse(it.readText()) }

    fun ping() { json("ping") }

    fun albums(type: String, offset: Int, filters: Map<String, String>) =
        albumList(json("getAlbumList2", filters + mapOf("type" to type, "size" to PAGE.toString(), "offset" to offset.toString())))

    internal fun albumList(data: JsonObject) = data.getAsJsonObject("albumList2").items("album").map { it.album() }

    fun album(id: String): Results {
        val data = json("getAlbum", mapOf("id" to id)).getAsJsonObject("album")
        val album = data.album()
        return Results(listOf(album), data.items("song").map { song(it, album) })
    }

    fun star(albumId: String, on: Boolean) { json(if (on) "star" else "unstar", mapOf("albumId" to albumId)) }

    fun artists() = json("getArtists").getAsJsonObject("artists").items("index")
        .flatMap { it.items("artist") }.map { it.artist() }

    fun artist(id: String) = json("getArtist", mapOf("id" to id)).getAsJsonObject("artist")
        .items("album").map { it.album() }

    fun genres() = json("getGenres").getAsJsonObject("genres").items("genre").mapNotNull { it.string("value") }

    fun podcasts() = podcastList(json("getPodcasts", mapOf("includeEpisodes" to "false")))

    internal fun podcastList(data: JsonObject) = data.get("podcasts")?.takeIf { it.isJsonObject }
        ?.asJsonObject?.get("channel")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
            val item = it.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val url = item.string("url")?.trim()?.toHttpUrlOrNull() ?: return@mapNotNull null
            Podcast(url.toString(), item.string("title")?.takeIf(String::isNotBlank) ?: url.host,
                    item.string("coverArt").orEmpty(), item.string("originalImageUrl").orEmpty())
        }.orEmpty().distinctBy { it.key }

    fun episode(channel: Podcast, item: Episode): Audio = song(JsonObject().apply {
        addProperty("id", channel.key + "-" + item.key)
        addProperty("title", item.title)
        addProperty("artist", channel.title)
        addProperty("album", channel.title)
        addProperty("albumId", channel.key)
        addProperty("suffix", SongUri.PODCAST)
        addProperty("duration", item.seconds)
        addProperty("contentType", item.mime)
    }, channel.album())

    fun stations() = json("getInternetRadioStations").let(::stationList)

    internal fun stationList(data: JsonObject) = data.getAsJsonObject("internetRadioStations")?.items("internetRadioStation").orEmpty()
        .mapNotNull { item ->
            val url = item.string("streamUrl")?.trim()?.takeIf { it.toHttpUrlOrNull() != null } ?: return@mapNotNull null
            song(JsonObject().apply {
                addProperty("id", url)
                addProperty("title", item.string("name") ?: url)
                addProperty("suffix", SongUri.RADIO)
                val art = item.string("coverArt").orEmpty().trim().take(1024)
                val home = stationSite(item.string("homePageUrl"))?.toString().orEmpty()
                // Keep the legacy URI when neither hint is available. Neither hint affects ref.hash.
                if (art.isNotEmpty() || home.isNotEmpty()) {
                    addProperty("coverArt", art.substringBefore('\n') + "\n" + home)
                }
            })
        }

    /**
     * gonic wants all words within one field, so "floyd echoes" finds nothing. If the direct search misses, each word is
     * also searched alone, keeping what has all of them across artist, album and title.
     */
    suspend fun search(query: String, offset: Int): Results = coroutineScope {
        val words = query.split(' ').filter { it.isNotBlank() }.distinct()
        val direct = search(query, offset, PAGE)
        val others = fallbackWords(words, offset, direct).map { async(Dispatchers.IO) { search(it, 0, 500) } }.awaitAll()
        Results((direct.albums + others.flatMap { it.albums }.filter { containsAll(words, it.artist, it.name) }).distinctBy { it.id },
                (direct.songs + others.flatMap { it.songs }.filter { containsAll(words, it.artist, it.albumArtist, it.album, it.title) })
                    .distinctBy { it.hash },
                direct.artists, maxOf(direct.albums.size, direct.songs.size, direct.artists.size) == PAGE)
    }

    internal fun fallbackWords(words: List<String>, offset: Int, direct: Results): List<String> {
        if (offset > 0 || words.size < 2 || direct.albums.isNotEmpty() || direct.songs.isNotEmpty()) return emptyList()
        return words.sortedByDescending { it.length }.take(4)
    }

    private suspend fun search(query: String, offset: Int, count: Int): Results {
        val params = mutableMapOf("query" to query)
        for (kind in listOf("album", "song", "artist")) {
            params[kind + "Count"] = count.toString()
            params[kind + "Offset"] = offset.toString()
        }
        val data = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<JsonObject> { continuation ->
                continuation.resumeWith(runCatching {
                    request("search3", params, onCall = { call ->
                        continuation.invokeOnCancellation { call.cancel() }
                    }).bufferedReader().use { parse(it.readText()) }
                })
            }
        }.getAsJsonObject("searchResult3")
        return Results(data.items("album").map { it.album() }, data.items("song").map { song(it) },
                data.items("artist").map { it.artist() })
    }

    internal fun stationCover(id: String) =
        request("getCoverArt", mapOf("id" to id, "size" to "512"), icon = true)

    fun cover(id: String, onLength: (Long) -> Unit = {}) =
        request("getCoverArt", mapOf("id" to id, "size" to "640"), onLength = onLength)

    fun stream(id: String, start: Long, length: Long, onLength: (Long) -> Unit) = request("stream", mapOf("id" to id, "format" to "raw"),
            if (start == 0L && length < 0) null else "bytes=$start-" + if (length < 0) "" else (start + length - 1).toString(), onLength = onLength)

    /**
     * Streams what the server's profile for this client yields, the original if there is none.
     * gonic only knows length and ranges of a finished transcode, and the player needs both to seek.
     * HEAD makes it transcode into its cache without sending the audio.
     */
    fun streamProfile(id: String, start: Long, length: Long, onLength: (Long) -> Unit): InputStream {
        val params = mapOf("id" to id)
        request("stream", params, head = true).close()
        return request("stream", params, if (start == 0L && length < 0) null
        else "bytes=$start-" + if (length < 0) "" else (start + length - 1).toString(), onLength = onLength)
    }

    internal fun song(data: JsonObject, parent: AlbumItem? = null): Audio = with(data) {
        val id = get("id").asString
        val suffix = string("suffix")?.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) } ?: "audio"
        val ref = SongUri(server.key, id, parent?.cover ?: string("albumId") ?: string("coverArt").orEmpty(), suffix)
        Audio().also { a ->
            a.uri = ref.uri(app)
            a.hash = ref.hash
            a.id = a.hash // Stable adapter identity until Room assigns a row ID on upsert.
            a.isAvailable = false
            a.title = string("title") ?: id
            a.name = a.title + "." + suffix
            a.artist = string("artist") ?: parent?.artist
            a.album = string("album") ?: parent?.name
            a.albumArtist = string("albumArtist") ?: items("albumArtists").firstOrNull()?.string("name") ?: parent?.artist ?: a.artist
            a.albumId = (string("albumId") ?: parent?.id)?.let { SongUri(server.key, it, "", suffix).hash } ?: 0
            a.track = number("track").toInt()
            a.trackNumber = string("track")
            a.discNumber = string("discNumber")
            a.year = string("year") ?: parent?.year
            a.genre = string("genre") ?: items("genres").firstOrNull()?.string("name")
            a.duration = number("duration") * 1000
            a.size = number("size")
            a.bitrate = number("bitRate")
            a.mimeType = string("contentType") ?: "audio/$suffix"
            a.sampleRate = number("samplingRate").takeIf { it > 0 } ?: number("sampleRate")
            a.bitPerSample = number("bitDepth")
            a.dateAdded = System.currentTimeMillis()
            a.dateModified = a.dateAdded
            a.titleNormalized = a.title?.normalizeForSearch()
            a.artistNormalized = a.artist?.normalizeForSearch()
            a.albumNormalized = a.album?.normalizeForSearch()
            a.genreNormalized = a.genre?.normalizeForSearch()
            get("replayGain")?.takeIf { it.isJsonObject }?.asJsonObject?.let {
                a.replayGainTrackGain = it.string("trackGain")
                a.replayGainAlbumGain = it.string("albumGain")
                a.replayGainTrackPeak = it.string("trackPeak")
                a.replayGainAlbumPeak = it.string("albumPeak")
            }
        }
    }

    companion object {
        const val PAGE = 60
        private val http by lazy { OkHttpClient.Builder().followRedirects(false).build() }
        private val icons by lazy { http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build() }
        private val patient by lazy { http.newBuilder().readTimeout(2, TimeUnit.MINUTES).build() }
        private val random = SecureRandom()

        internal fun containsAll(words: List<String>, vararg fields: String?): Boolean {
            val text = fields.joinToString(" ") { it.orEmpty() }.normalizeForSearch()
            return words.all { text.contains(it.normalizeForSearch()) }
        }

        internal fun token(password: String, salt: String) = digest(password + salt, "MD5").hex()

        internal fun parse(json: String): JsonObject {
            val root = runCatching { JsonParser.parseString(json).asJsonObject.get("subsonic-response").asJsonObject }
                .getOrNull() ?: throw IOException("Invalid Subsonic response")
            if (root.string("status") != "ok") {
                val error = root.getAsJsonObject("error")
                throw IOException("Subsonic " + error?.string("code").orEmpty() + " " +
                        (error?.string("message") ?: "Request failed"))
            }
            return root
        }
    }
}
