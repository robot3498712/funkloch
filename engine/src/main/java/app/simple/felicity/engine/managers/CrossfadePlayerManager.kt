package app.simple.felicity.engine.managers

import android.content.Context
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import app.simple.felicity.engine.audio.ItemGain
import app.simple.felicity.engine.subsonic.SubsonicDataSource
import app.simple.felicity.engine.utils.PcmInfoFormatter
import app.simple.felicity.repository.subsonic.SongUri
import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.icy.IcyInfo
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.simple.felicity.engine.audio.SharedAudioMixer
import app.simple.felicity.engine.audio.VirtualAudioSink
import app.simple.felicity.engine.factories.AppExtractorsFactory
import app.simple.felicity.preferences.AudioPreferences

/**
 * Owns two [ExoPlayer] instances (A and B) that both render into the same [SharedAudioMixer]
 * through their own [VirtualAudioSink], and drives crossfades between them.
 *
 * Near the end of a track the idle player is pre-rolled with the next item. When the overlap
 * window opens, the roles are swapped: the pre-rolled player becomes the active one (the one the
 * service and the UI talk to), the mixer ramps the two sinks against each other, and the old
 * player is stopped once the ramp has completed.
 *
 * Because the service only ever sees the active player, events the idle player produced while it
 * was pre-rolling are swallowed and the relevant ones are synthesized at swap time.
 */
@UnstableApi
class CrossfadePlayerManager(
        private val context: Context,
        val sharedMixer: SharedAudioMixer,
        private val audioProcessorManager: AudioProcessorManager,
        private val extensionRendererMode: Int,
        private val loadControl: LoadControl
) {

    private class Slot(val sink: VirtualAudioSink, val player: ExoPlayer) {
        var decoderEvent: DecoderEvent? = null
        var formatEvent: FormatEvent? = null
        var radioTitle: Pair<String, String>? = null
    }

    private class DecoderEvent(
            val eventTime: AnalyticsListener.EventTime,
            val name: String,
            val timestampMs: Long,
            val durationMs: Long
    )

    private class FormatEvent(
            val eventTime: AnalyticsListener.EventTime,
            val format: Format,
            val reuse: DecoderReuseEvaluation?
    )

    /**
     * The two slots are always in exactly one of these states.
     *  - [Steady]: [active] plays, [idle] is stopped and empty.
     *  - [Prerolling]: [idle] is buffering the single target item.
     *  - [Transitioning]: the roles were already swapped. [active] is the incoming track and
     */
    private sealed class State {
        object Steady : State()

        class Prerolling(
                val targetIndex: Int,
                val mediaId: String,
                val itemCount: Int,
                val manual: Boolean,
                val requestedAtMs: Long
        ) : State() {
            /** Whether [idle] was already given the target item. */
            var prepared = false

            fun matches(index: Int, id: String, count: Int) =
                targetIndex == index && mediaId == id && itemCount == count
        }

        /**
         * [outgoingSlot] (which is [idle]) is fading out inside the mixer.
         */
        class Transitioning(val token: Int, val outgoingSlot: Slot) : State()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val extractorsFactory = AppExtractorsFactory()
    private val audioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_NEVER)
        .build()

    // DefaultLoadControl refuses to be shared between players on different playback threads.
    private val playbackThread = HandlerThread("Felicity-Playback", Process.THREAD_PRIORITY_AUDIO).also {
        it.start()
    }

    private val sources = SubsonicDataSource.factory(context)
    private val prefetchScope = MainScope()
    private var prefetch: Job? = null
    private var nextUri: android.net.Uri? = null

    private val slotA: Slot
    private val slotB: Slot
    private var activeIsA = true

    private var state: State = State.Steady
    private var fadeToken = 0

    // Set while this class seeks the incoming player itself, so the resulting events do not abort the fade.
    private var ignoringInternalSeek = false
    private var released = false

    private var sessionPlayer: ForwardingPlayer? = null

    /** Uptime of the last manual skip request; drives the rapid-skip guard in #requestCrossfadeTo. */
    private var lastManualSkipAtMs: Long = 0L

    /** Length of the overlap. Set to 0 to turn crossfading off. */
    @Volatile
    var crossfadeDurationMs: Long = AudioPreferences.DEFAULT_CROSSFADE_DURATION
        set(value) {
            field = value
            updateTick()
        }

    var eventListener: Player.Listener? = null
    var analyticsListener: AnalyticsListener? = null
    var onActivePlayerChanged: ((Player) -> Unit)? = null

    /**
     * Resolves the linear ReplayGain for an item (1.0 when it has none). Called on the main
     * thread, so it must not block.
     */
    var replayGainResolver: ((MediaItem?) -> ItemGain)? = null

    private fun resolveReplayGain(item: MediaItem?): ItemGain = replayGainResolver?.invoke(item) ?: ItemGain(1f)

    /**
     * Re-evaluates the ReplayGain of the active track, and of a pre-rolled one. The outgoing
     * slot of a running crossfade is deliberately left alone so it fades with its own gain.
     */
    fun refreshReplayGain(upcomingOnly: Boolean = false) {
        if (released) return
        val act = active
        if (!upcomingOnly) act.sink.setReplayGain(resolveReplayGain(act.player.currentMediaItem), newTrack = false)
        val st = state
        if (st is State.Prerolling && st.prepared) {
            val inn = idle
            inn.sink.setReplayGain(resolveReplayGain(inn.player.currentMediaItem), newTrack = false)
        }
    }
    private val active: Slot get() = if (activeIsA) slotA else slotB
    private val idle: Slot get() = if (activeIsA) slotB else slotA

    val appliedReplayGain: Float get() = active.sink.appliedGain

    val activePlayer: ExoPlayer?
        get() = if (released) null else active.player

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (released) return
            try {
                tick()
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Crossfade monitor failed", e)
            }
            // release() may have run while tick() was in flight (e.g. a decoder error on the
            // playback thread triggers an engine rebuild from inside tick()). Its
            // removeCallbacksAndMessages cannot cancel a runnable that is already executing,
            // so without this second check we re-enqueue ourselves against a manager whose
            // playback looper has already been quit, producing "message to a dead thread"
            // warnings and keeping the stale manager reachable.
            updateTick()
        }
    }

    private fun updateTick() {
        mainHandler.removeCallbacks(tickRunnable)
        if (released) return
        if (crossfadeDurationMs > 0 && active.player.isPlaying) {
            mainHandler.postDelayed(tickRunnable, TICK_MS)
        } else {
            finishManualRequest()
        }
    }

    init {
        slotA = buildSlot(handleAudioFocus = true)
        slotB = buildSlot(handleAudioFocus = false)
        sharedMixer.sinkA = slotA.sink
        sharedMixer.sinkB = slotB.sink
        sharedMixer.onCrossfadeComplete = { sink, token -> mainHandler.post { onFadeFinished(sink, token) } }
        sharedMixer.start()
    }

    // ---------------------------------------------------------------------------------------------
    // Construction
    // ---------------------------------------------------------------------------------------------

    private fun buildSlot(handleAudioFocus: Boolean): Slot {
        val sink = VirtualAudioSink(sharedMixer)
        sink.setAudioProcessors(audioProcessorManager.getPreMixProcessors())

        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableOffload: Boolean
            ): AudioSink = sink
        }
        renderersFactory.setExtensionRendererMode(extensionRendererMode)
        renderersFactory.setEnableDecoderFallback(true)

        val player = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources, extractorsFactory))
            .setAudioAttributes(audioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setLoadControl(SubsonicDataSource.Buffers(loadControl))
            .setPlaybackLooper(playbackThread.looper)
            .build()

        val slot = Slot(sink, player)
        player.addListener(PlayerEvents(slot))
        player.addAnalyticsListener(AnalyticsEvents(slot))
        return slot
    }

    private val prefetchCheck = Runnable { if (!released) updatePrefetch() }
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun updatePrefetch() {
        mainHandler.removeCallbacks(prefetchCheck)
        val player = active.player
        val index = player.nextMediaItemIndex
        var uri = if (index == C.INDEX_UNSET || !player.playWhenReady) null
        else player.getMediaItemAt(index).localConfiguration?.uri?.takeIf {
            it.authority == context.packageName + ".subsonic" && SongUri.parse(it.toString())?.let { song -> !song.radio && !song.podcast } == true
        }
        if (uri != null && connectivity.isActiveNetworkMetered) {
            val duration = player.duration
            val waitMs = duration - player.currentPosition - 45_000L
            if (duration <= 0 || !player.isPlaying || waitMs > 0) {
                uri = null
                if (duration > 0 && player.isPlaying && waitMs > 0) {
                    mainHandler.postDelayed(prefetchCheck, (waitMs / player.playbackParameters.speed).toLong().coerceAtLeast(1L))
                }
            }
        }
        if (nextUri == uri) return
        nextUri = uri
        prefetch?.cancel()
        val target = uri ?: return
        prefetch = prefetchScope.launch(Dispatchers.IO) {
            delay(1500)
            // Bound read-ahead so a slow server can still prioritize the playing track.
            runCatching {
                runInterruptible {
                    val spec = DataSpec.Builder().setUri(target).setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build()
                    DataSourceInputStream(sources.createDataSource(), spec).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var bytes = 0
                        while (bytes < 4 * 1024 * 1024) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            bytes += count
                        }
                    }
                }
            }
        }
    }

    private fun updateTranscode() {
        val player = active.player
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri?.takeIf { it.authority == context.packageName + ".subsonic" }
        val mime = if (uri == null) null else player.currentTracks.groups
            .firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }?.getTrackFormat(0)?.sampleMimeType
        val codec = PcmInfoFormatter.transcodedCodec(mime, uri?.lastPathSegment.orEmpty().substringAfterLast('.'))
        AudioPipelineManager._transcodeFlow.value = if (item != null && codec != null) item.mediaId to codec else null
    }

    /** Shows the song below the station, also in the notification. The same address keeps playing. */
    private fun showRadioTitle() {
        val player = active.player
        val item = player.currentMediaItem ?: return
        val title = active.radioTitle?.takeIf { it.first == item.mediaId } ?: return
        AudioPipelineManager._radioTitleFlow.value = title
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon()
            .setMediaMetadata(item.mediaMetadata.buildUpon().setArtist(title.second).build()).build())
    }

    private inner class PlayerEvents(private val slot: Slot) : Player.Listener {

        private fun isActive() = !released && slot === active

        override fun onEvents(player: Player, events: Player.Events) {
            if (!isActive()) return
            updatePrefetch()
            if (events.containsAny(Player.EVENT_TRACKS_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) updateTranscode()
        }

        override fun onMetadata(metadata: Metadata) {
            val title = (0 until metadata.length()).firstNotNullOfOrNull { (metadata[it] as? IcyInfo)?.title }?.trim()
            val item = slot.player.currentMediaItem ?: return
            if (title.isNullOrEmpty() || SongUri.parse(item.localConfiguration?.uri?.toString())?.radio != true) return
            slot.radioTitle = item.mediaId to title
            if (isActive()) showRadioTitle()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!isActive()) return
            if (state is State.Transitioning &&
                    (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED)) {
                abortCrossfade()
            }
            eventListener?.onPlaybackStateChanged(playbackState)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isActive()) return
            updateTick()
            eventListener?.onIsPlayingChanged(isPlaying)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!isActive()) return
            abortCrossfade()
            eventListener?.onPlayerError(error)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!isActive()) return
            if (!playWhenReady) {
                val st = state
                if (st is State.Prerolling && st.manual) finishManualRequest()
                abortCrossfade()
            }
            eventListener?.onPlayWhenReadyChanged(playWhenReady, reason)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            // The queue was edited, so whatever was pre-rolled may no longer be the next item.
            val st = state
            if (isActive() && st is State.Prerolling && !st.manual) invalidatePreroll()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            slot.player.setWakeMode(if (mediaItem?.localConfiguration?.uri?.authority == context.packageName + ".subsonic")
                C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
            if (!isActive()) return
            slot.sink.setReplayGain(resolveReplayGain(mediaItem))
            if (!ignoringInternalSeek &&
                    (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                abortCrossfade()
            }
            eventListener?.onMediaItemTransition(mediaItem, reason)
        }

        override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
        ) {
            if (!isActive()) return
            if (!ignoringInternalSeek &&
                    (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_REMOVE)) {
                abortCrossfade()
            }
            eventListener?.onPositionDiscontinuity(oldPosition, newPosition, reason)
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            if (isActive()) eventListener?.onAudioSessionIdChanged(audioSessionId)
        }
    }

    private inner class AnalyticsEvents(private val slot: Slot) : AnalyticsListener {

        override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
        ) {
            slot.decoderEvent = DecoderEvent(eventTime, decoderName, initializedTimestampMs, initializationDurationMs)
            if (!released && slot === active) {
                analyticsListener?.onAudioDecoderInitialized(eventTime, decoderName, initializedTimestampMs, initializationDurationMs)
            }
        }

        override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            slot.formatEvent = FormatEvent(eventTime, format, decoderReuseEvaluation)
            if (format.sampleMimeType == MimeTypes.AUDIO_RAW) {
                slot.decoderEvent = null
            }
            if (!released && slot === active) {
                analyticsListener?.onAudioInputFormatChanged(eventTime, format, decoderReuseEvaluation)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Monitoring
    // ---------------------------------------------------------------------------------------------

    /** Podcasts never fade. Stations neither: the old one would play on until the new one has connected. */
    private fun MediaItem?.neverFades() = SongUri.parse(this?.localConfiguration?.uri?.toString())?.let { it.radio || it.podcast } == true

    private fun tick() {
        val st = state
        if (st is State.Transitioning) return

        val out = active.player
        val inn = idle.player

        if (st is State.Prerolling && st.manual) {
            val target = st.targetIndex
            val valid = target in 0 until out.mediaItemCount
            if (valid && crossfadeDurationMs > 0 && out.playbackState == Player.STATE_READY) {
                handleManualRequest(out, inn, st)
            } else {
                invalidatePreroll()
                if (valid) out.seekToDefaultPosition(target)
            }
            return
        }

        val next = out.nextMediaItemIndex
        val crossfadeAllowed = crossfadeDurationMs > 0 &&
                out.playWhenReady &&
                out.playbackState == Player.STATE_READY &&
                !out.pauseAtEndOfMediaItems &&
                out.repeatMode != Player.REPEAT_MODE_ONE &&
                next != C.INDEX_UNSET &&
                !out.currentMediaItem.neverFades() && !out.getMediaItemAt(next).neverFades()
        if (!crossfadeAllowed) {
            invalidatePreroll()
            return
        }

        val duration = out.duration
        if (duration == C.TIME_UNSET || duration <= 0) {
            invalidatePreroll()
            return
        }

        val remaining = duration - out.currentPosition
        val overlap = minOf(crossfadeDurationMs, duration / 2)

        if (remaining > overlap + PREROLL_LEAD_MS) {
            invalidatePreroll()
            return
        }

        val mediaId = out.getMediaItemAt(next).mediaId
        val current = st as? State.Prerolling
        val preroll = if (current != null && current.matches(next, mediaId, out.mediaItemCount)) {
            current
        } else {
            State.Prerolling(next, mediaId, out.mediaItemCount, false, SystemClock.elapsedRealtime())
        }
        ensurePreroll(out, inn, preroll)

        if (remaining <= overlap && inn.playbackState == Player.STATE_READY) {
            startCrossfade(preroll, auto = true, durationMs = minOf(overlap, remaining.coerceAtLeast(1)))
        }
    }

    private fun handleManualRequest(out: ExoPlayer, inn: ExoPlayer, requested: State.Prerolling) {
        // The queue may have changed since the request was made.
        val target = requested.targetIndex
        val mediaId = out.getMediaItemAt(target).mediaId
        val st = if (requested.matches(target, mediaId, out.mediaItemCount)) {
            requested
        } else {
            State.Prerolling(target, mediaId, out.mediaItemCount, true, requested.requestedAtMs)
        }

        ensurePreroll(out, inn, st)
        val waited = SystemClock.elapsedRealtime() - st.requestedAtMs
        if (inn.playbackState == Player.STATE_READY) {
            val duration = out.duration
            val remaining = if (duration == C.TIME_UNSET) Long.MAX_VALUE else duration - out.currentPosition
            startCrossfade(st, auto = false, durationMs = minOf(crossfadeDurationMs, remaining.coerceAtLeast(1)))
        } else if (waited > MANUAL_WAIT_MS) {
            // Next track did not get ready in time; fall back to an ordinary skip.
            invalidatePreroll()
            out.seekToDefaultPosition(target)
        }
    }

    /** Makes [st] the current state and gives [idle] its item, unless that already happened. */
    private fun ensurePreroll(out: ExoPlayer, inn: ExoPlayer, st: State.Prerolling) {
        state = st
        if (st.prepared) return

        copySettings(out, inn)
        inn.playWhenReady = false
        val targetItem = out.getMediaItemAt(st.targetIndex)
        idle.sink.setReplayGain(resolveReplayGain(targetItem))
        inn.setMediaItem(targetItem, 0L)
        inn.prepare()
        st.prepared = true
    }

    /** Back to [State.Steady]: stops [idle] if it was buffering something. */
    private fun invalidatePreroll() {
        val st = state as? State.Prerolling ?: return
        state = State.Steady
        if (st.prepared) {
            val inn = idle.player
            inn.stop()
            inn.clearMediaItems()
            idle.decoderEvent = null
            idle.formatEvent = null
        }
    }

    /** Like [invalidatePreroll], but a skip that was still waiting happens now, without a fade. */
    private fun finishManualRequest() {
        val target = pendingManualIndex()
        invalidatePreroll()
        val player = active.player
        if (target in 0 until player.mediaItemCount) player.seekToDefaultPosition(target)
    }

    private fun copySettings(from: ExoPlayer, to: ExoPlayer) {
        // Must happen before the idle player renders anything, otherwise its sink would push its
        // own default speed/skip-silence values to the shared hardware sink.
        to.playbackParameters = from.playbackParameters
        to.skipSilenceEnabled = from.skipSilenceEnabled
        to.repeatMode = from.repeatMode
        to.pauseAtEndOfMediaItems = from.pauseAtEndOfMediaItems
        to.volume = 1f
    }

    // ---------------------------------------------------------------------------------------------
    // Crossfade
    // ---------------------------------------------------------------------------------------------

    private fun startCrossfade(preroll: State.Prerolling, auto: Boolean, durationMs: Long) {
        val outSlot = active
        val inSlot = idle
        val out = outSlot.player
        val inn = inSlot.player

        val oldIndex = out.currentMediaItemIndex
        val oldItem = out.currentMediaItem
        val oldPosition = out.currentPosition

        val targetIndex = preroll.targetIndex

        val token = ++fadeToken
        state = State.Transitioning(token, outSlot)

        copySettings(out, inn)

        // Sync the full timeline to the incoming player.
        // It currently only holds the target item at index 0.
        if (targetIndex != C.INDEX_UNSET && targetIndex < out.mediaItemCount) {
            if (targetIndex > 0) {
                val before = (0 until targetIndex).map { out.getMediaItemAt(it) }
                inn.addMediaItems(0, before)
            }
            if (targetIndex + 1 < out.mediaItemCount) {
                val after = (targetIndex + 1 until out.mediaItemCount).map { out.getMediaItemAt(it) }
                inn.addMediaItems(inn.mediaItemCount, after)
            }
        }

        // Hand audio focus over so the incoming player does not make the outgoing one pause itself.
        out.setAudioAttributes(audioAttributes, false)
        inn.setAudioAttributes(audioAttributes, true)

        activeIsA = !activeIsA

        // The outgoing player must not advance into the next item on its own anymore.
        out.repeatMode = Player.REPEAT_MODE_OFF
        if (oldIndex + 1 < out.mediaItemCount) {
            out.removeMediaItems(oldIndex + 1, out.mediaItemCount)
        }

        // Registered before the incoming sink starts so it can never be audible at full level.
        sharedMixer.beginCrossfade(outSlot.sink, inSlot.sink, durationMs, token)

        publishSwap(oldIndex, oldItem, oldPosition, auto)
        inn.playWhenReady = true

        scheduleFadeTimeout(token, durationMs)
    }

    private val fadeTimeout = object : Runnable {
        var token = 0

        override fun run() {
            val st = state as? State.Transitioning ?: return
            if (released || st.token != token) return
            // Normally the mixer reports the end of the fade. Getting here means it did not, so
            // fade the outgoing track out quickly and force the transition shut if even that fails.
            abortCrossfade()
            mainHandler.postDelayed({ if (state === st) finishTransition(st) }, ABORT_GRACE_MS)
        }
    }

    private fun scheduleFadeTimeout(token: Int, durationMs: Long) {
        mainHandler.removeCallbacks(fadeTimeout)
        fadeTimeout.token = token
        mainHandler.postDelayed(fadeTimeout, durationMs + FADE_TIMEOUT_SLACK_MS)
    }

    private fun publishSwap(oldIndex: Int, oldItem: MediaItem?, oldPositionMs: Long, auto: Boolean) {
        updateTick()
        updatePrefetch()
        updateTranscode()
        val inn = active.player
        val newIndex = inn.currentMediaItemIndex
        val newItem = inn.currentMediaItem
        val newPositionMs = inn.currentPosition

        val oldInfo = Player.PositionInfo(
                null, oldIndex, oldItem, null, oldIndex, oldPositionMs, oldPositionMs,
                C.INDEX_UNSET, C.INDEX_UNSET)
        val newInfo = Player.PositionInfo(
                null, newIndex, newItem, null, newIndex, newPositionMs, newPositionMs,
                C.INDEX_UNSET, C.INDEX_UNSET)

        sessionPlayer = null
        onActivePlayerChanged?.invoke(getSessionPlayer()!!)

        eventListener?.let {
            it.onPositionDiscontinuity(
                    oldInfo, newInfo,
                    if (auto) Player.DISCONTINUITY_REASON_AUTO_TRANSITION else Player.DISCONTINUITY_REASON_SEEK)
            it.onMediaItemTransition(
                    newItem,
                    if (auto) Player.MEDIA_ITEM_TRANSITION_REASON_AUTO else Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        }

        // Those were swallowed while this player was pre-rolling.
        val slot = active
        analyticsListener?.let { listener ->
            slot.decoderEvent?.let {
                listener.onAudioDecoderInitialized(it.eventTime, it.name, it.timestampMs, it.durationMs)
            }
            slot.formatEvent?.let { listener.onAudioInputFormatChanged(it.eventTime, it.format, it.reuse) }
        }
        showRadioTitle()
    }

    /** Fades the outgoing track out over a few milliseconds; the mixer reports back when done. */
    private fun abortCrossfade() {
        val st = state as? State.Transitioning ?: return
        sharedMixer.abortOutgoing(st.outgoingSlot.sink, ABORT_FADE_MS, notify = true)
    }

    private fun onFadeFinished(sink: VirtualAudioSink, token: Int) {
        if (released) return
        val st = state as? State.Transitioning ?: return
        // The incoming sink reports its own fade-in as well, which does not end the transition.
        if (st.token != token || st.outgoingSlot.sink !== sink) return
        finishTransition(st)
    }

    private fun finishTransition(st: State.Transitioning) {
        mainHandler.removeCallbacks(fadeTimeout)
        state = State.Steady
        val slot = st.outgoingSlot
        if (slot !== active) {
            slot.player.stop()
            slot.player.clearMediaItems()
            slot.decoderEvent = null
            slot.formatEvent = null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------------------

    /**
     * The player to hand to a [androidx.media3.session.MediaSession]. Next-track requests made
     * through it are crossfaded; everything else is passed through to the active player.
     */
    fun getSessionPlayer(): Player? {
        if (released) return null
        return sessionPlayer ?: SessionPlayer(active.player).also { sessionPlayer = it }
    }

    private inner class SessionPlayer(val internalPlayer: ExoPlayer) : ForwardingPlayer(internalPlayer) {
        override fun play() {
            internalPlayer.prepareIfIdle()
            super.play()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) internalPlayer.prepareIfIdle()
            super.setPlayWhenReady(playWhenReady)
        }

        override fun seekToNext() {
            finishManualRequest() // or a second quick press would aim at the same song
            if (!requestCrossfadeTo(internalPlayer.nextMediaItemIndex)) {
                super.seekToNext()
            }
        }

        override fun seekToNextMediaItem() {
            finishManualRequest() // or a second quick press would aim at the same song
            if (!requestCrossfadeTo(internalPlayer.nextMediaItemIndex)) {
                super.seekToNextMediaItem()
            }
        }

        override fun seekToPrevious() {
            finishManualRequest() // or a second quick press would aim at the same song
            if (!requestCrossfadeTo(internalPlayer.previousMediaItemIndex)) {
                // Otherwise it would first return to the start, which a live station does not have.
                val uri = internalPlayer.currentMediaItem?.localConfiguration?.uri?.toString()
                if (SongUri.parse(uri)?.radio == true) super.seekToPreviousMediaItem()
                else super.seekToPrevious()
            }
        }

        override fun seekToPreviousMediaItem() {
            finishManualRequest() // or a second quick press would aim at the same song
            if (!requestCrossfadeTo(internalPlayer.previousMediaItemIndex)) {
                super.seekToPreviousMediaItem()
            }
        }

        override fun seekToDefaultPosition(mediaItemIndex: Int) {
            if (!requestCrossfadeTo(mediaItemIndex)) {
                super.seekToDefaultPosition(mediaItemIndex)
            }
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if ((positionMs == C.TIME_UNSET || positionMs == 0L) && mediaItemIndex != currentMediaItemIndex) {
                if (requestCrossfadeTo(mediaItemIndex)) return
            }

            invalidatePreroll()
            super.seekTo(mediaItemIndex, positionMs)
        }

        // A skip still waiting belongs to the old queue.
        override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            invalidatePreroll()
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
            invalidatePreroll()
            super.setMediaItems(mediaItems, resetPosition)
        }

        override fun getCurrentMediaItemIndex(): Int {
            val pending = pendingManualIndex()
            return if (pending != C.INDEX_UNSET) pending else super.getCurrentMediaItemIndex()
        }

        override fun getCurrentPeriodIndex(): Int {
            val pending = pendingManualIndex()
            return if (pending != C.INDEX_UNSET) {
                val timeline = currentTimeline
                if (!timeline.isEmpty && pending >= 0 && pending < timeline.windowCount) {
                    timeline.getWindow(pending, Timeline.Window()).firstPeriodIndex
                } else pending
            } else {
                super.getCurrentPeriodIndex()
            }
        }

        override fun getCurrentPosition(): Long {
            return if (pendingManualIndex() != C.INDEX_UNSET) 0L else super.getCurrentPosition()
        }

        override fun getContentPosition(): Long {
            return if (pendingManualIndex() != C.INDEX_UNSET) 0L else super.getContentPosition()
        }

        override fun getCurrentMediaItem(): MediaItem? {
            val pending = pendingManualIndex()
            return if (pending != C.INDEX_UNSET && pending >= 0 && pending < internalPlayer.mediaItemCount) {
                internalPlayer.getMediaItemAt(pending)
            } else {
                super.getCurrentMediaItem()
            }
        }
    }

    /** Target of a manual skip that is still waiting for [idle] to get ready, or [C.INDEX_UNSET]. */
    private fun pendingManualIndex(): Int {
        val st = state
        return if (st is State.Prerolling && st.manual) st.targetIndex else C.INDEX_UNSET
    }

    private fun requestCrossfadeTo(targetIndex: Int): Boolean {
        if (!AudioPreferences.isCrossfadeManualSkipEnabled()) return false
        if (released || crossfadeDurationMs <= 0) return false
        val cur = active.player
        if (!cur.playWhenReady) return false
        if (targetIndex == C.INDEX_UNSET || targetIndex < 0 || targetIndex >= cur.mediaItemCount) return false
        if (cur.currentMediaItem.neverFades() || cur.getMediaItemAt(targetIndex).neverFades()) {
            invalidatePreroll()
            return false
        }

        // Rapid skipping: a 2 s fade is inaudible when the user is hammering the next button,
        // and every press otherwise re-prepares the idle player just to abort it 200 ms later.
        // Measured on #224: ~35 MB of RSS per press with barely one track change per burst.
        // Falling through to a plain seek keeps crossfade for deliberate skips and for
        // automatic transitions, which is where it is actually heard.
        val now = SystemClock.elapsedRealtime()
        val isRapidSkip = now - lastManualSkipAtMs < RAPID_MANUAL_SKIP_WINDOW_MS
        lastManualSkipAtMs = now
        if (isRapidSkip) {
            invalidatePreroll()
            return false
        }

        val st = state
        if (st is State.Transitioning) {
            if (targetIndex == cur.currentMediaItemIndex) return false
            retargetIncoming(st, cur, targetIndex)
            return true
        }

        if (cur.playbackState != Player.STATE_READY) {
            invalidatePreroll()
            return false
        }

        val mediaId = cur.getMediaItemAt(targetIndex).mediaId
        val request = State.Prerolling(
                targetIndex, mediaId, cur.mediaItemCount, true, SystemClock.elapsedRealtime())
        // Keep a pre-roll that already holds this very item instead of loading it again.
        if (st is State.Prerolling && st.prepared && st.matches(targetIndex, mediaId, cur.mediaItemCount)) {
            request.prepared = true
        }
        state = request
        tick()
        return true
    }

    /**
     * Points the fade-in at another track while the outgoing one keeps fading out untouched. The
     * incoming player already holds the whole queue, so it just seeks.
     */
    private fun retargetIncoming(st: State.Transitioning, incoming: ExoPlayer, targetIndex: Int) {
        ignoringInternalSeek = true
        try {
            incoming.seekTo(targetIndex, 0L)
        } finally {
            ignoringInternalSeek = false
        }
        active.sink.setReplayGain(resolveReplayGain(incoming.getMediaItemAt(targetIndex)))
        sharedMixer.retargetIncoming(active.sink, crossfadeDurationMs)
        scheduleFadeTimeout(st.token, crossfadeDurationMs)
    }

    private fun ExoPlayer.prepareIfIdle() {
        if (playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
    }

    fun play() {
        active.player.prepareIfIdle()
        active.player.play()
    }

    fun pause() {
        active.player.pause()
    }

    fun release() {
        prefetchScope.cancel()
        if (released) return
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        sharedMixer.onCrossfadeComplete = null
        sessionPlayer = null

        // Players first, so their sinks are gone before the mixer thread and hardware sink are.
        slotA.player.release()
        slotB.player.release()
        sharedMixer.stop()
        playbackThread.quitSafely()
        // ExoPlayer.release() posts its teardown onto the playback looper. quitSafely() only
        // marks the queue as draining; without join() the thread can still be alive when this
        // manager is dropped, and with every decoder fallback/restore building a brand new
        // manager + HandlerThread, the un-joined threads and the native sinks/decoders they
        // own pile up until the heap hits its limit (OOM after sustained sequential playback
        // of a library whose tracks all need the FFmpeg fallback).
        try {
            playbackThread.join(THREAD_JOIN_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "CrossfadePlayerManager"
        const val TICK_MS = 200L
        const val PREROLL_LEAD_MS = 6000L
        const val MANUAL_WAIT_MS = 2500L
        const val FADE_TIMEOUT_SLACK_MS = 5000L
        const val ABORT_FADE_MS = 50L
        const val ABORT_GRACE_MS = 1000L
        const val THREAD_JOIN_MS = 2000L

        /**
         * A manual skip that arrives this soon after the previous one counts as part of a
         * skip burst: no crossfade, no idle-player pre-roll (see [requestCrossfadeTo]).
         * Issue #224.
         */
        const val RAPID_MANUAL_SKIP_WINDOW_MS = 600L
    }
}
