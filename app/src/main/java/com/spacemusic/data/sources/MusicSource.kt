package com.spacemusic.data.sources

import com.spacemusic.data.model.Song
import java.util.Locale

/**
 * A URL the player can open, and what is expected to come back out of it.
 *
 * [headers] travel with the fetch because some sources bind the stream URL to
 * the request that asks for it. Sources that don't care leave it empty.
 */
data class SourceStream(
    val url: String,
    val format: StreamFormat = StreamFormat(),
    val headers: Map<String, String> = emptyMap(),
    /** How long the server says this recording is, when it says. */
    val durationSec: Int? = null,
    /**
     * Which [MusicSource.configId] this came from, when the caller knows.
     *
     * Set by [SourceResolver] once a source has actually answered — never by a
     * source itself, since it has no reason to know its own id.
     */
    val sourceConfigId: String? = null,
)

/**
 * How much of the stream the caller is willing to pay for.
 *
 * Not a quality *setting* — the setting lives in
 * [AppSettings][com.spacemusic.data.settings.AppSettings] and is turned
 * into one of these per request, because the answer depends on the connection
 * in hand at the moment a track starts, not on what was chosen in Settings
 * an hour ago on a different network.
 */
sealed interface StreamRequest {
    /** The file as the server keeps it, whatever it costs. */
    data object Lossless : StreamRequest

    /** A transcode at or below [maxKbps]. What a metered connection asks for. */
    data class Capped(val maxKbps: Int) : StreamRequest
}

/**
 * Whether a source is reachable and usable, asked before it is trusted with a
 * track.
 *
 * The distinction between [Unreachable] and [Rejected] is the whole point:
 * a server that is down is worth retrying and worth leaving enabled, and one
 * that refused the credentials is neither. Both look identical at the call
 * site otherwise, and a sources screen that renders them the same way sends
 * people to re-type a password that was never wrong.
 */
sealed interface SourceHealth {
    data class Ok(val detail: String? = null) : SourceHealth
    data class Unreachable(val reason: String) : SourceHealth
    data class Rejected(val reason: String) : SourceHealth

    val isOk: Boolean get() = this is Ok
}

/**
 * One place tracks can come from: a server of the listener's.
 *
 * Deliberately small: a source is asked to search its own library and to turn
 * one of its own track ids into something openable. What the screens browse is
 * asked of the server's own client.
 *
 * Implementations are constructed by [SourceRegistry] from a stored
 * [SourceConfig] and are expected to be cheap to build and safe to hold: no
 * connections are opened until something is actually asked for.
 *
 * All three methods run on IO and may throw; [SourceResolver] and the sources
 * screen are the only callers, and both treat a throw as "this one didn't
 * work" rather than letting it reach the user as a crash.
 */
interface MusicSource {

    /** The stored config this was built from. */
    val config: SourceConfig

    /** The configured instance this was built from — unique across the registry. */
    val configId: String get() = config.id

    val kind: SourceKind get() = config.kind

    /** What the user named it, falling back to the server's own hostname. */
    val displayName: String get() = config.displayName

    /** Reachability and credentials, for the sources screen. */
    suspend fun health(): SourceHealth

    /**
     * Tracks matching [target], as [Song]s already tagged with this source's id
     * so that playing one comes back here — see [SourceRegistry.trackUri].
     */
    suspend fun search(target: TrackMatcher.Target, limit: Int = 25): List<Song>

    /**
     * @param trackId this source's own id for the track, as issued by [search].
     * @return an openable stream, or null when this source turns out not to
     *   have the track after all — which is a miss, not an error.
     */
    suspend fun stream(trackId: String, request: StreamRequest): SourceStream?
}
