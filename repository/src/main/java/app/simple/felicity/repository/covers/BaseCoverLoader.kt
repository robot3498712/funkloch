package app.simple.felicity.repository.covers

import app.simple.felicity.repository.subsonic.RadioIcons
import app.simple.felicity.repository.subsonic.SongUri
import app.simple.felicity.repository.subsonic.PodcastStore
import app.simple.felicity.repository.subsonic.SubsonicStore
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import app.simple.felicity.repository.R
import app.simple.felicity.preferences.SAFPreferences
import app.simple.felicity.preferences.LibraryPreferences
import app.simple.felicity.repository.covers.MediaStoreCover.loadCoverFromMediaStore
import app.simple.felicity.repository.covers.MediaStoreCover.uriToBitmap
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.metadata.TagLibBridge
import java.io.File

internal class ArtworkNames(album: String?) {
    private val name = album.orEmpty().replace(sanitize, "_").lowercase()
    private val names = if (name.isEmpty()) common else common + listOf(name, "${name}_cover", "${name}_front", "${name}_back")

    fun cacheKey(authority: String?, folder: String, target: Int) = "$authority\u0000$folder\u0000$name\u0000$target"

    fun rank(filename: String): Int? {
        val ext = extensions.indexOf(filename.substringAfterLast('.', "").lowercase())
        if (ext < 0) return null
        val base = names.indexOf(filename.substringBeforeLast('.').lowercase())
        return if (base < 0) null else base * extensions.size + ext
    }

    private companion object {
        val sanitize = Regex("[^a-zA-Z0-9.-]")
        val common = listOf("folder", "cover", "front", "album", "albumart", "artist")
        val extensions = listOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
    }
}

internal object BaseCoverLoader {
    private const val TAG = "BaseCoverLoader"

    /** Lower/upper bounds for the artwork cache budget, in bytes. */
    private const val MIN_CACHE_BYTES = 32L * 1024 * 1024
    private const val MAX_CACHE_BYTES = 96L * 1024 * 1024

    /**
     * Charge for a cached "this folder has no artwork" marker, so negative lookups stay cheap
     * but still occupy the cache and can be evicted.
     */
    private const val NEGATIVE_ENTRY_BYTES = 256

    /**
     * Caches the external artwork bitmap (or a "we already looked and found nothing" marker)
     * keyed by folder, album and requested size. This prevents us from scanning the
     * same folder over and over for every track inside an album — which was the main culprit
     * behind the 2-second load times.
     *
     * The value is an [ArtworkEntry] so we can distinguish between "not cached yet" (absent) and
     * "cached as empty" (present with a null bitmap inside), and so the byte cost stays frozen
     * even after the bitmap has been recycled.
     *
     * <p>Bounded by bytes, not entries: the previous unbounded map pinned one full-resolution
     * master per album and kept the native heap climbing for as long as the user kept skipping
     * tracks (#213). Evicted masters are recycled eagerly; callers only ever receive a copy, so
     * the cache is the sole owner of the pixels it holds.</p>
     */
    private val externalArtworkCache = object : LruCache<String, ArtworkEntry>(cacheBudgetBytes()) {

        override fun sizeOf(key: String, value: ArtworkEntry): Int = value.bytes

        override fun entryRemoved(
                evicted: Boolean,
                key: String,
                oldValue: ArtworkEntry,
                newValue: ArtworkEntry?
        ) {
            val bitmap = oldValue.bitmap ?: return
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * A cached artwork result: the master bitmap (null when the folder simply has no artwork) plus
     * the byte cost measured **when it was inserted**.
     *
     * <p>The cost has to be frozen here: [LruCache] re-reads `sizeOf` for an entry it already
     * holds, and recycling a bitmap drives `allocationByteCount` to zero, which made it throw
     * "sizeOf() is reporting inconsistent results" and failed the cover load.</p>
     */
    private class ArtworkEntry(val bitmap: Bitmap?, val bytes: Int) {

        companion object {
            fun of(bitmap: Bitmap?): ArtworkEntry = ArtworkEntry(
                    bitmap,
                    bitmap?.allocationByteCount ?: NEGATIVE_ENTRY_BYTES
            )
        }
    }

    /**
     * Budget for [externalArtworkCache]: a fraction of the heap, clamped so that a small device
     * still keeps a handful of covers and a big one cannot hold the whole library.
     */
    private fun cacheBudgetBytes(): Int =
            (Runtime.getRuntime().maxMemory() / 12)
                .coerceIn(MIN_CACHE_BYTES, MAX_CACHE_BYTES)
                .toInt()

    /**
     * Clears the in-memory external artwork cache. Call this when the user adds or removes
     * music folders so stale entries don't linger.
     */
    fun clearExternalArtworkCache() {
        externalArtworkCache.evictAll()
        Log.d(TAG, "External artwork cache cleared")
    }

    /**
     * Caches an independent copy of a freshly decoded artwork and returns the decode to the
     * caller.
     *
     * The cache owns (and eagerly recycles on eviction) whatever it holds. The two cold lookup
     * paths used to hand *that same instance* to Glide, so an eviction overlapping a Glide
     * transformation freed the pixels while they were being drawn:
     *
     * ```
     * Abort message: 'Error, cannot access an invalid/free'd bitmap here!'
     *   TransformationUtils.centerCrop -> applyMatrix -> CanvasJNI.drawBitmapMatrix
     * ```
     *
     * With a copy in the cache, the cache can recycle its own pixels without affecting a
     * bitmap any caller is still using. The hot lookup path already works this way. If a copy
     * is not possible (HARDWARE bitmaps cannot be copied), skip caching instead of storing an
     * instance we cannot safely recycle.
     */
    private fun cacheCopyAndReturn(cacheKey: String, bitmap: Bitmap): Bitmap {
        bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)?.let { master ->
            externalArtworkCache.put(cacheKey, ArtworkEntry.of(master))
        }
        return bitmap
    }

    // ---------------------------------------------------------------------------------------------
    // Sampled decoding
    // ---------------------------------------------------------------------------------------------

    /**
     * Decodes an image through [open] without ever materialising it at full resolution.
     *
     * <p>Two passes: the first only reads the bounds ([BitmapFactory.Options.inJustDecodeBounds]),
     * the second decodes with a power-of-two [BitmapFactory.Options.inSampleSize] and lets
     * [capToMaxDimension] trim whatever is left. Both passes reopen the stream, which content
     * resolvers support.</p>
     *
     * @param open Opens a fresh stream over the image bytes; called twice.
     * @return The downsampled bitmap, or null when the bytes are not a decodable image.
     */
    fun decodeSampled(target: Int = 0, open: () -> java.io.InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = sampledOptions(bounds.outWidth, bounds.outHeight, target) ?: return null
        return capToMaxDimension(open()?.use { BitmapFactory.decodeStream(it, null, options) })
    }

    /** Byte-array variant of [decodeSampled]; used for embedded artwork. */
    private fun decodeSampled(bytes: ByteArray, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = sampledOptions(bounds.outWidth, bounds.outHeight, target) ?: return null
        return capToMaxDimension(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    }

    /**
     * Builds the decode options that get the longest side close to [MAX_ARTWORK_DIMENSION].
     *
     * <p>[BitmapFactory.Options.inSampleSize] only halves, so a 3000 px source can land on
     * 1500 px; [capToMaxDimension] trims the remainder. A density-based scale would land exactly
     * on the cap but leaves the bitmap tagged with a fake dpi, which some views then mis-size.</p>
     *
     * @return null when the bounds are unusable (not an image, or a broken header).
     */
    private fun sampledOptions(width: Int, height: Int, target: Int): BitmapFactory.Options? {
        if (width <= 0 || height <= 0) return null

        return BitmapFactory.Options().apply { inSampleSize = coverSampleSize(width, height, target) }
    }

    /**
     * Scales [bitmap] down to [MAX_ARTWORK_DIMENSION] on its longest side, recycling the
     * intermediate decode so it does not linger until the next GC.
     */
    private fun capToMaxDimension(bitmap: Bitmap?): Bitmap? {
        if (bitmap == null) return null
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= MAX_ARTWORK_DIMENSION) return bitmap

        val scale = MAX_ARTWORK_DIMENSION.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
        )
        if (scaled !== bitmap && !bitmap.isRecycled) bitmap.recycle()
        return scaled
    }

    private fun external(context: Context, folder: String, album: String?, target: Int, source: Uri? = null): Bitmap? {
        val names = ArtworkNames(album)
        val key = names.cacheKey(source?.authority, folder, target)
        synchronized(externalArtworkCache) {
            externalArtworkCache.get(key)?.let {
                val bitmap = it.bitmap ?: return null
                return bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
            }
        }
        val matches = sortedMapOf<Int, Uri>()
        fun match(filename: String, uri: () -> Uri) {
            names.rank(filename)?.let { matches[it] = uri() }
        }
        val resolver = context.contentResolver
        try {
            if (folder.startsWith('/')) {
                val dir = File(folder)
                dir.list()?.forEach { file -> match(file) { Uri.fromFile(File(dir, file)) } } ?: return null
            } else {
                val tree = source?.takeIf { DocumentsContract.isTreeUri(it) } ?: SAFPreferences.getTreeUris().firstNotNullOfOrNull { value ->
                    val uri = value.toUri()
                    if (source != null && uri.authority != source.authority) return@firstNotNullOfOrNull null
                    val root = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                            ?: return@firstNotNullOfOrNull null
                    uri.takeIf { folder == root || folder.startsWith("$root/") || root.endsWith(':') && folder.startsWith(root) }
                } ?: return null
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder)
                val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                resolver.query(children, columns, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        match(cursor.getString(0) ?: continue) {
                            DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(1))
                        }
                    }
                } ?: return null
            }
        } catch (_: Exception) {
            return null
        }
        for (uri in matches.values) {
            val bitmap = runCatching { decodeSampled(target) { resolver.openInputStream(uri) } }.getOrNull()
            if (bitmap != null) return cacheCopyAndReturn(key, bitmap)
        }
        externalArtworkCache.put(key, ArtworkEntry.of(null))
        return null
    }

    private fun parent(path: String): String? {
        if (path.startsWith('/')) return File(path).parent
        val uri = path.toUri()
        if (uri.scheme == "file") return uri.path?.let { File(it).parent }
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        return id.substringBeforeLast('/', "").ifEmpty { null }
    }

    fun load(context: Context, paths: List<String>, target: Int, album: String? = null,
             albumId: Long? = null, folder: String? = null): Bitmap? {
        val remote = "content://${context.packageName}.subsonic/"
        val first = paths.firstOrNull()
        if (first != null && !first.startsWith(remote) && LibraryPreferences.isUseMediaStoreArtwork()) {
            runCatching { context.loadCoverFromMediaStore(first) }.getOrNull()?.let { uri ->
                context.uriToBitmap(uri, target)?.let { return it }
            }
        }
        val folders = mutableSetOf<String>()
        if (folder != null && folder != first?.let(::parent)) {
            external(context, folder, null, target)?.let { return it }
            folders.add(folder)
        }
        for (path in paths) {
            if (path.startsWith(remote)) continue
            val dir = parent(path) ?: continue
            if (!folders.add(dir)) continue
            val title = album ?: if (albumId == null) AudioDatabase.getInstance(context).audioDao()?.albumForPath(path) else null
            val source = if (path.startsWith("content://")) path.toUri() else null
            external(context, dir, title, target, source)?.let { return it }
            if (folders.size >= 3) break
        }
        val tried = mutableSetOf<String>()
        for (index in 0 until minOf(paths.size, 5)) {
            val path = paths[index]
            val uri = if (path.startsWith('/')) Uri.fromFile(File(path)) else path.toUri()
            loadEmbeddedArtwork(context, uri, albumId, target, tried)?.let { return it }
        }
        return null
    }

    private fun loadEmbeddedArtwork(context: Context, audioUri: Uri, albumId: Long?, target: Int, tried: MutableSet<String>): Bitmap? {
        SongUri.parse(audioUri.toString(), context.packageName)?.let { ref ->
            if (ref.radio) return RadioIcons.bitmap(context, ref, target)
            SubsonicStore.localCover(context, ref, albumId)?.let { file ->
                runCatching { decodeSampled(target) { file.inputStream() } }.getOrNull()?.let { return it }
            }
            if (ref.cover.isBlank() || !tried.add(ref.server + "/" + ref.cover)) return null
            return runCatching {
                PodcastStore.artwork(context, ref).use { decodeSampled(it.readBytes(), target) }
            }.getOrNull()
        }
        return loadEmbeddedArtworkViaTagLib(context, audioUri, target)
            ?: loadEmbeddedArtworkViaMMR(context, audioUri, target)
    }

    /**
     * Uses TagLib (via JNI) to extract the embedded cover art. TagLib handles WAV,
     * FLAC, APE, and most other lossless formats more reliably than MMR.
     */
    private fun loadEmbeddedArtworkViaTagLib(context: Context, audioUri: Uri, target: Int): Bitmap? {
        return try {
            context.contentResolver.openFileDescriptor(audioUri, "r")?.use { pfd ->
                val bytes = TagLibBridge.nativeExtractArtworkFromFd(pfd.fd)
                if (bytes != null && bytes.isNotEmpty()) {
                    val bitmap = decodeSampled(bytes, target)
                    if (bitmap != null) Log.d(TAG, "TagLib extracted artwork from: $audioUri")
                    bitmap
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TagLib failed to extract artwork from: $audioUri", e)
            null
        }
    }

    /**
     * Uses MediaMetadataRetriever as a fallback for formats that TagLib missed,
     * such as certain MP4/AAC variants where the system decoder has an edge.
     */
    private fun loadEmbeddedArtworkViaMMR(context: Context, audioUri: Uri, target: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, audioUri)
            val embeddedPicture = retriever.embeddedPicture
            if (embeddedPicture != null && embeddedPicture.isNotEmpty()) {
                val bitmap = decodeSampled(embeddedPicture, target)
                if (bitmap != null) Log.d(TAG, "MMR extracted artwork from: $audioUri")
                bitmap
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "MMR failed to extract artwork from: $audioUri", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing MediaMetadataRetriever", e)
            }
        }
    }

    fun loadEmptyAudioCover(context: Context): Bitmap {
        return requireNotNull(context.getDrawable(R.drawable.funkloch_cover)).toBitmap(512, 512)
    }
}
