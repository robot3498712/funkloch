package app.simple.felicity.repository.covers

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.Album

object AlbumCover {
    fun load(context: Context, album: Album, target: Int = 0): Bitmap =
        BaseCoverLoader.load(context, album.songPaths, target, album.name)
            ?: BaseCoverLoader.loadEmptyAudioCover(context)
}
