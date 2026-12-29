package com.spacemusic.data.sources

import android.net.Uri
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.AudioQuality
import kotlinx.coroutines.CancellationException

/**
 * Turns a queued track into an openable stream.
 *
 * **The quality question is answered once**, here, from the connection in hand
 * and the listener's ceiling for it — see [requestForLibrary]. A source is told
 * what to serve; it doesn't re-derive it.
 *
 * A track is the server's it came from. Only one that names a server this
 * phone doesn't have — a row a Listen Together guest queued off their own — is
 * looked for by name, among the listener's own; see [TrackMatcher].
 */
object SourceResolver {

    private const val TAG = "SpaceMusic"

    /**
     * What a server is asked for at a rung of the ceiling, for a stream or for
     * a file being kept.
     *
     * A Subsonic server transcodes, so every rung is a request it can answer:
     * the ceiling becomes `maxBitRate`, and a file already thinner than that is
     * played as stored. Lossless alone asks for the file as it is.
     */
    internal fun requestForLibrary(ceiling: AudioQuality): StreamRequest =
        if (ceiling == AudioQuality.LOSSLESS) StreamRequest.Lossless else StreamRequest.Capped(ceiling.maxKbps)

    /**
     * @param uri a `spacemusic://source?...` URI as built by [SourceRegistry.trackUri].
     * @param held the rendition a library track's cache entry already holds,
     *   when the caller knows of one. Re-opens of a track — a seek, a retry
     *   after the network dropped — must keep resolving to the encoding the
     *   entry was started with, or the entry ends up holding two files. A
     *   rendition the URI itself names still wins: see [withRendition].
     * @return the stream, or null when nothing enabled could serve the track.
     */
    suspend fun resolve(uri: Uri, held: AudioQuality? = null): SourceStream? {
        val configId = uri.getQueryParameter("s") ?: return null
        val trackId = uri.getQueryParameter("t") ?: return null
        val active = SourceRegistry.active()
        // A rendition the URI names outranks whatever the caller holds: it is
        // the handover's continuation, filling an entry of its own.
        val named = uri.getQueryParameter(RENDITION_PARAM)?.toIntOrNull()?.takeIf { it > 0 }
        // A track whose cache entry is already part-filled keeps the rendition
        // that entry holds, whatever the ceiling is doing: a re-open into
        // another encoding splices two files under one key.
        val quality = uri.getQueryParameter(RENDITION_QUALITY_PARAM)?.let(::qualityNamed)
            ?: held
            ?: AppSettings.effectiveAudioQuality
        val request = named?.let { StreamRequest.Capped(it) } ?: requestForLibrary(quality)

        // Off the enabled list alone, so that a server switched off is off for
        // what was queued from it earlier too.
        val own = active.firstOrNull { it.configId == configId }
            ?: return matched(active, targetIn(uri), request)
        val offsetSec = offsetOf(uri)
        // A rendition the URI names is one a network change is waiting on. The
        // library already knows the row, and asking the server for it first is
        // a round trip before the audio.
        val known = if (named != null) SubsonicLibraryCache.songById(trackId) else null
        return attempt(own) {
            if (own is SubsonicSource) own.stream(trackId, request, known, offsetSec) else own.stream(trackId, request)
        }?.copy(sourceConfigId = own.configId)
    }

    /**
     * The first of [sources] to hold the recording in [target], for a track
     * that came from a server this phone doesn't have.
     *
     * Each query the matcher offers is tried in turn, because the first one
     * failing is often the library disagreeing about how a track is *filed*,
     * not about whether it holds it.
     */
    internal suspend fun matched(
        sources: List<MusicSource>,
        target: TrackMatcher.Target,
        request: StreamRequest,
    ): SourceStream? {
        if (target.title.isBlank()) return null
        for (source in sources) {
            val rows = attempt(source) { source.search(target, limit = MATCH_CANDIDATES) } ?: continue
            val row = TrackMatcher.best(rows, target) ?: continue
            val trackId = SourceRegistry.parseTrackKey(row.videoId)?.second ?: row.videoId
            val stream = attempt(source) { source.stream(trackId, request) } ?: continue
            TrackLog.d(TAG, "'${target.title}' is from another server; ${source.displayName} has it too")
            return stream.copy(sourceConfigId = source.configId)
        }
        return null
    }

    /**
     * The rendition a playback URI names, or null when it leaves the choice to
     * the ceiling in force. See [RENDITION_PARAM] and [RENDITION_QUALITY_PARAM].
     */
    fun renditionOf(uri: Uri): AudioQuality? =
        uri.getQueryParameter(RENDITION_QUALITY_PARAM)?.let(::qualityNamed)
            ?: uri.getQueryParameter(RENDITION_PARAM)?.toIntOrNull()?.let { kbps ->
                AudioQuality.entries.firstOrNull { it.maxKbps == kbps }
            }

    private fun qualityNamed(name: String): AudioQuality? = AudioQuality.entries.firstOrNull { it.name == name }

    /**
     * [uri] carrying exactly one rendition — [quality]'s — whatever it carried
     * before: the parameter a handover stamps on the continuation it queues,
     * so the continuation resolves to the bytes the new network should carry
     * and to its own cache entry (see [AudioCache]'s key).
     */
    fun withRendition(uri: Uri, quality: AudioQuality): Uri {
        val builder = withoutRendition(uri).buildUpon()
        return when (quality) {
            AudioQuality.LOSSLESS -> builder.appendQueryParameter(RENDITION_QUALITY_PARAM, quality.name)
            else -> builder.appendQueryParameter(RENDITION_PARAM, quality.maxKbps.toString())
        }.build()
    }

    /** [uri] as it was queued: no rendition named, and no offset. */
    fun withoutRendition(uri: Uri): Uri {
        val builder = uri.buildUpon().clearQuery()
        uri.queryParameterNames
            .filterNot { it == RENDITION_PARAM || it == RENDITION_QUALITY_PARAM || it == OFFSET_PARAM }
            .forEach { name -> uri.getQueryParameters(name).forEach { builder.appendQueryParameter(name, it) } }
        return builder.build()
    }

    /** [uri], its stream beginning [seconds] into the track. */
    fun withOffset(uri: Uri, seconds: Long): Uri =
        uri.buildUpon().appendQueryParameter(OFFSET_PARAM, seconds.toString()).build()

    /** The second of the track [uri]'s stream begins at, or null for one that begins at its start. */
    fun offsetOf(uri: Uri): Long? =
        if (uri.authority != "source") null else uri.getQueryParameter(OFFSET_PARAM)?.toLongOrNull()?.takeIf { it > 0 }

    /**
     * The rung a stream measuring [kbps] falls on, or null for nothing
     * measured. A track the cache holds whole made no request that
     * [renditionOf] could read; the decoder's format can still say which rung
     * its bytes are.
     */
    fun libraryRenditionOf(kbps: Int): AudioQuality? =
        if (kbps <= 0) null else AudioQuality.entries.firstOrNull { it != AudioQuality.LOSSLESS && kbps <= it.maxKbps } ?: AudioQuality.HIGH

    /**
     * `&r=` on a playback URI: the rendition, in kbps, the stream must be
     * served as. A network handover stamps it on the continuation it queues
     * behind a playing track — the capped rendition loads under its own cache
     * key ([AudioCache]'s key splits on the same parameter) and resolves to
     * exactly those bytes. [RENDITION_QUALITY_PARAM] is its twin for the
     * lossless rendition, which has no kbps to name. See [withRendition].
     */
    const val RENDITION_PARAM = "r"

    /** `&rq=` on a playback URI: the rendition by name — see [RENDITION_PARAM]. */
    const val RENDITION_QUALITY_PARAM = "rq"

    /** `&o=` on a playback URI: the second of the track its stream begins at — see `TranscodeOffset`. */
    const val OFFSET_PARAM = "o"

    /** The stream to save a track as a file of [quality], or null when its server can't serve it now. */
    suspend fun forDownload(configId: String, trackId: String, quality: AudioQuality): SourceStream? {
        val source = SourceRegistry.active().firstOrNull { it.configId == configId } ?: return null
        val request = requestForLibrary(quality)
        return attempt(source) {
            if (source is SubsonicSource) {
                source.stream(trackId, request, known = SubsonicLibraryCache.songById(trackId))
            } else {
                source.stream(trackId, request)
            }
        }?.copy(sourceConfigId = source.configId)
    }

    /**
     * The recording a playback URI describes, for finding it on another server.
     *
     * Title, artist and runtime ride in the URI because they are what a match
     * is made on, and the resolver runs on ExoPlayer's loader thread with
     * nothing but a DataSpec in hand — see
     * [toMediaItem][com.spacemusic.playback.toMediaItem].
     */
    private fun targetIn(uri: Uri) = TrackMatcher.Target(
        title = uri.getQueryParameter("n").orEmpty(),
        artist = uri.getQueryParameter("a").orEmpty(),
        durationSec = uri.getQueryParameter("d")?.toIntOrNull(),
        album = uri.getQueryParameter("l"),
        isExplicit = uri.getQueryParameter("e")?.let { it == "1" },
    )

    /**
     * Runs [block], turning any failure into null and a log line: a server
     * that throws must cost the caller an answer, not a crash. Cancellation is
     * re-thrown: that is the caller giving up.
     */
    private suspend fun <T> attempt(source: MusicSource, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TrackLog.w(TAG, "${source.displayName} failed: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    /** How many of a server's answers are worth weighing. */
    private const val MATCH_CANDIDATES = 15
}
