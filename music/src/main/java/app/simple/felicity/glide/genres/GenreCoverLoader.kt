package app.simple.felicity.glide.genres

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.Genre
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey

class GenreCoverLoader(private val context: Context) : ModelLoader<Genre, Bitmap> {
    override fun buildLoadData(model: Genre, width: Int, height: Int, options: Options): ModelLoader.LoadData<Bitmap?>? {
        val target = if (width > 0 && height > 0) maxOf(width, height) else 0
        return ModelLoader.LoadData(ObjectKey("Genre3:${model.id}:${model.songPaths.hashCode()}"), GenreCoverFetcher(context, model, target))
    }

    override fun handles(model: Genre): Boolean {
        return true
    }

    internal class Factory(private val context: Context) : ModelLoaderFactory<Genre, Bitmap> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<Genre, Bitmap> {
            return GenreCoverLoader(context)
        }

        override fun teardown() {}
    }
}