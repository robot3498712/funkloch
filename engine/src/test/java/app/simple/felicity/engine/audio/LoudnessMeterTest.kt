package app.simple.felicity.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

class LoudnessMeterTest {
    private fun sine(rate: Int, channels: Int, seconds: Double, dbfs: Double, active: Set<Int>, hz: Double = 997.0): FloatArray {
        val amp = 10.0.pow(dbfs / 20)
        return FloatArray((rate * seconds).toInt() * channels) {
            if (it % channels in active) (amp * sin(2 * PI * hz * (it / channels) / rate)).toFloat() else 0f
        }
    }

    private fun measure(rate: Int, channels: Int, vararg parts: FloatArray) =
        LoudnessMeter(rate, channels).also { m -> parts.forEach { m.add(it, it.size) } }.result()

    @Test fun referenceToneAtAllUsualRates() {
        for (rate in listOf(22050, 44100, 48000, 96000)) {
            assertEquals(-3.01f, measure(rate, 2, sine(rate, 2, 5.0, 0.0, setOf(0)))!!.lufs, 0.05f)
            assertEquals(-23f, measure(rate, 2, sine(rate, 2, 5.0, -23.0, setOf(0, 1)))!!.lufs, 0.05f)
            // Mono plays on both speakers and has to count the same.
            assertEquals(-23f, measure(rate, 1, sine(rate, 1, 5.0, -23.0, setOf(0)))!!.lufs, 0.05f)
        }
    }

    @Test fun surroundChannels() {
        assertEquals(-3.01f + 1.49f, measure(48000, 6, sine(48000, 6, 5.0, 0.0, setOf(4)))!!.lufs, 0.05f)
        assertEquals(-3.01f, measure(48000, 6, sine(48000, 6, 5.0, 0.0, setOf(2)))!!.lufs, 0.05f)
        assertNull(measure(48000, 6, sine(48000, 6, 5.0, 0.0, setOf(3))))
    }

    @Test fun quietPartsAreGated() {
        // EBU Tech 3341, case 3.
        val quiet = sine(48000, 2, 10.0, -36.0, setOf(0, 1))
        val loud = sine(48000, 2, 60.0, -23.0, setOf(0, 1))
        assertEquals(-23f, measure(48000, 2, quiet, loud, quiet)!!.lufs, 0.1f)
    }

    @Test fun silencePeakAndAlbum() {
        assertNull(measure(44100, 2, FloatArray(441000)))
        assertNull(measure(44100, 2, FloatArray(100) { 1f }))
        assertEquals(0.5f, measure(44100, 2, sine(44100, 2, 2.0, -6.0206, setOf(1)))!!.peak, 0.001f)
        val album = LoudnessMeter.album(listOf(Loudness(-10f, 0.9f) to 1000L, Loudness(-30f, 0.2f) to 1000L))!!
        assertEquals(-12.97f, album.lufs, 0.02f)
        assertEquals(0.9f, album.peak, 0f)
    }

    @Test fun radioIsLevelledSlowlyAndHoldsInSilence() {
        val live = LiveLevel(-5f, known = false)
        val second = sine(48000, 2, 1.0, -8.0, setOf(0, 1))
        var last = live.db
        repeat(30) {
            live.feed(second, 48000, 2, 48000)
            assertTrue(abs(live.db - last) <= 3.01f)
            last = live.db
        }
        assertEquals(-10f, live.db, 0.3f)
        live.feed(FloatArray(48000 * 2 * 20), 48000 * 20, 2, 48000)
        assertEquals(last, live.db, 0f)
        // A known station that turns up louder moves by half a decibel per second at most.
        val known = LiveLevel(-2f, known = true)
        known.feed(second, 48000, 2, 48000)
        assertTrue(known.db in -2.51f..-2f)
    }
}
