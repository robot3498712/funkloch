package app.simple.felicity.repository.subsonic

import android.content.Context
import app.simple.felicity.repository.SecretStore
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.room.withTransaction
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.models.Audio
import java.io.File
import java.io.IOException

object SubsonicStore {
    private val secrets = SecretStore("felicity.subsonic")

    private fun prefs(context: Context) = context.getSharedPreferences("subsonic", Context.MODE_PRIVATE)

    @Synchronized
    fun save(context: Context, server: Server) {
        val editor = prefs(context).edit().putString("base", server.base).putString("user", server.user)
        check(secrets.put(editor, "password", server.password, server.key).commit())
        cached = server
    }

    private var cached: Server? = null

    @Synchronized
    fun read(context: Context): Server? {
        cached?.let { return it }
        val values = prefs(context)
        val base = values.getString("base", null) ?: return null
        val user = values.getString("user", null) ?: return null
        val password = secrets.get(values, "password", Server(base, user, "-").key)
        return Server(base, user, password).also { cached = it }
    }

    /** Where to use the original file. Otherwise the server's transcoding profile saves data and space. */
    enum class Original { WIFI, MOBILE, DOWNLOADS }

    fun original(context: Context, use: Original): Boolean {
        val values = prefs(context)
        val quality = values.getInt("quality", 0) // The former single setting: 0 automatic, 1 original, 2 profile
        val default = when (use) {
            Original.WIFI -> quality != 2
            Original.MOBILE -> quality == 1
            Original.DOWNLOADS -> true
        }
        return values.getBoolean("original_" + use.name.lowercase(), default)
    }

    fun setOriginal(context: Context, use: Original, value: Boolean) =
        prefs(context).edit().putBoolean("original_" + use.name.lowercase(), value).apply()

    /** Whether to stream the server's transcoding profile now. A VPN reports the transports below it as well. */
    fun useProfile(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager?.getNetworkCapabilities(manager.activeNetwork)
        val mobile = network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        return !original(context, if (mobile) Original.MOBILE else Original.WIFI)
    }

    fun client(context: Context, ref: SongUri): SubsonicClient {
        val server = read(context)?.takeIf { it.key == ref.server } ?: throw IOException("Subsonic server unavailable")
        return SubsonicClient(server, context.packageName)
    }

    fun file(context: Context, ref: SongUri, profile: Boolean = false): File {
        val root = context.getExternalFilesDir(null) ?: throw IOException("Storage unavailable")
        return File(root, "subsonic/" + ref.server + "/" + ref.filename + if (profile) ".profile" else "")
    }

    /** The download of this song, original or converted by the server's profile. */
    fun localFile(context: Context, ref: SongUri): File? = runCatching {
        file(context, ref).takeIf { it.isFile } ?: file(context, ref, true).takeIf { it.length() > 0 }
    }.getOrNull()

    fun downloaded(context: Context, audio: Audio): Boolean {
        val ref = SongUri.parse(audio.uri, context.packageName) ?: return false
        val file = localFile(context, ref) ?: return false
        // Only the original's size is known in advance.
        return file.length() > 0 && (file.name != ref.filename || audio.size <= 0 || file.length() == audio.size)
    }

    private const val MAX_COVER_BYTES = 5L * 1024 * 1024

    private fun coverFile(context: Context, ref: SongUri, albumId: Long): File {
        val key = albumId.takeIf { it != 0L } ?: ref.hash
        return File(file(context, ref).parentFile, ".album-$key.cover")
    }

    fun localCover(context: Context, ref: SongUri, albumId: Long? = null): File? = runCatching {
        if (ref.radio) return null
        val id = albumId ?: AudioDatabase.getInstance(context).audioDao()?.getAlbumIdByHash(ref.hash)
        // Album tiles use the album ID itself as the URI's synthetic song ID.
        coverFile(context, ref, id ?: ref.hash).takeIf { it.length() in 1..MAX_COVER_BYTES }
    }.getOrNull()

    fun saveCover(context: Context, ref: SongUri, albumId: Long) {
        if (ref.cover.isBlank() || localCover(context, ref, albumId) != null) return
        val target = coverFile(context, ref, albumId)
        val part = File.createTempFile("cover-", ".part", target.parentFile)
        try {
            var expected = -1L
            PodcastStore.artwork(context, ref) { expected = it }.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var size = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > MAX_COVER_BYTES) throw IOException("Cover too large")
                        output.write(buffer, 0, count)
                    }
                    if (size == 0L || (expected >= 0 && size != expected)) throw IOException("Incomplete cover")
                }
            }
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(part.path, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0 && !part.renameTo(target)) throw IOException("Cannot store cover")
        } finally {
            part.delete()
        }
    }

    suspend fun upsert(context: Context, songs: List<Audio>) {
        val db = AudioDatabase.getInstance(context)
        val dao = checkNotNull(db.audioDao())
        songs.forEach { it.isAvailable = downloaded(context, it) }
        db.withTransaction {
            val existing = songs.map { it.hash }.distinct().chunked(900)
                .flatMap { dao.getAudioByHashes(it) }.associateByTo(mutableMapOf()) { it.hash }
            songs.forEach { song ->
                val old = existing[song.hash]
                if (old == null) {
                    song.id = 0
                    song.id = dao.insertOrIgnore(song)
                    check(song.id > 0)
                } else {
                    song.id = old.id
                    song.isFavorite = old.isFavorite
                    song.isAlwaysSkip = old.isAlwaysSkip
                    song.dateAdded = old.dateAdded
                    song.dateModified = old.dateModified
                    if (song != old || song.replayGainTrackGain != old.replayGainTrackGain ||
                        song.replayGainTrackPeak != old.replayGainTrackPeak || song.replayGainAlbumGain != old.replayGainAlbumGain ||
                        song.replayGainAlbumPeak != old.replayGainAlbumPeak || song.titleNormalized != old.titleNormalized ||
                        song.artistNormalized != old.artistNormalized || song.albumNormalized != old.albumNormalized ||
                        song.genreNormalized != old.genreNormalized) {
                        song.dateModified = System.currentTimeMillis()
                        dao.update(song)
                    }
                }
                existing[song.hash] = song
            }
        }
    }

    suspend fun remove(context: Context, audio: Audio) {
        val ref = requireNotNull(SongUri.parse(audio.uri, context.packageName))
        for (profile in listOf(false, true)) {
            val target = file(context, ref, profile)
            if (target.exists() && !target.delete()) throw IOException("Could not remove download")
        }
        val dao = checkNotNull(AudioDatabase.getInstance(context).audioDao())
        dao.setDownloaded(audio.id, false)
        if (audio.albumId == 0L || !dao.hasDownloadedAlbumTrack(audio.albumId)) {
            val cover = coverFile(context, ref, audio.albumId)
            if (cover.exists() && !cover.delete()) throw IOException("Could not remove cover")
        }
        audio.isAvailable = false
    }
}
