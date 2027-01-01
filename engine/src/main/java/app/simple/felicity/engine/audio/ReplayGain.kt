package app.simple.felicity.engine.audio

import kotlin.math.log10
import kotlin.math.pow

/** Where the gain of a song comes from. */
enum class GainSource { TAG, MEASURED, ESTIMATED, LIVE }

/** Levelling of a stream while it plays. [remember] gets its loudness from time to time. */
class Live(val key: String, val startDb: Float, val rememberedLufs: Float?, val remember: (Float) -> Unit)

/** What the player applies to one item. */
class ItemGain(val linear: Float, val live: Live? = null, val source: GainSource? = null)

internal data class ReplayGain(val db: Float, val source: GainSource = GainSource.TAG) {
    val linear get() = 10f.pow(db / 20f)

    companion object {
        fun parse(tag: String?): Float? = tag?.trim()?.removeSuffix("dB")
                ?.lowercase()?.removeSuffix("db")?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }

        fun median(tags: List<Float>): Float {
            if (tags.size < 10) return -5f
            val sorted = tags.sorted()
            return sorted[(tags.size - 1) / 2] / 2f + sorted[tags.size / 2] / 2f
        }

        /** @param measured by the app itself, for radio and podcasts from an earlier time. */
        fun resolve(track: String?, album: String?, trackPeak: String?, albumPeak: String?,
                    albumMode: Boolean, fallback: Float, podcast: Boolean, radio: Boolean, measured: Loudness? = null): ReplayGain {
            if (podcast || radio) {
                val db = if (measured != null) LiveLevel.gainFor(measured.lufs) else if (podcast) -2f else -6f
                return ReplayGain(db, GainSource.LIVE)
            }
            val t = parse(track)
            val a = parse(album)
            val useAlbum = a != null && (albumMode || t == null)
            val tagged = if (useAlbum) a else t
            return when {
                tagged != null -> ReplayGain(cap(tagged, parse(if (useAlbum) albumPeak else trackPeak)))
                measured != null -> ReplayGain(cap(LiveLevel.TARGET - measured.lufs, measured.peak), GainSource.MEASURED)
                else -> ReplayGain(cap(fallback, null), GainSource.ESTIMATED)
            }
        }

        /** Never lift the loudest sample above full scale; without a known peak never lift at all. */
        private fun cap(db: Float, peak: Float?): Float {
            val ceiling = if (peak == null || peak <= 0f) 0f else -20f * log10(peak)
            return db.coerceAtMost(30f).coerceAtMost(ceiling)
        }
    }
}

/** Mixer-thread state. Track boundaries take effect immediately, later corrections slew. */
internal class ReplayGainRamp {
    private var generation = -1L
    private var target = 1f
    private var left = 0
    var value = 1f
        private set

    fun update(next: Float, track: Long, rate: Int) {
        if (generation != track) {
            generation = track
            value = next
            left = 0
        } else if (target != next) {
            left = rate / 5
        }
        target = next
    }

    fun next(): Float {
        if (left > 0) {
            value += (target - value) / left
            left--
        }
        return value
    }
}
