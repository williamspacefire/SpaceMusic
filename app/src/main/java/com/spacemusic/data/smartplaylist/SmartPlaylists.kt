package com.spacemusic.data.smartplaylist

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.navidrome.NavidromeClient
import com.spacemusic.data.navidrome.NavidromeException
import com.spacemusic.data.navidrome.NavidromeLogin
import com.spacemusic.data.navidrome.NavidromePlaylist
import com.spacemusic.data.navidrome.NavidromeSessionStore
import com.spacemusic.data.navidrome.PlaylistPatch
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.sources.SubsonicSource
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID

/**
 * What the device remembers of one of the server's smart playlists. The
 * Subsonic API lists a smart playlist as an ordinary one, so without this
 * the Library would forget which were smart whenever the server can't be
 * asked — offline, or behind a proxy that hides its own API.
 */
@Serializable
data class SmartPlaylistRecord(
    val id: String,
    val name: String = "",
    val comment: String = "",
    val ownerId: String? = null,
    val ownerName: String? = null,
    val public: Boolean = false,
    val path: String = "",
    val sync: Boolean = false,
    val songCount: Int = 0,
    /** The rules as stored, or null when the server's copy couldn't be read. */
    val rules: JsonElement? = null,
    val evaluatedAt: String? = null,
    val updatedAt: String? = null,
)

/**
 * Smart playlists: which server has them, where each one lives, and how the
 * ones kept on this device are worked out.
 *
 * A smart playlist is an ordinary playlist whose tracks are chosen by rules.
 * Who does the choosing depends on the server:
 *
 * - **Navidrome** has the rules itself, through its own API — the one its web
 *   player speaks, which the Subsonic API has no equivalent of. A playlist
 *   made here is stored there, evaluated there, and shows up in every other
 *   client of that server. [detect] finds out once per launch; [server] is
 *   what it answered, and [refresh] asks again.
 * - **Any other server** — or Navidrome behind a proxy that only exposes the
 *   Subsonic routes — has no way to hold rules, so the playlist stays here,
 *   in [local], and the synced library is what it is evaluated against
 *   (`songsOf`). The rules are stored in the server's own format either way,
 *   so nothing about them is particular to this app.
 *
 * Both kinds open as the same playlist page every playlist does, and are
 * edited in the same editor; only the header says which of the two it is.
 */
object SmartPlaylists {

    private const val TAG = "SpaceMusic"

    /** A smart playlist kept on this device: a name, a comment, and the rules. */
    @Serializable
    data class Local(
        val id: String,
        val name: String,
        val comment: String = "",
        /** The rules in the server's format, as [SmartRules] writes them. */
        val rules: JsonObject,
        val createdAt: Long,
        val updatedAt: Long,
    ) {
        val browseId: String get() = SubsonicSongs.LOCAL_SMART_PREFIX + id
    }

    /** One of the server's smart playlists, as its own API last described it. */
    class Server(
        val record: SmartPlaylistRecord,
        /** Null when the stored rules couldn't be read — it stays a smart playlist, it just can't be edited here. */
        val rules: SmartRules?,
        /** Only the owner or an admin may change it — the server refuses anyone else. */
        val editable: Boolean,
    ) {
        val id: String get() = record.id
    }

    private lateinit var folder: File
    private val localFile get() = File(folder, "smart-playlists.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val loadLock = Mutex()
    private val probeLock = Mutex()
    private val writeLock = Mutex()
    @Volatile private var loaded = false

    private val _local = MutableStateFlow<List<Local>>(emptyList())
    /** The smart playlists kept on this device, in the order they were made. */
    val local: StateFlow<List<Local>> = _local.asStateFlow()

    private val _server = MutableStateFlow<Map<String, Server>>(emptyMap())
    /** The server's smart playlists by id, as last known — this launch's answer, or the cache's. */
    val server: StateFlow<Map<String, Server>> = _server.asStateFlow()

    private val _onServer = MutableStateFlow<Boolean?>(null)
    /**
     * Whether the active server holds smart playlists itself. Null until it
     * has answered — see [detect].
     */
    val onServer: StateFlow<Boolean?> = _onServer.asStateFlow()

    /** The server [onServer] was settled for this launch, or null while it hasn't been. */
    @Volatile private var settledFor: String? = null

    /** Who the session is for, as the last sign-in answered — it decides whose playlist is whose. */
    @Volatile private var account: Pair<String, Boolean>? = null

    fun init(context: Context) {
        folder = File(context.filesDir, "smart-playlists").apply { mkdirs() }
    }

    /** Reads the device's own playlists to memory, once, off the main thread. */
    suspend fun ensureLoaded() = withContext(Dispatchers.IO) {
        loadLock.withLock {
            if (loaded) return@withLock
            runCatching {
                if (localFile.exists()) {
                    _local.value = json.decodeFromString(ListSerializer(Local.serializer()), localFile.readText())
                }
            }.onFailure { TrackLog.w(TAG, "device smart playlists unreadable: ${it.message}") }
            loaded = true
        }
    }

    // ── Does the server have them? ──────────────────────────────────────

    /**
     * Asks the active server whether it holds smart playlists itself, and
     * leaves [onServer] saying so. Answered once per launch per server; the
     * calls that follow return that answer.
     *
     * A server that couldn't be asked — offline, timing out — isn't settled:
     * what was last settled stands for now, and the next call asks again. One
     * that answers "not me" is settled for good: a server doesn't grow an API
     * between two launches.
     */
    suspend fun detect(): Boolean {
        val source = SubsonicRepository.activeSource()
        if (source == null) {
            _onServer.value = false
            return false
        }
        val configId = source.config.id
        if (settledFor == configId) return _onServer.value == true
        // What the last launch settled, so there is an answer from the first
        // frame — and whose session the stored token is.
        if (_onServer.value == null) AppSettings.smartPlaylistsOnServer(configId)?.let { _onServer.value = it }
        if (account == null) account = AppSettings.nativeAccount(configId)
        ensureLoaded()
        SubsonicLibraryCache.ensureLoaded()
        // The smart playlists the cache remembers are better than none while
        // the server is being asked, and the only answer if it never is.
        if (_server.value.isEmpty()) publish(SubsonicLibraryCache.cachedSmartPlaylists())
        // One probe at a time: the Library, the tile and an open editor may
        // all be asking at once.
        return probeLock.withLock {
            if (settledFor == configId) return@withLock _onServer.value == true
            probe(source)
        }
    }

    private suspend fun probe(source: SubsonicSource): Boolean = withContext(Dispatchers.IO) {
        val configId = source.config.id
        val subsonic = source.client() ?: return@withContext settle(configId, false)
        // Asked of the server the Subsonic way first: only Navidrome has the
        // API, and there is no point signing in to one that hasn't.
        val type = runCatching { subsonic.ping().type.trim().lowercase() }.getOrNull()
        if (type == null) {
            TrackLog.d(TAG, "smart playlists: server not asked (${_onServer.value})")
            return@withContext _onServer.value == true
        }
        if (type != "navidrome") {
            TrackLog.d(TAG, "smart playlists: $type keeps none, they stay on this device")
            return@withContext settle(configId, false)
        }
        try {
            refresh(client(source, subsonic))
            TrackLog.d(TAG, "smart playlists: the server holds ${_server.value.size} of them")
            settle(configId, true)
        } catch (failure: NavidromeException) {
            if (failure.isTransient) {
                TrackLog.d(TAG, "smart playlists: server not asked — ${failure.message}")
                _onServer.value == true
            } else {
                TrackLog.d(TAG, "smart playlists: no API to keep them (${failure.kind}) — they stay on this device")
                settle(configId, false)
            }
        }
    }

    private fun settle(configId: String, value: Boolean): Boolean {
        _onServer.value = value
        settledFor = configId
        AppSettings.setSmartPlaylistsOnServer(configId, value)
        return value
    }

    /** Asks the server for its smart playlists again — what the Library does whenever it is opened. */
    suspend fun refresh() {
        val source = SubsonicRepository.activeSource() ?: return
        val subsonic = source.client() ?: return
        try {
            refresh(client(source, subsonic))
        } catch (failure: NavidromeException) {
            // What was last known stands: the Library still knows which
            // playlists are smart, and the next opening asks again.
            TrackLog.d(TAG, "smart playlists not refreshed: ${failure.message}")
        }
    }

    private suspend fun refresh(client: NavidromeClient) {
        val me = account
        val listed = client.playlists().filter { it.isSmart }
        publish(
            listed.map { row ->
                SmartPlaylistRecord(
                    id = row.id,
                    name = row.name,
                    comment = row.comment,
                    ownerId = row.ownerId,
                    ownerName = row.ownerName,
                    public = row.public,
                    path = row.path,
                    sync = row.sync,
                    songCount = row.songCount,
                    rules = row.rules,
                    evaluatedAt = row.evaluatedAt,
                    updatedAt = row.updatedAt,
                )
            },
        )
    }

    /** The server's list as known, by record — fresh or remembered — and the cache holding a copy. */
    private suspend fun publish(records: List<SmartPlaylistRecord>) {
        val me = account
        _server.value = records.associate { record ->
            record.id to Server(
                record = record,
                rules = runCatching { SmartRules.parse(record.rules) }.getOrNull(),
                editable = me != null && (me.second || record.ownerId == me.first),
            )
        }
        runCatching { SubsonicLibraryCache.storeSmartPlaylists(records) }
            .onFailure { TrackLog.w(TAG, "smart playlist cache not written: ${it.message}") }
    }

    /**
     * The server's own API for whoever else needs it, on the session kept
     * here. Null without a server, or with one known not to have it.
     */
    internal suspend fun nativeClient(): NavidromeClient? {
        val source = SubsonicRepository.activeSource() ?: return null
        if (AppSettings.smartPlaylistsOnServer(source.config.id) == false) return null
        return source.client()?.let { client(source, it) }
    }

    private fun client(source: SubsonicSource, subsonic: SubsonicClient): NavidromeClient {
        val configId = source.config.id
        return NavidromeClient(
            baseUrl = source.config.baseUrl,
            username = subsonic.username,
            password = subsonic.password,
            sessions = object : NavidromeSessionStore {
                override fun read(): String? = AppSettings.nativeSession(configId)
                override fun write(token: String?) = AppSettings.setNativeSession(configId, token)
            },
            onSignedIn = ::remember,
        )
    }

    private fun remember(login: NavidromeLogin) {
        account = login.userId to login.isAdmin
        SubsonicRepository.activeSource()?.let { AppSettings.setNativeAccount(it.config.id, login.userId, login.isAdmin) }
    }

    // ── What is where ───────────────────────────────────────────────────

    /** One of the server's smart playlists, as last known. */
    fun onServerOf(playlistId: String): Server? = _server.value[playlistId]

    /** Whether the active server answered for this one. */
    fun isOnServer(playlistId: String): Boolean = playlistId in _server.value

    fun isLocal(browseId: String): Boolean = browseId.startsWith(SubsonicSongs.LOCAL_SMART_PREFIX)

    /** The device's own playlist a browse id names, when it names one. */
    fun localOf(browseId: String): Local? {
        if (!isLocal(browseId)) return null
        val id = browseId.removePrefix(SubsonicSongs.LOCAL_SMART_PREFIX)
        return _local.value.firstOrNull { it.id == id }
    }

    // ── Writing ─────────────────────────────────────────────────────────

    /**
     * Creates a smart playlist on the server and answers it as stored. The
     * rules go exactly as written — [SmartRules]
     * produces the server's own format.
     */
    suspend fun createOnServer(
        name: String,
        comment: String,
        public: Boolean,
        rules: SmartRules,
    ): Server {
        val (source, subsonic) = active() ?: throw offline()
        val made = client(source, subsonic).createPlaylist(name, comment, public, rules.toJson())
        return remember(made)
    }

    /** Changes what [patch] names on the server, and answers the playlist as it stands. */
    suspend fun updateOnServer(playlistId: String, patch: PlaylistPatch): Server {
        val (source, subsonic) = active() ?: throw offline()
        val updated = client(source, subsonic).updatePlaylist(playlistId, patch)
        return remember(updated)
    }

    suspend fun deleteOnServer(playlistId: String) {
        val (source, subsonic) = active() ?: throw offline()
        client(source, subsonic).deletePlaylist(playlistId)
        publish(_server.value.values.filterNot { it.id == playlistId }.map { it.record })
    }

    /** Folds the server's answer for one playlist into what this app knows, and caches the lot. */
    private suspend fun remember(row: com.spacemusic.data.navidrome.NavidromePlaylist): Server {
        val record = SmartPlaylistRecord(
            id = row.id,
            name = row.name,
            comment = row.comment,
            ownerId = row.ownerId,
            ownerName = row.ownerName,
            public = row.public,
            path = row.path,
            sync = row.sync,
            songCount = row.songCount,
            rules = row.rules,
            evaluatedAt = row.evaluatedAt,
            updatedAt = row.updatedAt,
        )
        publish(_server.value.values.map { it.record }.filterNot { it.id == row.id } + record)
        return _server.value.getValue(row.id)
    }

    suspend fun createLocal(
        name: String,
        comment: String,
        rules: SmartRules,
    ): Local {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val made = Local(
            id = UUID.randomUUID().toString().replace("-", ""),
            name = name,
            comment = comment,
            rules = rules.toJson(),
            createdAt = now,
            updatedAt = now,
        )
        write(_local.value + made)
        return made
    }

    /** Rewrites the device's own playlist. A null [rules] leaves the rules as they are. */
    suspend fun updateLocal(id: String, name: String, comment: String, rules: SmartRules?): Local? {
        val existing = _local.value.firstOrNull { it.id == id } ?: return null
        val updated = existing.copy(
            name = name,
            comment = comment,
            rules = rules?.toJson() ?: existing.rules,
            updatedAt = System.currentTimeMillis(),
        )
        write(_local.value.map { if (it.id == id) updated else it })
        return updated
    }

    suspend fun deleteLocal(id: String): Boolean {
        val remaining = _local.value.filterNot { it.id == id }
        if (remaining.size == _local.value.size) return false
        write(remaining)
        return true
    }

    private suspend fun write(rows: List<Local>) = withContext(Dispatchers.IO) {
        _local.value = rows
        writeLock.withLock {
            runCatching { localFile.writeText(json.encodeToString(ListSerializer(Local.serializer()), rows)) }
                .onFailure { TrackLog.w(TAG, "device smart playlists not saved: ${it.message}") }
        }
    }

    // ── Working them out on this device ─────────────────────────────────

    /** The device's own playlist, evaluated against the synced library as it stands right now. */
    suspend fun songsOf(playlist: Local): List<SubsonicSong> {
        val rules = SmartRules.parse(playlist.rules) ?: return emptyList()
        return songsOf(rules)
    }

    /**
     * The tracks of the synced library that pass [rules], in their order. The
     * library as last synced — and the starred lists as last fetched, which
     * is where "loved" reads from.
     */
    suspend fun songsOf(rules: SmartRules): List<SubsonicSong> = withContext(Dispatchers.Default) {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        SmartPlaylistEvaluator.apply(
            rules,
            SubsonicLibraryCache.cachedSongs(),
            environment(),
        )
    }

    /**
     * How many tracks of the synced library pass [rules] — the figure the
     * editor shows as it is edited. Null when the rules name something the
     * device can't read: a guess would be worse than no figure.
     */
    suspend fun matching(rules: SmartRules): Int? {
        if (!rules.evaluableOnDevice()) return null
        return songsOf(rules).size
    }

    /** The library as the evaluator asks for it: every fact a rule can name, from where the cache keeps it. */
    private fun environment(): RuleEnvironment {
        val starred = SubsonicLibraryCache.cachedStarred().associateBy { it.id }
        val albums = SubsonicLibraryCache.cachedAlbums().associateBy { it.id }
        val lovedAlbums = SubsonicLibraryCache.cachedStarredAlbums().map { it.id }.toSet()
        val lovedArtists = SubsonicLibraryCache.cachedStarredArtists().map { it.id }.toSet()
        val referenced = HashMap<String, Set<String>>()
        return RuleEnvironment(
            loved = { it.id in starred },
            dateLoved = { starred[it.id]?.starred },
            albumOf = { albums[it] },
            albumLoved = { it.id in lovedAlbums },
            artistLoved = { it in lovedArtists },
            // Another playlist's tracks, as the sync copied them — read once per
            // playlist, not once per track that asks.
            playlistTracks = { id -> referenced.getOrPut(id) { SubsonicLibraryCache.songsOfPlaylist(id).mapTo(HashSet()) { row -> row.id } } },
        )
    }

    private suspend fun active(): Pair<SubsonicSource, SubsonicClient>? {
        val source = SubsonicRepository.activeSource() ?: return null
        return source to (SubsonicRepository.client() ?: return null)
    }

    private fun offline() = NavidromeException(NavidromeException.Kind.UNREACHABLE, "No server to save to")

    /** Whether every field [this] names is one the device can read — see [matching]. */
    private fun SmartRules.evaluableOnDevice(): Boolean {
        val conditions = ArrayList<RuleExpression.Condition>()
        fun walk(expression: RuleExpression) {
            when (expression) {
                is RuleExpression.Group -> expression.items.forEach(::walk)
                is RuleExpression.Condition -> conditions += expression
            }
        }
        walk(root)
        fun readable(field: String) =
            field.equals(RuleFields.RANDOM, ignoreCase = true) || RuleFields.of(field)?.onDevice == true
        return conditions.all { readable(it.field) } && effectiveSort.all { readable(it.field) }
    }
}
