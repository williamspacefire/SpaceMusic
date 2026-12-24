package com.spacemusic.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.spacemusic.R
import com.spacemusic.data.LocalMediaRepository
import com.spacemusic.data.AppUpdateChecker
import com.spacemusic.data.LikeState
import com.spacemusic.data.subsonic.Moment
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRecents
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSync
import com.spacemusic.data.navidrome.PlaylistPatch
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.smartplaylist.SmartRules
import com.spacemusic.data.smartplaylist.RuleExpression
import com.spacemusic.data.smartplaylist.RuleField
import com.spacemusic.data.smartplaylist.RuleFields
import com.spacemusic.data.smartplaylist.RuleMatch
import com.spacemusic.data.smartplaylist.RuleOperator
import com.spacemusic.data.smartplaylist.RuleValueKind
import com.spacemusic.data.smartplaylist.SmartRuleTree
import com.spacemusic.data.smartplaylist.SortKey
import kotlinx.serialization.json.JsonPrimitive
import com.spacemusic.data.model.TopPick
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import com.spacemusic.data.model.SPOTIFY_MISSING_PREFIX
import com.spacemusic.data.model.SPOTIFY_PENDING_PREFIX
import com.spacemusic.data.spotify.SPOTIFY_PAGE_PREFIX
import com.spacemusic.data.spotify.SpotifyLibrary
import com.spacemusic.data.spotify.SpotifyTrack
import com.spacemusic.data.lyrics.EmbeddedLyrics
import com.spacemusic.data.lyrics.LyricLine
import com.spacemusic.data.lyrics.LyricsRepository
import com.spacemusic.data.lyrics.LyricsSource
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.ui.navigation.AppNavigator
import com.spacemusic.data.model.BrowseType
import com.spacemusic.data.model.DetailPage
import com.spacemusic.data.model.HomeShelf
import com.spacemusic.data.model.LibraryPage
import com.spacemusic.data.model.LibraryState
import com.spacemusic.data.model.LikeStatus
import com.spacemusic.data.model.MoodGenre
import com.spacemusic.data.model.MoodGenreSection
import com.spacemusic.data.model.SearchFilter
import com.spacemusic.data.model.SearchResult
import com.spacemusic.data.model.ShelfItem
import com.spacemusic.data.model.ShelfLayout
import com.spacemusic.data.model.KeyedMix
import com.spacemusic.data.model.Song
import com.spacemusic.data.model.UiState
import com.spacemusic.data.model.UserPlaylist
import com.spacemusic.data.model.SearchHistoryEntity
import com.spacemusic.data.model.EntityType
import com.spacemusic.data.settings.SearchHistory
import com.spacemusic.download.Downloads
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.spacemusic.data.sources.AddonSource
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.sources.TrackMatcher
import com.spacemusic.playback.AudioCache
import com.spacemusic.playback.BoundedContextRequests
import com.spacemusic.playback.contextEntryKey
import com.spacemusic.ui.screens.CACHE_FOLDER_BROWSE_ID
import com.spacemusic.data.LocalGroup
import com.spacemusic.data.LocalGroups
import com.spacemusic.data.OfflinePlaylists
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * An alternate catalogue the Search tab can be pointed at instead of the
 * listener's server: the enabled addons, searched together.
 */
enum class SearchSource { LIBRARY, ADDONS }

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val _home = MutableStateFlow<UiState<List<HomeShelf>>>(UiState.Loading)
    val home: StateFlow<UiState<List<HomeShelf>>> = _home.asStateFlow()

    /**
     * Requests still filling out the first Play page. The core feed and the
     * AudioMuse supplement run in parallel and publish as they land, so the
     * list goes Success while several shelves are still on the wire — counted
     * here so the feed can say more is coming instead of just ending mid-load.
     */
    private val _homePendingShelves = MutableStateFlow(0)

    /** True whenever shelves are still due at the end of the feed. */
    val homeLoadingMore: StateFlow<Boolean> = _homePendingShelves
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val homeLoadGeneration = AtomicLong(0L)

    /** What the page on screen is missing — see [onHomeShown]. Ahead of [init], which loads the page. */
    private val homeFreshness = HomeFreshness(
        today = { LocalDate.now().toEpochDay() },
        now = System::currentTimeMillis,
        // The language too: the playlists' names are written when the page is made.
        moment = { Moment.at(System.currentTimeMillis(), ZoneId.systemDefault()) to java.util.Locale.getDefault() },
    )

    /**
     * Home's "Top Picks for You" row: null until built, empty if there was
     * nothing to build it from. Declared ahead of [init] for the same reason
     * as [homeContinuation] — [loadHome] reaches it synchronously.
     */
    private val _topPicks = MutableStateFlow<List<TopPick>?>(null)
    val topPicks: StateFlow<List<TopPick>?> = _topPicks.asStateFlow()

    private val _explore = MutableStateFlow<UiState<List<MoodGenreSection>>>(UiState.Loading)
    val explore: StateFlow<UiState<List<MoodGenreSection>>> = _explore.asStateFlow()

    /** The signed-in "Mixed for you" cards: My Mixes, Supermix, the mood mixes. */
    private val _mixes = MutableStateFlow<UiState<List<KeyedMix>>>(UiState.Loading)
    val mixes: StateFlow<UiState<List<KeyedMix>>> = _mixes.asStateFlow()

    private val _selectedMoodGenre = MutableStateFlow<MoodGenre?>(null)
    val selectedMoodGenre: StateFlow<MoodGenre?> = _selectedMoodGenre.asStateFlow()

    private val _moodGenreShelves = MutableStateFlow<UiState<List<HomeShelf>>>(UiState.Loading)
    val moodGenreShelves: StateFlow<UiState<List<HomeShelf>>> = _moodGenreShelves.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _results = MutableStateFlow<UiState<List<SearchResult>>?>(null)
    val results: StateFlow<UiState<List<SearchResult>>?> = _results.asStateFlow()

    /** The mixed result page — every shape at once — is the fast, useful default. */
    private val _filter = MutableStateFlow(SearchFilter.ALL)
    val filter: StateFlow<SearchFilter> = _filter.asStateFlow()

    /** Increments once per first-page request so the UI can reset its list. */
    private val _searchScrollReset = MutableStateFlow(0)
    val searchScrollReset: StateFlow<Int> = _searchScrollReset.asStateFlow()

    /** True while a committed search is in flight — gates suggestion/media callbacks. */
    private var searchSubmitted = false

    /**
     * What the search page offers while a query is being typed, led by the
     * query itself.
     *
     * Non-empty *is* the signal that the field is mid-edit, so the screen
     * needs no second flag: these rows are shown in place of the results
     * whenever there are any, and cleared the moment a search is actually run
     * — see [submitSearch], [searchFor].
     *
     * Element 0 is always the raw text as typed. It's put there by the
     * keystroke itself rather than taken from a response, so the row the
     * thumb is already heading for is correct before any network answers, and
     * stays correct if it never does.
     */
    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions.asStateFlow()

    /**
     * Live media results shown alongside the typed text. Populated by a
     * lightweight server search that runs behind the debounce; the UI renders
     * these as playable track cards and browse items below the text
     * suggestion row. Cleared when the user commits to a search or empties
     * the field.
     */
    private val _typeaheadResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val typeaheadResults: StateFlow<List<SearchResult>> = _typeaheadResults.asStateFlow()

    /** Where the Search tab looks — see [setSearchSource]. */
    private val _searchSource = MutableStateFlow(SearchSource.LIBRARY)
    val searchSource: StateFlow<SearchSource> = _searchSource.asStateFlow()

    /**
     * The Addons source's answer for the submitted query: every enabled addon
     * searched at once and their rows interleaved. Null until something has
     * been submitted. These songs carry source track keys, so a tap plays the
     * addon's own stream with no YouTube lookup in between.
     */
    private val _addonResults = MutableStateFlow<UiState<List<Song>>?>(null)
    val addonResults: StateFlow<UiState<List<Song>>?> = _addonResults.asStateFlow()
    private var addonSearchJob: Job? = null

    /** The words typed into the Addons search before, newest first. */
    val addonSearchHistory: StateFlow<List<String>> = SearchHistory.addonRecent

    fun removeAddonSearch(query: String) = SearchHistory.removeAddonQuery(query)

    fun clearAddonSearchHistory() = SearchHistory.clearAddonQueries()

    // The search pipeline's own state. Declared here, above [init], because
    // that is where the collector is started from and a property declared
    // below it would still be null when it runs. See [startSearchPipeline].

    /**
     * Buffered so an emission is never lost to a collector that happens to be
     * mid-search, and [BufferOverflow.DROP_OLDEST] because when two arrive
     * together the later one is the one meant.
     */
    private val searchRequests = MutableSharedFlow<SearchRequest>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * The same arrangement as [searchRequests], for the typeahead — where the
     * drop policy earns its keep rather than just being safe: this one really
     * does take a keystroke each, and a fast typist's backlog should collapse
     * to the prefix they ended on instead of being worked through a letter at
     * a time.
     */
    private val suggestRequests = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val newestRequestId = AtomicLong(0L)

    /**
     * Results of recent searches, so a query searched before is answered
     * without asking again. That covers the two ways a query is repeated most:
     * a filter tab, which re-runs the same text against a different tab and
     * then usually goes back, and a term tapped out of the recent searches.
     *
     * Its other half is [prefixMatch], which is what a long session makes worth
     * keeping: picking "coldplay yellow" off a list is normally preceded by
     * having searched "coldplay", and those results are close enough to leave
     * up for the moment the narrower one takes rather than blanking the page
     * to a spinner.
     */
    private data class SearchCacheEntry(
        val rows: List<SearchResult>,
    )

    private val searchCache = LruCache<String, SearchCacheEntry>(SEARCH_CACHE_ENTRIES)

    /** Synced lyrics for whatever is playing; null while unknown or absent. */
    private val _lyrics = MutableStateFlow<List<LyricLine>?>(null)
    val lyrics: StateFlow<List<LyricLine>?> = _lyrics.asStateFlow()

    /** Which of the four databases [lyrics] came from, for the panel's credit. */
    private val _lyricsSource = MutableStateFlow<LyricsSource?>(null)
    val lyricsSource: StateFlow<LyricsSource?> = _lyricsSource.asStateFlow()

    /**
     * Whether the lookup for the current track has finished. [lyrics] alone
     * can't tell "still looking" apart from "looked, found nothing" — both
     * are null — and the player needs that distinction to show "Lyrics not
     * available" only once it actually means that.
     */
    private val _lyricsChecked = MutableStateFlow(false)
    val lyricsChecked: StateFlow<Boolean> = _lyricsChecked.asStateFlow()

    private var lyricsJob: Job? = null
    private val manualLyricsJobs = mutableMapOf<LyricsSource, Job>()

    private val _lyricsProviderStates = MutableStateFlow(
        LyricsSource.entries.associateWith { LyricsProviderState.NOT_FETCHED },
    )
    val lyricsProviderStates: StateFlow<Map<LyricsSource, LyricsProviderState>> =
        _lyricsProviderStates.asStateFlow()

    /** Completed hits are retained for the playing track so choosing one is instant. */
    private val lyricsProviderResults = ConcurrentHashMap<LyricsSource, LyricsRepository.Result>()

    private data class LyricsRequest(
        val videoId: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val album: String?,
    )

    private var currentLyricsRequest: LyricsRequest? = null
    private var lyricsGeneration = 0L
    private var selectedLyricsSource: LyricsSource? = null

    /**
     * What the loaded lyrics are for. Both the track *and* the settings that
     * chose them, so switching a source on or off re-runs the lookup rather
     * than leaving the last answer sitting on a player that would now find a
     * different one.
     */
    private var lyricsFor: List<Any>? = null

    /**
     * Called as the playing track changes; cheap no-op when already loaded.
     *
     * [localUri] is the file this track plays from when it is on the device,
     * and it is tried before the network: a downloaded track had its lyrics
     * fetched once already and written into its own file (see `LyricsTag`), so
     * asking the same servers again is a round trip to arrive at a string that
     * is on disk — and one that fails outright with the connection off, which
     * is what made a downloaded song show nothing offline.
     */
    fun loadLyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        localUri: String? = null,
    ) {
        val sources = if (AppSettings.syncedLyrics.value) {
            AppSettings.lyricsSources.value
        } else {
            emptySet()
        }
        val key = lyricsLookupKey(
            videoId, sources, AppSettings.lyricsSourceOrder.value, AppSettings.prioritizeSyllableSync.value,
        )
        if (lyricsFor == key) return
        // The duration lands a beat after the track, and a database match needs
        // it. Turned away here rather than inside the job below: claiming the
        // lookup first and giving it up asynchronously means the very re-trigger
        // that carries the duration can arrive while the claim still stands, be
        // dropped as a duplicate, and leave the track marked as being looked up
        // by nobody — which is what left a paused track loading for ever, since
        // pausing is when the duration is most likely to arrive a frame late.
        if (localUri == null && durationMs <= 0L) return
        lyricsFor = key
        lyricsGeneration += 1
        val generation = lyricsGeneration
        currentLyricsRequest = LyricsRequest(videoId, title, artist, durationMs, album)
        selectedLyricsSource = null
        manualLyricsJobs.values.forEach(Job::cancel)
        manualLyricsJobs.clear()
        lyricsProviderResults.clear()
        _lyricsProviderStates.value =
            LyricsSource.entries.associateWith { LyricsProviderState.NOT_FETCHED }
        _lyrics.value = null
        _lyricsSource.value = null
        lyricsJob?.cancel()
        if (sources.isEmpty()) {
            // Switched off, or every source unticked. Nothing to look up, and
            // nothing to say about it — the player drops the lyric strip
            // rather than reporting a track with no lyrics.
            _lyricsChecked.value = true
            return
        }
        _lyricsChecked.value = false
        lyricsJob = viewModelScope.launch {
            // The file first, and without the duration gate below: a length is
            // only needed to *match* a track against a stranger's database, and
            // nothing is being matched here — these lyrics were written into
            // this exact file, for this exact recording.
            // Plain words from the file: shown at once, but they only stand in
            // until a source answers with timing. Most taggers store lyrics
            // untimed (an MP3's USLT nearly always is), and ending the lookup
            // on them would cost every such file the synced lyrics it got
            // before the file's own words were read at all.
            var embeddedPlain: List<LyricLine>? = null
            if (localUri != null) {
                EmbeddedLyrics.forUri(getApplication(), localUri)?.let { embedded ->
                    _lyrics.value = embedded
                    // No source to name: what the file records is the lyrics,
                    // not which of the eight services they came from months ago.
                    _lyricsSource.value = null
                    _lyricsChecked.value = true
                    if (EmbeddedLyrics.isSynced(embedded)) return@launch
                    embeddedPlain = embedded
                }
            }
            if (durationMs <= 0L) {
                // Duration arrives a beat after the track does; wait for it.
                lyricsFor = null
                return@launch
            }
            val found = LyricsRepository.lyrics(
                videoId, title, artist, durationMs, album, sources,
                AppSettings.lyricsSourceOrder.value, AppSettings.prioritizeSyllableSync.value,
                onSourceStarted = { source -> providerStarted(generation, source) },
                onSourceResult = { source, result ->
                    providerFinished(generation, source, result)
                },
                onSourceCancelled = { source -> providerCancelled(generation, source) },
            )
            val picked = selectedLyricsSource?.let(lyricsProviderResults::get)
            // The file's own words beat a stranger's untimed copy; only timing,
            // or a provider the listener picked by hand, displaces them.
            val selected = picked
                ?: found?.takeIf { embeddedPlain == null || EmbeddedLyrics.isSynced(it.lines) }
            if (selected == null && embeddedPlain != null) {
                _lyrics.value = embeddedPlain
                _lyricsSource.value = null
            } else {
                _lyrics.value = selected?.lines
                _lyricsSource.value = selected?.source
            }
            _lyricsChecked.value = true
        }
    }

    /**
     * Selects a provider from the player drawer. Completed hits are applied
     * from memory; misses are inert; only an untouched provider goes online.
     */
    fun selectLyricsProvider(source: LyricsSource) {
        val request = currentLyricsRequest ?: return
        when (_lyricsProviderStates.value[source]) {
            LyricsProviderState.FOUND -> {
                selectedLyricsSource = source
                lyricsProviderResults[source]?.let(::showLyricsResult)
            }
            LyricsProviderState.FETCHING -> {
                // Apply it as soon as the already-running automatic attempt completes.
                selectedLyricsSource = source
            }
            LyricsProviderState.NOT_FETCHED, null -> {
                selectedLyricsSource = source
                fetchLyricsProvider(request, lyricsGeneration, source)
            }
            LyricsProviderState.NOT_FOUND -> Unit
        }
    }

    private fun fetchLyricsProvider(
        request: LyricsRequest,
        generation: Long,
        source: LyricsSource,
    ) {
        if (manualLyricsJobs[source]?.isActive == true) return
        manualLyricsJobs[source] = viewModelScope.launch {
            LyricsRepository.lyrics(
                videoId = request.videoId,
                title = request.title,
                artist = request.artist,
                durationMs = request.durationMs,
                album = request.album,
                sources = setOf(source),
                order = listOf(source),
                prioritizeSyllableSync = false,
                onSourceStarted = { provider -> providerStarted(generation, provider) },
                onSourceResult = { provider, result ->
                    providerFinished(generation, provider, result)
                },
                onSourceCancelled = { provider -> providerCancelled(generation, provider) },
            )
        }
    }

    private fun providerStarted(generation: Long, source: LyricsSource) {
        if (generation != lyricsGeneration) return
        _lyricsProviderStates.update { it + (source to LyricsProviderState.FETCHING) }
    }

    private fun providerFinished(
        generation: Long,
        source: LyricsSource,
        result: LyricsRepository.Result?,
    ) {
        if (generation != lyricsGeneration) return
        if (result == null) {
            _lyricsProviderStates.update { it + (source to LyricsProviderState.NOT_FOUND) }
            return
        }
        lyricsProviderResults[source] = result
        _lyricsProviderStates.update { it + (source to LyricsProviderState.FOUND) }
        if (selectedLyricsSource == source) showLyricsResult(result)
    }

    private fun providerCancelled(generation: Long, source: LyricsSource) {
        if (generation != lyricsGeneration) return
        _lyricsProviderStates.update { states ->
            if (states[source] == LyricsProviderState.FETCHING) {
                states + (source to LyricsProviderState.NOT_FETCHED)
            } else {
                states
            }
        }
        // A tap may have selected a provider while the priority race was still
        // using it. If that race then cancels the loser, honour the tap with a
        // dedicated request instead of leaving the row stuck at "Fetching".
        if (selectedLyricsSource == source) {
            currentLyricsRequest?.let { fetchLyricsProvider(it, generation, source) }
        }
    }

    private fun showLyricsResult(result: LyricsRepository.Result) {
        _lyrics.value = result.lines
        _lyricsSource.value = result.source
        _lyricsChecked.value = true
    }

    private val _history = MutableStateFlow<UiState<List<Song>>>(UiState.Loading)
    val history: StateFlow<UiState<List<Song>>> = _history.asStateFlow()

    private val _library = MutableStateFlow<UiState<LibraryPage>>(UiState.Loading)
    val library: StateFlow<UiState<LibraryPage>> = _library.asStateFlow()

    /**
     * Album / artist / playlist pages, as a stack — opening an artist from an
     * album page and pressing back returns to the album, not to search.
     */
    private val _detailStack = MutableStateFlow<List<DetailPage>>(emptyList())
    val detailStack: StateFlow<List<DetailPage>> = _detailStack.asStateFlow()

    /**
     * The app's back stack: the routes pushed over the tabs, interleaved with
     * [detailStack]. Held here so it survives a configuration change along
     * with the release pages it is ordered against.
     */
    val navigator = AppNavigator(
        detailDepth = { _detailStack.value.size },
        popDetail = ::closeDetail,
        clearDetails = ::clearDetail,
    )

    /** Set once per launch if GitHub has a release newer than this build. */
    val updateAvailable: StateFlow<AppUpdateChecker.UpdateInfo?> = AppUpdateChecker.available

    // ---- Ratings, library and playlists -------------------------------------

    /**
     * Ratings this session has set, which win over whatever the library feed
     * last said.
     *
     * Kept apart from the library rather than folded into it because the two
     * answer different questions: Liked Music is what YouTube knew when the
     * page was fetched, and this is what the user has done since. Layering
     * them ([likeStatuses]) means a tap shows immediately without the library
     * having to be re-fetched, and a later refresh can't undo it.
     */
    /** Every rating known for this account: the library's, then this session's.
     *
     * The cache's starred-changed counter rides along as a third source so a
     * sync (or the disk load) that moves the starred set repains the hearts
     * even where the library page itself never fetched — the state the
     * notification already trusted, now reaching the screens too.
     */
    val likeStatuses: StateFlow<Map<String, LikeStatus>> =
        combine(_library, LikeState.overrides, SubsonicLibraryCache.starredChanged) { library, overrides, _ ->
            val liked = (library as? UiState.Success)?.data?.likedSongs
                ?.associate { it.videoId to LikeStatus.LIKE }
                .orEmpty()
            liked + overrides
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    fun likeStatusOf(videoId: String): LikeStatus =
        likeStatuses.value[videoId]
            // The cache set, when the library page has no answer: a fresh
            // install whose sync has run knows its stars long before the
            // Library page has a Success to read.
            ?: LikeStatus.LIKE.takeIf { SubsonicRepository.isTrackStarred(videoId) }
            ?: LikeStatus.INDIFFERENT

    /**
     * Sets (or clears) the thumbs rating on [videoId].
     *
     * The heart is the server's own star: only a track a configured library
     * server knows (`src:` row) can carry one. [LikeState] paints it
     * immediately, and the write is rolled back if the server refuses. A
     * rating is a one-tap, low-stakes action taken while a song is playing;
     * waiting on a round trip before the heart fills reads as the tap not
     * having registered, and people tap again. A row no record can hold —
     * an addon result — is a no-op.
     */
    fun setLike(videoId: String, status: LikeStatus) {
        // [SubsonicRepository.owns] rather than a bare parse: a `src:` key
        // minted by any source parses, and another source's track must not
        // star itself against the music server.
        if (!SubsonicRepository.owns(videoId)) return
        val previous = likeStatusOf(videoId)
        if (previous == status) return
        LikeState.set(videoId, status)
        libraryStale = true
        viewModelScope.launch {
            val held = SubsonicRepository.toggleStar(videoId, status == LikeStatus.LIKE)
            if (held) {
                // An unstar leaves the starred lists at once; the refetch
                // will agree with the server either way.
                if (status != LikeStatus.LIKE) dropFromLikedLists(videoId)
            } else {
                LikeState.set(videoId, previous)
            }
        }
    }

    /**
     * Takes an un-liked track out of the list that exists *because* it was
     * liked — the Library tab's Liked Music section.
     *
     * Marking the library stale isn't enough on its own: that only acts when
     * the tab is next opened, and un-liking is nearly always done from inside
     * that list, looking straight at the row. Leaving it there reads as the
     * tap not having worked — the menu says "Like" again while the song sits
     * in Liked Music.
     *
     * Only ever removes. A track liked from somewhere else doesn't get spliced
     * into a list the server orders for itself; the next fetch places it.
     */
    private fun dropFromLikedLists(videoId: String) {
        val library = (_library.value as? UiState.Success)?.data
        if (library != null && library.likedSongs.any { it.videoId == videoId }) {
            _library.value = UiState.Success(
                library.copy(likedSongs = library.likedSongs.filterNot { it.videoId == videoId }),
            )
        }
    }

    /** The heart: liked becomes neutral, anything else becomes liked. */
    fun toggleLike(videoId: String) = setLike(
        videoId,
        if (likeStatusOf(videoId) == LikeStatus.LIKE) LikeStatus.INDIFFERENT else LikeStatus.LIKE,
    )

    // ── Artists' stars ───────────────────────────────────────────────────

    /**
     * The server's starred artists, as the cache holds them — the artist
     * page's heart and the Library page's Favorite artists shelf read this.
     * Seeded from the cache so it is right from the first frame, spliced in
     * place by [toggleArtistStar] when a write lands, and refilled by the
     * library fetch (which asks the server the same list) whenever the page
     * refreshes.
     */
    private val _starredArtists = MutableStateFlow(SubsonicLibraryCache.cachedStarredArtists())

    /** The starred artists' raw server ids — the membership test the hearts ask. */
    val starredArtistIds: StateFlow<Set<String>> =
        _starredArtists.map { rows -> rows.map { it.id }.toSet() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, _starredArtists.value.map { it.id }.toSet())

    /** The server's starred albums, painted as the cache holds them — the album page's heart. */
    private val _starredAlbums = MutableStateFlow(SubsonicLibraryCache.cachedStarredAlbums())

    val starredAlbumIds: StateFlow<Set<String>> =
        _starredAlbums.map { rows -> rows.map { it.id }.toSet() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, _starredAlbums.value.map { it.id }.toSet())

    fun artistStarred(artistId: String): Boolean = artistId in starredArtistIds.value

    /**
     * Stars or unstars one artist: optimistic paint, server write, cache and
     * shelf spliced by the repository when it lands, rollback if the server
     * refuses. The same shape as [setLike] — a star is a one-tap, low-stakes
     * action, and waiting on a round trip before the heart fills reads as the
     * tap not having registered.
     */
    /**
     * Stars or unstars one artist. [nameForPaint] names the optimistic row
     * when the cache has never met the artist — the write still goes out.
     */
    fun toggleArtistStar(artistId: String, nameForPaint: String = "") {
        val previousList = _starredArtists.value
        val target = previousList.none { it.id == artistId }
        _starredArtists.value = if (target) {
            // The optimistic row: the cache's own when it has one — name and
            // picture for the Favorite artists shelf — else a stub carrying
            // the id and the page's own name, until the next fetch places the
            // server's row.
            val row = SubsonicLibraryCache.artistById(artistId)
                ?: com.spacemusic.data.subsonic.SubsonicArtist(id = artistId, name = nameForPaint)
            listOf(row) + previousList.filterNot { it.id == artistId }
        } else {
            previousList.filterNot { it.id == artistId }
        }
        libraryStale = true
        viewModelScope.launch {
            if (!SubsonicRepository.toggleArtistStar(artistId, target)) {
                _starredArtists.value = previousList
            }
        }
    }

    /** Re-reads the starred artists the last server answer left in the cache. */
    private fun refillStarredArtists() {
        _starredArtists.value = SubsonicLibraryCache.cachedStarredArtists()
    }

    /**
     * Stars or unstars one album: optimistic paint, server write, cache
     * spliced by the repository when it lands, rollback if the server
     * refuses. The same shape as [toggleArtistStar]. [nameForPaint] names
     * the optimistic row when the cache has never met the album.
     */
    fun toggleAlbumStar(albumId: String, nameForPaint: String = "") {
        val previousList = _starredAlbums.value
        val target = previousList.none { it.id == albumId }
        _starredAlbums.value = if (target) {
            val row = SubsonicLibraryCache.albumById(albumId)
                ?: com.spacemusic.data.subsonic.SubsonicAlbum(id = albumId, name = nameForPaint)
            listOf(row) + previousList.filterNot { it.id == albumId }
        } else {
            previousList.filterNot { it.id == albumId }
        }
        libraryStale = true
        viewModelScope.launch {
            if (!SubsonicRepository.toggleAlbumStar(albumId, target)) {
                _starredAlbums.value = previousList
            }
        }
    }

    /**
     * Writes one of the day's AI playlists to the listener's server, and
     * marks its page saved when the server takes it — the header's + is the
     * way a keeper of the day survives tomorrow's regeneration.
     */
    fun saveAiPlaylistToServer(browseId: String) {
        viewModelScope.launch {
            val saved = SubsonicRepository.saveAiPlaylistToServer(browseId)
            if (saved) setSavedOnPage(browseId, true)
        }
    }

    /**
     * Restates whether a page is saved. By id rather than by index: the user may
     * have pushed or popped pages while the write was in flight.
     */
    private fun setSavedOnPage(browseId: String, saved: Boolean) {
        _detailStack.value = _detailStack.value.map { page ->
            val library = page.library
            if (page.browseId != browseId || library == null) {
                page
            } else {
                page.copy(library = library.copy(saved = saved))
            }
        }
    }

    /**
     * The user's own playlists — the server's, for the picker and the
     * library tab. Re-fetched rather than cached for the session: playlists
     * are edited here.
     */
    private val _playlists = MutableStateFlow<List<UserPlaylist>>(emptyList())
    val playlists: StateFlow<List<UserPlaylist>> = _playlists.asStateFlow()

    private val _playlistsLoading = MutableStateFlow(false)
    val playlistsLoading: StateFlow<Boolean> = _playlistsLoading.asStateFlow()

    /**
     * Re-fetched rather than cached for the session: playlists are edited here.
     * The sync's copy of the server's list paints first, so the picker never
     * opens empty while the round trip runs.
     */
    fun loadPlaylists() {
        if (_playlistsLoading.value) return
        _playlistsLoading.value = true
        viewModelScope.launch {
            if (_playlists.value.isEmpty()) {
                val cached = SubsonicRepository.serverPlaylistsCached()
                if (cached.isNotEmpty()) _playlists.value = cached
            }
            // Which of the server's playlists are smart, the Subsonic list
            // can't say — only the server's own API can, so it is asked first
            // and its answer is what the list below is read through.
            runCatching { SmartPlaylists.detect() }
            if (SmartPlaylists.onServer.value == true) runCatching { SmartPlaylists.refresh() }
            val server = SubsonicRepository.serverPlaylists()
            _playlists.value = server
            _playlistsLoading.value = false
        }
    }

    /**
     * The library feed's Playlists shelf, rewritten by [edit].
     *
     * Every playlist edit has to do this by hand, because the library tab reads
     * `_library` and nothing else — [playlists] is the picker's list, not the
     * tab's — so a rename that only updated that list left the card on screen
     * still bearing the old name.
     *
     * Re-fetching instead is what this replaces, and it did not work: the
     * server's playlist list can be a read behind an edit that just returned,
     * and the denial is what reached the screen — the bug this exists to fix.
     * The re-fetch still happens, via [libraryStale], once the tab is next
     * opened and the feed has caught up.
     *
     * A shelf that isn't there yet is created by [edit] returning rows for it
     * (a first playlist has no shelf to add to), and one left empty is dropped —
     * see [LibraryScreen], which draws the create tile with or without a shelf.
     */
    private fun editPlaylistShelf(edit: (List<ShelfItem>) -> List<ShelfItem>) {
        val page = (_library.value as? UiState.Success)?.data ?: return
        val existing = page.shelves.firstOrNull { it.title == LibraryPage.PLAYLISTS_SHELF }
        val items = edit(existing?.items.orEmpty())
        if (items == existing?.items) return
        val shelves = when {
            existing == null && items.isEmpty() -> return
            // No shelf yet: this is the account's first playlist, so the feed
            // has never had one to send. Leads the page, as the feed orders it.
            existing == null ->
                listOf(HomeShelf(LibraryPage.PLAYLISTS_SHELF, items)) + page.shelves
            // Emptied by deleting the last playlist. Dropped rather than left as
            // a heading over nothing; the create tile is drawn either way.
            items.isEmpty() -> page.shelves.filterNot { it === existing }
            else -> page.shelves.map { if (it === existing) existing.copy(items = items) else it }
        }
        _library.value = UiState.Success(page.copy(shelves = shelves))
    }

    /**
     * Restates a playlist's name everywhere it is currently drawn: its card in
     * the library, the picker's list, and its own open page — header and top
     * bar both, which read [DetailPage.title].
     */
    private fun setPlaylistTitle(playlist: UserPlaylist, title: String) {
        _playlists.value = _playlists.value.map {
            if (it.playlistId == playlist.playlistId) it.copy(title = title) else it
        }
        editPlaylistShelf { items ->
            items.map { if (it.browseId == playlist.browseId) it.copy(title = title) else it }
        }
        _detailStack.value = _detailStack.value.map {
            if (it.browseId == playlist.browseId) it.copy(title = title) else it
        }
    }

    /**
     * Adds [song] to every playlist in [playlists] — the picker's ticked rows —
     * and reports how each went, once, when they all have.
     *
     * Not optimistic, unlike a rating: the picker closes on the tap and there is
     * nothing left of it to update, and a playlist that shows a track it turned
     * out not to have taken is worse than one that shows it a moment late. The
     * playlist's own page is the exception — see [addOne].
     *
     * Whether the track is already in a playlist is checked per playlist, so a
     * track already in one of them is skipped there and still added to the rest.
     */
    fun addToPlaylists(
        playlists: List<UserPlaylist>,
        song: Song,
        onResult: (added: Int, alreadyThere: Int, failed: Int) -> Unit = { _, _, _ -> },
    ) {
        if (playlists.isEmpty()) return
        viewModelScope.launch {
            val outcomes = playlists.map { addOne(it, song) }
            onResult(
                outcomes.count { it == AddOutcome.ADDED },
                outcomes.count { it == AddOutcome.ALREADY_THERE },
                outcomes.count { it == AddOutcome.FAILED },
            )
        }
    }

    /** Adds every distinct song in [songs] to each selected playlist, serially. */
    fun addSongsToPlaylists(
        playlists: List<UserPlaylist>,
        songs: List<Song>,
        onResult: (added: Int, alreadyThere: Int, failed: Int) -> Unit = { _, _, _ -> },
    ) {
        if (songs.isEmpty()) return onResult(0, 0, 0)
        // Answered either way: the queue's picker waits on this to close.
        if (playlists.isEmpty()) return onResult(0, 0, songs.size)
        viewModelScope.launch {
            var addedCount = 0
            var alreadyThereCount = 0
            var failedCount = 0
            val uniqueSongs = songs.distinctBy { it.videoId }
            playlists.forEach { playlist ->
                val missing = uniqueSongs.filterNot {
                    SubsonicRepository.serverPlaylistHas(playlist.playlistId, it)
                }
                alreadyThereCount += uniqueSongs.size - missing.size
                if (missing.isNotEmpty() &&
                    SubsonicRepository.serverPlaylistAdd(playlist.playlistId, missing) > 0
                ) {
                    libraryStale = true
                    addedCount += missing.size
                    missing.forEach { appendToOpenPlaylist(playlist.browseId, it, null) }
                } else if (missing.isNotEmpty()) {
                    failedCount += missing.size
                }
            }
            onResult(addedCount, alreadyThereCount, failedCount)
        }
    }

    private enum class AddOutcome { ADDED, ALREADY_THERE, FAILED }

    private suspend fun addOne(playlist: UserPlaylist, song: Song): AddOutcome {
        if (SubsonicRepository.serverPlaylistHas(playlist.playlistId, song)) return AddOutcome.ALREADY_THERE
        return if (SubsonicRepository.serverPlaylistAdd(playlist.playlistId, listOf(song)) > 0) {
            libraryStale = true
            appendToOpenPlaylist(playlist.browseId, song, null)
            AddOutcome.ADDED
        } else {
            AddOutcome.FAILED
        }
    }

    /**
     * Creates a playlist, seeded with [song] when the flow started from a
     * track's menu — one request, so it can't half-succeed into an empty
     * playlist the user has to add to again.
     */
    fun createPlaylist(title: String, song: Song? = null) {
        val name = title.trim().ifBlank { text(R.string.new_playlist) }
        // On the server the create is one call, seed included.
        viewModelScope.launch {
            SubsonicRepository.serverPlaylistCreate(name, song)?.let { created ->
                publishCreatedPlaylist(created, song?.thumbnailUrl)
            }
        }
    }

    /** Batch create: the playlist is made whole on the server, then counted. */
    fun createPlaylist(
        title: String,
        songs: List<Song>,
        onResult: (added: Int, alreadyThere: Int, failed: Int) -> Unit,
    ) {
        if (songs.isEmpty()) {
            onResult(0, 0, 0)
            return
        }
        val name = title.trim().ifBlank { text(R.string.new_playlist) }
        val uniqueSongs = songs.distinctBy { it.videoId }
        viewModelScope.launch {
            // One server call creates the playlist whole; the API takes the
            // seed rows, so there is no chunk ladder here.
            val accepted = SubsonicRepository.serverPlaylistCreate(name, uniqueSongs.firstOrNull())
            if (accepted == null) {
                onResult(0, 0, songs.size)
                return@launch
            }
            // The seed rode the create; everything else follows it.
            val acceptedIds = HashSet<String>()
            uniqueSongs.firstOrNull()?.let { acceptedIds.add(it.videoId) }
            val rest = uniqueSongs.drop(1)
            if (rest.isNotEmpty() &&
                SubsonicRepository.serverPlaylistAdd(accepted.playlistId, rest) == 0
            ) {
                // The follow-up failed as a whole: only the seed made it.
            } else {
                rest.forEach { acceptedIds.add(it.videoId) }
            }
            publishCreatedPlaylist(accepted)
            var added = 0
            var alreadyThere = 0
            var failed = 0
            val counted = HashSet<String>()
            songs.forEach { song ->
                when {
                    song.videoId in acceptedIds && counted.add(song.videoId) -> added++
                    song.videoId in acceptedIds -> alreadyThere++
                    else -> failed++
                }
            }
            onResult(added, alreadyThere, failed)
        }
    }

    /** Publishes a created playlist: the playlist arrives already carrying its page address. */
    private fun publishCreatedPlaylist(created: UserPlaylist, thumbnailUrl: String? = created.thumbnailUrl) {
        libraryStale = true
        _playlists.value = listOf(created) +
            _playlists.value.filterNot { it.playlistId == created.playlistId }
        editPlaylistShelf { items ->
            listOf(
                ShelfItem(
                    title = created.title,
                    subtitle = created.subtitle,
                    thumbnailUrl = thumbnailUrl,
                    videoId = null,
                    browseId = created.browseId,
                ),
            ) + items.filterNot { it.browseId == created.browseId }
        }
    }

    /**
     * Drops [song] from the playlist page it is being read on, and takes the
     * row out from under the reader rather than waiting for a re-fetch.
     *
     * The server expresses a removal as a position, so the index is read off
     * the open page — the same list the reader is looking at.
     */
    fun removeFromPlaylist(browseId: String, song: Song) {
        if (!SubsonicRepository.isSubsonicBrowseId(browseId)) return
        val position = (_detailStack.value.firstOrNull { it.browseId == browseId }
            ?.songs as? UiState.Success)?.data?.indexOfFirst { it.videoId == song.videoId }
            ?.takeIf { it >= 0 } ?: return
        val playlistId = browseId.removePrefix("VL")
        viewModelScope.launch {
            if (SubsonicRepository.serverPlaylistRemoveAt(playlistId, position)) {
                libraryStale = true
                _detailStack.value = _detailStack.value.map { page ->
                    val songs = (page.songs as? UiState.Success)?.data
                    if (page.browseId != browseId || songs == null) {
                        page
                    } else {
                        page.copy(
                            songs = UiState.Success(
                                songs.filterNot { it.videoId == song.videoId },
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Puts [song] at the end of the playlist page at [browseId], if that page
     * is open — where the server's own web player puts it, so the order
     * survives the next fetch.
     *
     * An empty playlist counts as open: it renders as an empty-state message, and the
     * first track added to one has to replace that message rather than be
     * dropped for want of a list to join. Only that message, though — any other
     * error is a page that failed to load, whose real contents are unknown, and
     * answering it with a one-track listing would be a playlist invented out of
     * a network failure. A page still loading is left alone too: the fetch in
     * flight is newer than this and will land with the addition already in it.
     */
    private fun appendToOpenPlaylist(browseId: String, song: Song, setVideoId: String?) {
        val added = song.copy(setVideoId = setVideoId)
        _detailStack.value = _detailStack.value.map { page ->
            if (page.browseId != browseId) return@map page
            val songs = when (val state = page.songs) {
                is UiState.Success -> state.data
                is UiState.Error -> if (state.message == text(R.string.no_tracks_here)) emptyList() else return@map page
                UiState.Loading -> return@map page
            }
            // Already there — a duplicate row from a double tap is not
            // something the user asked for.
            if (songs.any { it.videoId == song.videoId }) return@map page
            page.copy(
                songs = UiState.Success(
                    songs + added.copy(
                        thumbnailUrl = added.thumbnailUrl ?: page.thumbnailUrl,
                    ),
                ),
            )
        }
    }

    /**
     * Renames a playlist, and says so everywhere it is named — see
     * [setPlaylistTitle]. Renaming is nearly always done from the playlist's
     * own page or its card, so there is always something on screen still
     * showing the old name.
     */
    fun renamePlaylist(playlist: UserPlaylist, title: String) {
        val name = title.trim()
        if (name.isBlank() || name == playlist.title) return
        viewModelScope.launch {
            val local = SmartPlaylists.localOf(playlist.browseId)
            val renamed = when {
                // A smart playlist's name lives where its rules do: on this
                // device, or on the server's own API.
                local != null -> SmartPlaylists.updateLocal(local.id, name, local.comment, null) != null
                playlist.smart && SmartPlaylists.isOnServer(playlist.playlistId) -> runCatching {
                    SmartPlaylists.updateOnServer(playlist.playlistId, PlaylistPatch.empty().name(name))
                }.isSuccess

                else -> SubsonicRepository.serverPlaylistRename(playlist.playlistId, name)
            }
            if (renamed) {
                setPlaylistTitle(playlist, name)
                libraryStale = true
            }
        }
    }

    fun deletePlaylist(playlist: UserPlaylist) {
        viewModelScope.launch {
            val deleted = when {
                SmartPlaylists.localOf(playlist.browseId) != null ->
                    SmartPlaylists.deleteLocal(playlist.playlistId)

                playlist.smart && SmartPlaylists.isOnServer(playlist.playlistId) -> runCatching {
                    SmartPlaylists.deleteOnServer(playlist.playlistId)
                }.isSuccess

                else -> SubsonicRepository.serverPlaylistDelete(playlist.playlistId)
            }
            if (deleted) {
                _playlists.value = _playlists.value
                    .filterNot { it.playlistId == playlist.playlistId }
                // The card in the library tab, which is the surface the
                // deletion was almost certainly ordered from — and which the
                // re-fetch that used to stand in for this left in place; see
                // [editPlaylistShelf].
                editPlaylistShelf { items ->
                    items.filterNot { it.browseId == playlist.browseId }
                }
                // Its page may be the one open; a deleted playlist has
                // nothing left to show.
                _detailStack.value = _detailStack.value
                    .filterNot { it.browseId == playlist.browseId }
                navigator.onDetailStackShrunk(_detailStack.value.size)
                libraryStale = true
            }
        }
    }

    /**
     * Whether [browseId] is a playlist this app can be asked to edit: one of
     * the server's own, as [playlists] lists them. Every playlist the server
     * answers this user with is theirs to rename and delete, so the list alone
     * is the answer — there is no stranger's playlist in it to guard against.
     */
    fun editablePlaylist(browseId: String?): UserPlaylist? {
        if (browseId == null || !SubsonicRepository.isSubsonicBrowseId(browseId)) return null
        // A smart playlist's tracks are its rules' answer: there is no row
        // to take out, and the server refuses the attempt.
        return _playlists.value.firstOrNull { it.browseId == browseId }?.takeUnless { it.smart }
    }

    /**
     * Whether the account's menus may offer to rename and delete a playlist.
     * Every ordinary playlist is; a smart one only for its owner or an admin,
     * as the server decides it — and always one kept on this device.
     */
    fun mayEditPlaylist(playlist: UserPlaylist): Boolean =
        !playlist.smart || (smartInfo.value[playlist.browseId]?.editable ?: false)

    // ── Smart playlists ─────────────────────────────────────────────────

    /** What an open smart playlist's page and menus need to know about it. */
    data class SmartInfo(
        /** The server holds it; false for one kept on this device. */
        val onServer: Boolean,
        /** Its rules — null when the stored ones couldn't be read. */
        val rules: SmartRules?,
        /** Whether this account may change it: always one of the device's own, the server's for its owner or an admin. */
        val editable: Boolean,
    )

    /** Every smart playlist by browse id — a page's summary and a menu's "Edit rules" read this. */
    val smartInfo: StateFlow<Map<String, SmartInfo>> =
        combine(SmartPlaylists.server, SmartPlaylists.local) { server, local ->
            server.values.associate { info ->
                SubsonicRepository.playlistBrowseId(info.id) to SmartInfo(true, info.rules, info.editable)
            } + local.associate { playlist ->
                playlist.browseId to SmartInfo(false, SmartRules.parse(playlist.rules), true)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /**
     * The smart playlist editor's whole form, held here rather than on the
     * screen: the field, condition and value windows are composed by the
     * host, over the page, and they apply their picks through these methods.
     * A screen-owned form would have made the host's windows blind to it.
     */
    data class SmartEditorState(
        val browseId: String?,
        val onServer: Boolean,
        val name: String,
        val comment: String,
        val public: Boolean,
        val root: RuleExpression.Group,
        val sortKeys: List<SortKey>,
        val limitCount: String,
        val limitPercent: String,
        val offset: String,
        val refresh: String,
        val locked: Boolean,
        val unreadable: Boolean,
    ) {
        val editing: Boolean get() = browseId != null

        /** The rules as they stand, as the save sends them. */
        val rules: SmartRules
            get() = SmartRules(
                root = root,
                sort = sortKeys,
                limit = limitCount.toIntOrNull() ?: 0,
                limitPercent = limitPercent.toIntOrNull()?.coerceIn(0, 100) ?: 0,
                offset = offset.toIntOrNull() ?: 0,
                refreshDelay = refresh.takeIf { it.isNotBlank() },
            )
    }

    private val _smartEditor = MutableStateFlow<SmartEditorState?>(null)
    val smartEditor: kotlinx.coroutines.flow.StateFlow<SmartEditorState?> = _smartEditor.asStateFlow()

    /** The picker window the editor asked the host for, if any. */
    private val _smartPicker = MutableStateFlow<com.spacemusic.ui.screens.SmartPickerRequest?>(null)
    val smartPicker: kotlinx.coroutines.flow.StateFlow<com.spacemusic.ui.screens.SmartPickerRequest?> = _smartPicker.asStateFlow()

    fun requestSmartPicker(request: com.spacemusic.ui.screens.SmartPickerRequest) {
        _smartPicker.value = request
    }

    fun dismissSmartPicker() {
        _smartPicker.value = null
    }

    /** Opens the editor blank, or on the smart playlist [browseId] names. */
    fun openSmartEditor(browseId: String?) {
        viewModelScope.launch {
            val draft = smartDraft(browseId)
            _smartEditor.value = SmartEditorState(
                browseId = draft.browseId,
                onServer = draft.onServer,
                name = draft.name,
                comment = draft.comment,
                public = draft.public,
                root = draft.rules.root,
                sortKeys = draft.rules.sort,
                limitCount = draft.rules.limit.takeIf { it > 0 }?.toString().orEmpty(),
                limitPercent = draft.rules.limitPercent.takeIf { it > 0 }?.toString().orEmpty(),
                offset = draft.rules.offset.takeIf { it > 0 }?.toString().orEmpty(),
                refresh = draft.rules.refreshDelay.orEmpty(),
                locked = draft.unreadable || !draft.editable,
                unreadable = draft.unreadable,
            )
        }
    }

    fun closeSmartEditor() {
        _smartEditor.value = null
    }

    private fun updateSmartEditor(transform: (SmartEditorState) -> SmartEditorState) {
        _smartEditor.value = _smartEditor.value?.let(transform)
    }

    /** Sets one rule's field; its operator and value start over for the new kind. */
    fun smartEditorSetField(path: List<Int>?, sortIndex: Int, isSort: Boolean, field: RuleField) = updateSmartEditor { state ->
        if (isSort) {
            state.copy(sortKeys = state.sortKeys.toMutableList().also { list ->
                while (list.size <= sortIndex) list += SmartRules.DEFAULT_SORT
                list[sortIndex] = SortKey(field.id, descending = list[sortIndex].descending)
            })
        } else {
            path?.let { path ->
                val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
                val operator = field.operators.firstOrNull { it == current.operator } ?: field.operators.first()
                state.copy(
                    root = SmartRuleTree.setAt(
                        state.root,
                        path,
                        current.copy(field = field.id, operator = operator, value = SmartRuleTree.defaultValueFor(operator, field)),
                    ),
                )
            } ?: state
        }
    }

    fun smartEditorSetCustomField(path: List<Int>, name: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        val field = RuleField.custom(name)
        state.copy(
            root = SmartRuleTree.setAt(
                state.root,
                path,
                current.copy(field = field.id, value = SmartRuleTree.defaultValueFor(field.operators.first(), field)),
            ),
        )
    }

    fun smartEditorSetOperator(path: List<Int>, operator: RuleOperator) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(
            root = SmartRuleTree.setAt(
                state.root,
                path,
                current.copy(operator = operator, value = SmartRuleTree.defaultValueFor(operator, RuleFields.of(current.field))),
            ),
        )
    }

    fun smartEditorSetPlaylistReference(path: List<Int>, playlistId: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(field = "id", value = JsonPrimitive(playlistId))))
    }

    fun smartEditorSetValue(path: List<Int>, text: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(value = JsonPrimitive(text))))
    }

    fun smartEditorToggleValueFlag(path: List<Int>, flag: Boolean) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(value = JsonPrimitive(flag))))
    }

    fun smartEditorTypeValue(path: List<Int>, text: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        val field = RuleFields.of(current.field)
        val filtered = when (field?.kind) {
            RuleValueKind.NUMBER -> text.filter { c -> c.isDigit() || c == '.' || c == '-' }
            else -> text
        }
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(value = JsonPrimitive(filtered))))
    }

    fun smartEditorSetRangeBound(path: List<Int>, low: String, high: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(value = SmartRuleTree.rangeValue(low, high))))
    }

    fun smartEditorSetDays(path: List<Int>, text: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(value = JsonPrimitive(text.filter(Char::isDigit)))))
    }

    fun smartEditorSetDateText(path: List<Int>, text: String) = updateSmartEditor { state ->
        val current = SmartRuleTree.at(state.root, path) as? RuleExpression.Condition ?: return@updateSmartEditor state
        state.copy(root = SmartRuleTree.setAt(state.root, path, current.copy(value = JsonPrimitive(text))))
    }

    fun smartEditorAddRule() = updateSmartEditor { state ->
        state.copy(root = state.root.copy(items = state.root.items + SmartRuleTree.defaultCondition()))
    }

    fun smartEditorAddGroup() = updateSmartEditor { state ->
        if (SmartRuleTree.depth(state.root) >= 3) state else state.copy(
            root = state.root.copy(items = state.root.items + RuleExpression.Group(RuleMatch.ANY, listOf(SmartRuleTree.defaultCondition()))),
        )
    }

    fun smartEditorRemoveRule(path: List<Int>) = updateSmartEditor { state ->
        state.copy(root = SmartRuleTree.removeAt(state.root, path))
    }

    fun smartEditorSetGroup(path: List<Int>, group: RuleExpression.Group) = updateSmartEditor { state ->
        state.copy(root = SmartRuleTree.setAt(state.root, path, group))
    }

    fun smartEditorSetMatch(any: Boolean) = updateSmartEditor { state ->
        state.copy(root = state.root.copy(match = if (any) RuleMatch.ANY else RuleMatch.ALL))
    }

    fun smartEditorSetSortDirection(index: Int, descending: Boolean) = updateSmartEditor { state ->
        state.copy(sortKeys = state.sortKeys.toMutableList().also { it[index] = state.sortKeys[index].copy(descending = descending) })
    }

    fun smartEditorRemoveSort(index: Int) = updateSmartEditor { state ->
        state.copy(sortKeys = state.sortKeys.filterIndexed { i, _ -> i != index })
    }

    fun smartEditorSetName(value: String) = updateSmartEditor { it.copy(name = value) }
    fun smartEditorSetComment(value: String) = updateSmartEditor { it.copy(comment = value) }
    fun smartEditorSetPublic(value: Boolean) = updateSmartEditor { it.copy(public = value) }
    fun smartEditorSetLimitCount(value: String) = updateSmartEditor { it.copy(limitCount = value.filter(Char::isDigit), limitPercent = "") }
    fun smartEditorSetLimitPercent(value: String) = updateSmartEditor { it.copy(limitPercent = value.filter(Char::isDigit).take(3), limitCount = "") }
    fun smartEditorSetLimitNone() = updateSmartEditor { it.copy(limitCount = "", limitPercent = "") }
    fun smartEditorSetOffset(value: String) = updateSmartEditor { it.copy(offset = value.filter(Char::isDigit)) }
    fun smartEditorSetRefresh(value: String) = updateSmartEditor { it.copy(refresh = value) }

    /** The live match count for a device's own playlist — the editor's figure. */
    val smartEditorMatches: kotlinx.coroutines.flow.StateFlow<Int?> =
        _smartEditor
            .map { state -> state?.takeUnless { it.onServer }?.rules }
            .map { rules ->
                if (rules == null) {
                    null
                } else {
                    kotlinx.coroutines.delay(350)
                    SmartPlaylists.matching(rules)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Saves the editor's form — a playlist made or remade, on the server or
     * on this device — and restates it everywhere it is drawn.
     */
    fun saveSmartEditor(onOpen: (String, String) -> Unit) {
        val state = _smartEditor.value ?: return
        viewModelScope.launch {
            val saved = runCatching {
                when {
                    state.onServer && state.browseId == null ->
                        SmartPlaylists.createOnServer(state.name.trim(), state.comment, state.public, state.rules)
                            .let { SubsonicRepository.playlistBrowseId(it.id) }

                    state.onServer ->
                        SmartPlaylists.updateOnServer(
                            SubsonicRepository.entityOf(state.browseId.orEmpty()).orEmpty(),
                            PlaylistPatch.empty().name(state.name.trim()).comment(state.comment).public(state.public)
                                .rules(state.rules.toJson()),
                        ).id.let(SubsonicRepository::playlistBrowseId)

                    state.browseId == null ->
                        SmartPlaylists.createLocal(state.name.trim(), state.comment, state.rules).browseId

                    else ->
                        checkNotNull(
                            SmartPlaylists.updateLocal(
                                SubsonicRepository.entityOf(state.browseId.orEmpty()).orEmpty(),
                                state.name.trim(),
                                state.comment,
                                state.rules,
                            ),
                        ).browseId
                }
            }
            saved.onSuccess { browseId ->
                publishSmartCard(browseId, state.name.trim())
                refreshDetail(browseId)
                _smartEditor.value = null
                onOpen(browseId, state.name.trim())
            }
        }
    }

    /** A smart playlist as the editor opens it: a blank one, or one that exists. */
    data class SmartDraft(
        /** Null for a playlist that doesn't exist yet. */
        val browseId: String?,
        val onServer: Boolean,
        val name: String,
        val comment: String,
        val public: Boolean,
        val rules: SmartRules,
        val editable: Boolean,
        /** The stored rules couldn't be read — the editor shows that and saves nothing over them. */
        val unreadable: Boolean = false,
    )

    /**
     * What the editor starts from. Asks the server first whether it holds
     * smart playlists itself, since that is what decides where a new one is
     * saved.
     */
    suspend fun smartDraft(browseId: String?): SmartDraft {
        val onServer = SmartPlaylists.detect()
        SmartPlaylists.ensureLoaded()
        if (browseId == null) return SmartDraft(null, onServer, "", "", false, SmartRules.empty(), true)
        SmartPlaylists.localOf(browseId)?.let { local ->
            return SmartDraft(
                browseId = browseId,
                onServer = false,
                name = local.name,
                comment = local.comment,
                public = false,
                rules = SmartRules.parse(local.rules) ?: SmartRules.empty(),
                editable = true,
                unreadable = SmartRules.parse(local.rules) == null,
            )
        }
        val info = SmartPlaylists.onServerOf(SubsonicRepository.entityOf(browseId).orEmpty())
        return SmartDraft(
            browseId = browseId,
            onServer = true,
            name = info?.record?.name.orEmpty(),
            comment = info?.record?.comment.orEmpty(),
            public = info?.record?.public == true,
            rules = info?.rules ?: SmartRules.empty(),
            editable = info?.editable == true,
            unreadable = info == null || info.rules == null,
        )
    }

    /**
     * Saves what the editor holds — a playlist made or remade, on the server
     * or on this device, wherever [draft] says it lives — and restates it
     * everywhere it is drawn. Answers its page's browse id, or the failure.
     */
    fun saveSmartPlaylist(
        draft: SmartDraft,
        name: String,
        comment: String,
        public: Boolean,
        rules: SmartRules,
        onDone: (Result<String>) -> Unit,
    ) {
        viewModelScope.launch {
            val saved = runCatching {
                val title = name.trim()
                val id = draft.browseId
                val playlistId = id?.let { SubsonicRepository.entityOf(it).orEmpty() }
                when {
                    draft.onServer && id == null ->
                        SmartPlaylists.createOnServer(title, comment, public, rules).id
                            .let(SubsonicRepository::playlistBrowseId)
                            .also { publishSmartCard(it, title) }

                    draft.onServer ->
                        SmartPlaylists.updateOnServer(
                            playlistId.orEmpty(),
                            PlaylistPatch.empty().name(title).comment(comment).public(public).rules(rules.toJson()),
                        ).also { publishSmartCard(id.orEmpty(), title) }.id.let(SubsonicRepository::playlistBrowseId)

                    id == null ->
                        SmartPlaylists.createLocal(title, comment, rules).browseId
                            .also { publishSmartCard(it, title) }

                    else ->
                        checkNotNull(SmartPlaylists.updateLocal(playlistId.orEmpty(), title, comment, rules)).browseId
                            .also { publishSmartCard(it, title) }
                }
            }
            saved.onSuccess { browseId ->
                // The rules are what decide the tracks: a page already open
                // is showing the old answer.
                refreshDetail(browseId)
            }
            onDone(saved)
        }
    }

    /** Puts a smart playlist on every list it belongs to, newest first — the picker's and the Library's shelf. */
    private fun publishSmartCard(browseId: String, title: String) {
        _playlists.value = listOf(
            UserPlaylist(
                playlistId = SubsonicRepository.entityOf(browseId).orEmpty(),
                title = title,
                subtitle = "",
                thumbnailUrl = null,
                browseIdOverride = browseId,
                smart = true,
            ),
        ) + _playlists.value.filterNot { it.browseId == browseId }
        editPlaylistShelf { items ->
            listOf(
                ShelfItem(
                    title = title,
                    subtitle = "Smart playlist",
                    thumbnailUrl = null,
                    videoId = null,
                    browseId = browseId,
                    isSmart = true,
                ),
            ) + items.filterNot { it.browseId == browseId }
        }
        libraryStale = true
    }

    /**
     * Reads an open page again, leaving it as it is if the server can't be
     * asked. For a smart playlist after its rules are saved — and for a
     * device's own one, which is reworked out against the library each time.
     */
    fun refreshDetail(browseId: String) {
        if (_detailStack.value.none { it.browseId == browseId }) return
        viewModelScope.launch {
            val page = SubsonicRepository.detailPage(browseId).getOrNull() ?: return@launch
            _detailStack.value = _detailStack.value.map { existing ->
                if (existing.browseId == browseId) page.mergedInto(existing) else existing
            }
        }
    }

    /** The server's page merged into the one on the stack: what it doesn't answer for stays. */
    private fun DetailPage.mergedInto(existing: DetailPage): DetailPage = existing.copy(
        songs = songs,
        sections = sections,
        // The server answer's latest-release card replaces the cache's, as
        // its shelves just did.
        topRelease = topRelease ?: existing.topRelease,
        thumbnailUrl = thumbnailUrl ?: existing.thumbnailUrl,
        title = title.ifBlank { existing.title },
        subtitle = subtitle.ifBlank { existing.subtitle },
        description = description,
        monthlyListenerCount = monthlyListenerCount,
        subscriberCountText = subscriberCountText,
    )

    /**
     * Whether the library needs re-fetching. Set by every write above and
     * acted on when the tab is next opened, for the same reason [homeFreshness]
     * exists: rearranging a page under whoever is reading it is worse than
     * showing it a moment out of date.
     */
    private var libraryStale = false

    /** Whether the library page has been asked for; loaded the first time only. */
    private var libraryRequested = false

    /** Call when the library tab becomes visible. */
    fun onLibraryShown() {
        loadPlaylists()
        if (!libraryRequested) {
            // The one feed with no first-show load of its own: the configs
            // collector that runs at the server step was its only trigger,
            // and missing that left this page a skeleton forever — Loading
            // has no retry, and pull-to-refresh is refused until a page
            // exists. Ask for it once, like Explore and Mixes do.
            libraryRequested = true
            loadLibrary()
            return
        }
        if (!libraryStale) return
        libraryStale = false
        if (_library.value is UiState.Success) refresh(Feed.LIBRARY)
    }

    init {
        startSearchPipeline()
        startTypeaheadMediaPipeline()
        loadHome()
        // Which library tracks are already starred, so their hearts are full
        // from the first frame rather than after the Library tab's first
        // open. Waits for the registry, which opens off the main thread.
        viewModelScope.launch {
            SourceRegistry.configs.first { it.isNotEmpty() }
            if (libraryCatalogue()) {
                loadLibrary()
                // …and whether the server holds smart playlists itself, asked
                // now so the Library has the answer by the time it is opened.
                runCatching { SmartPlaylists.detect() }
            }
        }
        // The library page built without the server is refetched once it is
        // back, when next opened; Home asks the same of [homeFreshness].
        viewModelScope.launch {
            SubsonicRepository.serverOnline.drop(1).collect { online ->
                if (online) libraryStale = true
            }
        }
        // The library's own plays, noted by the player: the Recents shelf
        // takes them in when Home is next opened.
        viewModelScope.launch {
            SubsonicRecents.changed.drop(1).collect { homeFreshness.played() }
        }
        viewModelScope.launch {
            // The painted list mirrors the cache's starred artists, and the
            // cache moves under it — the disk load lands after construction
            // on a cold start, and the sync refills it unannounced. Bumps on
            // the cache's counter are what repaint these hearts; without
            // this the artist page showed a star it had, unfavorited, until
            // a library fetch happened to run.
            SubsonicLibraryCache.starredArtistsChanged.collect {
                _starredArtists.value = SubsonicLibraryCache.cachedStarredArtists()
            }
        }
        viewModelScope.launch {
            // The albums' hearts ride the same announcement: the starred store
            // moved — sync, disk load, or a splice — so repaint from it.
            SubsonicLibraryCache.starredChanged.collect {
                _starredAlbums.value = SubsonicLibraryCache.cachedStarredAlbums()
            }
        }
        viewModelScope.launch {
            BoundedContextRequests.snapshot.collect { snapshot ->
                snapshot?.let(::applyBoundedContextSnapshot)
            }
        }
        viewModelScope.launch {
            AppSettings.filterNonMusicAudio.drop(1).collect {
                if (_detailStack.value.any { page -> page.browseId == "local:all" }) {
                    reloadLocalDetail("local:all")
                }
            }
        }
        viewModelScope.launch {
            // Emptied from Settings while the folder sits open underneath.
            AudioCache.contentsChanged.drop(1).collect {
                if (_detailStack.value.any { page -> page.browseId == CACHE_FOLDER_BROWSE_ID }) {
                    reloadLocalDetail(CACHE_FOLDER_BROWSE_ID)
                }
            }
        }
        viewModelScope.launch {
            AppSettings.webdavUrl.drop(1).collect {
                reloadRemoteDetail(com.spacemusic.data.webdav.WebDavConfig.BROWSE_ID)
            }
        }
        viewModelScope.launch {
            combine(
                AppSettings.smbHost,
                AppSettings.smbShare,
                AppSettings.smbBasePath,
                AppSettings.smbUsername,
                AppSettings.smbPassword,
            ) { fields -> fields.toList() }
                .drop(1)
                .debounce(300)
                .collect { reloadRemoteDetail(com.spacemusic.data.smb.SmbConfig.BROWSE_ID) }
        }
        viewModelScope.launch {
            // A leftover APK only means "Install Now" for the session that
            // downloaded it — see AppUpdateChecker.clearCache. The check is a
            // no-op in builds without a release channel (UPDATE_REPO blank).
            AppUpdateChecker.clearCache(getApplication())
            AppUpdateChecker.check()
        }
        viewModelScope.launch {
            // The whole browsable surface follows the Subsonic sources it can
            // draw on — a source enabled or disabled on the sources screen is
            // a different library asking to be shown. [drop(1)] skips the
            // initial value, which the first load of each screen already reads.
            SourceRegistry.configs
                .drop(1)
                .collect {
                    val ready = libraryCatalogue()
                    // Whatever the switch to, the screens hold the previous
                    // library's rows or the new one's from the other side of
                    // it: both reload.
                    if (ready || _home.value is UiState.Success) loadHome()
                    if (ready || _explore.value is UiState.Success) loadExplore()
                    if (ready || _library.value is UiState.Success) loadLibrary()
                }
        }
    }

    /**
     * Call when the home tab becomes visible. Whatever it is owed arrives
     * without a spinner and without a sync: those, and a new turn of the
     * picks, are what a pull asks for.
     */
    fun onHomeShown() {
        // A first load already in flight will pick the new play up by itself.
        if (_home.value !is UiState.Success) return
        when (homeFreshness.onShown(SubsonicRepository.serverOnline.value)) {
            HomeFreshness.Step.NOTHING -> viewModelScope.launch { takeInServerPlays() }
            HomeFreshness.Step.RECENTS -> viewModelScope.launch {
                redrawRecents()
                takeInServerPlays()
            }
            HomeFreshness.Step.STORED_PAGE -> {
                val generation = homeLoadGeneration.get()
                viewModelScope.launch {
                    val stored = SubsonicRepository.homeFromCache(picksRotation) ?: return@launch
                    if (!isCurrentHomeLoad(generation)) return@launch
                    _home.value = UiState.Success(stored.shelves.laidOut())
                    homeFreshness.drawn()
                }
            }
            HomeFreshness.Step.PAGE -> {
                // Another day's picks, not only another day's mixes.
                if (homeFreshness.day != LocalDate.now().toEpochDay()) picksRotation++
                viewModelScope.launch { rebuildHomeQuietly(homeLoadGeneration.incrementAndGet()) }
            }
        }
    }

    /** What was played in another app since Home was last shown, put where it belongs on Recents. */
    private suspend fun takeInServerPlays() {
        if (!SubsonicRepository.serverOnline.value) return
        if (SubsonicRepository.refreshServerPlays(maxAgeMs = SubsonicRepository.PLAYS_FRESH_MS)) redrawRecents()
    }

    private suspend fun redrawRecents() {
        val fresh = SubsonicRepository.recentsShelf() ?: return
        val page = (_home.value as? UiState.Success)?.data ?: return
        _home.value = UiState.Success(page.withRecents(fresh))
    }

    /** Fetches the page again and swaps it in whole, once all of it is there. */
    private suspend fun rebuildHomeQuietly(generation: Long) {
        homeFreshness.loading()
        // The load this one replaces may have been counting its shelves in.
        _homePendingShelves.value = 0
        prepareMoods()
        val (feed, extra) = coroutineScope {
            val extra = async { SubsonicRepository.homeWithAudiomuse() }
            SubsonicRepository.home(picksRotation).getOrNull() to extra.await()
        }
        if (!isCurrentHomeLoad(generation)) return
        homeFreshness.loaded(withServer = feed != null)
        if (feed == null || feed.shelves.isEmpty()) return
        _home.value = UiState.Success(feed.shelves.withSuggestions(extra).laidOut())
        SubsonicRepository.topPicks(picksRotation).takeIf { it.isNotEmpty() }?.let { _topPicks.value = it }
        prepareTopPicks()
    }

    /** Has the mood tiles' mixes ready before one is tapped — see [SubsonicRepository.prepareMixes]. */
    private fun prepareMoods() {
        if (AppSettings.hideHomeMoods.value) return
        viewModelScope.launch { SubsonicRepository.prepareMixes(SubsonicRepository.findYourMoodMixes()) }
    }

    /** The same for the Top Picks row, once it is dealt. */
    private fun prepareTopPicks() {
        if (AppSettings.hideTopPicks.value) return
        val mixes = _topPicks.value.orEmpty().mapNotNull { it.browseId }
        viewModelScope.launch { SubsonicRepository.prepareMixes(mixes) }
    }

    /**
     * A feed that can be pulled down to refresh. Tracked per feed rather than
     * as one flag: a pull on Library while Home is still refreshing in the
     * background shouldn't leave the wrong tab showing a loader.
     */
    enum class Feed { HOME, EXPLORE, LIBRARY, MIXES }

    private val _refreshing = MutableStateFlow(emptySet<Feed>())
    val refreshing: StateFlow<Set<Feed>> = _refreshing.asStateFlow()

    /**
     * Re-fetches [feed] in place. Unlike the `load*` entry points this leaves
     * the current content on screen rather than dropping back to the loading
     * state — a refresh that swapped the page for a spinner would be a worse
     * experience than the stale content it replaces.
     */
    fun refresh(feed: Feed) {
        if (feed in _refreshing.value) return
        // The library's feeds are the server's own; without one there is
        // nothing to re-fetch and the pull is refused.
        if ((feed == Feed.LIBRARY || feed == Feed.MIXES) && !libraryCatalogue()) return
        _refreshing.value = _refreshing.value + feed
        viewModelScope.launch {
            when (feed) {
                Feed.HOME -> refreshHome()
                Feed.EXPLORE -> fetchExplore()
                Feed.LIBRARY -> fetchLibrary()
                Feed.MIXES -> fetchMixes()
            }
            _refreshing.value = _refreshing.value - feed
        }
    }

    fun loadExplore() {
        exploreRequested = true
        viewModelScope.launch {
            // The page as last built opens first — today's snapshot, or the
            // newest day kept — and the live read replaces it when it lands.
            // Loading only when nothing is stored: a built page never draws
            // a skeleton over itself.
            val snapshot = SubsonicRepository.exploreCached()
            if (_explore.value !is UiState.Success) {
                _explore.value = snapshot?.let { UiState.Success(it) } ?: UiState.Loading
            }
            fetchExplore()
        }
    }

    private var exploreRequested = false

    /** The day the on-screen explore page was built — 0 for none. */
    private var exploreDay = 0L

    /** Call when the Explore tab becomes visible; loads it, refreshing on a new day. */
    fun onExploreShown() {
        if (!libraryCatalogue()) return
        if (exploreRequested) {
            // The page turns with the day: one opened on yesterday's
            // snapshot refreshes in the background, over the content.
            if (exploreDay != LocalDate.now().toEpochDay()) refresh(Feed.EXPLORE)
        } else {
            loadExplore()
        }
    }

    /** Whether the mixes page has been asked for; loaded the first time only. */
    private var mixesRequested = false

    /** The day the on-screen mixes page was built — 0 for none. */
    private var mixesDay = 0L

    fun loadMixes() {
        mixesRequested = true
        viewModelScope.launch {
            // Same first paint as Explore: the stored page, then the read.
            val snapshot = SubsonicRepository.mixesCached()
            if (_mixes.value !is UiState.Success) {
                _mixes.value = snapshot?.let { UiState.Success(it) } ?: UiState.Loading
            }
            fetchMixes()
        }
    }

    /** Call when the mixes page becomes visible; refreshes on a new day. */
    fun onMixesShown() {
        if (!libraryCatalogue()) return
        if (mixesRequested) {
            if (mixesDay != LocalDate.now().toEpochDay()) refresh(Feed.MIXES)
        } else {
            loadMixes()
        }
    }

    /** Whether the browsable screens are drawing on the user's own server. */
    private fun libraryCatalogue(): Boolean = SourceRegistry.libraryConfigured.value

    /** Public read for screens that need to know the server is the library. */
    val inLibraryCatalogue: Boolean get() = libraryCatalogue()

    private suspend fun fetchMixes() {
        // The library's mixes are the user's own: what they play, star and
        // added, and what AudioMuse hears in it. There is no other catalogue
        // to ask — without a server the page says so, with the welcome on
        // screen offering the way to fix it.
        val next = if (libraryCatalogue()) {
            SubsonicRepository.mixes()
                .takeIf { it.isNotEmpty() }
                ?.let { UiState.Success(it) }
                ?: UiState.Error(text(R.string.nothing_to_explore))
        } else {
            UiState.Error(text(R.string.nothing_to_explore))
        }
        if (next is UiState.Error && _mixes.value is UiState.Success) {
            // A failed refresh never blanks the page for an error: the last
            // good read stands.
            return
        }
        if (next is UiState.Success) mixesDay = LocalDate.now().toEpochDay()
        _mixes.value = next
    }

    private suspend fun fetchExplore() {
        // The explore page is the library's own genres — and, when AudioMuse
        // is configured, its mood clusters, which say more about *this*
        // collection than any public genre list can.
        val next = if (!libraryCatalogue()) {
            // Without a server there is nothing to explore; the onboarding is
            // the way to fix that.
            UiState.Error(text(R.string.nothing_to_explore))
        } else {
            SubsonicRepository.explore().fold(
                onSuccess = { sections ->
                    if (sections.isEmpty()) UiState.Error(text(R.string.nothing_to_explore))
                    else UiState.Success(sections)
                },
                onFailure = { UiState.Error(it.friendly()) },
            )
        }
        if (next is UiState.Error && _explore.value is UiState.Success) {
            // The last good page stands a failed refresh out.
            return
        }
        if (next is UiState.Success) exploreDay = LocalDate.now().toEpochDay()
        _explore.value = next
    }

    fun openMoodGenre(item: MoodGenre) {
        _selectedMoodGenre.value = item
        _moodGenreShelves.value = UiState.Loading
        // A mood/genre opens as one shelf of its own songs — the library's
        // answer, never a stranger's playlists for the label.
        viewModelScope.launch {
            val songs = when {
                // A mix's own tracks — a mood's, as the Radio page holds it.
                SubsonicRepository.isLibraryMix(item.browseId) ->
                    SubsonicRepository.mixSongs(item.browseId).take(30)
                else -> SubsonicRepository.moodSongs(item.title).getOrDefault(emptyList())
            }
            _moodGenreShelves.value = if (songs.isEmpty()) {
                UiState.Error(text(R.string.nothing_to_explore))
            } else {
                UiState.Success(
                    listOf(
                        HomeShelf(
                            title = item.title,
                            items = songs.take(20).map { song ->
                                ShelfItem(
                                    title = song.title,
                                    subtitle = song.artist,
                                    thumbnailUrl = song.thumbnailUrl,
                                    videoId = song.videoId,
                                    byAi = song.byAi,
                                    browseId = null,
                                )
                            },
                            layout = ShelfLayout.LIST,
                        ),
                    ),
                )
            }
        }
    }

    fun closeMoodGenre(): Boolean {
        if (_selectedMoodGenre.value == null) return false
        _selectedMoodGenre.value = null
        return true
    }

    /** Tapping a tab should leave any pushed page behind. */
    fun clearDetail() {
        if (_detailStack.value.isNotEmpty()) _detailStack.value = emptyList()
        navigator.onDetailStackShrunk(0)
    }

    fun loadHome() {
        val generation = homeLoadGeneration.incrementAndGet()
        _home.value = UiState.Loading
        _homePendingShelves.value = 0
        viewModelScope.launch { loadLibraryHome(generation) }
    }

    /**
     * One of the parallel first-page requests has finished. Ignored once a newer
     * load has taken over, which has already reset the count for its own fan-out.
     */
    /** The rotation the Top Picks row is on; the hour at first, a step per pull. */
    private var picksRotation: Long = System.currentTimeMillis() / 3_600_000L

    /**
     * The library's home feed, in two steps.
     *
     * The server's own shelves land first — one round of reads — so the page
     * is never held up on AudioMuse. Its shelves are on it from the start as
     * last worked out, and are replaced in place when the next ones land —
     * see [SubsonicRepository.homeWithAudiomuse].
     *
     * [generation] is the load this answers for; a later one makes its
     * results stale.
     */
    private suspend fun loadLibraryHome(generation: Long, seed: Long = picksRotation, renew: Boolean = false) {
        if (_home.value !is UiState.Success) _home.value = UiState.Loading
        homeFreshness.loading()
        val withAudiomuse = SubsonicRepository.audiomuse() != null
        _homePendingShelves.value = if (withAudiomuse) 2 else 1
        // The last Top Picks row stands before the server is asked, so the
        // shelf never waits on it — and never blanks when it doesn't answer.
        SubsonicLibraryCache.ensureLoaded()
        val cachedPicks = SubsonicLibraryCache.cachedTopPicks()
        if (cachedPicks.isNotEmpty()) _topPicks.value = cachedPicks
        try {
            // The cache stands in the moment it has an answer, so a cold open
            // draws from disk; the server's answer replaces it when it lands.
            val cachedFeed = SubsonicRepository.homeFromCache(seed)
            if (cachedFeed != null && isCurrentHomeLoad(generation) &&
                _home.value !is UiState.Success
            ) {
                _home.value = UiState.Success(cachedFeed.shelves.laidOut())
                homeFreshness.drawn()
            }
            prepareMoods()
            SubsonicRepository.home(seed)
                .onSuccess { feed ->
                    if (!isCurrentHomeLoad(generation)) return@onSuccess
                    homeFreshness.loaded(withServer = true)
                    _home.value = UiState.Success(feed.shelves.laidOut())
                    // The row above the feed: the library's own picks,
                    // rotated by [seed] — the hour's own until a pull
                    // asks for a different reading of the same library.
                    _topPicks.value = SubsonicRepository.topPicks(seed)
                    prepareTopPicks()
                }
                .onFailure { failure ->
                    if (isCurrentHomeLoad(generation)) homeFreshness.loaded(withServer = false)
                    if (isCurrentHomeLoad(generation) && _home.value !is UiState.Success) {
                        _home.value = UiState.Error(failure.friendly())
                    }
                }
        } finally {
            homeShelfRequestSettled(generation)
        }
        // AudioMuse's shelves are asked beside the wait rather than inside
        // it: the page shows without them, and they slot in when they land.
        // Without AudioMuse this still runs — the "Made for you" playlists
        // are the library's own accounting then — see
        // [SubsonicRepository.homeWithAudiomuse].
        viewModelScope.launch {
            try {
                val extra = SubsonicRepository.homeWithAudiomuse(renew)
                if (extra.isEmpty() || !isCurrentHomeLoad(generation)) return@launch
                val current = (_home.value as? UiState.Success)?.data ?: return@launch
                _home.value = UiState.Success(current.withSuggestions(extra).laidOut())
            } finally {
                homeShelfRequestSettled(generation)
            }
        }
    }

    private fun homeShelfRequestSettled(generation: Long) {
        if (!isCurrentHomeLoad(generation)) return
        _homePendingShelves.value = (_homePendingShelves.value - 1).coerceAtLeast(0)
    }

    private fun isCurrentHomeLoad(generation: Long) =
        generation == homeLoadGeneration.get()

    /** Refreshes the core feed without blanking the current Play page first. */
    private suspend fun refreshHome() {
        // The feed loads in two steps and slots its own shelves in — see
        // [loadLibraryHome], which keeps the current feed showing. A pull
        // asks the picks for a different rotation than they showed, and
        // takes the chance to refresh the offline library with it.
        SubsonicSync.start(getApplication())
        loadLibraryHome(homeLoadGeneration.incrementAndGet(), ++picksRotation, renew = true)
    }

    fun loadLibrary() {
        viewModelScope.launch { fetchLibrary() }
    }

    /** The library page: the server's own — starred tracks, playlists, artists. */
    private suspend fun fetchLibrary() {
        // The page the cache can build paints first, and the server's answer
        // replaces it. Only a first load with nothing stored draws a skeleton
        // — a refresh that dropped the page back to one would be worse than
        // the staleness it fixes.
        if (_library.value !is UiState.Success) {
            SubsonicRepository.libraryCached()?.let { page ->
                if (!page.isEmpty) _library.value = UiState.Success(page)
            }
            if (_library.value !is UiState.Success) _library.value = UiState.Loading
        }
        val next = SubsonicRepository.library().fold(
            onSuccess = { page ->
                if (page.isEmpty) UiState.Error(text(R.string.library_empty))
                else UiState.Success(page)
            },
            onFailure = { UiState.Error(it.friendly()) },
        )
        if (next is UiState.Error && _library.value is UiState.Success) {
            // The last good page stands a failed refresh out.
            return
        }
        _library.value = next
        // The server's starred-artist answer reached the cache on the way —
        // the hearts read the painted list, so bring it along.
        refillStarredArtists()
    }

    /**
     * The listening record: what this device's player heard, newest first.
     *
     * Re-read on every visit — the page's whole subject is what happened most
     * recently — but the previous reading stays on screen while it does, and
     * the reads themselves answer mostly from the sync's copy of the library.
     */
    fun loadHistory() {
        viewModelScope.launch {
            if (_history.value !is UiState.Success) _history.value = UiState.Loading
            val next = SubsonicRepository.listeningHistory().fold(
                onSuccess = { songs ->
                    if (songs.isEmpty()) UiState.Error(text(R.string.history_empty))
                    else UiState.Success(songs)
                },
                onFailure = { UiState.Error(it.friendly()) },
            )
            if (next is UiState.Error && _history.value is UiState.Success) return@launch
            _history.value = next
        }
    }

    /** Takes one play back out of the listening record. */
    fun removeFromHistory(videoId: String, onSuccess: () -> Unit = {}, onFailure: (Throwable) -> Unit = {}) {
        SubsonicRecents.remove(videoId)
        val current = _history.value
        if (current is UiState.Success) {
            _history.value = current.copy(data = current.data.filterNot { it.videoId == videoId })
        }
        onSuccess()
    }

    /** Recent searches, kept on device as rich entity records. */
    val searchHistory: StateFlow<List<SearchHistoryEntity>> = SearchHistory.recent

    /**
     * Records a full entity payload in the history — used when the user taps
     * a suggestion, result row, or typeahead card so the recents list shows
     * real artwork and metadata instead of raw text.
     */
    fun recordEntity(entity: SearchHistoryEntity) = SearchHistory.record(entity)

    /**
     * Records a track entity from a search hit.
     * Checks _typeaheadResults first (live media while typing), then _results
     * (committed search). Falls back to recording the raw query if no song data
     * is available.
     */
    fun recordSearch() {
        val q = _query.value.trim()
        if (q.isEmpty()) return
        // Prefer typeahead results — they are live and always available while typing.
        val fromTypeahead = _typeaheadResults.value.firstOrNull {
            it is SearchResult.TopTrack || it is SearchResult.Track
        }
        if (fromTypeahead is SearchResult.Track) {
            recordEntity(SearchHistoryEntity(
                id = fromTypeahead.song.videoId,
                title = fromTypeahead.song.title,
                subtitle = listOfNotNull(fromTypeahead.song.artist).joinToString(" · "),
                artworkUrl = fromTypeahead.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
            return
        }
        if (fromTypeahead is SearchResult.TopTrack) {
            recordEntity(SearchHistoryEntity(
                id = fromTypeahead.song.videoId,
                title = fromTypeahead.song.title,
                subtitle = listOfNotNull(fromTypeahead.song.artist).joinToString(" · "),
                artworkUrl = fromTypeahead.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
            return
        }
        // Fall back to committed search results.
        val topResult = (_results.value as? UiState.Success)?.data?.firstOrNull {
            it is SearchResult.TopTrack || it is SearchResult.Track
        }
        if (topResult is SearchResult.Track) {
            recordEntity(SearchHistoryEntity(
                id = topResult.song.videoId,
                title = topResult.song.title,
                subtitle = listOfNotNull(topResult.song.artist).joinToString(" · "),
                artworkUrl = topResult.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
        } else if (topResult is SearchResult.TopTrack) {
            recordEntity(SearchHistoryEntity(
                id = topResult.song.videoId,
                title = topResult.song.title,
                subtitle = listOfNotNull(topResult.song.artist).joinToString(" · "),
                artworkUrl = topResult.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
        } else {
            // Fallback: record as a raw-text entity for backwards compatibility
            recordEntity(SearchHistoryEntity(
                id = "q:$q",
                title = q,
                subtitle = "",
                artworkUrl = null,
                entityType = EntityType.TRACK,
            ))
        }
    }

    /**
     * Runs a term the user picked out of a list rather than typed — a recent
     * search, or one of [suggestions] — and floats it to the top of the
     * history. Picking is as deliberate as submitting, so it searches on the
     * spot.
     *
     * Recording happens downstream via [recordSearch] when the user actually
     * interacts with a result (taps a song, album, or artist card), which
     * ensures the saved entity carries real artwork and metadata instead of
     * a blank placeholder.
     */
    fun searchFor(term: String) {
        _query.value = term
        searchSubmitted = true
        _suggestions.value = emptyList()
        _typeaheadResults.value = emptyList()
        runSearch()
    }

    fun removeSearch(id: String) = SearchHistory.remove(id)

    fun clearSearchHistory() = SearchHistory.clear()

    fun onQueryChange(newValue: String) {
        _query.value = newValue
        if (newValue.isBlank()) {
            searchSubmitted = false
            _suggestions.value = emptyList()
            _typeaheadResults.value = emptyList()
            _results.value = null
            addonSearchJob?.cancel()
            _addonResults.value = null
            // The list is about to switch from search results to recent
            // searches (or the empty state) — without this it can keep
            // whatever scroll offset the results list was left at, landing
            // the new, much shorter list somewhere other than the top.
            _searchScrollReset.value += 1
            return
        }
        // Reset the submission gate so the typeahead pipeline fires again.
        searchSubmitted = false
        // The typed text is itself the first suggestion row — the thumb is
        // already heading for it, and it stays correct even if the media
        // pipeline below never answers. There are no completions to fetch:
        // the server's search has no typeahead of its own.
        _suggestions.value = listOf(newValue)
        // While typing, surface the server's own rows as live media cards —
        // the pipeline already feeds them through [suggestRequests].
        suggestRequests.tryEmit(newValue)
    }

    /**
     * Commits the current query text: clears suggestions/typeahead, runs the
     * full search, and records the term in history for future recall.
     */
    fun submitSearch() {
        val q = _query.value.trim()
        if (q.isEmpty()) return
        searchSubmitted = true
        _suggestions.value = emptyList()
        _typeaheadResults.value = emptyList()
        if (_searchSource.value == SearchSource.ADDONS) {
            runAddonSearch(q)
            return
        }
        runSearch(refresh = true)
    }

    /**
     * Asks every enabled addon for [q] in parallel. A slow or failing addon
     * only costs its own rows; the list is the rest of them, round-robin so
     * no single catalogue buries the others.
     */
    private fun runAddonSearch(q: String) {
        SearchHistory.recordAddonQuery(q)
        addonSearchJob?.cancel()
        _searchScrollReset.value += 1
        // Every enabled addon, including ones the connection's quality setting
        // skips for playback: their rows are still worth seeing, and the
        // search page dims them and says why on a tap — see `isBlocked` there.
        val addons = SourceRegistry.active().filterIsInstance<AddonSource>()
        if (addons.isEmpty()) {
            _addonResults.value = UiState.Error(text(R.string.search_addons_none))
            return
        }
        _addonResults.value = UiState.Loading
        addonSearchJob = viewModelScope.launch {
            val perAddon = coroutineScope {
                addons.map { addon ->
                    async {
                        withTimeoutOrNull(ADDON_SEARCH_TIMEOUT_MS) {
                            runCatching { addon.search(q, limit = ADDON_SEARCH_LIMIT) }.getOrDefault(emptyList())
                        } ?: emptyList()
                    }
                }.map { it.await() }
            }
            val merged = buildList {
                val longest = perAddon.maxOfOrNull { it.size } ?: 0
                for (i in 0 until longest) perAddon.forEach { rows -> rows.getOrNull(i)?.let(::add) }
            }
            _addonResults.value = UiState.Success(merged)
        }
    }

    /**
     * Points the Search tab at the listener's server or at the enabled addons.
     *
     * The query carries over: whatever is in the field is answered again by
     * the source just picked, so flipping is a way to compare the two rather
     * than a reset.
     */
    fun setSearchSource(source: SearchSource) {
        if (_searchSource.value == source) return
        _searchSource.value = source
        _suggestions.value = emptyList()
        _typeaheadResults.value = emptyList()
        _searchScrollReset.value += 1
        if (_query.value.isNotBlank()) submitSearch()
    }

    fun onFilterChange(value: SearchFilter) {
        if (_filter.value == value) return
        _filter.value = value
        searchSubmitted = true
        // A tab already fetched for this query is shown from the cache rather
        // than asked again; one that has not been is fetched from the server.
        runSearch()
    }

    /**
     * A search asked for, as a request the pipeline below decides what to do
     * with.
     *
     * [requestId] is what makes a late answer harmless: a response is only
     * written to the screen if its id is still the newest one asked for.
     *
     * [refresh] sends the request even when this exact query is cached: an
     * explicit submit is what files the query in the search history, and
     * what the user reaches for to get a fresh answer.
     */
    private data class SearchRequest(
        val query: String,
        val filter: SearchFilter,
        val requestId: Long,
        val refresh: Boolean = false,
    )

    private fun cacheKey(query: String, filter: SearchFilter) = "${filter.name}:$query"

    /**
     * The results of the longest earlier query this one starts with — near
     * enough to leave up while the narrower search runs.
     */
    private fun prefixMatch(query: String, filter: SearchFilter): List<SearchResult>? {
        val prefix = "${filter.name}:"
        return searchCache.snapshot()
            .filterKeys { it.startsWith(prefix) && query.startsWith(it.removePrefix(prefix), true) }
            .maxByOrNull { it.key.length }
            ?.value
            ?.rows
    }

    private fun runSearch(refresh: Boolean = false) {
        val query = _query.value
        if (query.isBlank()) {
            // Nothing in flight can still be waiting to overwrite this: the
            // id it would be checked against has already moved past it.
            newestRequestId.incrementAndGet()
            _results.value = null
            return
        }
        val id = newestRequestId.incrementAndGet()
        _searchScrollReset.value += 1
        searchRequests.tryEmit(SearchRequest(query, _filter.value, id, refresh))
    }

    /**
     * The search pipeline, started once and left running for the lifetime of
     * the view model.
     *
     * The point of it being one long-lived collector is that a new search no
     * longer cancels the request before it out of a fresh coroutine.
     * Cancelling a call mid-flight tears down its socket, and on a pooled HTTP
     * client that is felt by whatever picks that connection up next — which is
     * how one search could end in "Software caused connection abort" for a
     * request that was never itself in any trouble.
     *
     * There is no debounce here any more, and nothing to absorb: a search is
     * only ever asked for by a deliberate act — the search button, a
     * suggestion or history row, a filter tab — so the request that arrives is
     * already the one the user meant, and making them wait out a timer for it
     * would be a delay with nothing behind it. Typing asks
     * [startSuggestPipeline] for completions instead and leaves the results
     * alone.
     */
    private fun startSearchPipeline() = viewModelScope.launch {
        searchRequests
            .collectLatest { request ->
                val key = cacheKey(request.query, request.filter)
                // Something to look at immediately: the exact answer if this
                // query has been run before, otherwise the closest earlier
                // one. Only fall back to a spinner with neither.
                val exact = searchCache.get(key)
                val cached = exact?.rows ?: prefixMatch(request.query, request.filter)
                _results.value = cached?.let { UiState.Success(it) } ?: UiState.Loading
                // An explicit submit still has to reach the server even when
                // the same query is cached: the user reached for a fresh
                // answer.
                if (exact != null && !request.refresh) {
                    return@collectLatest
                }

                // Search is the library's alone: every filter, with no
                // account involved. Without a server there is nothing to
                // search and the page says so; the onboarding is the way to
                // fix that.
                val rows = SubsonicRepository.search(request.query, request.filter)
                    .getOrDefault(emptyList())
                if (request.requestId != newestRequestId.get()) return@collectLatest
                if (rows.isEmpty()) {
                    _results.value = UiState.Error(text(R.string.no_results))
                } else {
                    searchCache.put(key, SearchCacheEntry(rows))
                    _results.value = UiState.Success(rows)
                }
            }
    }

    /**
     * Parallel pipeline that fetches live media results (tracks, artists,
     * albums) for the current query text. Debounced so a fast typist doesn't
     * saturate the network.
     *
     * A failure is left on the floor. There is no worthwhile way to report
     * "nothing yet" in a dropdown of cards, and the typed text is standing
     * there as a working first suggestion row regardless.
     */
    @OptIn(FlowPreview::class)
    private fun startTypeaheadMediaPipeline() = viewModelScope.launch {
        suggestRequests
            .debounce(TYPEAHEAD_MEDIA_DEBOUNCE_MS)
            .collectLatest { input ->
                if (input.isBlank()) {
                    _typeaheadResults.value = emptyList()
                    return@collectLatest
                }
                // Only show media results while the user is still typing — not
                // reading committed search results. The query-text check on its
                // own isn't enough: a late callback can repopulate
                // _suggestions after submission, and we must not re-open the
                // typeahead dropdown under an already-committed search.
                if (searchSubmitted) {
                    _typeaheadResults.value = emptyList()
                    return@collectLatest
                }
                // The library answers: its rows are the live suggestions, the
                // same ones a submitted search would land on.
                val libraryRows = SubsonicRepository.search(input).getOrDefault(emptyList())
                if (_query.value != input) {
                    _typeaheadResults.value = emptyList()
                    return@collectLatest
                }
                _typeaheadResults.value = libraryRows.take(TYPEAHEAD_MAX_RESULTS)
            }
    }

    companion object {
        /** Per-addon budget for the Addons search tab; a slow addon is left out, not waited on. */
        private const val ADDON_SEARCH_TIMEOUT_MS = 12_000L
        private const val ADDON_SEARCH_LIMIT = 20

        /** How many Spotify tracks are matched at once. */
        private const val SPOTIFY_MATCH_PARALLELISM = 6

        /**
         * How long a keystroke waits before the typeahead is asked about it.
         *
         * It only stops a fast typist spending a round trip per letter, so it
         * wants to be as short as it can be while still collapsing a burst:
         * long enough that "cold" isn't four lookups, short enough that the
         * list is up by the time the thumb has left the key.
         */
        const val SUGGEST_DEBOUNCE_MS = 180L

        /**
         * Debounce for the parallel media-search pipeline. Slightly longer than
         * the suggestion debounce so it doesn't fire on every single keystroke
         * — a full search is heavier than the field needs per letter, and the
         * UI only needs a few results to fill the dropdown.
         */
        const val TYPEAHEAD_MEDIA_DEBOUNCE_MS = 350L

        /**
         * Maximum number of live media results shown in the typeahead dropdown.
         * Enough to give variety without making the list unscrollable.
         */
        const val TYPEAHEAD_MAX_RESULTS = 15

        const val SEARCH_CACHE_ENTRIES = 100

        /**
         * What a page with an empty listing says.
         *
         * Named because it is a state one can be got *out* of, not just a
         * message: an own playlist with nothing in it lands here, and adding the
         * first track to it has to be able to tell "this page is empty" apart
         * from "this page failed to load" — see [appendToOpenPlaylist].
         */

        /**
         * What a downloaded playlist's page says once the files under it are
         * gone.
         *
         * A record here outlives the folder it names — the user is expected to
         * manage Downloads with a file manager — so this is a state its page has
         * to be able to reach, not an error. Named because three places say it:
         * the page, its refresh, and the long-press menu that queues it without
         * opening it.
         */

        fun browseTypeOf(browseId: String, fallback: BrowseType = BrowseType.OTHER): BrowseType = when {
            // Built for playlists, but an album downloaded whole opens through
            // the same prefix, and its page should read as the album it is.
            browseId.startsWith(Downloads.PLAYLIST_PREFIX) ->
                Downloads.recordIdOf(browseId)
                    ?.let { Downloads.collections.value[it] }
                    ?.takeIf { !it.playlist }
                    ?.let { BrowseType.ALBUM }
                    ?: BrowseType.PLAYLIST
            browseId.startsWith(LocalGroups.PREFIX) -> LocalGroups.typeOf(browseId) ?: fallback
            browseId.startsWith(OfflinePlaylists.PREFIX) -> BrowseType.PLAYLIST
            browseId.startsWith("UC") -> BrowseType.ARTIST
            browseId.startsWith("MPREb") || browseId.startsWith("VLOLAK") || browseId.startsWith("OLAK") -> BrowseType.ALBUM
            browseId.startsWith("VL") || browseId.startsWith("PL") -> BrowseType.PLAYLIST
            else -> fallback
        }
    }

    /**
     * A remote file library behind a `local:` page: how to list it and what
     * an empty listing says. One entry per library keeps the detail loader,
     * the refresher and the queue collector from each repeating the switch —
     * a third library adds one line here and nothing anywhere else.
     */
    private data class RemoteLibrary(
        val emptyRes: Int,
        val songs: suspend () -> List<Song>,
    )

    private fun remoteLibrary(browseId: String): RemoteLibrary? = when (browseId) {
        com.spacemusic.data.webdav.WebDavConfig.BROWSE_ID ->
            RemoteLibrary(
                R.string.webdav_empty,
                com.spacemusic.data.webdav.WebDavRepository::getSongs,
            )
        com.spacemusic.data.smb.SmbConfig.BROWSE_ID ->
            RemoteLibrary(
                R.string.smb_empty,
                com.spacemusic.data.smb.SmbRepository::getSongs,
            )
        else -> null
    }

    private suspend fun remoteSongsState(remote: RemoteLibrary): UiState<List<Song>> =
        com.spacemusic.data.remote.RemoteListing.state(runCatching { remote.songs() }, text(remote.emptyRes))

    /**
     * Re-reads an open remote-library page after its server settings change.
     * A no-op when the page isn't open — the next visit lists fresh anyway.
     */
    private fun reloadRemoteDetail(browseId: String) {
        if (_detailStack.value.any { page -> page.browseId == browseId }) {
            reloadLocalDetail(browseId)
        }
    }

    fun openDetail(
        browseId: String,
        title: String,
        subtitle: String = "",
        thumbnailUrl: String? = null,
        type: BrowseType = BrowseType.OTHER,
    ) {
        // A fast double tap used to push two identical loading pages and launch
        // two identical browse requests. Besides wasting the connection, both
        // completions then raced to update every matching browse id in the
        // stack. The page is pushed synchronously, so this closes that window
        // without suppressing a deliberate revisit after the first page loads.
        if (_detailStack.value.lastOrNull()?.let {
                it.browseId == browseId && it.songs is UiState.Loading
            } == true
        ) return
        if (browseId.startsWith(SPOTIFY_PAGE_PREFIX)) {
            openSpotifyPage(browseId, title, subtitle, thumbnailUrl)
            return
        }
        // A Subsonic page is served by its own repository — see the
        // `ndal:`/`ndar:`/`ndpl:` prefixes — and has no local or downloaded
        // copy to consider.
        if (SubsonicRepository.isSubsonicBrowseId(browseId)) {
            openSubsonicPage(browseId, title, subtitle, thumbnailUrl)
            return
        }
        val resolved = browseTypeOf(browseId, type)
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = UiState.Loading,
            type = resolved,
        )
        viewModelScope.launch {
            // Callers that open a page from a track — the player, the
            // long-press menu — only have that track's cover art and its full
            // credit ("A, B & C") to hand.
            var artwork: String? = null
            var name: String? = null
            /** The credit line, when the page had to supply its own. */
            var credit: String? = null
            val localPlaylist = com.spacemusic.data.spotify.LocalPlaylistStore.getPlaylist(browseId)
            val remote = remoteLibrary(browseId)
            // A release downloaded whole and opened by its download id —
            // a search hit, a card — shows the tracks already on the device
            // rather than a page the network has to fill.
            val onDevice = if (localPlaylist == null && remote == null && !browseId.startsWith("local:")) {
                downloadedCopyOf(browseId)
            } else {
                emptyList()
            }
            if (onDevice.isNotEmpty()) {
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId && it.songs is UiState.Loading) it.copy(songs = UiState.Success(onDevice)) else it
                }
            }
            if (localPlaylist != null) {
                name = localPlaylist.title
                credit = getApplication<Application>().getString(R.string.local_playlist_subtitle, localPlaylist.songs.size)
                artwork = localPlaylist.songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            }
            // Named by the store rather than by whatever opened it, which
            // may be a "Playing from" label from before a rename.
            OfflinePlaylists.get(browseId)?.let { name = it.title }
            val local = localPageState(browseId)
            // Reopened by id alone — the player's "Playing from" — a page off
            // the device arrives with only its title. It takes the cover and
            // credit its own card had instead.
            if (local is UiState.Success) {
                val record = Downloads.recordIdOf(browseId)?.let { Downloads.collections.value[it] }
                val group = LocalGroups.groupOf(browseId, local.data)
                if (thumbnailUrl == null) artwork = record?.thumbnailUrl ?: group?.thumbnailUrl
                if (subtitle.isBlank()) credit = (record?.subtitle ?: group?.subtitle)?.ifBlank { null }
            }
            // Everything browsable is served from the server or read off this
            // device. An id neither of them knows — a queue row remembered
            // from before the app's pages all came from the library — is an
            // empty page, not a lookup.
            val state = local ?: UiState.Error(text(R.string.no_tracks_here))
            // Update by id — the user may have pushed another page meanwhile.
            // A page showing its downloaded copy takes only a real listing: a
            // failed or empty read leaves the downloaded tracks up.
            _detailStack.value = _detailStack.value.map {
                if (it.browseId == browseId &&
                    (it.songs is UiState.Loading || (onDevice.isNotEmpty() && state is UiState.Success))
                ) {
                    it.copy(
                        songs = state,
                        thumbnailUrl = artwork ?: it.thumbnailUrl,
                        title = name ?: it.title,
                        subtitle = credit ?: it.subtitle,
                    )
                } else {
                    it
                }
            }
        }
    }

    /**
     * A Subsonic album, artist or playlist page — the same page shape the
     * YouTube router builds, from the user's own server.
     *
     * The header arrives with the push (title, subtitle, thumbnail from the
     * card) and the songs swap in once the server answers, so the page feels
     * the same as any other. An artist's albums land as the page's sections
     * carousel, the same place a YouTube artist page puts them.
     */
    private fun openSubsonicPage(browseId: String, title: String, subtitle: String, thumbnailUrl: String?) {
        val resolved = when {
            browseId.startsWith(SubsonicRepository.ALBUM_PREFIX) -> BrowseType.ALBUM
            browseId.startsWith(SubsonicRepository.ARTIST_PREFIX) -> BrowseType.ARTIST
            browseId.startsWith(SubsonicRepository.PLAYLIST_PREFIX) -> BrowseType.PLAYLIST
            else -> BrowseType.OTHER
        }
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = UiState.Loading,
            type = resolved,
            // An AI-made playlist carries its save state from the push, so
            // the header's + can write it to the server.
            library = if (SubsonicRepository.isAiMix(browseId)) {
                LibraryState(playlistId = browseId, saved = false)
            } else {
                null
            },
        )
        // The cache's page lands first — the tracks, albums, biography the
        // last sync held — so the page opens on content; the server's answer
        // replaces it when it arrives. A late cache read can't overtake a
        // server answer that is already on screen: it only fills Loading.
        viewModelScope.launch {
            SubsonicRepository.detailPageFromCache(browseId)?.let { cached ->
                _detailStack.value = _detailStack.value.map { existing ->
                    if (existing.browseId == browseId && existing.songs is UiState.Loading) {
                        existing.copy(
                            songs = cached.songs,
                            sections = cached.sections,
                            // The cache's latest-release card rides along with
                            // the shelves it was pulled out of.
                            topRelease = cached.topRelease ?: existing.topRelease,
                            thumbnailUrl = cached.thumbnailUrl ?: existing.thumbnailUrl,
                            title = cached.title.ifBlank { existing.title },
                            subtitle = cached.subtitle.ifBlank { existing.subtitle },
                            description = cached.description,
                            monthlyListenerCount = cached.monthlyListenerCount,
                            subscriberCountText = cached.subscriberCountText,
                        )
                    } else {
                        existing
                    }
                }
            }
        }
        viewModelScope.launch {
            val page = SubsonicRepository.detailPage(browseId).getOrElse {
                DetailPage(
                    browseId = browseId,
                    title = title,
                    subtitle = subtitle,
                    thumbnailUrl = thumbnailUrl,
                    songs = UiState.Error(it.friendly()),
                    type = resolved,
                )
            }
            _detailStack.value = _detailStack.value.map { existing ->
                if (existing.browseId == browseId) page.mergedInto(existing) else existing
            }
        }
    }

    /**
     * A Spotify playlist opened as an ordinary playlist page.
     *
     * Spotify's rows go up as soon as they are read, each marked as still
     * waiting on its YouTube Music version (see [isMatchPending]); the matches
     * then arrive in order and swap the rows in place, so the page is usable
     * before the last song has been found.
     */
    private fun openSpotifyPage(browseId: String, title: String, subtitle: String, thumbnailUrl: String?) {
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = UiState.Loading,
            type = BrowseType.PLAYLIST,
        )
        viewModelScope.launch {
            val playlistId = browseId.removePrefix(SPOTIFY_PAGE_PREFIX)
            fun open() = _detailStack.value.any { it.browseId == browseId }
            fun setSongs(songs: UiState<List<Song>>) {
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId) it.copy(songs = songs) else it
                }
            }
            // The list only had a thumbnail; the full-size cover replaces it
            // once this page has asked for it.
            launch {
                val cover = runCatching { SpotifyLibrary.cover(playlistId) }.getOrNull() ?: return@launch
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId) it.copy(thumbnailUrl = cover) else it
                }
            }
            val tracks = runCatching {
                SpotifyLibrary.tracks(playlistId) { soFar ->
                    setSongs(UiState.Success(soFar.map { it.asPendingSong() }))
                }
            }.getOrElse {
                setSongs(UiState.Error(it.message ?: text(R.string.failed)))
                return@launch
            }
            if (tracks.isEmpty()) {
                setSongs(UiState.Error(text(R.string.spotify_empty_tracks)))
                return@launch
            }
            val gate = Semaphore(SPOTIFY_MATCH_PARALLELISM)
            coroutineScope {
                tracks.forEachIndexed { index, track ->
                    launch {
                        gate.withPermit {
                            if (!open()) return@withPermit
                            val match = runCatching { matchSpotifyTrack(track) }.getOrNull()
                            val found = match?.copy(thumbnailUrl = match.thumbnailUrl ?: track.imageUrl)
                                ?: track.asPendingSong().let {
                                    it.copy(videoId = SPOTIFY_MISSING_PREFIX + track.id)
                                }
                            _detailStack.value = _detailStack.value.map { page ->
                                val list = (page.songs as? UiState.Success<List<Song>>)?.data
                                if (page.browseId == browseId && list != null && index < list.size) {
                                    page.copy(songs = UiState.Success(list.toMutableList().also { it[index] = found }))
                                } else page
                            }
                        }
                    }
                }
            }
        }
    }

    private fun SpotifyTrack.asPendingSong() = Song(
        videoId = SPOTIFY_PENDING_PREFIX + id,
        title = title,
        artist = artist,
        thumbnailUrl = imageUrl,
        durationText = durationMs.takeIf { it > 0 }?.let { ms ->
            "%d:%02d".format(ms / 60000, ms / 1000 % 60)
        },
        albumName = album,
    )

    /**
     * The library row a Spotify track's own metadata points at: search the
     * server's words, pick the best candidate by title, artist, length and
     * album, and fail that the search's first hit. The search is AudioMuse's
     * CLAP read where there is one — it hears past spelling — and the
     * server's word search otherwise.
     */
    private suspend fun matchSpotifyTrack(track: SpotifyTrack): Song? {
        val query = listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" ")
        val candidates = SubsonicRepository.searchCandidates(query)
        return TrackMatcher.best(
            candidates,
            TrackMatcher.Target(
                title = track.title,
                artist = track.artist,
                durationSec = track.durationMs.takeIf { it > 0 }?.div(1000),
                album = track.album,
            ),
        ) ?: candidates.firstOrNull()
    }

    /**
     * Pushes one album, playlist or artist out of a device folder as a page of
     * its own, with the rows the folder already had in hand — so it opens on
     * its tracks rather than on a skeleton while the folder is read again.
     * [reloadLocalDetail] keeps it current from there, like any `local:` page.
     */
    fun openLocalGroup(group: LocalGroup) {
        if (_detailStack.value.lastOrNull()?.browseId == group.browseId) return
        _detailStack.value += DetailPage(
            browseId = group.browseId,
            title = group.title,
            subtitle = group.subtitle,
            thumbnailUrl = group.thumbnailUrl,
            songs = if (group.songs.isEmpty()) UiState.Error(text(R.string.no_tracks_here)) else UiState.Success(group.songs),
            type = group.type,
        )
    }

    /** Renames an open page in place — a device playlist, whose title is the store's. */
    fun retitleDetail(browseId: String, title: String) {
        if (title.isBlank()) return
        _detailStack.value = _detailStack.value.map { if (it.browseId == browseId) it.copy(title = title) else it }
    }

    fun reloadLocalDetail(browseId: String) {
        viewModelScope.launch {
            val state = localPageState(browseId) ?: return@launch
            _detailStack.value = _detailStack.value.map {
                if (it.browseId == browseId) {
                    it.copy(songs = state)
                } else it
            }
        }
    }

    /**
     * The listing behind a page whose tracks come from this device or a file
     * server rather than YouTube — a device folder, a release downloaded whole,
     * a playlist in the app's own store, a remote library, or one album or
     * artist grouped out of a folder — or null for every other page.
     *
     * The one place each of those is read, so opening a page, refreshing it
     * and queueing it from a menu can't disagree about what is on it.
     */
    private suspend fun localPageState(browseId: String): UiState<List<Song>>? {
        val context = getApplication<Application>()
        fun nonEmpty(songs: List<Song>, empty: () -> String): UiState<List<Song>> =
            if (songs.isEmpty()) UiState.Error(empty()) else UiState.Success(songs)

        if (OfflinePlaylists.isOfflinePlaylist(browseId)) {
            // A playlist deleted while its page was still reachable — from
            // "Playing from", say — is an empty page, not a YouTube lookup.
            val playlist = OfflinePlaylists.get(browseId) ?: return UiState.Error(text(R.string.no_tracks_here))
            return nonEmpty(LocalMediaRepository.present(context, playlist.songs)) {
                text(if (playlist.isLiked) R.string.offline_liked_empty else R.string.offline_playlist_empty)
            }
        }
        com.spacemusic.data.spotify.LocalPlaylistStore.getPlaylist(browseId)?.let { playlist ->
            return nonEmpty(playlist.songs) { text(R.string.spotify_import_empty_playlist) }
        }
        remoteLibrary(browseId)?.let { return remoteSongsState(it) }
        LocalGroups.folderOf(browseId)?.let { folderId ->
            // Read off a fresh listing of the folder it came from: a grouping
            // has nothing of its own to read, and whatever the folder says
            // when it can't be listed is what this page says too.
            return when (val folder = localPageState(folderId)) {
                is UiState.Success -> nonEmpty(LocalGroups.songsOf(browseId, folder.data)) { text(R.string.no_tracks_here) }
                null -> UiState.Error(text(R.string.no_tracks_here))
                else -> folder
            }
        }
        return when {
            Downloads.recordIdOf(browseId) != null ->
                nonEmpty(downloadedPlaylist(browseId)) { text(R.string.downloaded_playlist_empty) }
            browseId == "local:downloads" ->
                nonEmpty(Downloads.getDownloadedSongs(context)) { "No downloaded tracks" }
            browseId == CACHE_FOLDER_BROWSE_ID -> cachedSongsState()
            browseId == "local:all" -> if (!LocalMediaRepository.hasStoragePermission(context)) {
                UiState.Error(text(R.string.storage_required_read))
            } else {
                nonEmpty(LocalMediaRepository.getLocalMusic(context)) { text(R.string.no_local_audio_found) }
            }
            else -> null
        }
    }

    /**
     * The tracks of the downloaded playlist [browseId] names that are still on
     * disk, in the order the playlist had.
     *
     * The download record already names those files, so opening this page must
     * not scan every unrelated download first. [Downloads.getCollectionSongs]
     * verifies only this collection and still collapses aliases that point to
     * the same saved file.
     *
     * Empty is the honest answer for a record whose files have all been deleted
     * from under it, and callers turn that into an empty-state message rather than
     * into a blank page.
     */
    private suspend fun downloadedPlaylist(browseId: String): List<Song> {
        val id = Downloads.recordIdOf(browseId) ?: return emptyList()
        return Downloads.getCollectionSongs(getApplication(), id)
    }

    /**
     * The downloaded copy of the release YouTube calls [browseId], if there
     * is one. A playlist is filed under whichever id it was downloaded from,
     * which may or may not carry the `VL` its page id does.
     */
    private suspend fun downloadedCopyOf(browseId: String): List<Song> {
        val bare = browseId.removePrefix("VL")
        val id = Downloads.collections.value.keys.firstOrNull { it.removePrefix("VL") == bare } ?: return emptyList()
        return Downloads.getCollectionSongs(getApplication(), id)
    }

    /**
     * The Cached songs folder: the YouTube and JioSaavn tracks the song cache
     * is holding, most recently played first. See [AudioCache.cachedSongs].
     */
    private suspend fun cachedSongsState(): UiState<List<Song>> {
        val songs = AudioCache.cachedSongs().map { it.song }
        return if (songs.isEmpty()) UiState.Error(text(R.string.cached_songs_empty)) else UiState.Success(songs)
    }

    /**
     * Applies the service-owned canonical context to its matching open page.
     *
     * The service only materialises a small queue window, while its registry
     * keeps the complete canonical list. Mirroring that registry here avoids a
     * page that appears to stop growing as soon as playback starts.
     */
    private fun applyBoundedContextSnapshot(snapshot: BoundedContextRequests.Snapshot) {
        val browseId = snapshot.request.source.id ?: return
        val stack = _detailStack.value
        val index = stack.indexOfLast { it.browseId == browseId }
        if (index < 0) return
        val page = stack[index]
        if (page.type != BrowseType.ALBUM && page.type != BrowseType.PLAYLIST) return
        val existing = (page.songs as? UiState.Success)?.data ?: return
        val known = existing.mapTo(HashSet()) { it.contextEntryKey() }
        val added = snapshot.songs
            .filter { known.add(it.contextEntryKey()) }
            .withArtwork(page.thumbnailUrl)
        if (added.isEmpty() && page.continuation == snapshot.continuationToken) return
        _detailStack.value = stack.toMutableList().also {
            it[index] = page.copy(
                songs = UiState.Success(existing + added),
                continuation = snapshot.continuationToken,
            )
        }
    }

    /**
     * Returns the newest page snapshot for a bounded playback handoff, with
     * the service's own mirror of it already applied (see
     * [applyBoundedContextSnapshot]).
     */
    fun takePlaybackContext(browseId: String): DetailPage? {
        val stack = _detailStack.value
        val index = stack.indexOfLast { it.browseId == browseId }
        if (index < 0) return null
        val mirrored = BoundedContextRequests.snapshot.value
            ?.takeIf { it.request.source.id == browseId }
        if (mirrored != null) {
            applyBoundedContextSnapshot(mirrored)
            return _detailStack.value.getOrNull(index)
        }
        return stack[index]
    }

    /**
     * An album's track listing doesn't repeat the cover on every row — the
     * page carries it once — so rows arrive with no artwork and stay blank
     * through to the queue and the notification. Fall back to the page's.
     */
    private fun List<Song>.withArtwork(fallback: String?): List<Song> {
        if (fallback == null) return this
        return map { if (it.thumbnailUrl == null) it.copy(thumbnailUrl = fallback) else it }
    }

    /**
     * Home and Explore cards don't say what they point at. The library's own
     * ids are prefixed by kind, and a page remembered from before the app's
     * pages all came from the library still is, so use that.
     *
     * Public because the long-press menus ask the same question of a card
     * before offering to queue what is behind it — an artist is not a running
     * order, so it gets no queue actions.
     */
    fun browseTypeOf(browseId: String, fallback: BrowseType = BrowseType.OTHER): BrowseType =
        Companion.browseTypeOf(browseId, fallback)

    /**
     * Every track behind a release, handed to [onResult] once it is all in.
     *
     * What a long-press on a card is acting on. A card has nothing but a browse
     * id — its page was never opened, so there is no track list anywhere to
     * read — and "add this album to the queue" means the whole release.
     *
     * Runs in [viewModelScope], not the caller's: the sheet the tap came from
     * closes immediately, and a three-hundred-track playlist must not be
     * abandoned halfway because of it.
     */
    fun collectSongs(
        browseId: String,
        artworkFallback: String? = null,
        onResult: (Result<List<Song>>) -> Unit,
    ) {
        viewModelScope.launch {
            val result = when (val local = localPageState(browseId)) {
                is UiState.Success -> Result.success(local.data)
                is UiState.Error -> Result.failure(IllegalStateException(local.message))
                UiState.Loading -> Result.failure(IllegalStateException(text(R.string.no_tracks_here)))
                // A page id neither the server nor this device lists — a
                // remembered queue row from before every page came from the
                // library — has nothing to collect.
                null -> Result.failure(IllegalStateException(text(R.string.no_tracks_here)))
            }
            onResult(result.map { it.withArtwork(artworkFallback) })
        }
    }

    /** Pops one page; returns false when there was nothing to pop. */
    fun closeDetail(): Boolean {
        val stack = _detailStack.value
        if (stack.isEmpty()) return false
        _detailStack.value = stack.dropLast(1)
        navigator.onDetailStackShrunk(_detailStack.value.size)
        return true
    }

    private fun Throwable.friendly(): String = when {
        message?.contains("resolve host", true) == true ||
            message?.contains("Unable to resolve", true) == true -> text(R.string.no_internet_connection)
        else -> message ?: text(R.string.something_went_wrong)
    }

    private fun text(id: Int): String = getApplication<Application>().getString(id)
}

/**
 * What one lyrics lookup for the playing track was made under. The order and
 * the syllable preference pick a different answer from the same providers, so
 * a change in either is a new lookup, as switching a source on or off is.
 */
internal fun lyricsLookupKey(
    videoId: String,
    sources: Set<LyricsSource>,
    order: List<LyricsSource>,
    prioritizeSyllableSync: Boolean,
): List<Any> = listOf(videoId, sources, order, prioritizeSyllableSync)
