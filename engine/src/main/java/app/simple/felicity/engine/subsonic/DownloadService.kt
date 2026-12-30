package app.simple.felicity.engine.subsonic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import app.simple.felicity.engine.R
import app.simple.felicity.repository.database.instances.AudioDatabase
import app.simple.felicity.repository.subsonic.SongUri
import app.simple.felicity.repository.subsonic.SubsonicStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

@UnstableApi
class DownloadService : Service() {
    private val scope = MainScope()
    private val pending = linkedSetOf<Long>()
    private val active = mutableSetOf<Long>()
    private var done = 0
    private var failed = false
    private var lastStart = 0
    private val manager by lazy { getSystemService(NotificationManager::class.java)!! }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == CANCEL) {
            stop()
            return START_NOT_STICKY
        }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.subsonic_downloads),
                NotificationManager.IMPORTANCE_LOW))
        intent?.getLongArrayExtra(IDS)?.forEach { if (it !in active) pending.add(it) }
        startForeground(ID, notification())
        pump()
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val cancel = PendingIntent.getService(this, 0, Intent(this, DownloadService::class.java).setAction(CANCEL),
                PendingIntent.FLAG_IMMUTABLE)
        val total = done + pending.size + active.size
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.subsonic_downloads))
            .setContentText("$done / $total")
            .setProgress(total, done, false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(android.R.string.cancel), cancel).build())
            .build()
    }

    /** Stops only up to the last delivered start, so a download requested meanwhile still runs. */
    private fun stop() {
        scope.coroutineContext.cancelChildren()
        pending.clear()
        active.clear()
        done = 0
        failed = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStart)
    }

    private fun pump() {
        while (active.size < 2 && pending.isNotEmpty()) {
            val id = pending.first()
            pending.remove(id)
            active.add(id)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { download(id) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                }
                active.remove(id)
                done++
                pump()
            }
        }
        if (active.isEmpty()) {
            if (failed) {
                android.widget.Toast.makeText(this, R.string.subsonic_failed, android.widget.Toast.LENGTH_LONG).show()
            }
            stop()
        } else {
            manager.notify(ID, notification())
        }
    }

    private suspend fun download(id: Long) {
        val dao = checkNotNull(AudioDatabase.getInstance(this).audioDao())
        val song = checkNotNull(dao.getAudioById(id))
        val ref = requireNotNull(SongUri.parse(song.uri, packageName))
        if (!SubsonicStore.downloaded(this, song)) {
            val profile = !ref.podcast && !SubsonicStore.original(this, SubsonicStore.Original.DOWNLOADS)
            val target = SubsonicStore.file(this, ref, profile)
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            val job = currentCoroutineContext()
            try {
                runInterruptible {
                    val spec = DataSpec.Builder().setUri(song.uri).setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                        .setKey(if (profile) ref.key + SubsonicDataSource.PROFILE else ref.key).build()
                    DataSourceInputStream(SubsonicDataSource.remote(this, ref), spec).use { input ->
                        part.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                job.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                job.ensureActive()
                check(part.length() > 0 && (profile || song.size <= 0 || part.length() == song.size))
                check(part.renameTo(target))
            } finally {
                part.delete()
            }
        }
        dao.setDownloaded(id, true)
        // Artwork is best effort. A missing cover must not fail the audio download.
        runCatching { SubsonicStore.saveCover(this, ref, song.albumId) }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "subsonic_downloads"
        private const val ID = 7463
        private const val CANCEL = "cancel"
        private const val IDS = "ids"

        fun start(context: Context, ids: LongArray) {
            context.startForegroundService(Intent(context, DownloadService::class.java).putExtra(IDS, ids))
        }
    }
}
