package app.simple.felicity.engine.subsonic

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.subsonic.SongUri
import app.simple.felicity.repository.subsonic.PodcastStore
import app.simple.felicity.repository.subsonic.SubsonicStore
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream

@UnstableApi
object SubsonicDataSource {
    internal const val PROFILE = "/profile"
    private var cache: SimpleCache? = null

    @Synchronized
    private fun cache(context: Context): SimpleCache {
        return cache ?: SimpleCache(File(context.cacheDir, "subsonic"),
                LeastRecentlyUsedCacheEvictor(2L * 1024 * 1024 * 1024),
                StandaloneDatabaseProvider(context.applicationContext)).also { cache = it }
    }

    fun complete(context: Context, song: Audio): Boolean {
        val ref = SongUri.parse(song.uri, context.packageName) ?: return true
        return SubsonicStore.downloaded(context, song) ||
                (song.size > 0 && cache(context).isCached(ref.key, 0, song.size))
    }

    private fun originalCached(context: Context, ref: SongUri): Boolean {
        val cache = cache(context)
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(ref.key))
        return length > 0 && cache.isCached(ref.key, 0, length)
    }

    /** Cache key under which the whole song is present, original or converted, or null. */
    internal fun cachedKey(context: Context, ref: SongUri): String? {
        val cache = cache(context)
        return listOf(ref.key, ref.key + PROFILE).firstOrNull {
            val length = ContentMetadata.getContentLength(cache.getContentMetadata(it))
            length > 0 && cache.isCached(it, 0, length)
        }
    }

    /** Reads a completely cached song and never touches the network. */
    internal fun offline(context: Context, ref: SongUri): MediaDataSource {
        val cache = cache(context)
        val key = cachedKey(context, ref) ?: throw IOException("Song is not cached")
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        val source = CacheDataSource.Factory().setCache(cache).createDataSource()
        return object : MediaDataSource() {
            private var next = -1L

            override fun getSize() = length

            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position >= length) return -1
                if (position != next) {
                    source.close()
                    source.open(DataSpec.Builder().setUri(Uri.parse(ref.uri(context.packageName))).setKey(key).setPosition(position).build())
                    next = position
                }
                val count = source.read(buffer, offset, size)
                if (count > 0) next += count
                return count
            }

            override fun close() = source.close()
        }
    }

    // A publisher may replace the bytes behind a stable GUID. Never join cached ranges
    // of an old enclosure to a new one. Explicit downloads still use the local file.
    internal fun remote(context: Context, ref: SongUri): DataSource =
        if (ref.podcast) Stream(context.applicationContext) else cached(context)

    fun cached(context: Context): CacheDataSource {
        val cache = cache(context)
        return CacheDataSource.Factory()
            .setCache(cache)
            .setCacheKeyFactory { it.key ?: requireNotNull(SongUri.parse(it.uri.toString(), context.packageName)).key }
            .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache).setFragmentSize(512 * 1024L))
            .setUpstreamDataSourceFactory { Stream(context.applicationContext) }
            .createDataSource()
    }

    fun factory(context: Context): DataSource.Factory {
        val app = context.applicationContext
        val local = DefaultDataSource.Factory(app)
        return DataSource.Factory {
            object : DataSource {
                private val listeners = mutableListOf<TransferListener>()
                private var source: DataSource? = null
                // Fixed for the lifetime of this source: seeks must not switch format mid-track.
                private var profile: Boolean? = null

                override fun addTransferListener(transferListener: TransferListener) {
                    listeners.add(transferListener)
                    source?.addTransferListener(transferListener)
                }

                override fun open(dataSpec: DataSpec): Long {
                    val ref = SongUri.parse(dataSpec.uri.toString(), app.packageName)
                    val file = ref?.takeUnless { it.radio }?.let { SubsonicStore.localFile(app, it) }
                    var spec = dataSpec
                    val delegate = when {
                        ref == null -> local.createDataSource()
                        ref.radio -> {
                            spec = dataSpec.withUri(Uri.parse(ref.id))
                            RadioDataSource()
                        }
                        file != null && profile == null -> {
                            spec = dataSpec.withUri(Uri.fromFile(file))
                            FileDataSource()
                        }
                        ref.podcast -> remote(app, ref)
                        else -> {
                            val transcode = profile ?: (SubsonicStore.useProfile(app) && !originalCached(app, ref)).also { profile = it }
                            spec = dataSpec.buildUpon().setFlags(dataSpec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                                .setKey(if (transcode) ref.key + PROFILE else ref.key).build()
                            cached(app)
                        }
                    }
                    source = delegate
                    listeners.forEach(delegate::addTransferListener)
                    return delegate.open(spec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int) =
                    checkNotNull(source).read(buffer, offset, length)

                override fun getUri() = source?.uri
                override fun getResponseHeaders() = source?.responseHeaders.orEmpty()
                override fun close() {
                    source?.close()
                    source = null
                }
            }
        }
    }

    private class Stream(private val context: Context) : BaseDataSource(true) {
        private var currentUri: Uri? = null
        private var input: InputStream? = null
        private var remaining = -1L

        override fun getUri() = currentUri

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val ref = requireNotNull(SongUri.parse(dataSpec.uri.toString(), context.packageName))
            currentUri = dataSpec.uri
            try {
                val onLength = { length: Long -> remaining = if (dataSpec.length >= 0) dataSpec.length else length }
                input = when {
                    ref.podcast -> PodcastStore.stream(context, ref, dataSpec.position, dataSpec.length, onLength)
                    dataSpec.key?.endsWith(PROFILE) == true ->
                        SubsonicStore.client(context, ref).streamProfile(ref.id, dataSpec.position, dataSpec.length, onLength)
                    else -> SubsonicStore.client(context, ref).stream(ref.id, dataSpec.position, dataSpec.length, onLength)
                }
            } catch (e: Exception) {
                throw IOException("Subsonic stream unavailable", e)
            }
            transferStarted(dataSpec)
            return remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val count = checkNotNull(input).read(buffer, offset, length)
            if (count < 0 && remaining > 0) throw EOFException()
            if (count > 0) {
                if (remaining > 0) remaining -= count
                bytesTransferred(count)
            }
            return count
        }

        override fun close() {
            currentUri = null
            val stream = input ?: return
            input = null
            try {
                stream.close()
            } finally {
                transferEnded()
            }
        }
    }

    /** Kotlin's `by` skips Java default methods, so everything ExoPlayer calls is forwarded explicitly. */
    class Buffers(private val local: LoadControl) : LoadControl {
        override fun onPrepared(playerId: PlayerId) = local.onPrepared(playerId)
        override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray,
                                      trackSelections: Array<out ExoTrackSelection?>) =
            local.onTracksSelected(parameters, trackGroups, trackSelections)
        override fun onStopped(playerId: PlayerId) = local.onStopped(playerId)
        override fun onReleased(playerId: PlayerId) = local.onReleased(playerId)
        override fun getAllocator(playerId: PlayerId) = local.getAllocator(playerId)
        override fun getBackBufferDurationUs(playerId: PlayerId) = local.getBackBufferDurationUs(playerId)
        override fun retainBackBufferFromKeyframe(playerId: PlayerId) = local.retainBackBufferFromKeyframe(playerId)
        override fun shouldStartPlayback(parameters: LoadControl.Parameters) = local.shouldStartPlayback(parameters)
        override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline,
                                              mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long) =
            local.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
            val timeline = parameters.timeline
            val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
            if (index != C.INDEX_UNSET && parameters.bufferedDurationUs < 25_000_000L) {
                val window = timeline.getPeriod(index, Timeline.Period()).windowIndex
                val uri = timeline.getWindow(window, Timeline.Window()).mediaItem.localConfiguration?.uri
                if (uri?.authority?.endsWith(".subsonic") == true) return true
            }
            return local.shouldContinueLoading(parameters)
        }
    }
}
