package com.spacemusic.data.sources

import com.spacemusic.auth.AuthStore
import com.spacemusic.data.TrackLog
import com.spacemusic.data.model.Song
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "SpaceMusic"
/** What the server transcodes to under a ceiling — see [SubsonicClient.TRANSCODE_FORMAT]. */
private val TRANSCODED_CODEC get() = com.spacemusic.data.subsonic.TRANSCODE_FORMAT

/**
 * The user's own Subsonic-compatible server, as the source system sees it.
 *
 * This is the one source that is a *library* rather than a catalogue: the
 * rows it returns are the user's own files, and [search] therefore means
 * "what does my library hold", not "find me anything with this title". That
 * is why the source consults the server's [SubsonicClient.search], which
 * matches title, artist and album — the closest thing the API has to the
 * catalogue match every other source does.
 *
 * Credentials: the URL and username ride on the [SourceConfig], which is
 * persisted in the encrypted sources store; the password is read from
 * [AuthStore.subsonicPassword] at every use rather than held, so editing
 * the password on the sources screen takes effect on the next request
 * without rebuilding the source.
 *
 * Stream requests are honoured by the API's own transcoding: a
 * [StreamRequest.Capped] asks for `maxBitRate` at the requested rate, and
 * anything lossless asks for the file as stored, which on a server like
 * Navidrome is the bit-exact FLAC. The returned [SourceStream] describes
 * the format the *stored* file has — what the ceiling decides to actually
 * serve is the server's answer, and the player's own format readout shows
 * what arrived.
 */
class SubsonicSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.SUBSONIC
    override val displayName: String get() = config.displayName

    /**
     * The client for this server. Rebuilt on demand, and only after the
     * health check confirmed the credentials — so a source whose server is
     * down is not left holding a client that would keep being asked.
     *
     * Held behind a mutex because [health] is called from the sources screen
     * on every row render while [search] and [stream] come from playback,
     * and the first of those to arrive must be the one that builds it.
     */
    private var builtClient: SubsonicClient? = null
    private val clientLock = Mutex()

    /** The password from the encrypted store, as [SourceRegistry] published it. */
    private val password: String
        get() = SubsonicPasswords.of(config.id).orEmpty()

    /**
     * The authenticated client, or null when the config doesn't hold a
     * complete server. Kept once built so the artwork URLs baked into
     * returned rows keep naming the same connection.
     */
    suspend fun client(): SubsonicClient? = clientLock.withLock {
        if (!config.isComplete) return null
        builtClient?.let { return it }
        val fresh = SubsonicClient(
            baseUrl = config.baseUrl,
            username = config.username,
            password = password,
        )
        builtClient = fresh
        fresh
    }

    /**
     * Ping as the health probe, because it exercises exactly what every
     * other call needs: the address, the TLS, and the credentials. A wrong
     * password is the API's own error 40 and reads as [SourceHealth.Rejected]
     * — worth surfacing differently from a server that is simply down,
     * because a rejected credential will not fix itself by waiting.
     */
    override suspend fun health(): SourceHealth {
        val client = client() ?: return SourceHealth.Rejected("Server address or username is missing")
        return try {
            val info = client.ping()
            val server = info.type.ifBlank { "Subsonic" }
            val version = info.version.ifBlank { "unknown version" }
            SourceHealth.Ok("$server $version")
        } catch (failure: com.spacemusic.data.subsonic.SubsonicException) {
            if (failure.isAuthFailure) {
                SourceHealth.Rejected(failure.message ?: "Wrong username or password")
            } else {
                SourceHealth.Unreachable(failure.message ?: "Couldn't reach the server")
            }
        } catch (failure: Exception) {
            SourceHealth.Unreachable(failure.message ?: "Couldn't reach the server")
        }
    }

    /**
     * The library's own search, as rows the player can queue.
     *
     * [target] is honoured when given: the API has no title/artist split, so
     * the target's query form is searched the same way the plain query is,
     * and rows that don't match are dropped by the resolver's own ranking.
     */
    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> {
        if (query.isBlank()) return emptyList()
        val client = client() ?: return emptyList()
        return try {
            val asked = target?.let { TrackMatcher.queries(it).firstOrNull() } ?: query
            val results = client.search(asked.ifBlank { query }, songCount = limit)
            results.song.map { row -> SubsonicSongs.songOf(row, config.id, client) }
        } catch (failure: Exception) {
            TrackLog.w(TAG, "Subsonic search failed on ${config.displayName}: ${failure.message}")
            emptyList()
        }
    }

    /**
     * The stream URL for one of this server's own track ids.
     *
     * The URL carries the credentials in its query (the API has no header
     * auth), minted per call, so a cached URL is not replayable forever —
     * the salt is random each time and the token hashes it with the
     * password, but the password itself is never in the URL.
     *
     * [request] decides the ceiling: a Capped request asks the server to
     * transcode at that rate, and everything else asks for the file as
     * stored.
     */
    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        stream(trackId, request, known = null)

    /**
     * [stream], described from [known] — the track's row as the library sync
     * holds it — instead of asking the server for it first. For downloads,
     * which read the format off the file itself and ask for hundreds in a row,
     * and for a network handover, whose next request is the audio or nothing.
     *
     * [offsetSec] begins a transcode part-way — see [SubsonicClient.streamUrl].
     */
    suspend fun stream(
        trackId: String,
        request: StreamRequest,
        known: SubsonicSong?,
        offsetSec: Long? = null,
    ): SourceStream? {
        val client = client() ?: return null
        val maxKbps = when (request) {
            is StreamRequest.Capped -> request.maxKbps
            else -> null
        }
        // The row's own declared format, for the picker's ranking — read
        // fresh so a file the library re-scanned is described as it now is.
        val row = known ?: runCatching { client.call("getSong.view", listOf("id" to trackId)).song }
            .getOrNull()
        val stream = try {
            val url = client.streamUrl(trackId, maxKbps, offsetSec = offsetSec)
            // What the server will serve, not only what it holds: under a
            // ceiling a file thicker than it is transcoded, and describing
            // that stream as the stored FLAC had the picker and the readout
            // believe a lossless file was playing.
            val stored = row?.let(SubsonicSongs::streamFormatOf)
                ?: com.spacemusic.data.sources.StreamFormat()
            val transcoded = maxKbps != null && (row?.bitRate ?: 0) > maxKbps
            SourceStream(
                url = url,
                format = if (transcoded) {
                    stored.copy(
                        codec = TRANSCODED_CODEC,
                        kbps = maxKbps,
                        bitDepth = null,
                        sampleRateHz = null,
                        kbpsInferred = true,
                    )
                } else {
                    stored
                },
                durationSec = row?.duration?.takeIf { it > 0 },
            )
        } catch (failure: Exception) {
            TrackLog.w(TAG, "Subsonic stream failed for $trackId: ${failure.message}")
            null
        }
        if (stream != null) {
            TrackLog.d(
                TAG,
                "server stream for $trackId: asked ${maxKbps?.let { "up to $it kbps" } ?: "for the file as stored" }" +
                    " -> ${stream.format.codec} ${stream.format.kbps} kbps",
            )
        }
        return stream
    }

    /** The row behind one track id, for the queue's own metadata read. */
    suspend fun songOf(trackId: String): Song? {
        val client = client() ?: return null
        val row = runCatching {
            client.call("getSong.view", listOf("id" to trackId)).song
        }.getOrNull() ?: return null
        return SubsonicSongs.songOf(row, config.id, client)
    }
}
