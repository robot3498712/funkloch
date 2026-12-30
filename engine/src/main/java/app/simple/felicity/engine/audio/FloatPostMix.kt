package app.simple.felicity.engine.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.simple.felicity.engine.utils.PcmUtils
import com.google.common.collect.ImmutableList
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.tanh

/** Keep the same soft knee on both AudioTrack paths, after effects for float PCM. */
internal fun softClip(x: Float): Float {
    val knee = 0.85f
    val headroom = 1f - knee
    val a = abs(x)
    if (a <= knee) return x
    val shaped = knee + headroom * tanh((a - knee) / headroom)
    return if (x < 0f) -shaped else shaped
}

/** AudioTrack may accept only part of a buffer. Hold the processed bytes until it accepts all. */
@OptIn(UnstableApi::class)
internal class FloatPostMix(processors: Array<AudioProcessor>) {
    private val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(processors))
    private var encoding = C.ENCODING_INVALID
    private var scratch = AudioProcessor.EMPTY_BUFFER
    private var input: ByteBuffer? = null
    private var pending: ByteBuffer? = null
    private var ending = false
    val hasPending get() = pending != null || input != null
    val ended get() = ending && !hasPending && pipeline.isEnded

    fun configure(format: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        encoding = format.encoding
        val out = pipeline.configure(AudioProcessor.AudioFormat(format.sampleRate, format.channelCount, C.ENCODING_PCM_FLOAT))
        flush()
        return out
    }

    fun flush() {
        input = null
        pending = null
        ending = false
        pipeline.flush()
    }

    fun reset() {
        input = null
        pending = null
        ending = false
        pipeline.reset()
    }

    private fun floatInput(buffer: ByteBuffer): ByteBuffer {
        if (encoding == C.ENCODING_PCM_FLOAT) return buffer.duplicate().order(ByteOrder.nativeOrder())
        val bytes = buffer.remaining() / PcmUtils.bytesPerSample(encoding) * 4
        if (scratch.capacity() < bytes) scratch = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        scratch.clear()
        val src = buffer.duplicate().order(ByteOrder.nativeOrder())
        while (src.hasRemaining()) scratch.putFloat(PcmUtils.readFloat(src, encoding))
        scratch.flip()
        return scratch
    }

    private fun drain(write: (ByteBuffer) -> Boolean): Boolean {
        while (true) {
            val out = pending ?: pipeline.output.also { fresh ->
                if (!fresh.hasRemaining()) return true
                var i = fresh.position()
                while (i < fresh.limit()) {
                    fresh.putFloat(i, softClip(fresh.getFloat(i)))
                    i += 4
                }
                pending = fresh
            }
            if (!write(out)) return false
            pending = null
        }
    }

    fun write(buffer: ByteBuffer, write: (ByteBuffer) -> Boolean): Boolean {
        val src = input ?: floatInput(buffer).also { input = it }
        if (!drain(write)) return false
        while (src.hasRemaining()) {
            val before = src.position()
            pipeline.queueInput(src)
            if (!drain(write) || src.position() == before) return false
        }
        buffer.position(buffer.limit())
        input = null
        return true
    }

    fun finish(write: (ByteBuffer) -> Boolean): Boolean {
        if (!ending) {
            pipeline.queueEndOfStream()
            ending = true
        }
        return drain(write) && ended
    }
}
