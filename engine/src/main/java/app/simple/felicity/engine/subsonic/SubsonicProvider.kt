package app.simple.felicity.engine.subsonic

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.subsonic.SongUri
import app.simple.felicity.repository.subsonic.PodcastStore
import app.simple.felicity.repository.subsonic.SubsonicStore
import java.io.FileNotFoundException

@UnstableApi
class SubsonicProvider : ContentProvider() {
    private val app get() = checkNotNull(context)
    private val handler by lazy { Handler(HandlerThread("Subsonic proxy").apply { start() }.looper) }

    override fun onCreate() = true

    private fun ref(uri: Uri) = SongUri.parse(uri.toString(), app.packageName) ?: throw FileNotFoundException()

    private fun audio(uri: Uri) = AudioDatabase.getInstance(app).audioDao()?.getAudioByPath(uri.toString())
        ?: throw FileNotFoundException()

    override fun getType(uri: Uri): String {
        val ref = ref(uri)
        if (uri.getQueryParameter("art") == "1") return "image/*"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ref.suffix.lowercase()) ?: "audio/" + ref.suffix
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        ref(uri)
        val song = audio(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            val row = newRow()
            columns.forEach {
                row.add(when (it) {
                    OpenableColumns.DISPLAY_NAME -> song.name
                    OpenableColumns.SIZE -> song.size
                    else -> null
                })
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        val ref = ref(uri)
        if (uri.getQueryParameter("art") == "1") {
            SubsonicStore.localCover(app, ref)?.let {
                return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            return openPipeHelper(uri, "image/*", null, ref) { output, _, _, _, _ ->
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(output).use { sink ->
                        PodcastStore.artwork(app, ref, thumbnail = true).use { it.copyTo(sink) }
                    }
                }
            }
        }
        val song = audio(uri)
        if (SubsonicStore.downloaded(app, song)) {
            return ParcelFileDescriptor.open(SubsonicStore.localFile(app, ref), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = song.size

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset >= song.size || size == 0) return 0
                val count = minOf(size.toLong(), song.size - offset).toInt()
                try {
                    val source = SubsonicDataSource.remote(app, ref)
                    try {
                        source.open(DataSpec.Builder().setUri(uri).setPosition(offset).setLength(count.toLong()).build())
                        var read = 0
                        while (read < count) {
                            val n = source.read(data, read, count - read)
                            if (n <= 0) break
                            read += n
                        }
                        return read
                    } finally {
                        source.close()
                    }
                } catch (_: Exception) {
                    throw ErrnoException("read", OsConstants.EIO)
                }
            }

            override fun onRelease() = Unit
        }
        return checkNotNull(app.getSystemService(StorageManager::class.java))
            .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
