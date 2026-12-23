package com.spacemusic.data.subsonic

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.spacemusic.data.TrackLog
import com.spacemusic.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Reports plays to the Subsonic server the tracks came from, so the
 * listener's own dashboard shows what SpaceMusic is playing — the same
 * relationship the Last.fm and ListenBrainz integrations have with *their*
 * dashboards.
 *
 * The API's one verb is `scrobble.view`, with a `submission` flag that is
 * the whole contract: `false` says "this is playing right now" (the
 * server's now-playing list, replaced when the track ends) and `true` says
 * "this was played" (the play count). Sending only the second is exactly
 * how a listener watches their own dashboard stay blank while their music
 * plays, which is the bug this exists to fix.
 *
 * Only tracks that came *from* a configured server are reported: a YouTube
 * id or a local file has no id on that server to name. Which servers are
 * configured is read per call through the registry — nothing here is held
 * between calls, so a source edited or disabled mid-listen takes effect on
 * the next report without this object noticing the change.
 *
 * ## Cache plays count, and offline plays are not lost
 *
 * A report is about the *listen*, not the transfer: a track played from
 * this device's cache or a download is reported exactly like a streamed
 * one. And a submission made with no connection is kept on the device —
 * newest report first — and sent when the network comes back: on the next
 * successful report, on the next launch, and the moment Android announces
 * a usable network. Now-playing announcements are not queued; they describe
 * a moment that has passed.
 */
object SubsonicScrobbler {

    private const val TAG = "SpaceMusic"

    private const val PENDING_MAX_ROWS = 500
    private const val PENDING_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var prefs: SharedPreferences
    private lateinit var dir: java.io.File
    private val json = Json
    private val queueLock = Mutex()

    /**
     * The `(serverId, trackId)` last announced as playing, so a pause and
     * resume of the same track does not re-announce it, and a stop reports
     * the right one even if the queue has already moved.
     */
    @Volatile
    private var announced: Pair<String, String>? = null

    /** One kept submission: which server, which track, when it was played. */
    @Serializable
    private data class Pending(val serverId: String, val trackId: String, val at: Long)

    private val pendingFile: java.io.File
        get() = java.io.File(dir, "pending-scrobbles.json")

    /** Called once from the app's startup, before any playback can report. */
    fun init(context: Context) {
        prefs = context.getSharedPreferences("spacemusic_scrobbles", Context.MODE_PRIVATE)
        dir = java.io.File(context.filesDir, "scrobbles").apply { mkdirs() }
        scope.launch { flush() }
        // The moment Android says a usable network is up is the moment the
        // backlog goes — no waiting for the next played track.
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        scope.launch { flush() }
                    }
                },
            )
        }.onFailure { TrackLog.d(TAG, "connectivity callback unavailable: ${it.message}") }
    }

    private fun pending(): List<Pending> = runCatching {
        if (!pendingFile.exists()) return emptyList()
        json.decodeFromString(ListSerializer(Pending.serializer()), pendingFile.readText())
    }.getOrDefault(emptyList())

    private fun storePending(rows: List<Pending>) {
        runCatching {
            if (rows.isEmpty()) pendingFile.delete()
            else pendingFile.writeText(json.encodeToString(ListSerializer(Pending.serializer()), rows))
        }
    }

    /**
     * The now-playing announcement for a track that just became audible.
     *
     * Fire-and-forget: a report that fails costs nothing but a log line,
     * and holding a track open on it would be the tail wagging the dog.
     * (Now-playing is a moment; only completed listens are worth queueing.)
     *
     * Recents are not written here. This runs on every media-item transition —
     * including the launch-time restore of the queue, which would head the
     * list with whatever was paused days ago and never sounded again. The
     * note is taken where the track is actually heard, at
     * [com.spacemusic.playback.PlaybackService]'s audible hook.
     */
    fun onPlaying(song: Song) {
        val (serverId, trackId) = SubsonicSongs.parsePackedId(song.videoId) ?: return
        if (announced == serverId to trackId) return
        announced = serverId to trackId
        scope.launch(TrackLog.about(song.videoId)) {
            runCatching { report(serverId, trackId, submission = false) }
                .onFailure { logIfWorthIt(it) }
        }
    }

    /**
     * The completed-listen report for the track that was playing.
     *
     * Called at every track change, with [played] saying whether the track was
     * listened to — the rule the Replay counts plays by. A skipped track is not
     * reported: the server would add it to the play count, date it as the last
     * thing played and pass it on to Last.fm, and everything built on those
     * would take what was turned down for a favourite. A report that cannot leave —
     * the server down, the phone offline — is kept on the device and sent
     * when the network returns; see [flush].
     */
    fun onStopped(song: Song, played: Boolean) {
        val (serverId, trackId) = SubsonicSongs.parsePackedId(song.videoId) ?: return
        val previous = announced ?: return
        if (previous != serverId to trackId) return
        announced = null
        if (!played) return
        val now = System.currentTimeMillis()
        scope.launch(TrackLog.about(song.videoId)) {
            runCatching { report(serverId, trackId, submission = true, at = now) }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    logIfWorthIt(it)
                    keep(serverId, trackId, now)
                }
        }
    }

    /** Files a report away on the device, newest first, until it can be sent. */
    private suspend fun keep(serverId: String, trackId: String, now: Long) = queueLock.withLock {
        // The same listen reported twice (a retry that also failed) stays one
        // row; a report a month unsent is a stale backlog and is dropped.
        val rows = pending().filter { it.at >= now - PENDING_MAX_AGE_MS }
        if (rows.any { it.serverId == serverId && it.trackId == trackId }) return@withLock
        storePending(listOf(Pending(serverId, trackId, now)) + rows.take(PENDING_MAX_ROWS - 1))
        TrackLog.d(TAG, "scrobble of " + trackId + " kept on device for later (" + (rows.size + 1) + " pending)")
    }

    /**
     * Sends everything kept on the device, oldest report first, stopping at
     * the first failure so the order of plays is preserved for the rest.
     * Asked at startup, after every successful report, and whenever Android
     * announces a network.
     */
    suspend fun flush() = queueLock.withLock {
        val rows = pending()
        if (rows.isEmpty()) return@withLock
        var sent = 0
        for (row in rows.reversed()) {
            runCatching { report(row.serverId, row.trackId, submission = true, at = row.at) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .onFailure {
                    TrackLog.d(TAG, "flush stopped at ${row.trackId}: ${it.message}")
                    return@withLock
                }
                .onSuccess { sent++ }
        }
        storePending(emptyList())
        TrackLog.d(TAG, "flushed $sent scrobble(s) kept on device")
    }

    private suspend fun report(serverId: String, trackId: String, submission: Boolean, at: Long? = null) {
        // The repository answers with the first *enabled* source, which is
        // not necessarily the one this track came from — so the client is
        // built for this track's own server, from the config it names.
        val config = com.spacemusic.data.sources.SourceRegistry.config(serverId)
            ?.takeIf { it.kind == com.spacemusic.data.sources.SourceKind.SUBSONIC && it.enabled }
            ?: throw IllegalStateException("server $serverId not configured")
        val password = com.spacemusic.data.sources.SubsonicPasswords.of(serverId)
            ?: throw IllegalStateException("no password for $serverId")
        SubsonicClient(
            baseUrl = config.baseUrl,
            username = config.username,
            password = password,
        ).scrobble(trackId, submission, at)
    }

    /** Nothing here is worth more than a line: a missed report is not a failure the listener sees. */
    private fun logIfWorthIt(failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) return
        TrackLog.w(TAG, "scrobble to Subsonic failed: ${failure.message}")
    }
}
