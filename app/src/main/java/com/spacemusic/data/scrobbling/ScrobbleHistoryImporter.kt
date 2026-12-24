package com.spacemusic.data.scrobbling

import com.spacemusic.data.DebugLog as Log
import com.spacemusic.data.Http
import com.spacemusic.data.model.Song
import com.spacemusic.data.model.durationMillis
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.sources.TrackMatcher
import com.spacemusic.data.stats.ListenLog
import com.spacemusic.data.stats.ListeningStats
import com.spacemusic.data.stats.PeerListening
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Brings a listening history from Last.fm or ListenBrainz into the Replay.
 *
 * The Replay is drawn from what this device's own sampler heard — which, on
 * a fresh install, is nothing. A listener who has scrobbled for years has
 * that history sitting in their scrobbling account, and an import puts it
 * where the Replay reads: every past play lands on the day it happened,
 * counted exactly like one the sampler recorded.
 *
 * ## The listens are matched to the library before they are filed
 *
 * Every scrobble this account ever sent came from the listener's server, so
 * the metadata the library sync downloads answers for them: each unique
 * (artist, title) pair is matched — by the same matcher playback substitutes
 * with — against the songs the offline cache holds, and a match files the
 * listen under the library's own row, with its real length, its cover and
 * its place in the library's charts. A pair the cache cannot place is
 * searched on the server once, then read off MusicBrainz for its length and
 * cover.
 *
 * ## A busy answer is a wait, not an answer
 *
 * MusicBrainz has no length for a track that does not exist — that is the
 * one "no way" that files the listen with an assumed length. But a busy or
 * failed answer is only a wait: the listen is queued and the walk retries in
 * rounds, and what is still unresolved when the rounds run out is kept on
 * disk, to be resolved on a later launch or import. An assumed length is
 * never written for a listen whose answer simply has not arrived.
 *
 * ## Only what is not here yet
 *
 * The account holds this app's own plays too, sent there by the listener's
 * server, so every listen is held against what is already counted first and
 * only those made in other apps are filed; see [ListenFilter]. An import picks
 * up where the last one stopped, going [OVERLAP_DAYS] back over ground already
 * covered, because a play made offline reaches the account days after it
 * happened.
 *
 * The first one goes back to the Replay's own horizon — it keeps
 * [HORIZON_MONTHS] months, and asking for more is bandwidth for a page nothing
 * draws. Listens are read oldest first and each page is filed before the next
 * is asked for, so an import cut short carries on from there.
 */
object ScrobbleHistoryImporter {

    private const val TAG = "ScrobbleHistory"

    /** The Replay keeps 36 months; a play older than that is never drawn. */
    private const val HORIZON_MONTHS = 36

    /** How far back over the last import the next one looks again. */
    private const val OVERLAP_DAYS = 7L

    /** A page per request; the APIs cap well below these. */
    private const val LASTFM_PAGE = 200
    private const val LISTENBRAINZ_PAGE = 1000

    /** ListenBrainz and MusicBrainz ask for one call a second — the walk paces itself. */
    private const val PACED_CALL_MS = 1_100L

    /** How many retry rounds a busy MusicBrainz is given before it waits on disk. */
    private const val MB_FLUSH_ROUNDS = 6

    /** The pause between retry rounds — long enough for a busy service to breathe. */
    private const val MB_ROUND_PAUSE_MS = 20_000L

    /**
     * Minutes credited to an imported play whose real length no source will
     * ever record. The Replay's charts are drawn on time, and a play with no
     * length would be invisible on them; the length of an average song.
     */
    private const val ASSUMED_PLAY_MS = 3 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Where ListenBrainz answers. */
    internal var listenBrainzApi = "https://api.listenbrainz.org/1"

    /** How often a call that found the service unwell is made, and how long apart. */
    private const val TRIES = 4
    internal var retryPauseMs = 3_000L

    const val LAST_FM = "Last.fm"
    const val LISTENBRAINZ = "ListenBrainz"

    sealed interface State {
        data object Idle : State
        data class Running(val service: String, val imported: Int) : State
        data class Done(val service: String, val imported: Int) : State
        data class Failed(val service: String, val message: String) : State

        /** Last.fm keeps reading for API keys whose owner has Pro, and this build's has not. */
        data class NeedsPro(val service: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Whether an import is walking right now; a second tap is refused. */
    fun isRunning(): Boolean = _state.value is State.Running

    private lateinit var dir: File
    private val pendingMbFile: File get() = File(dir, "pending-listens.json")

    /** Called once from the app's startup, before an import can run. */
    fun init(context: android.content.Context) {
        open(File(context.filesDir, "scrobble-history"))
        // A previous run may have left listens queued behind a busy MusicBrainz.
        if (pendingMbRows().isNotEmpty()) resolvePendingInBackground()
    }

    internal fun open(directory: File) {
        dir = directory.apply { mkdirs() }
    }

    /**
     * Resolves the listens a previous import queued behind a busy MusicBrainz.
     * Asked from startup, on its own thread: the walk paces itself and costs
     * nothing while the queue is empty.
     */
    fun resolvePendingInBackground() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            runCatching {
                val resolver = buildResolver()
                resolver.absorbPersisted()
                resolver.flushPendingMb { }
            }.onFailure { Log.w(TAG, "pending listen resolution failed: ${it.message}") }
        }
    }

    /**
     * Imports what the connected Last.fm account has and this device doesn't.
     * [quietly] for the periodic one, which nobody is waiting on: a phone with
     * no signal is not worth an error on the settings page. Whether it got to
     * the end is the answer.
     */
    suspend fun importLastFm(quietly: Boolean = false): Boolean {
        val user = AppSettings.lastfmUsername.value
        if (user.isBlank() || AppSettings.lastfmSessionKey.value.isBlank()) {
            if (!quietly) _state.value = State.Failed(LAST_FM, "not connected")
            return false
        }
        return run(LAST_FM, quietly) { filing ->
            val until = System.currentTimeMillis() / 1000
            suspend fun page(number: Int): JsonObject? {
                val root = json.parseToJsonElement(
                    LastFM.getRecentTracks(user, filing.from / 1000, number, LASTFM_PAGE, until),
                ).jsonObject
                root["error"]?.let { error(root["message"]?.jsonPrimitive?.contentOrNull ?: "Last.fm error $it") }
                return root["recenttracks"]?.jsonObject
            }
            // Pages count from the newest listen back, so the last comes first.
            val newest = page(1)
            val pages = newest?.get("@attr")?.jsonObject?.get("totalPages")?.jsonPrimitive?.intOrNull ?: 1
            for (number in pages downTo 1) {
                val recent = (if (number == 1) newest else page(number)) ?: continue
                filing.file(lastFmListens(recent["track"]))
            }
            until * 1000
        }
    }

    /** Imports what the connected ListenBrainz account has and this device doesn't; [quietly] as for Last.fm. */
    suspend fun importListenBrainz(quietly: Boolean = false): Boolean {
        val token = AppSettings.listenBrainzToken.value
        if (token.isBlank()) {
            if (!quietly) _state.value = State.Failed(LISTENBRAINZ, "not connected")
            return false
        }
        return run(LISTENBRAINZ, quietly) { filing ->
            // The token names its owner; the history is read under that name.
            val user = json.parseToJsonElement(get("$listenBrainzApi/validate-token", token))
                .jsonObject["user_name"]?.jsonPrimitive?.contentOrNull
            if (user.isNullOrBlank()) error("token is not valid")
            val listensOf = "$listenBrainzApi/user/${java.net.URLEncoder.encode(user, "UTF-8").replace("+", "%20")}/listens"
            val until = System.currentTimeMillis()
            // Asked for what follows a moment, ListenBrainz answers with the
            // listens nearest to it, so the walk goes forward and each page is
            // filed as it comes. Never with a max_ts too: that still answers
            // with the oldest, and a walk back from them ends at once.
            var after = filing.from / 1000 - 1
            var edge = emptySet<Listen>()
            var any = false
            while (true) {
                val rows = json.parseToJsonElement(get("$listensOf?count=$LISTENBRAINZ_PAGE&min_ts=$after", token))
                    .jsonObject["payload"]?.jsonObject?.get("listens").asObjects()
                val newest = rows.mapNotNull { it.jsonObject["listened_at"]?.jsonPrimitive?.longOrNull }.maxOrNull() ?: break
                val listens = listenBrainzListens(rows)
                filing.file(listens.filter { it !in edge && it.playedAtMillis <= until })
                any = true
                // From a second before the newest: a page can end between two
                // listens of the same second, and "after" would skip the other.
                if (newest - 1 <= after) break
                after = newest - 1
                edge = listens.filterTo(HashSet()) { it.playedAtMillis == newest * 1000 }
                kotlinx.coroutines.delay(PACED_CALL_MS)
            }
            // An account with nothing in it yet may still be given its past.
            if (any) until else PlayLedger.through(LISTENBRAINZ)
        }
    }

    // ── Reading a page ──────────────────────────────────────────────────

    /** One finished listen as a history page tells it. */
    data class Listen(val artist: String, val title: String, val album: String?, val playedAtMillis: Long)

    /**
     * The finished listens in a Last.fm page: a track still playing has no
     * date and is not one, and a row missing its artist or title is skipped.
     */
    internal fun lastFmListens(tracks: JsonElement?): List<Listen> =
        tracks.asObjects().mapNotNull { element ->
            val track = element.jsonObject
            val playedAt = track["date"]?.jsonObject?.get("uts")?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val listen = Listen(track.textOf("artist"), track.textOf("name"), track.textOf("album"), playedAt * 1000)
            listen.takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
        }

    /** The finished listens in a ListenBrainz page — the same reading, its shape. */
    internal fun listenBrainzListens(listens: List<JsonElement>): List<Listen> =
        listens.mapNotNull { element ->
            val listen = element.jsonObject
            val metadata = listen["track_metadata"]?.jsonObject ?: return@mapNotNull null
            val playedAt = listen["listened_at"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val read = Listen(
                metadata.textOf("artist_name"),
                metadata.textOf("track_name"),
                metadata.textOf("release_name"),
                playedAt * 1000,
            )
            read.takeIf { it.artist.isNotBlank() && it.title.isNotBlank() }
        }

    /** A field that is either text or `{ "#text": ... }`, as Last.fm returns both. */
    private fun JsonObject.textOf(key: String): String {
        val value = this[key] ?: return ""
        return (value as? JsonObject)?.get("#text")?.jsonPrimitive?.contentOrNull
            ?: value.jsonPrimitive.contentOrNull
            ?: ""
    }

    /** A field that is a list, or one lone object — the shape a single-item page takes. */
    private fun JsonElement?.asObjects(): List<JsonElement> = when (this) {
        null -> emptyList()
        is JsonArray -> jsonArray
        is JsonPrimitive -> emptyList()
        else -> listOf(this)
    }

    // ── Matching to the library ─────────────────────────────────────────

    /** One imported listen, resolved to the row it is filed under. */
    private data class Resolved(val song: Song, val listenedMs: Long)

    /** A listen waiting for a MusicBrainz answer that was only a wait away. */
    @Serializable
    private data class PendingListen(
        val artist: String,
        val title: String,
        val album: String?,
        val playedAtMillis: Long,
    )

    /**
     * Matches an imported listen to the metadata the library sync downloaded.
     *
     * The offline cache is the first and usually the only source — the whole
     * library's songs, with their lengths, covers and ids, are already on the
     * device. A pair it cannot place is searched on the server once, then
     * asked to MusicBrainz.
     */
    private class ListenResolver(
        private val subsonic: SubsonicClient?,
        private val serverKey: String,
        /** The cached songs, indexed by normalized artist for the match. */
        private val byArtist: Map<String, List<Song>>,
    ) {
        /** What the library answered for each pair: a history is mostly the same songs again. */
        private val known = HashMap<String, java.util.Optional<Song>>()

        /** Answers resolved from off the server, once each. */
        private val answered = HashMap<String, Resolved?>()

        /** The listens MusicBrainz was too busy to answer, still unfiled. */
        private val pendingMb = mutableListOf<PendingListen>()

        /** Loads what a previous run left queued, oldest report first. */
        fun absorbPersisted() {
            pendingMbRows().forEach { pendingMb += it }
        }

        /** The library's own row for a pair, from the sync's metadata alone. */
        fun inLibrary(artist: String, title: String): Song? =
            known.getOrPut(normalize(artist) + "\u0000" + normalize(title)) {
                java.util.Optional.ofNullable(match(byArtist[normalize(artist)].orEmpty(), artist, title))
            }.orElse(null)

        /** The play [listen] is filed as, or null while its answer has to be waited for. */
        suspend fun resolve(listen: Listen): ListeningStats.PastPlay? {
            val (artist, title, album, playedAtMillis) = listen
            val resolved =
                inLibrary(artist, title)
                    ?.let { song -> Resolved(song, song.durationMillis() ?: ASSUMED_PLAY_MS) }
                    // The server, for a pair the cache's copy misses.
                    ?: resolveOnServer(artist, title)
                        ?: run {
                            // MusicBrainz is the last source. Found: filed with
                            // its real length and cover. No such recording: the
                            // one "no way", filed with an assumed length. Busy:
                            // queued, and filed when the answer arrives.
                            when (val mb = musicBrainz(artist, title)) {
                                is MbAnswer.Found -> Resolved(mb.song, mb.listenedMs)
                                is MbAnswer.Missing ->
                                    Resolved(synthetic(artist, title, album), ASSUMED_PLAY_MS)
                                is MbAnswer.Busy -> {
                                    pendingMb += PendingListen(artist, title, album, playedAtMillis)
                                    null
                                }
                            }
                        }
            // A busy answer files nothing yet — the listen waits in the queue
            // and is recorded when its real metadata arrives.
            return resolved?.let { ListeningStats.PastPlay(it.song, it.listenedMs, playedAtMillis) }
        }

        /** Keeps what is still unanswered on disk, where the next import finds it. */
        fun keepPending() = storePendingMb(pendingMb)

        /**
         * Files every queued listen as soon as MusicBrainz answers it, in
         * rounds with a pause between — a busy service is a wait, and the
         * wait is worth several rounds before the queue rests on disk. What
         * is still unanswered when the rounds run out is persisted, and the
         * next launch picks it up from there.
         */
        suspend fun flushPendingMb(progress: (Int) -> Unit) {
            if (pendingMb.isEmpty()) return
            var recorded = 0
            var round = 0
            while (pendingMb.isNotEmpty() && round < MB_FLUSH_ROUNDS) {
                val batch = pendingMb.toList()
                pendingMb.clear()
                val busy = mutableListOf<PendingListen>()
                val filed = mutableListOf<ListeningStats.PastPlay>()
                for (p in batch) {
                    when (val mb = musicBrainz(p.artist, p.title)) {
                        is MbAnswer.Found -> filed += ListeningStats.PastPlay(mb.song, mb.listenedMs, p.playedAtMillis)
                        is MbAnswer.Missing -> filed += ListeningStats.PastPlay(
                            synthetic(p.artist, p.title, p.album), ASSUMED_PLAY_MS, p.playedAtMillis,
                        )
                        is MbAnswer.Busy -> busy += p
                    }
                }
                ListeningStats.recordPast(filed)
                recorded += filed.size
                storePendingMb(busy)
                pendingMb.addAll(0, busy)
                progress(recorded)
                if (busy.isEmpty()) break
                round++
                if (round < MB_FLUSH_ROUNDS) kotlinx.coroutines.delay(MB_ROUND_PAUSE_MS)
            }
            storePendingMb(pendingMb)
            if (pendingMb.isNotEmpty()) {
                Log.d(TAG, "${pendingMb.size} listen(s) still queued behind a busy MusicBrainz")
            }
        }

        private fun match(candidates: List<Song>, artist: String, title: String): Song? =
            TrackMatcher.best(candidates, TrackMatcher.Target(title = title, artist = artist))

        private suspend fun resolveOnServer(artist: String, title: String): Resolved? {
            val subsonic = subsonic ?: return null
            val key = "server:" + normalize(artist) + "\u0000" + normalize(title)
            if (answered.containsKey(key)) return answered[key]
            val resolved = runCatching {
                val rows = subsonic.search("$title $artist", songCount = 10, artistCount = 0, albumCount = 0).song
                match(rows.map { row -> SubsonicSongs.songOf(row, serverKey, subsonic) }, artist, title)
            }.getOrNull()
                ?.let { song -> Resolved(song, song.durationMillis() ?: ASSUMED_PLAY_MS) }
            answered[key] = resolved
            return resolved
        }

        /** MusicBrainz's answer: the recording, the absence of it, or a wait. */
        private sealed interface MbAnswer {
            data class Found(val song: Song, val listenedMs: Long) : MbAnswer
            data object Missing : MbAnswer
            data object Busy : MbAnswer
        }

        private val fromMusicBrainz = HashMap<String, MbAnswer>()

        /** One question per pair: a song on repeat elsewhere is one lookup, not thirty. */
        private suspend fun musicBrainz(artist: String, title: String): MbAnswer {
            val key = normalize(artist) + "\u0000" + normalize(title)
            fromMusicBrainz[key]?.let { return it }
            return askMusicBrainz(artist, title).also { if (it !is MbAnswer.Busy) fromMusicBrainz[key] = it }
        }

        private suspend fun askMusicBrainz(artist: String, title: String): MbAnswer {
            kotlinx.coroutines.delay(PACED_CALL_MS)
            val found = runCatching {
                val safeTitle = title.replace("\"", "")
                val safeArtist = artist.replace("\"", "")
                val query = "recording:\"$safeTitle\" AND artist:\"$safeArtist\""
                // Once: a busy MusicBrainz has rounds of its own.
                val body = getOnce(
                    "https://musicbrainz.org/ws/2/recording?fmt=json&limit=1&query=" +
                        java.net.URLEncoder.encode(query, "UTF-8"),
                    token = "",
                )
                // The service answers "busy" with its own error body on a 200,
                // and with a 503 under load — both are waits, not answers.
                if (body.contains("currently busy")) return MbAnswer.Busy
                val recording = json.parseToJsonElement(body).jsonObject["recordings"]
                    ?.jsonArray?.firstOrNull()?.jsonObject
                    ?: return MbAnswer.Missing
                val lengthMs = recording["length"]?.jsonPrimitive?.longOrNull
                val releaseId = recording["releases"]?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                MbAnswer.Found(
                    Song(
                        videoId = "mb:" + (recording["id"]?.jsonPrimitive?.contentOrNull ?: title),
                        title = recording["title"]?.jsonPrimitive?.contentOrNull ?: title,
                        artist = artist,
                        thumbnailUrl = releaseId
                            ?.let { "https://coverartarchive.org/release/$it/front-250" },
                        albumName = null,
                    ),
                    lengthMs ?: ASSUMED_PLAY_MS,
                )
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                Log.d(TAG, "MusicBrainz lookup failed for \"$title\": ${failure.message}")
                return MbAnswer.Busy
            }.getOrNull() ?: return MbAnswer.Busy
            return found
        }

        private fun synthetic(artist: String, title: String, album: String?): Song =
            Song(
                videoId = "imported:" + normalize(artist) + "\u0000" + normalize(title),
                title = title,
                artist = artist,
                thumbnailUrl = null,
                albumName = album?.takeIf { it.isNotBlank() },
            )

        /** Lowercase, accent-free, single-spaced — the match key's spelling. */
        private fun normalize(text: String): String = java.text.Normalizer.normalize(
            text.lowercase().trim(),
            java.text.Normalizer.Form.NFD,
        ).replace(Regex("\\p{Mn}+"), "").replace(Regex("\\s+"), " ")
    }

    // ── The busy queue ──────────────────────────────────────────────────

    private fun pendingMbRows(): List<PendingListen> = runCatching {
        if (!::dir.isInitialized || !pendingMbFile.exists()) return emptyList()
        json.decodeFromString(ListSerializer(PendingListen.serializer()), pendingMbFile.readText())
    }.getOrDefault(emptyList())

    private fun storePendingMb(rows: List<PendingListen>) {
        if (!::dir.isInitialized) return
        runCatching {
            if (rows.isEmpty()) pendingMbFile.delete()
            else pendingMbFile.writeText(json.encodeToString(ListSerializer(PendingListen.serializer()), rows))
        }
    }

    // ── Shared walk ─────────────────────────────────────────────────────

    /** Files a service's listens, a page at a time and oldest first. */
    private class Filing(
        private val service: String,
        private val resolver: ListenResolver,
        private val filter: ListenFilter,
        /** The oldest listen to ask for. */
        val from: Long,
        private val progress: (Int) -> Unit,
    ) {
        var imported = 0
            private set

        suspend fun file(page: List<Listen>) {
            val rows = mutableListOf<PlayLedger.Row>()
            val plays = mutableListOf<ListeningStats.PastPlay>()
            val timed = mutableListOf<ListenLog.Row>()
            for (listen in page.sortedBy { it.playedAtMillis }) {
                val id = resolver.inLibrary(listen.artist, listen.title)?.videoId
                val verdict = filter.judge(listen, id)
                if (verdict == ListenFilter.Verdict.DONE) continue
                if (verdict == ListenFilter.Verdict.NEW) {
                    resolver.resolve(listen)?.let { plays += it }
                    imported++
                    progress(imported)
                }
                // Counted or not, it says at what hour the track was played.
                id?.let { timed += ListenLog.Row(listen.playedAtMillis, it) }
                rows += PlayLedger.Row(
                    listen.playedAtMillis, listen.artist, listen.title,
                    from = service, claimed = verdict == ListenFilter.Verdict.COUNTED,
                )
            }
            // The plays, then the note that they are in, with nothing able to
            // stop the import in between: one without the other is a page
            // counted twice or not at all.
            withContext(NonCancellable) {
                ListeningStats.recordPast(plays)
                ListenLog.addPast(timed)
                resolver.keepPending()
                PlayLedger.add(rows)
                rows.maxOfOrNull { it.at }?.let { PlayLedger.readThrough(service, maxOf(it, PlayLedger.through(service))) }
            }
        }
    }

    /** One import at a time, whoever asked for it. */
    private val importing = Mutex()

    /**
     * Runs [walk], which files everything from [Filing.from] on and answers
     * with the moment it read up to, and settles the state.
     */
    private suspend fun run(service: String, quietly: Boolean, walk: suspend (Filing) -> Long): Boolean {
        if (!importing.tryLock()) return false
        _state.value = State.Running(service, 0)
        try {
            val imported = withContext(Dispatchers.IO) {
                val resolver = buildResolver()
                // Listens a previous import left queued behind a busy
                // MusicBrainz are resolved and filed first, oldest first.
                resolver.absorbPersisted()
                val zone = ZoneId.systemDefault()
                val filter = ListenFilter(
                    service = service,
                    rows = PlayLedger.rows(),
                    since = PlayLedger.since(),
                    zone = zone,
                    own = { month -> runBlocking { ListeningStats.ownMonth(month) } },
                    peers = { month -> PeerListening.buckets(month.toString()) },
                )
                val filing = Filing(service, resolver, filter, startOf(PlayLedger.through(service), zone)) { count ->
                    _state.value = State.Running(service, count)
                }
                val until = walk(filing)
                PlayLedger.readThrough(service, until)
                PlayLedger.checked(service)
                // Then the rounds for everything MusicBrainz was too busy to
                // answer during the walk.
                resolver.flushPendingMb { }
                filing.imported
            }
            Log.d(TAG, "$service history imported: $imported listens from elsewhere")
            _state.value = State.Done(service, imported)
            return true
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) {
                _state.value = State.Idle
                throw failure
            }
            Log.w(TAG, "$service history import failed", failure)
            _state.value = when {
                // Told even by the quiet one: no later look will do better by itself.
                (failure as? LastFM.LastFmException)?.code == LastFM.ERROR_PRO_REQUIRED -> State.NeedsPro(service)
                quietly -> State.Idle
                else -> State.Failed(service, failure.message?.lineSequence()?.firstOrNull()?.take(120) ?: "failed")
            }
            return false
        } finally {
            importing.unlock()
        }
    }

    /**
     * Where an import begins, given that the last one read [through]: some days
     * before, at the start of a day, since a day has to be counted whole.
     */
    internal fun startOf(through: Long, zone: ZoneId): Long {
        val horizon = horizonSeconds() * 1000
        if (through <= 0L) return horizon
        return Instant.ofEpochMilli(through).atZone(zone).toLocalDate()
            .minusDays(OVERLAP_DAYS).atStartOfDay(zone).toInstant().toEpochMilli()
            .coerceAtLeast(horizon)
    }

    // ── Resolver construction and the busy queue ────────────────────────

    /**
     * Builds the resolver, reading the offline library's songs into memory
     * first — the sync's own metadata is what the match is made against.
     */
    private suspend fun buildResolver(): ListenResolver {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        val subsonic = SubsonicRepository.client()
        val serverKey = serverKeyOf()
        // The sync's metadata rows, as the app's own songs — the shape the
        // matcher, the Replay and the covers read.
        val byArtist = if (subsonic != null) {
            SubsonicLibraryCache.cachedSongs()
                .filter { !it.artist.isNullOrBlank() }
                .map { row -> SubsonicSongs.songOf(row, serverKey, subsonic) }
                .filter { it.artist.isNotBlank() }
                .groupBy { normalize(it.artist) }
        } else {
            emptyMap()
        }
        return ListenResolver(subsonic, serverKey, byArtist)
    }

    /** Lowercase, accent-free, single-spaced — the match key's spelling. */
    private fun normalize(text: String): String = java.text.Normalizer.normalize(
        text.lowercase().trim(),
        java.text.Normalizer.Form.NFD,
    ).replace(Regex("\\p{Mn}+"), "").replace(Regex("\\s+"), " ")

    /**
     * The oldest play the Replay could still draw, as seconds.
     *
     * Calendar months off a plain [Instant] would throw — months are the one
     * unit an instant cannot subtract, having no fixed length — so the
     * horizon is taken in the device's own calendar.
     */
    private fun horizonSeconds(): Long =
        Instant.now().atZone(ZoneId.systemDefault())
            .minus(java.time.Period.ofMonths(HORIZON_MONTHS))
            .toInstant()
            .epochSecond

    /** The packed server key the library's rows carry, when one is active. */
    private fun serverKeyOf(): String =
        SubsonicRepository.activeSource()?.config?.id.orEmpty()

    /** A history is many calls, and one that fails in passing is not worth losing the rest over. */
    private suspend fun get(url: String, token: String): String {
        repeat(TRIES - 1) { tried ->
            try {
                return getOnce(url, token)
            } catch (failure: java.io.IOException) {
                Log.w(TAG, "a history call failed, trying again: ${failure.message}")
                kotlinx.coroutines.delay(retryPauseMs * (tried + 1))
            }
        }
        return getOnce(url, token)
    }

    private suspend fun getOnce(url: String, token: String): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        if (token.isNotBlank()) builder.header("Authorization", "Token $token")
        Http.client.newCall(
            builder
                .header("User-Agent", "SpaceMusic")
                .build(),
        ).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code == 429 || response.code >= 500) throw java.io.IOException("HTTP ${response.code}")
            if (!response.isSuccessful) error("HTTP ${response.code}: ${body.take(120)}")
            body
        }
    }
}
