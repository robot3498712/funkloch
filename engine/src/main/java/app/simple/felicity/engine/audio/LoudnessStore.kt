package app.simple.felicity.engine.audio

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** What the app measured itself. The [stamp] of a file changes with its content. */
class LoudnessStore private constructor(context: Context) {
    private data class Entry(val stamp: String, val value: Loudness)

    private val helper = object : SQLiteOpenHelper(context, "loudness.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) =
            db.execSQL("CREATE TABLE loudness (song TEXT PRIMARY KEY, stamp TEXT NOT NULL, lufs REAL NOT NULL, peak REAL NOT NULL)")

        override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit
    }
    private val writer = Executors.newSingleThreadExecutor()
    private val entries = ConcurrentHashMap<String, Entry>()

    init {
        guarded {
            helper.readableDatabase.rawQuery("SELECT song, stamp, lufs, peak FROM loudness", null).use {
                while (it.moveToNext()) entries[it.getString(0)] = Entry(it.getString(1), Loudness(it.getFloat(2), it.getFloat(3)))
            }
        }
    }

    fun get(song: String, stamp: String): Loudness? = entries[song]?.takeIf { it.stamp == stamp }?.value

    fun put(song: String, stamp: String, value: Loudness) {
        entries[song] = Entry(stamp, value)
        writer.execute {
            guarded {
                helper.writableDatabase.replace("loudness", null, ContentValues().apply {
                    put("song", song)
                    put("stamp", stamp)
                    put("lufs", value.lufs)
                    put("peak", value.peak)
                })
            }
        }
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: SQLiteException) {
            Log.e("LoudnessStore", "Cannot access measured loudness", e)
        }
    }

    companion object {
        @Volatile
        private var instance: LoudnessStore? = null

        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: LoudnessStore(context.applicationContext).also { instance = it }
        }
    }
}
