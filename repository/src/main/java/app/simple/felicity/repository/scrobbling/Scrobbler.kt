package app.simple.felicity.repository.scrobbling

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import app.simple.felicity.repository.SecretStore
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

class ScrobbleSettings(val enabled: Boolean, url: String, val token: String) {
    val base = url.trim().trimEnd('/').let { value ->
        if (value.isEmpty() && !enabled) "" else {
            val parsed = requireNotNull(value.toHttpUrlOrNull())
            require(parsed.isHttps || parsed.host in listOf("localhost", "127.0.0.1", "::1"))
            require(parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.query == null && parsed.fragment == null)
            parsed.toString().trimEnd('/')
        }
    }

    init {
        require((!enabled || token.isNotBlank()) && token.all { it.code in 33..126 })
    }

    internal fun request(path: String) = Request.Builder().url("$base/1/$path").header("Authorization", "Token $token")
}

enum class Verification { VALID, REJECTED, UNKNOWN }
data class ScrobbleStatus(val waiting: Int = 0, val rejected: Boolean = false, val wrongAddress: Boolean = false,
                          val storageError: Boolean = false)

internal fun retryDelay(header: String?): Long {
    if (header == null) return 0
    header.toLongOrNull()?.let { return TimeUnit.SECONDS.toMillis(it.coerceAtLeast(0)) }
    return runCatching {
        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis()
    }.getOrDefault(0).coerceAtLeast(0)
}

object Scrobbler {
    // All state and disk access are confined to io. A slow POST must never delay a durable enqueue.
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val http = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val secrets = SecretStore("felicity.scrobbling")
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS).build()
    }
    private val state = MutableStateFlow(ScrobbleStatus())
    val status = state.asStateFlow()
    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("scrobbling", Context.MODE_PRIVATE)
    private lateinit var queue: ScrobbleQueue
    private lateinit var settings: ScrobbleSettings
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var sending: Call? = null
    private var nowPlaying: Call? = null
    private var retry: Job? = null
    private var backoff = 15_000L
    private var retryAfter = 0L

    private fun load(context: Context) {
        if (::settings.isInitialized) return
        app = context.applicationContext
        queue = ScrobbleQueue(File(app.noBackupFilesDir, "scrobbles.jsonl"))
        val base = prefs.getString("base", "").orEmpty()
        val token = if (prefs.contains("token")) secrets.get(prefs, "token", base) else ""
        settings = ScrobbleSettings(prefs.getBoolean("enabled", false), base, token)
        state.value = ScrobbleStatus(queue.size, prefs.getBoolean("rejected", false))
    }

    fun start(context: Context) {
        scope.launch {
            runCatching { load(context); pump() }.onFailure { storageError() }
        }
    }

    suspend fun read(context: Context) = withContext(io) {
        load(context)
        settings
    }

    suspend fun save(context: Context, next: ScrobbleSettings, transfer: Boolean): Boolean = withContext(io) {
        load(context)
        if (!transfer && queue.size > 0 && settings.base != next.base) {
            return@withContext false
        }
        val editor = prefs.edit().clear().putBoolean("enabled", next.enabled).putString("base", next.base)
        if (next.token.isNotEmpty()) secrets.put(editor, "token", next.token, next.base)
        check(editor.commit())
        sending?.cancel()
        nowPlaying?.cancel()
        retry?.cancel()
        retry = null
        retryAfter = 0
        backoff = 15_000
        settings = next
        state.value = ScrobbleStatus(queue.size)
        pump()
        true
    }

    suspend fun verify(candidate: ScrobbleSettings) = withContext(http) {
        runCatching {
            client.newCall(candidate.request("validate-token").build()).execute().use { response ->
                when (response.code) {
                    401 -> Verification.REJECTED
                    200 -> when (JsonParser.parseString(response.body.string()).asJsonObject["valid"]?.toString()) {
                        "true" -> Verification.VALID
                        "false" -> Verification.REJECTED
                        else -> Verification.UNKNOWN
                    }
                    else -> Verification.UNKNOWN
                }
            }
        }.getOrDefault(Verification.UNKNOWN)
    }

    fun listen(track: Scrobble, epochMs: Long? = null) {
        scope.launch {
            if (!::settings.isInitialized || !settings.enabled) return@launch
            val entry = track.json(epochMs)
            if (epochMs == null) {
                if (state.value.rejected) return@launch
                nowPlaying?.cancel()
                val call = post(body(listOf(entry), now = true))
                nowPlaying = call
                val target = settings
                val reply = execute(call)
                if (settings === target && reply.code == 401) reject()
                if (nowPlaying === call) nowPlaying = null
            } else {
                runCatching { queue.add(entry) }.onFailure { storageError(); return@launch }
                pump()
            }
        }
    }

    private fun post(json: String): Call {
        val bytes = json.toByteArray()
        // Only the persistent queue may retry a POST, even on a 503 with Retry-After zero.
        val payload = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }
        return client.newCall(settings.request("submit-listens").post(payload).build())
    }

    private suspend fun execute(call: Call) = withContext(http) {
        runCatching {
            call.execute().use { Reply(it.code, retryDelay(it.header("Retry-After"))) }
        }.getOrDefault(Reply(0))
    }

    private fun storageError() {
        state.value = state.value.copy(storageError = true)
    }

    private fun reject() {
        sending?.cancel()
        nowPlaying?.cancel()
        state.value = state.value.copy(rejected = true)
        if (!prefs.edit().putBoolean("rejected", true).commit()) storageError()
        pump()
    }

    private fun pump() {
        state.value = state.value.copy(waiting = queue.size)
        val active = settings.enabled && !state.value.rejected && queue.size > 0
        watchNetwork(active)
        if (!active || sending != null || retry != null) return
        val target = settings
        val batch = queue.batch()
        val call = post(body(batch))
        sending = call
        scope.launch {
            val reply = execute(call)
            sending = null
            when {
                target !== settings || state.value.rejected -> pump()
                reply.code == 401 -> reject()
                runCatching { queue.accept(batch, reply.code) }.getOrElse { storageError(); false } -> {
                    backoff = 15_000
                    state.value = state.value.copy(wrongAddress = false)
                    pump()
                }
                else -> {
                    // Kept and retried slowly; the settings page points at the address.
                    state.value = state.value.copy(wrongAddress = reply.code in 300..399 || reply.code == 403 || reply.code == 404)
                    retryAfter = android.os.SystemClock.elapsedRealtime() + reply.retryMs
                    val wait = maxOf(backoff, reply.retryMs)
                    backoff = (backoff * 2).coerceAtMost(3_600_000)
                    retry = scope.launch {
                        delay(wait)
                        retry = null
                        pump()
                    }
                }
            }
        }
    }

    private fun watchNetwork(active: Boolean) {
        if (active == (callback != null)) return
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        if (!active) {
            callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
            callback = null
            return
        }
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val source = this
                scope.launch {
                    if (callback !== source || android.os.SystemClock.elapsedRealtime() < retryAfter) return@launch
                    retry?.cancel()
                    retry = null
                    pump()
                }
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(listener) }.onSuccess { callback = listener }
    }
}
