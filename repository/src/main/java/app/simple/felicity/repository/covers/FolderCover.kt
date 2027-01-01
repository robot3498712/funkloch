package app.simple.felicity.repository.covers

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.Folder

object FolderCover {
    fun load(context: Context, folder: Folder, target: Int = 0): Bitmap? =
        BaseCoverLoader.load(context, folder.songPaths, target, folder = folder.path)
}
