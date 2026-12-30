package app.simple.felicity.engine.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class)
class FloatPostMixTest {
    @Test fun partialWriteProcessesEachSampleOnceAndFlushDropsPendingBytes() {
        var calls = 0
        val processor = object : BaseAudioProcessor() {
            override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat) = inputAudioFormat
            override fun queueInput(inputBuffer: ByteBuffer) {
                // The pipeline also polls with empty buffers.
                calls += inputBuffer.remaining() / 8
                val out = replaceOutputBuffer(inputBuffer.remaining())
                while (inputBuffer.hasRemaining()) out.putFloat(inputBuffer.float * 2f)
                out.flip()
            }
        }
        val chain = FloatPostMix(arrayOf(processor))
        chain.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
        val data = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        data.putFloat(0.2f).putFloat(0.3f).flip()
        assertFalse(chain.write(data) { assertEquals(0.4f, it.float, 0f); false })
        assertTrue(chain.write(data) { assertEquals(0.6f, it.float, 0f); true })
        assertEquals(1, calls)
        assertTrue(chain.finish { false })
        chain.flush()
        data.rewind()
        assertFalse(chain.write(data) { false })
        chain.flush()
        assertFalse(chain.hasPending)
        assertTrue(softClip(1.3f) in 0.85f..1f)
    }
}
