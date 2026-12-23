package com.spacemusic.playback

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AudioQuality
import com.spacemusic.data.sources.SourceKind
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.sources.SourceResolver
import com.spacemusic.data.sources.StreamRequest
import com.spacemusic.data.sources.SubsonicSource
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Transcodes that begin part-way into a track.
 *
 * What the server transcodes comes down a pipe: it has no length and cannot be
 * opened in the middle, so a stream wanted from the fourth minute on used to
 * mean fetching the three before it first. A server with OpenSubsonic's
 * `transcodeOffset` (Navidrome among them) starts the transcode itself at a
 * given second, and that is what a network handover asks for: the lesser
 * rendition from where the old network's buffer stops, and nothing before.
 *
 * The offset rides the playback URI ([SourceResolver.OFFSET_PARAM]) because
 * three places need the same answer — the request, the timestamps (the stream
 * counts from zero; see [OffsetMediaPeriod]) and the cache, which must never
 * hold half a track as though it were one.
 */
@UnstableApi
object TranscodeOffset {

    private var prefs: SharedPreferences? = null

    /** Tracks whose server answered an offset with something that was not one. */
    private val refused = ConcurrentHashMap.newKeySet<String>()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("transcode_offset", Context.MODE_PRIVATE)
    }

    private fun supported(configId: String): Boolean = prefs?.getBoolean(configId, false) == true

    /**
     * Asks the servers not yet known to support an offset whether they do.
     * Remembered for good: the moment it is needed is the moment a network
     * has just changed, which is no time to be asking.
     */
    suspend fun probe() {
        val store = prefs ?: return
        SourceRegistry.activeForPlayback().filterIsInstance<SubsonicSource>().forEach { source ->
            if (supported(source.configId)) return@forEach
            runCatching {
                val found = source.client()?.extensions().orEmpty()
                if (EXTENSION in found) store.edit().putBoolean(source.configId, true).apply()
                TrackLog.d("SpaceMusic", "server transcodes from an offset: ${EXTENSION in found}")
            }
        }
    }

    /**
     * [uri] as [rendition], starting no later than [atMs] — or the whole
     * rendition, where the server cannot start one part-way or this phone
     * already holds all of it.
     */
    fun rendition(uri: Uri, rendition: AudioQuality, atMs: Long): Uri {
        val whole = SourceResolver.withRendition(uri, rendition)
        val seconds = atMs / 1_000L
        if (seconds < 1L) return whole
        val configId = uri.getQueryParameter("s") ?: return whole
        val trackId = uri.getQueryParameter("t") ?: return whole
        if (SourceRegistry.config(configId)?.kind != SourceKind.SUBSONIC) return whole
        if (!supported(configId) || trackId in refused) return whole
        val ceiling = (SourceResolver.requestForLibrary(rendition) as? StreamRequest.Capped)?.maxKbps ?: return whole
        val stored = runCatching { SubsonicLibraryCache.songById(trackId)?.bitRate }.getOrNull()
        if (!isTranscoded(stored, ceiling)) return whole
        if (AudioCache.hasCompleteEntry(AudioCache.cacheKeyOf(whole))) return whole
        return SourceResolver.withOffset(whole, seconds)
    }

    /** Whether [configId]'s server can start its transcode of [trackId] under [ceilingKbps] part-way in. */
    fun startsPartWay(configId: String, trackId: String, ceilingKbps: Int): Boolean =
        supported(configId) && trackId !in refused &&
            isTranscoded(runCatching { SubsonicLibraryCache.songById(trackId)?.bitRate }.getOrNull(), ceilingKbps)

    /**
     * Whether a file of [storedKbps] is certain to be transcoded under
     * [ceilingKbps]. One that fits is sent as stored, from its first byte,
     * whatever offset was asked for; one nobody measured might be.
     */
    internal fun isTranscoded(storedKbps: Int?, ceilingKbps: Int): Boolean =
        storedKbps != null && storedKbps > ceilingKbps

    /**
     * Whether [contentType] is what a transcode of a [suffix] file comes back
     * as, rather than the file itself.
     */
    internal fun isTranscode(contentType: String?, suffix: String?): Boolean {
        val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return true
        if (listOf("flac", "wav", "wave", "aiff", "alac", "dsd", "dsf").any { it in type }) return false
        return when (suffix?.lowercase()) {
            "mp3" -> type != "audio/mpeg" && type != "audio/mp3"
            "m4a", "mp4", "m4b" -> "mp4" !in type && "m4a" !in type
            "ogg", "oga" -> "ogg" !in type
            else -> true
        }
    }

    private const val EXTENSION = "transcodeOffset"

    /**
     * Refuses a stream that was asked to start part-way and is the stored file
     * instead. Played, it would be the start of the song in the middle of it.
     */
    class Guard(private val upstream: DataSource) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            val length = upstream.open(dataSpec)
            val uri = dataSpec.uri
            if (!uri.isHierarchical || uri.getQueryParameter("timeOffset") == null) return length
            val trackId = uri.getQueryParameter("id") ?: return length
            val type = upstream.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value?.firstOrNull()
            if (!isTranscode(type, SubsonicLibraryCache.songById(trackId)?.suffix)) {
                refused += trackId
                runCatching { upstream.close() }
                throw IOException("Asked for a transcode from an offset and got $type")
            }
            return length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)
        override fun getUri(): Uri? = upstream.uri
        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
        override fun close() = upstream.close()

        class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
            override fun createDataSource(): DataSource = Guard(upstream.createDataSource())
        }
    }
}

/** How far into its track the stream of [uri] begins, in µs. */
internal fun streamOffsetUs(uri: Uri): Long =
    (SourceResolver.offsetOf(uri) ?: 0L) * C.MICROS_PER_SECOND
