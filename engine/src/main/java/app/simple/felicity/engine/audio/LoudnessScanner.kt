package app.simple.felicity.engine.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import app.simple.felicity.engine.subsonic.SubsonicDataSource
import app.simple.felicity.preferences.EqualizerPreferences
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.subsonic.SongUri
import app.simple.felicity.repository.subsonic.SubsonicStore
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Measures songs that carry no loudness of their own, one at a time in the background. What is
 * playing goes first. Nothing is downloaded for this and no music file is changed.
 */
@OptIn(UnstableApi::class)
class LoudnessScanner(private val context: Context, private val onMeasured: (String) -> Unit) {
    data class Song(val key: String, val stamp: String, val uri: String)

    private val store = LoudnessStore.get(context)
    private val lock = Object()
    private var first = emptyList<Song>()
    private var library = ArrayDeque<Song>()
    private var all = emptyList<Song>()
    private var shorts = ShortArray(0)
    private val failed = HashSet<Song>()
    @Volatile
    private var stopped = false
    private val thread = Thread(::run, "loudness").apply { start() }

    fun stop() {
        stopped = true
        thread.interrupt()
    }

    fun playing(songs: List<Song>) = synchronized(lock) {
        first = songs
        lock.notifyAll()
    }

    fun library(songs: List<Song>) = synchronized(lock) {
        library = ArrayDeque(songs)
        all = songs
        countProgress()
        lock.notifyAll()
    }

    private fun countProgress() {
        progress = all.count { store.get(it.key, it.stamp) != null } to all.size
    }

    private fun missing(song: Song) = store.get(song.key, song.stamp) == null && song !in failed

    /** The library waits for enough battery, the song that comes next does not. */
    private fun next(): Song? = synchronized(lock) {
        if (!EqualizerPreferences.isAutoReplayGainEnabled()) return null
        first.firstOrNull { missing(it) && available(it) }?.let { return it }
        val battery = context.getSystemService(BatteryManager::class.java)
        if (context.getSystemService(PowerManager::class.java).isPowerSaveMode ||
                (!battery.isCharging && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) < 25)) return null
        while (library.isNotEmpty()) {
            val song = library.removeFirst()
            if (missing(song) && available(song)) return song
        }
        null
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        while (!stopped) {
            try {
                val song = next()
                if (song == null) {
                    synchronized(lock) { lock.wait(60_000L) }
                    continue
                }
                val start = SystemClock.elapsedRealtime()
                val result = measure(song)
                if (stopped) return
                if (result == null) {
                    failed += song
                } else {
                    store.put(song.key, song.stamp, result)
                    Log.d(TAG, "%.1f LUFS, peak %.2f in %d ms".format(result.lufs, result.peak, SystemClock.elapsedRealtime() - start))
                    synchronized(lock) { countProgress() }
                    onMeasured(song.key)
                }
            } catch (_: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.w(TAG, "Loudness scan failed", e)
                SystemClock.sleep(1000)
            }
        }
    }

    private fun available(song: Song): Boolean {
        val ref = SongUri.parse(song.uri, context.packageName) ?: return true
        return !ref.radio && !ref.podcast && (SubsonicStore.localFile(context, ref) != null || SubsonicDataSource.cachedKey(context, ref) != null)
    }

    private fun measure(song: Song): Loudness? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var source: MediaDataSource? = null
        try {
            val ref = SongUri.parse(song.uri, context.packageName)
            val file = ref?.let { SubsonicStore.localFile(context, it) }
            when {
                file != null -> extractor.setDataSource(file.path)
                ref != null -> extractor.setDataSource(SubsonicDataSource.offline(context, ref).also { source = it })
                else -> extractor.setDataSource(context, playable(song.uri), null)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            codec.configure(format, null, null, 0)
            codec.start()
            return decode(extractor, codec)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Cannot measure a song: ${e.javaClass.simpleName}")
            return null
        } finally {
            runCatching { codec?.release() }
            extractor.release()
            runCatching { source?.close() }
        }
    }

    private fun playable(uri: String): Uri = if (uri.startsWith("/")) Uri.fromFile(java.io.File(uri)) else uri.toUri()

    private fun decode(extractor: MediaExtractor, codec: MediaCodec): Loudness? {
        val info = MediaCodec.BufferInfo()
        var meter: LoudnessMeter? = null
        var float = false
        var rate = 0
        var channels = 0
        var samples = FloatArray(0)
        var ended = false
        var idle = 0
        while (!stopped) {
            var wait = 5_000L
            while (!ended) {
                val i = codec.dequeueInputBuffer(wait)
                if (i < 0) break
                wait = 0
                val size = extractor.readSampleData(checkNotNull(codec.getInputBuffer(i)), 0)
                ended = size < 0
                codec.queueInputBuffer(i, 0, size.coerceAtLeast(0), 0, if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                if (!ended) extractor.advance()
            }
            while (true) {
                val o = codec.dequeueOutputBuffer(info, if (ended) 10_000 else 0)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (ended && ++idle > 500) return null // A decoder that never finishes.
                    break
                }
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && meter != null) {
                    val changed = codec.outputFormat
                    // Rare, and the parts cannot be compared: leave such a file to the estimate.
                    if (changed.getInteger(MediaFormat.KEY_SAMPLE_RATE) != rate ||
                            changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels) return null
                }
                if (o < 0) continue
                idle = 0
                if (info.size > 0) {
                    // Asked once, every call into the codec counts for thousands of tiny buffers.
                    val active = meter ?: run {
                        val format = codec.getOutputFormat(o)
                        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        if (encoding != AudioFormat.ENCODING_PCM_FLOAT && encoding != AudioFormat.ENCODING_PCM_16BIT) return null
                        float = encoding == AudioFormat.ENCODING_PCM_FLOAT
                        rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        LoudnessMeter(rate, channels).also { meter = it }
                    }
                    val data = checkNotNull(codec.getOutputBuffer(o))
                    data.position(info.offset).limit(info.offset + info.size)
                    val count = info.size / if (float) 4 else 2
                    if (samples.size < count) samples = FloatArray(count)
                    read(data, samples, count, float)
                    active.add(samples, count)
                }
                val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(o, false)
                if (last) return meter?.result()
            }
        }
        throw InterruptedException()
    }

    private fun read(data: ByteBuffer, samples: FloatArray, count: Int, float: Boolean) {
        val pcm = data.slice().order(ByteOrder.nativeOrder())
        if (float) {
            pcm.asFloatBuffer().get(samples, 0, count)
        } else {
            if (shorts.size < count) shorts = ShortArray(count)
            val from = shorts
            pcm.asShortBuffer().get(from, 0, count)
            for (i in 0 until count) samples[i] = from[i] * (1f / 32768f)
        }
    }

    companion object {
        private const val TAG = "LoudnessScanner"

        /** A server's song keeps its ID, a file on the phone is known by its size and date. */
        fun song(audio: Audio): Song? {
            val uri = audio.uri ?: return null
            val ref = SongUri.parse(uri)
            return if (ref != null) Song(ref.key, "", uri) else Song(uri, "${audio.size}:${audio.dateModified}", uri)
        }

        fun tagged(audio: Audio) = ReplayGain.parse(audio.replayGainTrackGain) != null ||
                ReplayGain.parse(audio.replayGainAlbumGain) != null

        /** Songs without a tag: how many are measured, and how many there are. */
        @Volatile
        var progress = 0 to 0
            private set
    }
}
