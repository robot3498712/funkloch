package app.simple.felicity.repository.covers

import android.content.Context
import android.graphics.Bitmap
import app.simple.felicity.repository.models.Audio

object AudioCover {
    fun load(context: Context, audio: Audio, placeholder: Boolean = true, target: Int = 0): Bitmap? {
        val path = audio.uri ?: return null
        return BaseCoverLoader.load(context, listOf(path), target, audio.album, audio.albumId)
            ?: if (placeholder && !path.startsWith("content://" + context.packageName + ".subsonic/"))
                BaseCoverLoader.loadEmptyAudioCover(context) else null
    }
}
