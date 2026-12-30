package app.simple.felicity.engine.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit

/**
 * The music volume as one continuous scale. The system only offers a handful of steps, so what
 * lies between two of them is done by [gain], which the output applies as its very last stage.
 *
 * Everything but [gain] belongs to the main thread.
 */
@SuppressLint("StaticFieldLeak") // Holds the application context.
object FineVolume {
    private const val TAG = "FineVolume"
    private const val STREAM = AudioManager.STREAM_MUSIC
    private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"

    /** The system needs a moment to apply a lower step. Until then the app must not get louder. */
    private const val SETTLE_MS = 80L
    private const val SAVE_DELAY_MS = 400L
    private const val ROUTE_SETTLE_MS = 700L

    /** Read by the audio thread for every buffer, never above 1. */
    @Volatile
    var gain = 1f
        private set

    var percent = 0f
        private set

    /** Called after a change that did not come from [set]. */
    var onChanged: (() -> Unit)? = null

    private lateinit var context: Context
    private lateinit var manager: AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { context.getSharedPreferences("fine_volume", Context.MODE_PRIVATE) }
    private val maps = HashMap<Int, VolumeMap>()

    private var device = -1
    private var index = -1
    private var targetGain = 1f
    private var holdUntil = 0L

    private val map get() = maps.getOrPut(device) { createMap(device) }

    fun attach(any: Context) {
        if (::context.isInitialized) return
        context = any.applicationContext
        manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) = sync()
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(VOLUME_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        manager.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = routeChanged()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = routeChanged()
        }, handler)
        sync()
    }

    private val syncTask = Runnable { sync() }

    private fun routeChanged() {
        sync()
        handler.removeCallbacks(syncTask)
        handler.postDelayed(syncTask, ROUTE_SETTLE_MS)
    }

    /** Picks up what happened outside: another output, or a volume set by the system. */
    fun sync() {
        val now = manager.getStreamVolume(STREAM)
        val route = currentDevice()
        when {
            route != device -> {
                saveNow()
                device = route
                index = now
                val saved = prefs.getFloat("percent_$route", -1f)
                percent = if (saved >= 0f && map.settingFor(saved).index == now) saved else map.percentOf(now)
            }
            now != index -> {
                percent = map.shift(percent, index, now)
                index = now
                scheduleSave()
            }
            else -> return
        }
        publish(map.settingFor(percent).gain, settle = false)
        onChanged?.invoke()
    }

    fun set(value: Float) {
        val wanted = map.settingFor(value)
        percent = value.coerceIn(0f, 100f)
        if (wanted.index == index) {
            publish(wanted.gain, settle = false)
        } else {
            val lower = wanted.index < index
            // Up: turn the app down before the system gets louder. Down: the other way round.
            if (!lower) publish(wanted.gain, settle = false)
            try {
                manager.setStreamVolume(STREAM, wanted.index, 0)
            } catch (denied: SecurityException) {
                Log.w(TAG, "Music volume change denied", denied)
            }
            index = manager.getStreamVolume(STREAM)
            if (index != wanted.index) {
                // Refused, for example by the hearing protection: show what really applies.
                percent = map.percentOf(index)
                publish(1f, settle = false)
            } else if (lower) {
                publish(wanted.gain, settle = true)
            }
        }
        scheduleSave()
    }

    fun step(up: Boolean) = set(map.step(percent, up))

    private val releaseGain = Runnable { gain = targetGain }

    private fun publish(target: Float, settle: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (settle) holdUntil = now + SETTLE_MS
        targetGain = target
        handler.removeCallbacks(releaseGain)
        if (now < holdUntil && target > gain) handler.postDelayed(releaseGain, holdUntil - now) else gain = target
    }

    private val saveTask = Runnable { saveNow() }

    private fun scheduleSave() {
        handler.removeCallbacks(saveTask)
        handler.postDelayed(saveTask, SAVE_DELAY_MS)
    }

    private fun saveNow() {
        handler.removeCallbacks(saveTask)
        if (device != -1) prefs.edit { putFloat("percent_$device", percent) }
    }

    private fun currentDevice(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            manager.getAudioDevicesForAttributes(media).firstOrNull()?.let { return it.type }
        }
        val present = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        return PRIORITY.firstOrNull { it in present } ?: AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    }

    private fun createMap(type: Int): VolumeMap {
        val min = manager.getStreamMinVolume(STREAM)
        val max = manager.getStreamMaxVolume(STREAM)
        val levels = FloatArray(max - min + 1) {
            try {
                manager.getStreamVolumeDb(STREAM, min + it, type)
            } catch (unsupported: IllegalArgumentException) {
                Float.NaN
            }
        }
        Log.i(TAG, "Output type $type, steps $min..$max: ${levels.joinToString { "%.5f".format(it) }}")
        return VolumeMap(min, max, levels)
    }

    private val PRIORITY = listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_HDMI)
}
