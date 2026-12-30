package app.simple.felicity.engine.audio

import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow

/**
 * Turns the few steps of the system volume into a continuous scale.
 *
 * Positions run from 0 to 100 and line up with the system's own steps. A position between two
 * steps is played as the upper step, turned down by the app for the remainder.
 *
 * @param stepDb level of each system index from [min] to [max] as reported by the system.
 */
class VolumeMap(val min: Int, val max: Int, stepDb: FloatArray) {
    data class Setting(val index: Int, val gain: Float)

    private val count = (max - min).coerceAtLeast(1)
    private val db: FloatArray = toDb(stepDb).takeIf(::isUsable) ?: FloatArray(count + 1) { (it - count) * FALLBACK_RANGE_DB / count }

    /** Samsung answers with the amplitude, 0 to 1, where Android documents decibels, up to 0. */
    private fun toDb(levels: FloatArray): FloatArray {
        val amplitude = levels.isNotEmpty() && levels.last() > 0.5f && levels.all { it in 0f..1f }
        return if (amplitude) FloatArray(levels.size) { 20f * log10(levels[it]) } else levels
    }

    /** The lowest step may be silence, which has no usable level. All others have to rise. */
    private fun isUsable(levels: FloatArray): Boolean {
        if (levels.size != count + 1) return false
        for (i in 1..count) {
            if (!levels[i].isFinite()) return false
            if (i > 1 && levels[i] - levels[i - 1] !in 0f..MAX_STEP_DB) return false
        }
        return levels[count] > levels[1] || count == 1
    }

    fun percentOf(index: Int): Float = 100f * (index.coerceIn(min, max) - min) / count

    fun settingFor(percent: Float): Setting {
        val steps = percent.coerceIn(0f, 100f) / 100f * count
        if (steps <= 0f) return Setting(min, 0f)
        val upper = ceil(steps - EXACT).toInt().coerceIn(1, count)
        val below = upper - steps
        val gain = when {
            below <= EXACT -> 1f
            // Fade linearly into silence, there is no level to interpolate towards.
            upper == 1 -> 1f - below
            else -> 10f.pow((db[upper - 1] - db[upper]) * below / 20f)
        }
        return Setting(min + upper, gain)
    }

    /** The system moved from [from] to [to]: move by just as many steps, keep the fine part. */
    fun shift(percent: Float, from: Int, to: Int): Float {
        if (to <= min || to >= max) return percentOf(to)
        val moved = percent + 100f * (to - from) / count
        return if (settingFor(moved).index == to) moved else percentOf(to)
    }

    /** One key press: the next multiple of [KEY_STEP]. */
    fun step(percent: Float, up: Boolean): Float {
        val steps = percent / KEY_STEP
        val next = if (up) kotlin.math.floor(steps + 0.05f) + 1 else ceil(steps - 0.05f) - 1
        return (next * KEY_STEP).coerceIn(0f, 100f)
    }

    companion object {
        const val KEY_STEP = 2f
        private const val EXACT = 1e-3f
        private const val FALLBACK_RANGE_DB = 45f
        private const val MAX_STEP_DB = 30f
    }
}
