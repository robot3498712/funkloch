package app.simple.felicity.decorations

import kotlin.math.abs

/** Retain the last sample at or before the start of the lift-off window. */
internal class GestureFilter {
    private data class Sample(val time: Long, val value: Float)
    private val samples = ArrayDeque<Sample>()

    fun start(time: Long, value: Float) {
        samples.clear()
        record(time, value)
    }

    fun record(time: Long, value: Float) {
        samples.addLast(Sample(time, value))
        trim(time)
    }

    private fun trim(time: Long) {
        while (samples.size > 1 && samples[1].time <= time - 80) samples.removeFirst()
    }

    fun finish(time: Long, tolerance: Float): Float {
        trim(time)
        val base = samples.first().value
        return if (samples.all { abs(it.value - base) <= tolerance }) base else samples.last().value
    }

    companion object {
        fun delta(previous: Float, angle: Float): Float {
            if (!previous.isFinite() || !angle.isFinite()) return 0f
            return ((angle - previous + 540f) % 360f - 180f).coerceIn(-18f, 18f)
        }
    }
}
