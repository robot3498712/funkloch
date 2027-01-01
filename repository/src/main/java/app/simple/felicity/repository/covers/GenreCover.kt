package app.simple.felicity.repository.covers

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.Genre

object GenreCover {
    fun load(context: Context, genre: Genre, target: Int = 0): Bitmap =
        BaseCoverLoader.load(context, genre.songPaths, target)
            ?: BaseCoverLoader.loadEmptyAudioCover(context)
}
