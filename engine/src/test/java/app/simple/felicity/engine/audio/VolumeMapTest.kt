package app.simple.felicity.engine.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.pow

class VolumeMapTest {
    /** Uneven on purpose, like a real phone: big steps at the bottom, small ones at the top. */
    private val phone = floatArrayOf(Float.NEGATIVE_INFINITY, -58f, -50f, -43f, -37f, -32f, -28f, -24f, -20.5f, -17f, -14f, -11f, -8f, -5f, -2.5f, 0f)
    private val maps = listOf(
            VolumeMap(0, 15, phone) to phone,
            VolumeMap(0, 150, FloatArray(0)) to FloatArray(151) { (it - 150) * 0.3f })

    private fun level(levels: FloatArray, s: VolumeMap.Setting) = levels[s.index] + 20 * log10(s.gain)

    @Test fun everyMarkOnTheWheelChangesTheVolumeALittle() {
        for ((map, levels) in maps) {
            // Below the first step the sound fades to silence, so equal loudness steps end there.
            val first = kotlin.math.ceil(map.percentOf(1)).toInt()
            for (mark in first until 100) {
                val change = level(levels, map.settingFor(mark + 1f)) - level(levels, map.settingFor(mark.toFloat()))
                assertTrue("mark $mark changes by $change dB", change in 0.2f..1.5f)
            }
        }
    }

    @Test fun noJumpAtAnyStep() {
        for ((map, levels) in maps) {
            var last = level(levels, map.settingFor(map.percentOf(1)))
            var p = map.percentOf(1)
            while (p < 100f) {
                p += 0.05f
                val now = level(levels, map.settingFor(p))
                assertTrue("at $p: $last to $now", now - last in -0.01f..0.1f)
                last = now
            }
        }
    }

    @Test fun endsAndSystemStepsAreExact() {
        for ((map, _) in maps) {
            assertEquals(VolumeMap.Setting(map.min, 0f), map.settingFor(0f))
            assertEquals(VolumeMap.Setting(map.max, 1f), map.settingFor(100f))
            for (i in map.min + 1..map.max) assertEquals(VolumeMap.Setting(i, 1f), map.settingFor(map.percentOf(i)))
        }
    }

    @Test fun systemKeysMoveByOneStepAndReachBothEnds() {
        val map = maps[0].first
        assertEquals(43f + 100f / 15, map.shift(43f, 7, 8), 0.001f)
        assertEquals(43f - 100f / 15, map.shift(43f, 7, 6), 0.001f)
        assertEquals(100f, map.shift(91f, 14, 15), 0f)
        assertEquals(0f, map.shift(5f, 1, 0), 0f)
        for (p in 1..99) {
            val from = map.settingFor(p.toFloat()).index
            for (to in 0..15) if (to != from) assertEquals(to, map.settingFor(map.shift(p.toFloat(), from, to)).index)
        }
    }

    @Test fun keysWalkTheWholeScale() {
        val map = maps[0].first
        var p = 0f
        repeat(50) { p = map.step(p, true) }
        assertEquals(100f, p, 0f)
        repeat(50) { p = map.step(p, false) }
        assertEquals(0f, p, 0f)
        assertEquals(42f, map.step(40.7f, true), 0f)
        assertEquals(40f, map.step(40.7f, false), 0f)
    }

    @Test fun nonsenseLevelsFallBack() {
        val broken = VolumeMap(0, 15, FloatArray(16) { 0f })
        assertTrue(broken.settingFor(45f).gain < 1f)
        val silent = VolumeMap(0, 15, FloatArray(16) { Float.NEGATIVE_INFINITY })
        assertTrue(silent.settingFor(45f).gain in 0.5f..0.99f)
    }

    @Test fun amplitudesInsteadOfDecibelsGiveTheSameScale() {
        val amplitudes = FloatArray(16) { if (it == 0) 0f else 10f.pow(phone[it] / 20f) }
        val map = VolumeMap(0, 15, amplitudes)
        for (p in 0..100) {
            val expected = maps[0].first.settingFor(p.toFloat())
            assertEquals(expected.index, map.settingFor(p.toFloat()).index)
            assertEquals(expected.gain, map.settingFor(p.toFloat()).gain, 0.001f)
        }
    }
}
