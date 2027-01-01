package app.simple.felicity.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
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

    private fun LiveLevel.play(seconds: Int, dbfs: Double) {
        val tone = sine(24000, 1, 1.0, dbfs, setOf(0))
        repeat(seconds) { feed(tone, tone.size, 1, 24000) }
    }

    @Test fun loudRadioCutsQuicklyThenSettlesSlowly() {
        val live = LiveLevel(-6f, known = false)
        assertEquals(-6f, live.db, 0f)
        live.play(4, -6.0)
        assertTrue(live.db in -9.2f..-8.8f)
        live.play(270, -6.0)
        assertEquals(-12f, live.db, 0.25f)
        assertEquals(-6f, live.lufs, 0.05f)
    }

    @Test fun quietPodcastRisesSlowlyAndSilenceHolds() {
        val live = LiveLevel(-2f, known = false)
        live.play(30, -32.0)
        assertTrue(live.db in 0f..0.71f)
        assertEquals(-32f, live.lufs, 0.05f)
        val silence = FloatArray(24000)
        live.feed(silence, silence.size, 1, 24000)
        val before = live.db
        repeat(20) { assertTrue(!live.feed(silence, silence.size, 1, 24000)) }
        assertEquals(before, live.db, 0f)
        live.play(120, -32.0)
        assertEquals(6f, live.db, 0f)
    }

    @Test fun quietPassageDoesNotUndoTheCut() {
        val live = LiveLevel(-6f, known = false)
        live.play(10, -6.0)
        val before = live.db
        live.play(30, -30.0)
        assertTrue(live.db - before in 1f..2.71f)
    }

    @Test fun lowBackgroundDoesNotStartMeasurement() {
        val live = LiveLevel(-6f, known = false)
        live.play(15, -44.0)
        assertEquals(-6f, live.db, 0f)
        live.play(1, -8.0)
        assertEquals(-8f, live.lufs, 0.05f)
    }

    @Test fun suddenTwelveDbRiseIsMostlyCutWithinFourSeconds() {
        val live = LiveLevel(0f, known = true)
        live.play(10, -18.0)
        live.play(4, -6.0)
        assertTrue(12f + live.db in 2.9f..3.5f)
    }

    @Test fun rememberedMeanContinuesEvenWhenGainWasCapped() {
        val live = LiveLevel(6f, known = true, startLufs = -30f)
        assertEquals(6f, live.db, 0f)
        live.play(10, -20.0)
        assertEquals(-28.28f, live.lufs, 0.05f)
    }

    @Test fun liveMeasurementIsIndependentOfBufferSize() {
        val whole = LiveLevel(-6f, known = false)
        val split = LiveLevel(-6f, known = false)
        val tone = sine(24000, 1, 10.0, -8.0, setOf(0))
        assertTrue(whole.feed(tone, tone.size, 1, 24000))
        var saves = 0
        for (at in tone.indices step 1024) {
            val part = tone.copyOfRange(at, minOf(at + 1024, tone.size))
            if (split.feed(part, part.size, 1, 24000)) saves++
        }
        assertEquals(1, saves)
        assertEquals(whole.db, split.db, 0f)
        assertEquals(whole.lufs, split.lufs, 0f)
        assertEquals(-8f, split.lufs, 0.05f)
    }
}
