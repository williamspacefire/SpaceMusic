package com.music.bitchord.data.subsonic

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Reports plays to the Subsonic server the tracks came from, so the
 * listener's own dashboard shows what BitChord is playing — the same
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
 * configured is read per call through
 * [SubsonicRepository.activeSource]'s registry — nothing here is held
 * between calls, so a source edited or disabled mid-listen takes effect on
 * the next report without this object noticing the change.
 */
object SubsonicScrobbler {

    private const val TAG = "BitChord"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * The `(serverId, trackId)` last announced as playing, so a pause and
     * resume of the same track does not re-announce it, and a stop reports
     * the right one even if the queue has already moved.
     */
    @Volatile
    private var announced: Pair<String, String>? = null

    /**
     * The now-playing announcement for a track that just became audible.
     *
     * Fire-and-forget: a report that fails costs nothing but a log line,
     * and holding a track open on it would be the tail wagging the dog.
     */
    fun onPlaying(song: Song) {
        val (serverId, trackId) = SubsonicSongs.parsePackedId(song.videoId) ?: return
        if (announced == serverId to trackId) return
        announced = serverId to trackId
        // Remembered as a recent play here, for the home feed's Recents.
        SubsonicRecents.note(song.videoId)
        scope.launch(TrackLog.about(song.videoId)) {
            runCatching { report(serverId, trackId, submission = false) }
                .onFailure { logIfWorthIt(it) }
        }
    }

    /**
     * The completed-listen report for the track that was playing.
     *
     * Called at the track change, so a skipped track counts too — the same
     * choice Last.fm's own scrobbler makes.
     */
    fun onStopped(song: Song) {
        val (serverId, trackId) = SubsonicSongs.parsePackedId(song.videoId) ?: return
        val previous = announced ?: return
        if (previous != serverId to trackId) return
        announced = null
        scope.launch(TrackLog.about(song.videoId)) {
            runCatching { report(serverId, trackId, submission = true) }
                .onFailure { logIfWorthIt(it) }
        }
    }

    private suspend fun report(serverId: String, trackId: String, submission: Boolean) {
        // The repository answers with the first *enabled* source, which is
        // not necessarily the one this track came from — so the client is
        // built for this track's own server, from the config it names.
        val config = com.music.bitchord.data.sources.SourceRegistry.config(serverId)
            ?.takeIf { it.kind == com.music.bitchord.data.sources.SourceKind.SUBSONIC && it.enabled }
            ?: return
        val password = com.music.bitchord.data.sources.SubsonicPasswords.of(serverId) ?: return
        SubsonicClient(
            baseUrl = config.baseUrl,
            username = config.username,
            password = password,
        ).scrobble(trackId, submission)
    }

    /** Nothing here is worth more than a line: a missed report is not a failure the listener sees. */
    private fun logIfWorthIt(failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) return
        TrackLog.w(TAG, "scrobble to Subsonic failed: ${failure.message}")
    }
}
