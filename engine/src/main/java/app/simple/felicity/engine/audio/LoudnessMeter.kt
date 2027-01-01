package app.simple.felicity.engine.audio

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/** Loudness in LUFS and the highest sample, 1 being full scale. */
data class Loudness(val lufs: Float, val peak: Float)

/** The two filters of ITU-R BS.1770 that weigh frequencies like the ear does, for any sample rate. */
internal class KWeighting(rate: Int, private val channels: Int) {
    private val c = DoubleArray(7)
    private val state = DoubleArray(channels * 4)
    private val weights = DoubleArray(channels) {
        when {
            // A mono file comes out of both speakers.
            channels == 1 -> 2.0
            channels >= 6 && it == 3 -> 0.0 // Low frequency effects
            channels >= 5 && it >= channels - (if (channels == 5) 2 else channels - 4) -> 1.41
            else -> 1.0
        }
    }

    init {
        // High shelf, then high pass; the constants reproduce the standard's table at 48 kHz.
        var k = tan(PI * 1681.974450955533 / rate)
        var q = 0.7071752369554196
        val vh = 10.0.pow(3.999843853973347 / 20)
        val vb = vh.pow(0.4996667741545416)
        var a0 = 1 + k / q + k * k
        c[0] = (vh + vb * k / q + k * k) / a0
        c[1] = 2 * (k * k - vh) / a0
        c[2] = (vh - vb * k / q + k * k) / a0
        c[3] = 2 * (k * k - 1) / a0
        c[4] = (1 - k / q + k * k) / a0
        k = tan(PI * 38.13547087602444 / rate)
        q = 0.5003270373238773
        a0 = 1 + k / q + k * k
        c[5] = 2 * (k * k - 1) / a0
        c[6] = (1 - k / q + k * k) / a0
    }

    /** Weighted energy of [frames] frames from [first] on. Plain locals, this runs for every sample. */
    fun energy(samples: FloatArray, first: Int, frames: Int): Double {
        val b0 = c[0]
        val b1 = c[1]
        val b2 = c[2]
        val a1 = c[3]
        val a2 = c[4]
        val d1 = c[5]
        val d2 = c[6]
        var total = 0.0
        for (ch in 0 until channels) {
            val weight = weights[ch]
            if (weight == 0.0) continue
            val s = ch * 4
            var s0 = state[s]
            var s1 = state[s + 1]
            var s2 = state[s + 2]
            var s3 = state[s + 3]
            var sum = 0.0
            var i = first * channels + ch
            val end = (first + frames) * channels
            while (i < end) {
                val x = samples[i].toDouble()
                val shelf = b0 * x + s0
                s0 = b1 * x - a1 * shelf + s1
                s1 = b2 * x - a2 * shelf
                val y = shelf + s2
                s2 = s3 - 2.0 * shelf - d1 * y
                s3 = shelf - d2 * y
                sum += y * y
                i += channels
            }
            state[s] = s0
            state[s + 1] = s1
            state[s + 2] = s2
            state[s + 3] = s3
            total += weight * sum
        }
        return total
    }

    companion object {
        fun lufs(energy: Double) = -0.691 + 10 * log10(energy)
        fun energy(lufs: Double) = 10.0.pow((lufs + 0.691) / 10)
    }
}

/** Integrated loudness of a whole recording, ITU-R BS.1770-4 / EBU R128. */
class LoudnessMeter(rate: Int, private val channels: Int) {
    private val filter = KWeighting(rate, channels)
    private val hop = rate / 10
    private var energies = DoubleArray(4096)
    private var hops = 0
    private var sum = 0.0
    private var filled = 0
    private var peak = 0f

    fun add(samples: FloatArray, count: Int) {
        var top = peak
        for (i in 0 until count) {
            val x = samples[i]
            if (x > top) top = x else if (-x > top) top = -x
        }
        peak = top
        val frames = count / channels
        var at = 0
        while (at < frames) {
            val n = minOf(hop - filled, frames - at)
            sum += filter.energy(samples, at, n)
            at += n
            filled += n
            if (filled == hop) {
                if (hops == energies.size) energies = energies.copyOf(hops * 2)
                energies[hops++] = sum / hop
                sum = 0.0
                filled = 0
            }
        }
    }

    /** Null for silence and for anything shorter than one block of 400 ms. */
    fun result(): Loudness? {
        val blocks = DoubleArray((hops - 3).coerceAtLeast(0)) {
            (energies[it] + energies[it + 1] + energies[it + 2] + energies[it + 3]) / 4
        }
        val audible = mean(blocks, KWeighting.energy(-70.0)) ?: return null
        val loudness = mean(blocks, maxOf(audible / 10, KWeighting.energy(-70.0))) ?: return null
        return Loudness(KWeighting.lufs(loudness).toFloat(), peak)
    }

    private fun mean(blocks: DoubleArray, gate: Double): Double? {
        var total = 0.0
        var n = 0
        for (b in blocks) if (b > gate) {
            total += b
            n++
        }
        return if (n == 0) null else total / n
    }

    companion object {
        /** An album is as loud as all of its songs in a row. */
        fun album(songs: List<Pair<Loudness, Long>>): Loudness? {
            val time = songs.sumOf { it.second.coerceAtLeast(1) }
            if (songs.isEmpty()) return null
            val energy = songs.sumOf { (l, ms) -> KWeighting.energy(l.lufs.toDouble()) * ms.coerceAtLeast(1) } / time
            return Loudness(KWeighting.lufs(energy).toFloat(), songs.maxOf { it.first.peak })
        }
    }
}

/**
 * Levels radio and podcasts from the input before gain. Cuts large overshoots quickly, recovers
 * slowly and holds during silence. Only the long-term mean [lufs] is saved for the next start.
 */
internal class LiveLevel(startDb: Float, private val known: Boolean, startLufs: Float = TARGET - startDb) {
    private var filter: KWeighting? = null
    private var rate = 0
    private var channels = 0
    private var sum = 0.0
    private var filled = 0
    private var average = KWeighting.energy(startLufs.toDouble())
    private var fast = 0.0
    private var heard = 0
    private var gain = startDb.toDouble().coerceIn(-12.0, 6.0)

    val db get() = gain.toFloat()
    val lufs get() = KWeighting.lufs(average).toFloat()

    /** @return true about every ten seconds of audible sound, when the level is worth keeping. */
    fun feed(samples: FloatArray, frames: Int, channelCount: Int, sampleRate: Int): Boolean {
        val k = filter?.takeIf { rate == sampleRate && channels == channelCount }
            ?: KWeighting(sampleRate, channelCount).also {
                filter = it
                rate = sampleRate
                channels = channelCount
                sum = 0.0
                filled = 0
            }
        var keep = false
        var at = 0
        while (at < frames) {
            val n = minOf(sampleRate / 10 - filled, frames - at)
            sum += k.energy(samples, at, n)
            at += n
            filled += n
            if (filled < sampleRate / 10) break
            keep = block(sum / filled) || keep
            sum = 0.0
            filled = 0
        }
        return keep
    }

    private fun block(energy: Double): Boolean {
        fast += (energy - fast) / 10
        if (energy < floor || fast < gate) return false
        heard++
        average += (energy - average) / (if (known) 1800 else minOf(heard, 1800))
        val error = TARGET - KWeighting.lufs(fast) - gain
        val change = minOf(error / 900, error + 3).coerceIn(-0.4, 0.009)
        gain = (gain + change).coerceIn(-12.0, 6.0)
        return heard % 100 == 0
    }

    companion object {
        const val TARGET = -18f
        private val floor = KWeighting.energy(-50.0)
        private val gate = KWeighting.energy(-40.0)
        fun gainFor(lufs: Float) = (TARGET - lufs).coerceIn(-12f, 6f)
    }
}
