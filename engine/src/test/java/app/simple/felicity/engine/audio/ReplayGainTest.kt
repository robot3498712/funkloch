package app.simple.felicity.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayGainTest {
    @Test fun chooseTagAndRespectPeak() {
        assertEquals(ReplayGain(-4f), ReplayGain.resolve("-4 dB", "-6", null, null, false, -5f, false, false))
        assertEquals(ReplayGain(-6f), ReplayGain.resolve("-4", "-6DB", null, null, true, -5f, false, false))
        assertEquals(0f, ReplayGain.resolve("+6", null, null, null, false, -5f, false, false).db, 0f)
        val capped = ReplayGain.resolve("-4", "+8", "1", "0.8", true, -5f, false, false)
        assertEquals(1f, 0.8f * capped.linear, 0.00001f)
    }

    @Test fun fallbackAndSpokenAudio() {
        assertEquals(-5f, ReplayGain.median(List(9) { -2f }), 0f)
        val median = ReplayGain.median((0..9).map { -it.toFloat() })
        assertEquals(-4.5f, median, 0f)
        assertEquals(ReplayGain(median, GainSource.ESTIMATED), ReplayGain.resolve("NaN", null, null, null, false, median, false, false))
        assertEquals(ReplayGain(-6f, GainSource.LIVE), ReplayGain.resolve(null, null, null, null, false, median, false, true))
        assertEquals(ReplayGain(-2f, GainSource.LIVE), ReplayGain.resolve(null, null, null, null, false, median, true, false))
    }

    @Test fun measuredLoudnessFillsInForMissingTags() {
        fun gain(measured: Loudness, tag: String? = null, radio: Boolean = false) =
            ReplayGain.resolve(tag, null, null, null, false, -5f, false, radio, measured)
        assertEquals(ReplayGain(-8f, GainSource.MEASURED), gain(Loudness(-10f, 1f)))
        assertEquals(ReplayGain(-3f), gain(Loudness(-10f, 1f), tag = "-3"))
        // A quiet song is lifted, but only as far as its peak allows.
        assertEquals(6f, gain(Loudness(-24f, 0.4f)).db, 0.001f)
        assertEquals(1f, 0.8f * gain(Loudness(-24f, 0.8f)).linear, 0.0001f)
        assertEquals(ReplayGain(6f, GainSource.LIVE), ReplayGain.resolve(null, null, null, null, false, -5f, true, false, Loudness(-30f, 1f)))
        assertEquals(ReplayGain(-12f, GainSource.LIVE), gain(Loudness(-3f, 1f), radio = true))
    }

    @Test fun liveCorrectionsSlewFromTheCurrentValue() {
        val ramp = ReplayGainRamp()
        ramp.update(1f, 1, 48000)
        ramp.update(ReplayGain(-0.4f).linear, 1, 48000)
        repeat(4800) { ramp.next() }
        val halfway = ramp.value
        assertEquals((1f + ReplayGain(-0.4f).linear) / 2, halfway, 0.0001f)
        val target = ReplayGain(-0.8f).linear
        ramp.update(target, 1, 48000)
        assertEquals(halfway, ramp.next(), 0.00001f)
        repeat(9599) { ramp.next() }
        assertEquals(target, ramp.value, 0f)
    }

    @Test fun onlyLateChangesRamp() {
        val ramp = ReplayGainRamp()
        ramp.update(0.5f, 1, 1000)
        assertEquals(0.5f, ramp.next(), 0f)
        ramp.update(0.8f, 1, 1000)
        assertTrue(ramp.next() in 0.5f..0.51f)
        repeat(199) { ramp.next() }
        assertEquals(0.8f, ramp.value, 0.0001f)
        ramp.update(0.3f, 2, 1000)
        assertEquals(0.3f, ramp.next(), 0f)
    }
}
