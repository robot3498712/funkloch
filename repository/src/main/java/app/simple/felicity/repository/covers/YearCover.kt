package app.simple.felicity.repository.covers

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.YearGroup

object YearCover {
    fun load(context: Context, yearGroup: YearGroup, target: Int = 0): Bitmap? =
        BaseCoverLoader.load(context, yearGroup.songPaths, target)
}
