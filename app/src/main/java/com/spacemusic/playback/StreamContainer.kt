package com.spacemusic.playback

import androidx.media3.common.MimeTypes
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale

/**
 * Whether the URL serving a track points at audio or at an index of it.
 *
 * A stream URL is whatever its server feels like serving, and that is not
 * always a file: it can be an MPEG-DASH or an HLS manifest. Media3 plays both perfectly well, through `DashMediaSource` and
 * `HlsMediaSource`. What it will not do is work out which of those to build
 * after the fact: `DefaultMediaSourceFactory` chooses off the [MediaItem]
 * before a byte is fetched, and this app's playback URIs are
 * `spacemusic://source?…`. That carries no extension to infer from, so the
 * choice defaults to a progressive source — and
 * a progressive source handed a manifest fails on the only error it can raise:
 * it offers the XML to every extractor it has and none of them can sniff it.
 *
 * ```
 *   15:11:54  playback failed for Lx4gPURH35g at 0ms (ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
 *             None of the available extractors (FlvExtractor, FlacExtractor, …) could read the stream
 *             sniff failures: [NoDeclaredBrand, NoDeclaredBrand]
 * ```
 *
 * That URL was not broken, which is the whole reason this exists: the failure
 * above was read as a dead stream instead of as an undeclared manifest, and
 * the track was written off for the session.
 *
 * So the question "what is on the end of this URL" gets one answer, asked
 * where an item is (re)built and where a track that failed is put back on its
 * feet.
 *
 * Judged on the extension, deliberately, and not on what the server said the
 * codec was: `format: "flac"` describes the audio inside and says nothing about
 * the envelope the URL points at.
 */
object StreamContainer {

    /**
     * Gives a manifest retry a different playback URI from the progressive
     * item it replaces.
     *
     * Media3's [androidx.media3.exoplayer.source.ProgressiveMediaSource]
     * accepts an updated [androidx.media3.common.MediaItem] in place when its
     * URI, image duration and custom cache key are unchanged. MIME type is not
     * part of that decision. Consequently, replacing an item with the same URI
     * plus `application/dash+xml` only updates the old progressive source; it
     * does not send the item back through `DefaultMediaSourceFactory` to build
     * a DASH source.
     *
     * The marker changes only the app's virtual `spacemusic://` URI. The resolver
     * ignores it, and [AudioCache] keys source tracks from `s`/`t`, so it
     * neither changes the real stream selected nor invents another cache
     * rendition. Its sole job is to make Media3 construct the correctly typed
     * source.
     *
     * Kept as a string operation so this rule remains testable on the plain JVM
     * without Android's `Uri` implementation.
     */
    fun markedForManifestReopen(uri: String, mime: String): String {
        val transport = when (mime) {
            MimeTypes.APPLICATION_MPD -> "dash"
            MimeTypes.APPLICATION_M3U8 -> "hls"
            else -> return uri
        }
        val fragmentAt = uri.indexOf('#')
        val base = if (fragmentAt >= 0) uri.substring(0, fragmentAt) else uri
        val fragment = if (fragmentAt >= 0) uri.substring(fragmentAt) else ""
        val separator = if ('?' in base) '&' else '?'
        return "$base$separator$REOPEN_PARAMETER=$transport$fragment"
    }

    /**
     * The mime type Media3 needs to be told for [url], or null when it points
     * at ordinary audio and needs no telling.
     */
    fun manifestMimeOf(url: String): String? =
        when (url.substringBefore('?').substringAfterLast('.').lowercase(Locale.ROOT)) {
            "m3u8" -> MimeTypes.APPLICATION_M3U8
            "mpd" -> MimeTypes.APPLICATION_MPD
            else -> null
        }

    /** Whether [url] is an index of the audio rather than the audio. */
    fun isManifest(url: String) = manifestMimeOf(url) != null

    /**
     * What each track was last actually served, keyed by media id.
     *
     * The resolving data source is the only place that knows: everything above
     * it sees `spacemusic://…` and everything below it sees bytes. Recorded on
     * every resolve rather than only the interesting ones, so the entry is
     * never a stale claim about a track that has since moved to another source
     * — last write wins, and the last write is what is playing.
     */
    private val serving = ConcurrentHashMap<String, String>()

    /** Records that [mediaId] is being served from [url]. */
    fun served(mediaId: String, url: String) {
        // Bounded rather than pruned: nothing here is a promise, so the cheap
        // eviction is the right one.
        if (serving.size >= MAX_REMEMBERED) serving.clear()
        serving[mediaId] = url
    }

    /**
     * The mime type [mediaId]'s current stream needed and did not get, or null
     * if it is not being served a manifest.
     */
    fun manifestServing(mediaId: String): String? = serving[mediaId]?.let(::manifestMimeOf)

    private const val REOPEN_PARAMETER = "manifest_reopen"
    private const val MAX_REMEMBERED = 64
}
