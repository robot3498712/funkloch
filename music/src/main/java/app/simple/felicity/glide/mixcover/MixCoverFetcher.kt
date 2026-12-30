package app.simple.felicity.glide.mixcover

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.core.graphics.scale
import app.simple.felicity.repository.covers.AudioCover
import app.simple.felicity.viewmodels.panels.MixesViewModel.Mix
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.data.DataFetcher
import java.io.FileNotFoundException
import kotlin.math.abs
import kotlin.random.Random

class MixCoverFetcher internal constructor(
        private val context: Context,
        private val mix: Mix,
        private val width: Int,
        private val height: Int
) : DataFetcher<Bitmap> {

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
        try {
            val targetImageCount = Random.nextInt(4, 7)
            val numImages = minOf(mix.songs.size, targetImageCount)

            if (numImages == 0) {
                throw FileNotFoundException("No songs in mix to generate cover.")
            }

            // One slice per different cover: songs of one album share theirs, and songs
            // without a cover are left out instead of filling a slice with the placeholder.
            val bitmaps = mutableListOf<Bitmap>()
            val seen = mutableListOf<IntArray>()
            for (audio in mix.songs.distinctBy { it.album ?: it.uri }.take(MAX_TRIES)) {
                if (bitmaps.size == numImages) break
                val raw = try {
                    AudioCover.load(context, audio, placeholder = false)
                } catch (_: Exception) {
                    null
                } ?: continue
                val look = thumbprint(raw)
                if (seen.any { sameLook(it, look) }) {
                    raw.recycle()
                    continue
                }
                seen += look
                bitmaps += downscale(raw)
            }

            if (bitmaps.isEmpty()) throw FileNotFoundException("No song in this mix has a cover.")

            val collage = MixCoverGenerator.createDynamicCollage(bitmaps, width, height)

            // Recycle intermediate downscaled bitmaps as they are no longer needed
            bitmaps.forEach {
                it.recycle()
            }

            callback.onDataReady(collage)
        } catch (e: Exception) {
            Log.e(TAG, "Error generating mix collage", e)
            callback.onLoadFailed(e)
        }
    }

    /** Keeps the raw covers from taking up too much memory while compositing. */
    private fun downscale(raw: Bitmap): Bitmap {
        val scale = maxOf(width / 2f / raw.width, height / 2f / raw.height)
        if (scale >= 1f) return raw
        val scaled = raw.scale((raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1))
        if (scaled != raw) raw.recycle()
        return scaled
    }

    private fun thumbprint(bitmap: Bitmap): IntArray {
        val small = bitmap.scale(THUMB, THUMB)
        val pixels = IntArray(THUMB * THUMB)
        small.getPixels(pixels, 0, THUMB, 0, 0, THUMB, THUMB)
        if (small != bitmap) small.recycle()
        return pixels
    }

    /** The same picture in another size or compression still counts as the same. */
    private fun sameLook(a: IntArray, b: IntArray): Boolean {
        var difference = 0
        for (i in a.indices) for (shift in intArrayOf(0, 8, 16)) {
            difference += abs((a[i] shr shift and 0xFF) - (b[i] shr shift and 0xFF))
        }
        return difference < a.size * 3 * 10
    }

    override fun cleanup() {
        /* no-op */
    }

    override fun cancel() {
        /* no-op */
    }

    override fun getDataClass(): Class<Bitmap> {
        return Bitmap::class.java
    }

    override fun getDataSource(): DataSource {
        return DataSource.LOCAL
    }

    companion object {
        private const val TAG = "MixCoverFetcher"
        private const val MAX_TRIES = 12
        private const val THUMB = 8
    }
}
