package app.simple.felicity.ui.panels

import app.simple.felicity.repository.database.instances.AudioDatabase
import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.os.Bundle
import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.simple.felicity.decorations.overscroll.VerticalListViewHolder
import app.simple.felicity.R
import app.simple.felicity.adapters.ui.lists.AdapterAlbums
import app.simple.felicity.adapters.ui.lists.AdapterSongs
import app.simple.felicity.callbacks.GeneralAdapterCallbacks
import app.simple.felicity.constants.CommonPreferencesConstants.LayoutMode
import app.simple.felicity.databinding.FragmentSubsonicBinding
import app.simple.felicity.databinding.HeaderSubsonicBinding
import app.simple.felicity.databinding.RowPodcastBinding
import app.simple.felicity.repository.subsonic.Podcast
import app.simple.felicity.repository.subsonic.PodcastProgress
import app.simple.felicity.repository.subsonic.PodcastStore
import android.text.format.DateUtils
import java.text.DateFormat
import java.util.Date
import app.simple.felicity.decorations.views.AppHeader
import app.simple.felicity.engine.managers.MediaPlaybackManager
import app.simple.felicity.engine.subsonic.DownloadService
import app.simple.felicity.extensions.fragments.PanelFragment
import app.simple.felicity.glide.util.AudioCoverUtils.loadArtCoverWithPayload
import app.simple.felicity.preferences.AlbumPreferences
import app.simple.felicity.repository.models.Album
import app.simple.felicity.repository.models.Audio
import app.simple.felicity.repository.subsonic.AlbumFilter
import app.simple.felicity.repository.subsonic.AlbumItem
import app.simple.felicity.repository.subsonic.Results
import app.simple.felicity.repository.subsonic.SongUri
import app.simple.felicity.repository.subsonic.SubsonicClient
import app.simple.felicity.repository.subsonic.SubsonicStore
import app.simple.felicity.ui.preferences.sub.SubsonicSettings
import app.simple.felicity.theme.managers.ThemeManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Plain widgets follow the system's night mode; make them follow Felicity's own theme instead. */
internal fun Context.withAppTheme(): Context {
    val light = Color.luminance(ThemeManager.theme.textViewTheme.primaryTextColor) > 0.5f
    return ContextThemeWrapper(this, R.style.Theme_Felicity).apply {
        applyOverrideConfiguration(Configuration().apply {
            uiMode = if (light) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        })
    }
}

@AndroidEntryPoint
class Subsonic : PanelFragment() {
    private var request: Job? = null
    private var downloads: Job? = null
    private var dialog: AlertDialog? = null
    private var query = ""
    private var type = "newest"
    private val albumId get() = arguments?.getString("album")
    private val artistId get() = arguments?.getString("artist")
    private val podcastId get() = arguments?.getString("podcast")
    private var episodes = emptyList<Pair<Audio, Long>>()
    private var visibleEpisodes = emptyList<Audio>()
    private var headerView: HeaderSubsonicBinding? = null
    private val header get() = checkNotNull(headerView)
    private var listView: FragmentSubsonicBinding? = null
    private val list get() = checkNotNull(listView).recyclerView
    private var results = Results()
    private var client: SubsonicClient? = null
    private var offset = 0
    private var more = false
    private var loaded = false
    private var genres = emptyList<String>()
    private var stations = emptyList<Audio>()
    private var allGenres: List<String>? = null
    private var listState: Parcelable? = null
    private var starsSeen = 0

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        headerView = HeaderSubsonicBinding.inflate(inflater.cloneInContext(requireContext().withAppTheme()), container, false)
        return FragmentSubsonicBinding.inflate(inflater, container, false).also { listView = it }.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        list.requireAttachedMiniPlayer()
        listView?.appHeader?.apply {
            setContentView(header.root)
            attachTo(list, AppHeader.ScrollMode.HIDE_ON_SCROLL)
        }
        header.settings.setOnClickListener { settings() }
        header.search.isVisible = albumId == null && artistId == null
        if (podcastId != null) {
            header.search.setHint(R.string.subsonic_search_episodes)
            viewLifecycleOwner.lifecycleScope.launch {
                PodcastProgress.changes.collect { hash ->
                    val index = visibleEpisodes.indexOfFirst { it.hash == hash }
                    if (index >= 0) list.adapter?.notifyItemChanged(index)
                }
            }
        }
        header.search.setText(query)
        header.search.doAfterTextChanged {
            val text = it.toString().trim()
            if (text == query) return@doAfterTextChanged // e.g. restored view state
            query = text
            if (podcastId != null) showEpisodes() else load(debounce = true)
        }
        arguments?.getString("name")?.let { header.title.text = it }
    }

    override fun onResume() {
        super.onResume()
        val context = requireContext().applicationContext
        if (podcastId != null || type == "podcasts" && query.isEmpty()) {
            listState = list.layoutManager?.onSaveInstanceState() ?: listState
            load()
            return
        }
        if (type == "starred" && query.isEmpty() && starsSeen != starChanges) loaded = false
        if (list.adapter == null && loaded) { // back from an album: keep the list and its position
            if (albumId == null && artistId == null) browseActions()
            showResults()
            list.layoutManager?.onRestoreInstanceState(listState)
        }
        if (list.adapter == null) {
            load()
        } else {
            viewLifecycleOwner.lifecycleScope.launch {
                val server = withContext(Dispatchers.IO) { runCatching { SubsonicStore.read(context) }.getOrNull() }
                if (server !== client?.server) load()
            }
        }
    }

    private fun settings() = openFragment(SubsonicSettings(), "SubsonicSettings")

    private fun open(kind: String, id: String, name: String) {
        val key = client?.server?.key
        openFragment(Subsonic().apply {
            arguments = bundleOf(kind to id, "name" to name, "server" to key)
        }, "Subsonic/$kind/$id")
    }

    private fun button(label: Int, click: () -> Unit): Button {
        return Button(header.actions.context, null, android.R.attr.borderlessButtonStyle).apply {
            setText(label)
            setOnClickListener { click() }
            header.actions.addView(this)
        }
    }

    private fun browseActions() {
        header.actions.removeAllViews()
        val modes = listOf(R.string.subsonic_newest to "newest", R.string.subsonic_random to "random",
                R.string.recently_played to "recent", R.string.subsonic_frequent to "frequent",
                R.string.subsonic_starred to "starred", R.string.subsonic_az to "alphabeticalByName",
                R.string.artists to "artists", R.string.subsonic_genre to "genres",
                R.string.subsonic_radio to "radio", R.string.subsonic_podcasts to "podcasts")
        for ((label, mode) in modes) {
            button(label) {
                type = mode
                header.search.setText("")
                load()
            }.alpha = if (query.isEmpty() && type == mode) 1f else 0.65f
        }
        button(R.string.subsonic_year) {
            val field = EditText(requireContext()).apply { setHint(R.string.subsonic_year_hint) }
            dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.subsonic_year).setView(field)
                .setPositiveButton(android.R.string.ok) { _, _ -> header.search.setText("y:" + field.text.toString().trim()) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun status(message: String = "", retry: (() -> Unit)? = null) {
        header.status.isVisible = message.isNotEmpty()
        header.status.text = if (retry == null) message else message + " · " + getString(R.string.subsonic_retry)
        header.status.setOnClickListener { retry?.invoke() }
    }

    private fun load(append: Boolean = false, debounce: Boolean = false) {
        request?.cancel()
        downloads?.cancel()
        val context = requireContext().applicationContext
        val album = albumId
        val artist = artistId
        val text = query
        val mode = type
        val stars = starChanges
        if (!append) {
            results = Results()
            offset = 0
            loaded = false
            list.adapter = null
        }
        status(getString(R.string.loading))
        request = viewLifecycleOwner.lifecycleScope.launch {
            if (debounce) delay(300)
            try {
                val server = withContext(Dispatchers.IO) { SubsonicStore.read(context) }
                if (server == null || arguments?.getString("server")?.let { it != server.key } == true) {
                    header.actions.removeAllViews()
                    button(R.string.subsonic_settings) { settings() }
                    status()
                    return@launch
                }
                val api = SubsonicClient(server, context.packageName)
                client = api
                if (album == null && artist == null && podcastId == null) browseActions()
                if (podcastId != null || mode == "podcasts" && text.isEmpty()) {
                    loadPodcasts(context, api)
                    return@launch
                }
                val filter = AlbumFilter.parse(text)
                val start = offset
                var next = start + SubsonicClient.PAGE
                var hasMore = false
                var names = emptyList<String>()
                var radio = emptyList<Audio>()
                val page = withContext(Dispatchers.IO) {
                    when {
                        album != null -> api.album(album)
                        artist != null -> Results(albums = api.artist(artist))
                        text.isNotEmpty() && filter == null -> api.search(text, start).also {
                            hasMore = it.more
                        }
                        filter == null && mode == "artists" -> Results(artists = api.artists())
                        filter == null && mode == "genres" -> {
                            names = api.genres()
                            Results()
                        }
                        filter == null && mode == "radio" -> {
                            val label = context.getString(R.string.subsonic_radio_artist)
                            radio = api.stations().onEach {
                                it.artist = label
                                it.album = label
                            }
                            Results()
                        }
                        else -> {
                            val matches = mutableListOf<AlbumItem>()
                            val years = filter?.years
                            val genre = filter?.genre
                            val kind: String
                            val params: Map<String, String>
                            if (years != null) {
                                kind = "byYear"
                                params = mapOf("fromYear" to years.first.toString(), "toYear" to years.last.toString())
                            } else if (genre != null) {
                                kind = "byGenre"
                                val known = allGenres ?: api.genres().also { allGenres = it }
                                // The server wants the exact name.
                                params = mapOf("genre" to (known.find { it == genre } ?: known.find { it.equals(genre, true) }
                                    ?: known.filter { it.contains(genre, true) }.minByOrNull { it.length } ?: genre))
                            } else {
                                kind = mode
                                params = emptyMap()
                            }
                            var pageOffset = start
                            do {
                                ensureActive()
                                val albums = api.albums(kind, pageOffset, params)
                                hasMore = albums.size == SubsonicClient.PAGE
                                matches.addAll(if (filter == null) albums else albums.filter(filter::matches))
                                pageOffset += SubsonicClient.PAGE
                            } while (matches.isEmpty() && hasMore && pageOffset < start + 5 * SubsonicClient.PAGE)
                            next = pageOffset
                            Results(albums = matches)
                        }
                    }
                }
                offset = next
                results = Results((results.albums + page.albums).distinctBy { it.id },
                        (results.songs + page.songs).distinctBy { it.hash },
                        (results.artists + page.artists).distinctBy { it.id })
                more = hasMore
                genres = names
                stations = radio
                loaded = true
                starsSeen = stars
                showResults(append)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val message = if (podcastId != null || mode == "podcasts") null else e.message
                status(message ?: getString(R.string.subsonic_error)) { load(append) }
            }
        }
    }

    private suspend fun loadPodcasts(context: Context, api: SubsonicClient) {
        val store = PodcastStore(context, api.server.key)
        val id = podcastId
        val cached = withContext(Dispatchers.IO) { store.channels() }
        if (id == null) {
            cached?.let { showChannels(it) }
            val fresh = withContext(Dispatchers.IO) { checkNotNull(store.channels(api)) }
            if (fresh != cached) showChannels(fresh)
        } else {
            val channel = checkNotNull(cached?.find { it.key == id })
            header.cover.isVisible = true
            header.cover.loadArtCoverWithPayload(channel.album().model(SongUri.PODCAST))
            for (refresh in listOf(false, true)) {
                val rows = withContext(Dispatchers.IO) {
                    store.episodes(channel, refresh)?.map { api.episode(channel, it) to it.date }
                } ?: continue
                episodes = rows
                showEpisodes(keepPosition = true)
            }
        }
    }

    private fun showChannels(channels: List<Podcast>) {
        showPodcastRows(channels.size, true) { row, index ->
            val channel = channels[index]
            row.title.text = channel.title
            row.cover.loadArtCoverWithPayload(channel.album().model(SongUri.PODCAST))
            row.root.setOnClickListener { open("podcast", channel.key, channel.title) }
        }
    }

    private fun showEpisodes(keepPosition: Boolean = false) {
        val rows = episodes.filter { it.first.title.orEmpty().contains(query, ignoreCase = true) }
        val songs = rows.map { it.first }
        visibleEpisodes = songs
        val dates = DateFormat.getDateInstance(DateFormat.MEDIUM)
        showPodcastRows(rows.size, keepPosition) { row, index ->
            val (song, date) = rows[index]
            row.cover.isVisible = false
            row.title.text = song.title
            row.detail.isVisible = true
            val progress = PodcastProgress.read(row.root.context, song.hash)
            val state = when (progress) {
                PodcastProgress.PLAYED -> getString(R.string.subsonic_played)
                0L -> getString(R.string.subsonic_unplayed)
                else -> getString(R.string.subsonic_partial, DateUtils.formatElapsedTime(progress / 1000))
            }
            row.detail.text = listOfNotNull(date.takeIf { it > 0 }?.let { dates.format(Date(it)) },
                    song.duration.takeIf { it > 0 }?.let { DateUtils.formatElapsedTime(it / 1000) }, state).joinToString(" · ")
            row.root.setOnClickListener {
                prepare(songs) { tracks ->
                    if (MediaPlaybackManager.getCurrentSong()?.hash == song.hash &&
                            PodcastProgress.read(requireContext(), song.hash) == PodcastProgress.PLAYED) {
                        MediaPlaybackManager.seekTo(0)
                    }
                    setMediaItems(tracks, index)
                }
            }
            row.root.setOnLongClickListener { trackMenu(song); true }
        }
    }

    private fun showPodcastRows(count: Int, keepPosition: Boolean, bind: (RowPodcastBinding, Int) -> Unit) {
        val state = if (keepPosition) list.layoutManager?.onSaveInstanceState() ?: listState else null
        listState = null
        list.layoutManager = GridLayoutManager(requireContext(), 1)
        list.adapter = object : RecyclerView.Adapter<PodcastHolder>() {
            override fun getItemCount() = count
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                PodcastHolder(RowPodcastBinding.inflate(LayoutInflater.from(parent.context.withAppTheme()), parent, false))
            override fun onBindViewHolder(holder: PodcastHolder, position: Int) = bind(holder.row, position)
        }
        if (state != null) list.layoutManager?.onRestoreInstanceState(state)
        status(if (count == 0) getString(R.string.subsonic_empty) else "")
    }

    private class PodcastHolder(val row: RowPodcastBinding) : VerticalListViewHolder(row.root)

    private fun AlbumItem.model(suffix: String = "audio"): Album {
        val ref = SongUri(checkNotNull(client).server.key, id, cover, suffix)
        return Album(ref.hash, name, artist, 0, count, songPaths = listOf(ref.uri(requireContext().packageName)))
    }

    private fun showResults(append: Boolean = false) {
        val data = results
        val genres = genres
        val stations = stations
        if (stations.isNotEmpty()) {
            showPodcastRows(stations.size, true) { row, index ->
                row.title.text = stations[index].title
                row.detail.isVisible = false
                row.cover.loadArtCoverWithPayload(stations[index])
                row.root.setOnClickListener { prepare(stations) { setMediaItems(it, index) } }
            }
            return
        }
        val detail = albumId != null
        val albums = if (detail) emptyList() else data.albums
        if (detail) {
            val album = data.albums.first()
            header.cover.isVisible = true
            header.cover.loadArtCoverWithPayload(album.model())
            header.title.textSize = 18f
            header.title.text = listOf(album.name, album.artist, album.year).filter { it.isNotBlank() }.joinToString(" · ")
            header.actions.removeAllViews()
            if (data.songs.isNotEmpty()) albumActions(album, data.songs)
        }
        val span = if (albums.isEmpty()) 1 else AlbumPreferences.getGridSize().spanCount
        val previous = if (append) list.layoutManager?.onSaveInstanceState() else null
        val manager = GridLayoutManager(requireContext(), span)
        manager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (position < albums.size) 1 else span
        }
        list.layoutManager = manager
        val adapter = ConcatAdapter()
        if (albums.isNotEmpty()) {
            adapter.addAdapter(AdapterAlbums(albums.map { it.model() }).apply {
                setGeneralAdapterCallbacks(object : GeneralAdapterCallbacks {
                    override fun onAlbumClicked(albums: List<Album>, position: Int, view: View?) {
                        data.albums.getOrNull(position)?.let { open("album", it.id, it.name) }
                    }
                })
            })
        }
        if (data.songs.isNotEmpty()) {
            adapter.addAdapter(AdapterSongs(data.songs).apply {
                layoutMode = LayoutMode.LIST_ONE
                setGeneralAdapterCallbacks(object : GeneralAdapterCallbacks {
                    override fun onSongClicked(songs: MutableList<Audio>, position: Int, view: View) {
                        if (position in songs.indices) prepare(songs) { setMediaItems(it, position) }
                    }

                    override fun onSongLongClicked(audios: MutableList<Audio>, position: Int, imageView: ImageView?) {
                        audios.getOrNull(position)?.let { trackMenu(it) }
                    }
                })
            })
        }
        if (genres.isNotEmpty()) adapter.addAdapter(Links(genres) { header.search.setText("g:\"" + genres[it] + "\"") })
        if (data.artists.isNotEmpty()) adapter.addAdapter(Links(data.artists.map { it.name }) {
            val artist = data.artists[it]
            open("artist", artist.id, artist.name)
        })
        if (more) adapter.addAdapter(Links(listOf(getString(R.string.subsonic_more))) { load(append = true) })
        list.adapter = adapter
        if (previous != null) manager.onRestoreInstanceState(previous)
        status(if (adapter.itemCount == 0) getString(R.string.subsonic_empty) else "")
    }

    private fun prepare(songs: List<Audio>, action: (List<Audio>) -> Unit) {
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { songs.map { it.copy() }.also { SubsonicStore.upsert(context, it) } }
            }
            result.onSuccess(action).onFailure { status(getString(R.string.subsonic_error)) }
        }
    }

    private fun queue(songs: List<Audio>, next: Boolean) = withPlayback {
        if (MediaPlaybackManager.getQueueSize() == 0) MediaPlaybackManager.setSongs(songs)
        else if (next) songs.asReversed().forEach(MediaPlaybackManager::playNext)
        else songs.forEach(MediaPlaybackManager::addToQueue)
    }

    private fun starButton(album: AlbumItem) {
        var on = album.starred
        lateinit var star: Button
        star = button(if (on) R.string.subsonic_unstar else R.string.subsonic_star) {
            val api = client ?: return@button
            star.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { api.star(album.id, !on) } }
                star.isEnabled = true
                if (result.isSuccess) {
                    on = !on
                    starChanges++
                    results = results.copy(albums = results.albums.map { if (it.id == album.id) it.copy(starred = on) else it })
                    star.setText(if (on) R.string.subsonic_unstar else R.string.subsonic_star)
                } else Toast.makeText(requireContext(), R.string.subsonic_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun albumActions(album: AlbumItem, songs: List<Audio>) {
        button(R.string.play) { prepare(songs) { setMediaItems(it) } }
        val context = requireContext().applicationContext
        val download = button(R.string.subsonic_download) {}
        download.isEnabled = false
        starButton(album)
        button(R.string.shuffle) { prepare(songs) { shuffleMediaItems(it) } }
        button(R.string.play_next) { prepare(songs) { queue(it, true) } }
        button(R.string.add_to_queue) { prepare(songs) { queue(it, false) } }
        downloads = viewLifecycleOwner.lifecycleScope.launch {
            val dao = withContext(Dispatchers.IO) {
                AudioDatabase.getInstance(context).audioDao()
            }
            dao?.downloadCount(songs.map { it.hash }.take(900))?.collect {
                download.isEnabled = true
                val remove = withContext(Dispatchers.IO) { songs.all { SubsonicStore.downloaded(context, it) } }
                download.setText(if (remove) R.string.subsonic_remove else R.string.subsonic_download)
                download.setOnClickListener { prepare(songs) { tracks -> transfer(tracks, remove) } }
            }
        }
    }

    private fun trackMenu(song: Audio) {
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val remove = withContext(Dispatchers.IO) { SubsonicStore.downloaded(context, song) }
            val labels = listOf(R.string.play_next, R.string.add_to_queue,
                    if (remove) R.string.subsonic_remove else R.string.subsonic_download, R.string.subsonic_menu)
            dialog = AlertDialog.Builder(requireContext()).setTitle(song.title)
                .setItems(labels.map { getString(it) }.toTypedArray()) { _, index ->
                    prepare(listOf(song)) { tracks ->
                        when (index) {
                            0 -> queue(tracks, true)
                            1 -> queue(tracks, false)
                            2 -> transfer(tracks, remove)
                            else -> openSongsMenu(tracks.toMutableList(), 0, null)
                        }
                    }
                }.show()
        }
    }

    private fun transfer(songs: List<Audio>, remove: Boolean) {
        val context = requireContext().applicationContext
        if (!remove) {
            DownloadService.start(context, songs.map { it.id }.toLongArray())
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { songs.forEach { SubsonicStore.remove(context, it) } }
            }
            if (result.isFailure) Toast.makeText(context, R.string.subsonic_error, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroyView() {
        dialog?.dismiss()
        dialog = null
        request?.cancel()
        downloads?.cancel()
        request = null
        downloads = null
        listState = list.layoutManager?.onSaveInstanceState()
        list.adapter = null
        headerView = null
        listView = null
        super.onDestroyView()
    }

    private companion object {
        var starChanges = 0 // reloads an open "Starred" list when going back to it
    }

    private class Links(private val titles: List<String>, private val click: (Int) -> Unit) :
            RecyclerView.Adapter<Links.Holder>() {
        class Holder(val label: TextView) : VerticalListViewHolder(label)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context.withAppTheme()).inflate(android.R.layout.simple_list_item_1, parent, false) as TextView)

        override fun getItemCount() = titles.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.label.text = titles[position]
            holder.label.setOnClickListener { click(position) }
        }
    }
}
