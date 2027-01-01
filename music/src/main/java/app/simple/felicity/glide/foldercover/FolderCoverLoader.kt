package app.simple.felicity.glide.foldercover

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.Folder
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey

/**
 * Glide [ModelLoader] for [Folder] → [Bitmap] that wires a [Context] into
 * [FolderCoverFetcher] so it can query the MediaStore album art cache.
 *
 * @author Hamza417
 */
class FolderCoverLoader(private val context: Context) : ModelLoader<Folder, Bitmap> {
    override fun buildLoadData(model: Folder, width: Int, height: Int, options: Options): ModelLoader.LoadData<Bitmap?>? {
        val target = if (width > 0 && height > 0) maxOf(width, height) else 0
        return ModelLoader.LoadData(ObjectKey("Folder3:${model.id}:${model.songPaths.hashCode()}"), FolderCoverFetcher(context, model, target))
    }

    override fun handles(model: Folder): Boolean = true

    internal class Factory(private val context: Context) : ModelLoaderFactory<Folder, Bitmap> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<Folder, Bitmap> {
            return FolderCoverLoader(context)
        }

        override fun teardown() {}
    }
}
