package com.spacemusic.data.sources

import android.net.Uri
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.TrackLog
import com.spacemusic.data.model.Song
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.AudioQuality
import com.spacemusic.data.settings.DownloadQuality
import com.spacemusic.playback.StreamContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Turns a queued track into an openable stream, using whichever source can
 * best serve it.
 *
 * Two things happen here that don't happen in any single [MusicSource]:
 *
 *  1. **The quality question is answered once**, from the connection in hand
 *     and the user's ceiling for it — see [requestForNow], or
 *     [requestForDownload] for the one caller whose answer becomes a file
 *     rather than a stream. Sources are told what to serve; they don't each
 *     re-derive it.
 *
 *  2. **The order is applied.** A track is pinned to the source that produced
 *     it, but a pin is a starting point, not a cage: with lossless on, a
 *     higher-priority source that can serve the same recording bit-exact gets
 *     asked first, and a source that fails gets stepped over rather than
 *     failing the track.
 *
 * Whether another source *has* the same recording is [TrackMatcher]'s question,
 * not this one's. Everything here does with a candidate list is ask that, and
 * everything a source is asked for comes from the same place — so the library,
 * a playlist, radio and search all match on identical terms, whichever of them
 * a track was queued from.
 */
object SourceResolver {

    private const val TAG = "SpaceMusic"

    /**
     * What to ask a source for, right now, from the connection's ceiling alone
     * — see [AppSettings.effectiveAudioQuality].
     *
     * This only decides the *tier* a source is asked for. Which sources get
     * asked at all is [SourceRegistry.activeForPlayback]'s question, answered
     * off the same ceiling: below Lossless the addons are never reached, so a
     * [StreamRequest.Best] here never lands on one.
     */
    fun requestForNow(): StreamRequest {
        val ceiling = AppSettings.effectiveAudioQuality
        // Always the best the sources can do, bounded only by the connection's
        // own ceiling. There used to be a "Prefer lossless" switch in front of
        // this and it earned its removal: every source already degrades on its
        // own terms — a module hands back its best rendition, JioSaavn its
        // 320kbps AAC, YouTube its Opus — so switching it off asked the module
        // for a *worse* file than it was holding (`StreamRequest.Best` maps to
        // the module's `HIGH` tier) while changing nothing about the two lossy
        // sources. It was a switch whose only real effect was to downgrade the
        // one source that could do better.
        return when {
            ceiling == AudioQuality.LOSSLESS -> StreamRequest.Lossless
            ceiling.maxKbps == Int.MAX_VALUE -> StreamRequest.Best
            else -> StreamRequest.Capped(ceiling.maxKbps)
        }
    }

    /**
     * What the listener's server is asked for at a rung of the ceiling.
     *
     * The rungs were drawn for YouTube and JioSaavn, whose best is what it
     * is; a Subsonic server is different in the one way that matters here —
     * it transcodes. So every rung is a request it can answer: the ceiling
     * becomes `maxBitRate`, and a file already thinner than that is played as
     * stored. Lossless alone asks for the file as it is.
     */
    internal fun requestForLibrary(ceiling: AudioQuality): StreamRequest = when (ceiling) {
        AudioQuality.LOSSLESS -> StreamRequest.Lossless
        AudioQuality.HIGH -> StreamRequest.Capped(LIBRARY_HIGH_KBPS)
        AudioQuality.MEDIUM -> StreamRequest.Capped(LIBRARY_MEDIUM_KBPS)
        AudioQuality.LOW -> StreamRequest.Capped(ceiling.maxKbps)
    }

    private const val LIBRARY_HIGH_KBPS = 320
    private const val LIBRARY_MEDIUM_KBPS = 192

    /**
     * What to ask a source for on behalf of a file being kept.
     *
     * Reads [AppSettings.downloadQuality] and nothing else — not the ceilings,
     * not the lossless switch. Both of those are about what a *stream* costs on
     * the connection in hand, and this is the one request whose answer outlives
     * the connection: it becomes a file.
     *
     * That independence is the point. The ceilings used to decide this by
     * proxy, so downloading on capped mobile data returned a transcode from
     * YouTube even for someone whose own FLAC server was ranked above it — a
     * setting about data spend silently deciding what a permanent file was made
     * of. Data spend on a download is now [AppSettings.wifiOnlyDownloads]'
     * question, asked once at the point of queueing rather than mixed into
     * this one.
     *
     * @param quality defaults to the setting as it stands, which is what a
     *   caller with no download in flight wants. A caller that is already
     *   fetching one passes the value it started with — a lossless search can
     *   run for twenty seconds (`Downloads.SOURCE_LOOKUP_MS`), which is long
     *   enough for someone to open Settings and change the answer underneath a
     *   file that is half written.
     */
    fun requestForDownload(
        quality: DownloadQuality = AppSettings.downloadQuality.value,
    ): StreamRequest = when {
        quality.keepsLossless -> StreamRequest.Lossless
        quality.maxKbps == Int.MAX_VALUE -> StreamRequest.Best
        else -> StreamRequest.Capped(quality.maxKbps)
    }

    /**
     * [request] as a download puts it to a source of [kind].
     *
     * Only the listener's own server hears this differently. `Best` — the High
     * rung — was written for sources whose best is a 320, and a library server
     * answers it with the file as stored: High, chosen for its ~8MB a track,
     * produced the 35MB FLAC that Lossless asks for. So the rung is put to it
     * as the ceiling it is everywhere else — see [requestForLibrary] — and a
     * 320 transcode comes back, or the file itself where that is already
     * thinner. Standard's ceiling and Lossless need no translation, and no
     * other kind is touched: its `Best` is still its own best.
     */
    internal fun forDownloadFrom(kind: SourceKind, request: StreamRequest): StreamRequest =
        if (kind == SourceKind.SUBSONIC && request == StreamRequest.Best) {
            requestForLibrary(AudioQuality.HIGH)
        } else {
            request
        }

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
        return resolve(
            configId = configId,
            trackId = trackId,
            target = targetIn(uri),
            pickedMix = uri.getQueryParameter(MIX_PARAM),
            renditionKbps = uri.getQueryParameter(RENDITION_PARAM)?.toIntOrNull()?.takeIf { it > 0 },
            offsetSec = offsetOf(uri),
            // A rendition the URI names outranks whatever the caller holds.
            heldQuality = uri.getQueryParameter(RENDITION_QUALITY_PARAM)
                ?.let { AudioQuality.entries.firstOrNull { quality -> quality.name == it } }
                ?: held,
        )
    }

    /**
     * The rendition a playback URI names, or null when it leaves the choice to
     * the ceiling in force. See [RENDITION_PARAM] and [RENDITION_QUALITY_PARAM].
     */
    fun renditionOf(uri: Uri): AudioQuality? {
        uri.getQueryParameter(RENDITION_QUALITY_PARAM)?.let { named ->
            AudioQuality.entries.firstOrNull { it.name == named }?.let { return it }
        }
        return when (uri.getQueryParameter(RENDITION_PARAM)?.toIntOrNull()) {
            LIBRARY_MEDIUM_KBPS -> AudioQuality.MEDIUM
            LIBRARY_HIGH_KBPS -> AudioQuality.HIGH
            AudioQuality.LOW.maxKbps -> AudioQuality.LOW
            else -> null
        }
    }

    /**
     * [uri] carrying exactly one rendition — [quality]'s — whatever it carried
     * before: the parameter a handover stamps on the continuation it queues,
     * so the continuation resolves to the bytes the new network should carry
     * and to its own cache entry (see [AudioCache]'s key).
     */
    fun withRendition(uri: Uri, quality: AudioQuality): Uri {
        val builder = uri.buildUpon().clearQuery()
        uri.queryParameterNames
            .filterNot { it == RENDITION_PARAM || it == RENDITION_QUALITY_PARAM || it == OFFSET_PARAM }
            .forEach { name -> uri.getQueryParameters(name).forEach { builder.appendQueryParameter(name, it) } }
        return when (quality) {
            AudioQuality.LOSSLESS ->
                builder.appendQueryParameter(RENDITION_QUALITY_PARAM, quality.name).build()
            else -> builder.appendQueryParameter(RENDITION_PARAM, libraryKbps(quality).toString()).build()
        }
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

    private fun libraryKbps(quality: AudioQuality): Int = when (quality) {
        AudioQuality.HIGH -> LIBRARY_HIGH_KBPS
        AudioQuality.MEDIUM -> LIBRARY_MEDIUM_KBPS
        else -> quality.maxKbps
    }

    /**
     * `&mix=` on an addon row's playback URI: which mix the row itself was,
     * [MIX_ATMOS] or [MIX_STEREO] as its search answer tagged it, or [MIX_ANY]
     * when it said neither.
     *
     * Present on every addon row and nothing else. Those reach the queue one
     * way — picked by hand from the Addons search, then replayed from history
     * or a playlist — and the marker makes that play strict: the row the
     * listener chose, never its Atmos sibling, another source's better copy,
     * or YouTube's Opus. That last covers Automix too, which would otherwise
     * fetch a YouTube match just to measure the track — see
     * [isPickedAddonRow]. Absent, nothing changes.
     */
    const val MIX_PARAM = "mix"
    const val MIX_STEREO = "stereo"
    const val MIX_ATMOS = "atmos"
    const val MIX_ANY = "any"

    /**
     * The rung of the library ladder a stream measuring [kbps] falls on, or
     * null for nothing measured. A track the cache holds whole made no
     * request that [renditionOf] could read; the decoder's format can still
     * say which rung its bytes are.
     */
    fun libraryRenditionOf(kbps: Int): AudioQuality? = when {
        kbps <= 0 -> null
        kbps <= AudioQuality.LOW.maxKbps -> AudioQuality.LOW
        kbps <= LIBRARY_MEDIUM_KBPS -> AudioQuality.MEDIUM
        else -> AudioQuality.HIGH
    }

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

    /** Whether [uri] is an addon row played as itself — see [MIX_PARAM]. */
    fun isPickedAddonRow(uri: Uri): Boolean =
        uri.authority == "source" && uri.getQueryParameter(MIX_PARAM) != null

    /** The [MIX_PARAM] value for an addon row whose search answer tagged it [sourceQuality]. */
    fun mixOf(sourceQuality: String?): String = when (sourceQuality) {
        null -> MIX_ANY
        ModuleSource.DOLBY -> MIX_ATMOS
        else -> MIX_STEREO
    }

    /**
     * The stream for downloading a source row as itself — a track picked from
     * the Addons search, or one queued from such a pick — or null when its
     * source can't serve it now.
     *
     * [forDownload] matches a recording by title across every source, which is
     * the right question for a YouTube track and the wrong one for a row the
     * listener chose from a particular addon: it could come back as JioSaavn's
     * copy, or as the Atmos mix of a stereo pick. Same rules as [resolve]'s
     * pinned play, minus a source whose manifest forbids downloads.
     */
    suspend fun forDownloadOfRow(
        configId: String,
        trackId: String,
        sourceQuality: String?,
        request: StreamRequest = requestForDownload(),
    ): SourceStream? {
        val source = SourceRegistry.activeForDownload().firstOrNull { it.configId == configId } ?: return null
        return attempt(source) {
            if (source is AddonSource) {
                source.stream(trackId, request, stereoOnly = mixOf(sourceQuality) == MIX_STEREO)
            } else if (source is SubsonicSource) {
                source.stream(
                    trackId,
                    forDownloadFrom(source.kind, request),
                    known = SubsonicLibraryCache.songById(trackId),
                )
            } else {
                source.stream(trackId, forDownloadFrom(source.kind, request))
            }
        }?.copy(sourceConfigId = source.configId)
    }

    /**
     * The recording a playback URI describes, for matching it elsewhere.
     *
     * Title, artist and runtime ride in the URI because they are what a
     * cross-source match is made on, and the resolver runs on ExoPlayer's
     * loader thread with nothing but a DataSpec in hand — see
     * [toMediaItem][com.spacemusic.playback.toMediaItem].
     */
    fun targetIn(uri: Uri) = TrackMatcher.Target(
        title = uri.getQueryParameter("n").orEmpty(),
        artist = uri.getQueryParameter("a").orEmpty(),
        durationSec = uri.getQueryParameter("d")?.toIntOrNull(),
        album = uri.getQueryParameter("l"),
        isExplicit = uri.getQueryParameter("e")?.let { it == "1" },
        isVideo = uri.getQueryParameter("m") == "1",
    )

    /**
     * @param target is what a cross-source match is made on. Without it the
     *   only possible behaviour is "the pinned source or nothing", which is
     *   still a correct outcome — just a worse one.
     */
    suspend fun resolve(
        configId: String,
        trackId: String,
        target: TrackMatcher.Target,
        pickedMix: String? = null,
        renditionKbps: Int? = null,
        heldQuality: AudioQuality? = null,
        offsetSec: Long? = null,
    ): SourceStream? {
        val request = renditionKbps?.let { StreamRequest.Capped(it) } ?: requestForNow()
        val active = SourceRegistry.activeForPlayback()
        // A pin identifies where the row originally came from; it does not
        // override the source switch. Looking the instance up directly used to
        // reopen disabled JioSaavn/addon tracks already sitting in the queue.
        // Resolve the pin only from the enabled list so Off means off for both
        // newly matched tracks and source-backed rows queued earlier.
        val pinned = active.firstOrNull { it.configId == configId }

        // A track of the listener's own library is the server's alone. No
        // other source is ranked above it, none stands in when it can't
        // answer, and the ceiling is put to it as a transcode — see
        // [requestForLibrary]. The ladder below exists to trade one source's
        // copy for another's, and for a library track there is no other copy
        // to want: what came back was YouTube's or an addon's rendition of a
        // file the listener owns.
        if (pinned?.kind == SourceKind.SUBSONIC) {
            // A track whose cache entry is already part-filled keeps the
            // rendition that entry holds, whatever the ceiling is doing: a
            // re-open into another encoding splices two files under one key.
            // A rendition the URI names itself outranks that — it is the
            // handover's continuation, filling an entry of its own.
            val downgraded = renditionKbps?.let { StreamRequest.Capped(it) }
            val request = downgraded
                ?: heldQuality?.let { requestForLibrary(it) }
                ?: requestForLibrary(AppSettings.effectiveAudioQuality)
            return attempt(pinned) {
                // A rendition the URI names is one a network change is
                // waiting on. The library already knows the row, and asking
                // the server for it first is a round trip before the audio.
                val known = if (downgraded != null) SubsonicLibraryCache.songById(trackId) else null
                if (pinned is SubsonicSource && (known != null || offsetSec != null)) {
                    pinned.stream(trackId, request, known, offsetSec)
                } else {
                    pinned.stream(trackId, request)
                }
            }?.let { it.copy(sourceConfigId = pinned.configId) }
        }

        // The upgrade path: with lossless asked for and the pinned source
        // unable to serve it, anything ranked above it that can is worth
        // asking first. This is the whole reason the list is ordered — it is
        // what makes "my own FLAC of this, if I have one, else stream it"
        // expressible.
        // A row picked by hand is not up for substitution — see [MIX_PARAM].
        val picked = pickedMix != null && pinned is AddonSource
        if (!picked && request is StreamRequest.Lossless && pinned?.kind?.canServeLossless != true) {
            for (source in rankedAbove(configId, active)) {
                if (!source.kind.canServeLossless) continue
                val upgraded = matchAndStream(source, target, request) ?: continue
                // Only a genuinely lossless answer is an upgrade. A source that
                // *can* serve lossless but settled for a transcode of this
                // particular track has not beaten the pinned source at anything
                // — and returning its settle-for here jumped ahead of the
                // track's own source, which is the one the user picked and may
                // well hold something better. It falls through to the pinned
                // source instead, and to [bestAcross] below if that fails.
                if (upgraded.format.isLossless != true) continue
                TrackLog.d(TAG, "lossless upgrade: '${target.title}' served by ${source.displayName}")
                return upgraded
            }
        }

        if (pinned != null) {
            attempt(pinned) {
                if (picked) {
                    (pinned as AddonSource).stream(trackId, request, stereoOnly = pickedMix == MIX_STEREO)
                } else {
                    pinned.stream(trackId, request)
                }
            }
                ?.let { return it.copy(sourceConfigId = pinned.configId) }
        }

        // Last resort. A track whose own source is down is still a track the
        // user asked for, and another source having it is not unlikely — this
        // is the difference between a dead server skipping the queue forward
        // and a dead server being invisible.
        val fallbacks = active.filterNot { it.configId == configId }
        val (fallbackSource, stream) = bestAcross(fallbacks, target, request) ?: return null
        TrackLog.d(TAG, "fallback: '${target.title}' served by ${fallbackSource.displayName}")
        return stream
    }

    /**
     * The addons Direct Source Stream holds for: enabled, inside the
     * connection's ceiling, in rank order.
     */
    fun directAddons(): List<MusicSource> =
        SourceRegistry.activeForPlayback().filter { it.kind == SourceKind.ADDON }

    /**
     * The best copy of a track to download across every enabled source, or
     * null when none of them has the recording.
     *
     * This is the only search in this class whose result becomes a file.
     *
     * ### The order it asks in
     *
     *  1. **Bit-exact, in rank order** — on the Lossless rung only, since that
     *     is the only rung asking for it. The first source that hands back a
     *     genuinely lossless file wins outright and nothing else is asked: it is
     *     the whole point of the setting and no bitrate competes with it.
     *  2. **The best lossy copy otherwise.** A lossless source that settled for
     *     a transcode is not thereby wasted — its offer is kept and weighed
     *     against what the lossy sources hold, and the better rendition wins on
     *     [isBetter]. This is where JioSaavn's 320kbps AAC comes in: it outranks
     *     YouTube for playback and used to be skipped entirely here, so a track
     *     streamed at 320 was filed at whatever YouTube's ladder gave.
     *  3. **YouTube**, by this returning null. Which is not a failure — see the
     *     floor below for when it is deliberately preferred.
     *
     * Steps 1 and 2 are started together rather than in sequence. A module
     * search runs to twenty seconds and JioSaavn answers in about four tenths of
     * one, and the whole lookup is bounded by `Downloads.SOURCE_LOOKUP_MS` —
     * queued behind the modules, the fast source would routinely have the
     * timeout land on it and the download would fall to YouTube holding a 320
     * it never got to hear about. Same reasoning as [bestAcross], for the same
     * measured reason.
     *
     * On the **High** rung step 1 is empty and every ranked source goes into
     * step 2's race, asked for [StreamRequest.Best]. A bit-exact answer to that
     * loses to any lossy copy that clears the floor below — someone who chose
     * High over Lossless chose the smaller file — but is kept over YouTube's
     * Opus when nothing lossy does: a FLAC from the user's own addon is a better
     * answer to "best audio on offer" than a transcode from somewhere else.
     *
     * The listener's own server is the one source asked for something else:
     * put to it as `Best`, that request comes back as the stored file, which
     * for a library holding FLAC is Lossless under another name. It is asked
     * for the library's own High rung instead — see [forDownloadFrom].
     *
     * ### The floor, and why a lossy answer can still lose to YouTube
     *
     * A lossy candidate is only kept if it beats [YOUTUBE_BEST_AAC_KBPS] — the
     * top of YouTube's own AAC ladder. Anything at or under that is trading one
     * lossy copy for another and giving up the more reliable fetch to do it,
     * which is what the old blanket refusal of settle-fors was really protecting
     * against. So a 320 wins and a module's 128kbps MP3 does not, and neither
     * does a format that never stated a bitrate: a download has to *name the
     * file* before the first byte lands, and an unstated rendition is nothing to
     * judge. That last part is stricter than [streamBest]'s
     * [statesNothingLossy] allowance, deliberately — playback can hand an
     * undescribed URL to the decoder and let it work the codec out.
     *
     * ### Which settings get this far
     *
     * [DownloadQuality.LOSSLESS][com.spacemusic.data.settings.DownloadQuality.LOSSLESS]
     * and [DownloadQuality.HIGH][com.spacemusic.data.settings.DownloadQuality.HIGH];
     * not [DownloadQuality.STANDARD][com.spacemusic.data.settings.DownloadQuality.STANDARD].
     * Standard is a 128kbps ceiling chosen to fit more on the device, and a
     * source cannot be asked for *that* rung — only for the best it has, which
     * is a bigger file than the setting exists to avoid. YouTube's ladder is the
     * only one that can be capped, so Standard stays entirely YouTube's.
     *
     * Note which setting decides this, since it used to be the wrong one: the
     * connection's ceiling ended this here instead, which meant a download on
     * mobile data took a transcode of a recording the user owns losslessly. That
     * was a data-plan setting deciding what a permanent file was made of, and
     * [AppSettings.wifiOnlyDownloads] does the data-plan job properly now —
     * before a byte is fetched rather than by quietly downgrading the result.
     *
     * @param target the recording to look for, off the row being downloaded. A
     *   blank title can only produce a wrong match; a null runtime is allowed
     *   and costs the length check rather than the search.
     * @param request what the download is for, pinned by the caller for the
     *   duration of one file — see [requestForDownload].
     * @param keep the caller's word on whether a candidate can become a file,
     *   asked of *every* candidate before it may win: a winner thrown away
     *   afterwards sends the download to YouTube past a runner-up that could
     *   have been kept. It may also return the stream better described — see
     *   `Downloads.keepable`, which reads the bytes for the codec a source
     *   left unstated.
     * @param budgetMs when to stop and decide on whatever has answered. Bounded
     *   from outside instead, a slow addon used to take every answer with it —
     *   JioSaavn's included — and the download went to YouTube.
     */
    suspend fun forDownload(
        target: TrackMatcher.Target,
        request: StreamRequest = requestForDownload(),
        keep: suspend (SourceStream) -> SourceStream? = { it },
        budgetMs: Long? = null,
    ): SourceStream? = coroutineScope {
        val until = budgetMs?.let { System.nanoTime() + it * 1_000_000 }
        if (target.title.isBlank()) return@coroutineScope null
        val wantsLossless = when (request) {
            is StreamRequest.Lossless -> true
            is StreamRequest.Best -> false
            // Standard, and the one rung the sources are no use for: it is a
            // ceiling of 128kbps chosen to fit more on the device, and a source
            // has no way to be asked for *that* rung rather than for the best it
            // has. JioSaavn's 320 is not a better answer to it, it is the wrong
            // answer to it. YouTube's ladder is the only one that can be capped.
            is StreamRequest.Capped -> return@coroutineScope null
        }
        // [SourceRegistry.active] rather than the playback list: a download is
        // not budgeted by the connection's streaming ceiling. What it keeps is
        // [DownloadQuality]'s answer and what it may spend is
        // [AppSettings.wifiOnlyDownloads]'s. Minus any addon whose manifest says
        // `allowDownloads: 0`: that one plays, but the file comes from whoever
        // is next in line.
        val ranked = SourceRegistry.activeForDownload()
        val strictLength = target.durationSec != null

        // Who is in the bit-exact walk, and who is left to the race below it.
        //
        // On the High rung nobody is: there is no lossless answer to look for,
        // so every ranked source goes into the race and competes on rendition
        // alone. That is what puts JioSaavn's 320 in front of YouTube's AAC for
        // a setting whose own description is "best AAC on offer".
        val bitExact = if (wantsLossless) ranked.filter { it.kind.canServeLossless } else emptyList()
        val elsewhere = ranked - bitExact.toSet()

        // Asked now, read at the end — and raced rather than walked, because
        // these differ in speed by two orders of magnitude and the whole lookup
        // is on a clock. See [bestAcross], which takes the first answer that
        // clears the bar rather than the best of all of them: JioSaavn's four
        // tenths of a second is what that rule is tuned for, and a module that
        // beats it to the line with something thin is a case the floor below
        // catches by sending the download to YouTube.
        // On the High rung a bit-exact answer is held back rather than thrown
        // away: someone who picked High picked the ~8MB file, so any lossy copy
        // that beats YouTube's AAC still wins, but a FLAC from their own addon
        // is a better answer than YouTube's Opus when nothing lossy is on offer.
        val elsewhereBest = async {
            bestAcross(
                elsewhere,
                target,
                // Their best rendition, whichever rung is being served.
                // Putting the lossless request to a source that cannot meet it
                // would only come back marked [SourceStream.belowRequest] to
                // say so. Nothing is refused for being more than asked: there
                // is no cheaper source to fall back to, and [isBetter] ranks a
                // genuine lossless answer over a lossy one wherever it came
                // from. The listener's own server is the one asked for the
                // rung rather than for its best — see [forDownloadFrom].
                StreamRequest.Best,
                waitForAll = true,
                strictLength = strictLength,
                ask = { source -> forDownloadFrom(source.kind, StreamRequest.Best) },
                refine = { _, stream -> keep(stream) },
                timeoutMs = budgetMs,
            )
        }

        // Every bit-exact source asked at once, then read in rank order. Walked
        // one at a time, a slow first addon spent the whole budget and the
        // second was never asked; raced like [bestAcross], a quicker FLAC from
        // a lower-ranked addon would beat the one the user put first.
        val bitExactRuns = bitExact.map { source ->
            source to async {
                matchAndStream(
                    source,
                    target,
                    // The request the guard above already narrowed, rather than a
                    // second statement of it that could drift from the first.
                    request,
                    waitForAll = true,
                    strictLength = strictLength,
                )?.let { keep(it) }
            }
        }

        // The best lossy copy seen so far and who offered it — carried together
        // so the log line at the end can say where the file came from, which is
        // the only record of it there will be once it is on disk.
        var best: Pair<MusicSource, SourceStream>? = null
        try {
            for ((source, run) in bitExactRuns) {
                val stream = when {
                    run.isCompleted || until == null -> run.await()
                    else -> withTimeoutOrNull(remainingMs(until)) { run.await() }.also {
                        if (it == null && !run.isCompleted) {
                            TrackLog.w(TAG, "${source.displayName} ran out of download lookup time")
                        }
                    }
                } ?: continue
                // Dolby Atmos is not bit-exact PCM, but it is the native premium
                // rendition that playback already prefers.  Keep it on the same
                // first-class download path instead of throwing it away and
                // falling back to YouTube solely because it has no bitrate tag.
                if (stream.format.isLossless == true || stream.format.isDolbyAtmos) {
                    TrackLog.d(
                        TAG,
                        "download: '${target.title}' from ${source.displayName} at ${stream.format.summary}",
                    )
                    // Nothing is waiting on it any more, and leaving it running
                    // would hold this whole call open on a source whose answer has
                    // just been beaten by the requested premium rendition.
                    elsewhereBest.cancel()
                    return@coroutineScope stream
                }
                TrackLog.d(
                    TAG,
                    "${source.displayName} offered ${stream.format.summary} to download; not lossless or Dolby",
                )
                if (isBetter(stream.format, best?.second?.format)) best = source to stream
            }
        } finally {
            // [coroutineScope] does not return while a child runs, so one that
            // ran out of time would otherwise hold the download past its budget.
            bitExactRuns.forEach { (_, run) -> run.cancel() }
        }

        // Nothing bit-exact anywhere — or nothing was being looked for.
        // Whatever is left competes on rendition alone, wherever it came from.
        // Only a strictly better copy displaces one already held: every source
        // in the bit-exact walk is ranked above every source in this race.
        elsewhereBest.await()?.let { (source, stream) ->
            if (isBetter(stream.format, best?.second?.format)) best = source to stream
        }
        val (winner, chosen) = best ?: return@coroutineScope null
        TrackLog.d(
            TAG,
            "download: '${target.title}' from ${winner.displayName} at ${chosen.format.summary}",
        )
        chosen
    }

    /**
     * The sources ranked above [configId], in order.
     *
     * A config that isn't in [active] ranks last: it is disabled or incomplete,
     * and everything that *is* enabled is worth trying ahead of it.
     */
    private fun rankedAbove(configId: String, active: List<MusicSource>): List<MusicSource> =
        active.indexOfFirst { it.configId == configId }
            .let { if (it < 0) active.size else it }
            .let { active.take(it) }

    /**
     * The best stream the configured [sources] can serve for [target] — **all
     * of them asked at once** — or null if none of them has the recording.
     *
     * ### Why they race rather than queue
     *
     * Asking them in rank order is the obvious reading of an ordered list, and
     * it is wrong here, because the sources differ in speed by nearly two orders
     * of magnitude. Measured on '9:45':
     *
     * ```
     *   JioSaavn        search 245ms + stream 131ms   ≈ 0.4s
     *   Ricky's Addon   search → settled stream       ≈ 13.5s
     * ```
     *
     * Queued behind the module, JioSaavn's answer arrives at ~14s. Nobody is
     * waiting that long for a song to start — and a resolve that returned
     * nothing would fail the track outright, since there is no source behind
     * the list to fall back to. Raced, the track starts on whatever can serve
     * it first.
     *
     * ### What rank still decides, and what it no longer does
     *
     * Rank decides who is *asked* — [rankedAbove] is still what builds this list
     * — and it breaks ties between answers that arrive together, since each
     * sweep folds in everything that has already crossed the line and picks the
     * best of them with [isBetter]. What it no longer does is let a slow
     * favourite hold up a fast alternative.
     *
     * On the latency-critical path, sources still running when an answer is
     * taken are cancelled — nothing is waiting on a result nobody asked for.
     * The patient callers pass [waitForAll], however: they chose to wait for
     * every source's search window, so they must also collect the resulting
     * streams before choosing. Previously that flag only reached each source's
     * search call; this loop still returned the first usable stream and
     * cancelled the rest, which could discard an exact Tidal FLAC or JioSaavn
     * 320 result behind a quicker answer.
     *
     * Two answers of equal quality go to the higher-ranked source, whenever
     * each arrived. Arrival order used to decide that, which handed every tie
     * to JioSaavn's four tenths of a second over an addon the user had ranked
     * first.
     *
     * @param refine runs on each source's answer inside that source's own
     *   lookup, so its cost is paid in parallel. It may rewrite the stream
     *   (with what its bytes turned out to be) or refuse it with null.
     * @param timeoutMs ends the race at that point with whatever has already
     *   answered, rather than losing those answers along with the slow ones.
     * @param driftSec the [strictLength] bar — see [matchAndStream].
     * @param lengthLater, [checkFileLength] — see [matchAndStream]. Shared by
     *   every source's lookup, so it must be safe to call from each of them.
     * @return the winning source alongside its stream, so callers can name it in
     *   a log line without searching the list again.
     */
    internal suspend fun bestAcross(
        sources: List<MusicSource>,
        target: TrackMatcher.Target,
        request: StreamRequest,
        waitForAll: Boolean = false,
        strictLength: Boolean = false,
        requireSharedArtist: Boolean = false,
        driftSec: Int = UPGRADE_DRIFT_SEC,
        lengthLater: (suspend () -> Int?)? = null,
        checkFileLength: Boolean = false,
        /** [request] as each source should hear it — every one the same, unless told otherwise. */
        ask: (MusicSource) -> StreamRequest = { request },
        refine: suspend (MusicSource, SourceStream) -> SourceStream? = { _, stream -> stream },
        timeoutMs: Long? = null,
        accept: (MusicSource, SourceStream) -> Boolean = { _, _ -> true },
    ): Pair<MusicSource, SourceStream>? = coroutineScope {
        val until = timeoutMs?.let { System.nanoTime() + it * 1_000_000 }
        val rank = sources.withIndex().associate { (index, source) -> source to index }
        val running: MutableList<Deferred<Pair<MusicSource, SourceStream?>>> = sources
            .map { source ->
                async {
                    source to matchAndStream(
                        source,
                        target,
                        ask(source),
                        waitForAll,
                        strictLength,
                        requireSharedArtist,
                        driftSec,
                        lengthLater,
                        checkFileLength,
                    )?.let { refine(source, it) }
                }
            }
            .toMutableList()
        var best: Pair<MusicSource, SourceStream>? = null
        try {
            while (running.isNotEmpty()) {
                val awaiting = suspend {
                    select {
                        running.forEach { candidate -> candidate.onAwait { candidate } }
                    }
                }
                val first = if (until == null) {
                    awaiting()
                } else {
                    withTimeoutOrNull(remainingMs(until)) { awaiting() } ?: break
                }
                // Anything that crossed the line while that one was being waited
                // on is already sitting there. Folding those in costs no time at
                // all and is what lets rank break a tie between two sources that
                // both answered quickly.
                val ready = listOf(first) + running.filter { it !== first && it.isCompleted }
                running -= ready.toSet()
                for (done in ready) {
                    val (source, stream) = done.await()
                    if (stream == null) continue
                    if (!accept(source, stream)) continue
                    val held = best
                    val wins = held == null || isBetter(stream.format, held.second.format) ||
                        (!isBetter(held.second.format, stream.format) && rank.getValue(source) < rank.getValue(held.first))
                    if (wins) best = source to stream
                }
                // Playback needs the first usable answer so sound can start.
                // An upgrade is different: it runs while audio is already
                // playing, and its caller explicitly requested every source's
                // patient result. Let every source finish so a fast lower tier
                // cannot cancel a later, better rendition.
                if (best != null && !waitForAll) break
            }
        } finally {
            running.forEach { it.cancel() }
        }
        best
    }

    /**
     * Searches [source] for the recording in [target] and streams it if one of
     * the answers really is that recording — see [TrackMatcher].
     *
     * Each query the matcher offers is tried in turn, because the first one
     * failing is usually the catalogue disagreeing about how a track is
     * *filed*, not about whether it holds it. Stopping at the first empty
     * answer is what made a source look like it was missing half of what it
     * had. A source that *throws* still gets no second chance: that is its
     * server having a problem, and asking it again differently won't fix it.
     *
     * @param waitForAll holds a multi-backend search open for every backend
     *   instead of answering from whichever of them are quick — affordable only
     *   when nobody is waiting on the first note.
     * @param strictLength requires a candidate's runtime to agree with
     *   [target]'s to within [driftSec]. Kept apart from [waitForAll]
     *   because it is only meaningful when the target *has* a runtime:
     *   [TrackMatcher.withinSeconds] answers false for every candidate against a
     *   null one, so asking for this against a target that never carried a
     *   duration is not a strict search but an empty one.
     * @param driftSec [UPGRADE_DRIFT_SEC]; a caller deciding what a *file* is
     *   named keeps the fixed bar, which is what the tolerance setting is not
     *   about.
     * @param lengthLater the runtime for a [target] that has none, already
     *   being fetched by the caller. Awaited after the first search answers,
     *   and the rows are then ranked and length-checked against it.
     * @param checkFileLength measures each opened stream's file before
     *   accepting it — see [cutShort]. Only for a caller with no audition
     *   behind it.
     */
    private suspend fun matchAndStream(
        source: MusicSource,
        target: TrackMatcher.Target,
        request: StreamRequest,
        waitForAll: Boolean = false,
        strictLength: Boolean = false,
        requireSharedArtist: Boolean = false,
        driftSec: Int = UPGRADE_DRIFT_SEC,
        lengthLater: (suspend () -> Int?)? = null,
        checkFileLength: Boolean = false,
    ): SourceStream? {
        var matchOn = target
        for (query in TrackMatcher.queries(target)) {
            val candidates = attempt(source) {
                source.search(
                    query,
                    limit = MATCH_CANDIDATES,
                    waitForAll = waitForAll,
                    // The search and the stream are one question here: a
                    // catalogue that files its rows by tier should describe
                    // them at the tier this is about to ask for.
                    request = request,
                    target = target,
                )
            } ?: return null
            // A runtime the queue row never carried, looked up beside the
            // search by the caller and asked for only now that the search has
            // answered — so waiting on it costs the difference, if any, and
            // only the first query ever waits.
            if (matchOn.durationSec == null && lengthLater != null) {
                lengthLater()?.let { matchOn = matchOn.copy(durationSec = it) }
            }
            // A strict search against no runtime at all is an empty one — see
            // [strictLength] — so with nothing to measure by, it is not strict.
            val strict = strictLength && matchOn.durationSec != null
            var matches = TrackMatcher.ranked(candidates, matchOn)
            if (requireSharedArtist) {
                matches = matches.filter { TrackMatcher.sharesArtist(matchOn.artist, it.artist) }
            }
            // JioSaavn can return different audio under the same title and
            // artist on different releases. With no album on the requested
            // track there is no honest way to choose between those rows;
            // duration is not enough when the wrong recording is only a
            // second away. Treat it as this source missing and retain the
            // known-correct fallback.
            if (source.kind == SourceKind.JIOSAAVN &&
                TrackMatcher.hasConflictingAlbums(matches, matchOn)
            ) {
                val canonical = TrackMatcher.uniquelyMostCreditedCloseMatch(matches, matchOn)
                if (canonical == null) {
                    TrackLog.w(
                        TAG,
                        "${source.displayName} returned conflicting albums for '${matchOn.title}'; refusing to guess",
                    )
                    continue
                }
                TrackLog.d(
                    TAG,
                    "${source.displayName} resolved conflicting albums for '${matchOn.title}' " +
                        "using the uniquely fullest credit: '${canonical.artist}'",
                )
                matches = listOf(canonical)
            }
            // The extra bar for standing in for one specific recording: the
            // replacement has to be the same *length*, to the second or so. A
            // title and an artist can agree across two different edits of a
            // song; a runtime that agrees this closely is one recording, and
            // nothing else is worth cutting a listener's audio for — or filing
            // on their device under the name of the track they asked for.
            if (strict) {
                val (sameLength, otherLength) = matches.partition {
                    TrackMatcher.withinSeconds(it, matchOn, driftSec)
                }
                // Named rather than dropped silently: a copy refused for its
                // length reads in the log exactly like a source that never had
                // it, and the two have opposite fixes.
                if (otherLength.isNotEmpty()) {
                    TrackLog.d(
                        TAG,
                        "${source.displayName}: ${otherLength.size} match(es) for '${matchOn.title}' outside " +
                            "±${driftSec}s of ${matchOn.durationSec}s: " +
                            otherLength.joinToString { "'${it.title}' ${it.durationText ?: "?"}" },
                    )
                }
                matches = sameLength
            }
            if (matches.isEmpty()) continue
            return streamBest(
                source,
                matches,
                matchOn,
                request,
                // The listener's tolerance already decided which runtimes are
                // the same recording here; narrowing again to a fixed three
                // seconds would quietly undo a setting of five.
                sameLengthSec = if (strict) maxOf(SAME_RECORDING_SEC, driftSec) else SAME_RECORDING_SEC,
                // Only the patient lookups can afford to open more than one row.
                compareRows = waitForAll,
                checkFileLength = checkFileLength,
            )
        }
        return null
    }

    /**
     * Opens the best of [matches] that can actually serve [request].
     *
     * Two things happen here that a single "take the top match" cannot:
     *
     *  1. **Rows that advertise the tier asked for go first.** Every one of
     *     these is genuinely the recording, so which one plays is a question
     *     about quality, not identity — and a catalogue that has already said
     *     it holds a FLAC is a better place to ask for one than a catalogue
     *     that said nothing. Without this the order was confidence alone, and
     *     a 16-bit FLAC lost to a Deezer row over how its artists were spelt.
     *
     *  2. **What comes back is checked against what was asked for.** A module
     *     that cannot serve lossless does not always say so; some quietly walk
     *     their own fallback chain and hand back a 128kbps MP3 with the right
     *     title on it. Reading [StreamFormat] before accepting the URL is what
     *     turns that into "this one can't, try the next" instead of into the
     *     listener's evening.
     *
     * The under-quality stream is kept rather than dropped: if nothing better
     * exists anywhere, playing the MP3 is still better than skipping the
     * track. It is a floor, not a first choice.
     */
    /**
     * The matching rows, in the order they are worth opening.
     *
     * Two rules, and the order of them is the point:
     *
     *  1. **Length decides which recording, first.** When any candidate agrees
     *     with the runtime being asked for to within a couple of seconds, only
     *     the candidates that agree are eligible at all. A catalogue holding
     *     the track under its right title and right artist can still be
     *     holding a different *cut* of it — a DJ edit on a compilation, an
     *     extended mix — and the runtime is what separates those when nothing
     *     in the title does. If nothing agrees, nothing is excluded: the
     *     runtimes are simply not informative here and the score stands alone.
     *
     *  2. **Quality decides between equals, second.** Among rows that are the
     *     same recording, one advertising a lossless copy is the better place
     *     to ask. This was doing that job *first*, which is how a 185-second
     *     "Punjabi Dj Holi songs" cut beat the 180-second album track on the
     *     strength of the word `flac` in its listing. A declared tier is a
     *     reason to prefer one copy of a recording over another; it is not a
     *     reason to play a different recording.
     */
    internal fun preferred(
        matches: List<Song>,
        target: TrackMatcher.Target,
        wantsLossless: Boolean,
        sameLengthSec: Int = SAME_RECORDING_SEC,
    ): List<Song> {
        val sameLength = matches.filter { TrackMatcher.withinSeconds(it, target, sameLengthSec) }
        val eligible = sameLength.ifEmpty { matches }
        // The immersive mix goes first when the listener asked for immersive
        // audio and the device can decode it. This is not a quality rung and
        // is not competing with one: a catalogue may publish the Atmos mix as
        // its own row rather than as an alternate rendition of the stereo one,
        // in which case no `?atmos=` hint on the stereo row can ever reach it
        // — picking the row *is* the only way to hear it. Ordering is enough;
        // [streamBest] stops at the first row that answers, and an Atmos
        // answer on a device that cannot play it was already refused upstream
        // by [ModuleSource.unplayable].
        if (atmosWanted()) {
            val immersiveFirst = eligible.sortedByDescending { it.sourceQuality == ModuleSource.DOLBY }
            if (immersiveFirst.firstOrNull()?.sourceQuality == ModuleSource.DOLBY) return immersiveFirst
        }
        if (!wantsLossless) return eligible
        // Stable, so the confidence order [TrackMatcher.ranked] produced
        // survives inside each tier. Hi-res ahead of CD quality: both are
        // [ModuleSource.LOSSLESS], and with one tier for the two a catalogue
        // holding a 24-bit remaster and a 16-bit album cut of the same song
        // handed over whichever it happened to list first.
        return eligible.sortedByDescending {
            when {
                it.sourceQuality != ModuleSource.LOSSLESS -> 0
                it.sourceHiRes -> 2
                else -> 1
            }
        }
    }

    /**
     * Whether an immersive mix is worth preferring right now — the same two
     * gates the playback side enforces in [ModuleSource.unplayable] and the
     * addon path sends its `?atmos=` hint on, asked in the one place that
     * chooses between rows.
     */
    private fun atmosWanted(): Boolean = DeviceCodecs.atmosWanted

    /**
     * @param compareRows keeps opening the remaining lossless rows after one
     *   has answered, and returns the best of them by [isBetter], rather than
     *   the first. Only for a caller that is not holding up a first note: each
     *   row is another stream call. Row tags say lossless or not, and a hi-res
     *   hint only where the catalogue gave one — the stream's own format is
     *   the only place the bit depth and rate are certain.
     */
    private suspend fun streamBest(
        source: MusicSource,
        matches: List<Song>,
        target: TrackMatcher.Target,
        request: StreamRequest,
        sameLengthSec: Int = SAME_RECORDING_SEC,
        compareRows: Boolean = false,
        checkFileLength: Boolean = false,
    ): SourceStream? {
        val wantsLossless = request is StreamRequest.Lossless
        val ordered = preferred(matches, target, wantsLossless, sameLengthSec)
        var settleFor: SourceStream? = null
        var best: SourceStream? = null
        for (match in ordered.take(STREAM_ATTEMPTS)) {
            if (best != null) {
                // Past the first answer, only rows that could beat it: another
                // lossless one. An immersive answer is beaten by nothing.
                if (best.format.isDolbyAtmos || match.sourceQuality != ModuleSource.LOSSLESS) break
            }
            val trackId = SourceRegistry.parseTrackKey(match.videoId)?.second ?: match.videoId
            val opened = attempt(source) { source.stream(trackId, request) } ?: continue
            // The row this URL came from knows how long the recording is; the
            // URL itself doesn't. Carried along so a caller swapping this into
            // a track already playing can check it — see [SourceStream.durationSec].
            val stream = opened.copy(
                durationSec = TrackMatcher.secondsOf(match.durationText),
                sourceConfigId = source.configId,
            )
            // Dropped outright, not kept as a floor: a clip is not a lesser
            // copy of the recording, it is not the recording.
            if (checkFileLength && cutShort(source, match, stream, target)) continue
            val served = stream.format
            if (!wantsLossless || served.isLossless == true || served.isDolbyAtmos || served.statesNothingLossy) {
                TrackLog.d(
                    TAG,
                    "${source.displayName} matched '${match.title}' by '${match.artist}' " +
                        "id='${match.videoId}' album='${match.albumName ?: "?"}' " +
                        "duration=${match.durationText ?: "?"} explicit=${match.isExplicit ?: "?"} " +
                        "→ ${served.summary}",
                )
                if (!compareRows) return stream
                if (best == null || isBetter(stream.format, best.format)) best = stream
                continue
            }
            TrackLog.d(
                TAG,
                "${source.displayName} offered ${served.summary} for '${match.title}' " +
                    "by '${match.artist}' id='${match.videoId}' album='${match.albumName ?: "?"}' " +
                    "duration=${match.durationText ?: "?"} explicit=${match.isExplicit ?: "?"}; looking further",
            )
            // The floor is the *best* of what was refused, not the first of
            // it. These arrive in match order, which has nothing to do with
            // quality: a 320kbps AAC and a 128kbps MP3 are both rejections,
            // and which one the listener ends up on if nothing better exists
            // should not come down to which catalogue happened to be asked
            // first.
            settleFor = betterOf(settleFor, stream.copy(belowRequest = true))
        }
        return best ?: settleFor
    }

    /**
     * How far a candidate's file may sit from the recording it claims to be
     * before it is called a preview or a cut-off upload: Settings' "Track
     * length tolerance", asked by [cutShort]'s probe.
     */
    fun upgradeSlackSec(): Int = AppSettings.upgradeLengthSlackSeconds.value

    /**
     * Whether the file behind [stream] is too small to hold the recording —
     * an addon's 30-second preview, or a cut-off upload, under a row that
     * claims the full runtime.
     *
     * The row cannot say so: it is the row that is wrong. The size of the file
     * can, at the cost of one header-only request — see [StreamLengthProbe].
     * Measured against the row's own runtime, with the listener's "Track length
     * tolerance" as the bar.
     *
     * Answers no whenever it cannot measure — a manifest, a server that will
     * not say how big the file is — and leaves the rest to the decoded-length
     * check playback makes once the track is open.
     */
    private suspend fun cutShort(
        source: MusicSource,
        match: Song,
        stream: SourceStream,
        target: TrackMatcher.Target,
    ): Boolean {
        val expectedSec = target.durationSec ?: TrackMatcher.secondsOf(match.durationText) ?: return false
        if (StreamContainer.isManifest(stream.url)) return false
        val bytes = StreamLengthProbe.bytesOf(stream) ?: return false
        if (!StreamLengthProbe.tooShort(bytes, stream.format, expectedSec, upgradeSlackSec())) return false
        TrackLog.w(
            TAG,
            "${source.displayName} served ${bytes / 1024}kB of ${stream.format.summary} for " +
                "'${match.title}', too little to hold ${expectedSec}s — a preview or a cut-off file; looking further",
        )
        return true
    }

    /**
     * Whether [candidate] is a better rendition than [current], by codec first
     * and bitrate second. A null [current] is beaten by anything.
     *
     * The one rule for ranking two copies of the same recording, kept in one
     * place because two different walks need it: [streamBest] choosing between
     * rows inside a source, and [bestAcross] choosing between sources.
     */
    internal fun isBetter(candidate: StreamFormat, current: StreamFormat?): Boolean {
        if (current == null) return true
        // Immersive first, and ahead of lossless rather than behind it. This
        // used to sit *after* the lossless test, which made it unreachable in
        // the only comparison it exists for: an Atmos stream is E-AC-3 and so
        // answers `isLossless == false`, so a FLAC won on the line above and
        // the Atmos line below never ran. A track offered as both then played
        // as the FLAC no matter what the Atmos setting said — and worse, a
        // mid-playback upgrade would cut the FLAC in over an Atmos stream
        // already playing. Anything immersive that reaches here has already
        // cleared [ModuleSource.unplayable], so it is a mix this device and
        // this listener both want.
        if (candidate.isDolbyAtmos != current.isDolbyAtmos) return candidate.isDolbyAtmos
        if (candidate.isLossless != current.isLossless) return candidate.isLossless == true
        // Between two lossless copies, depth then rate. Bitrate is the wrong
        // measure for those: a FLAC's states how compressible the recording
        // was, and most lossless streams state none at all — so a 24/192 and a
        // 16/44.1 used to tie, and the tie went to whoever ranked first.
        if (candidate.isLossless == true) {
            val depth = (candidate.bitDepth ?: 0).compareTo(current.bitDepth ?: 0)
            if (depth != 0) return depth > 0
            val rate = (candidate.sampleRateHz ?: 0).compareTo(current.sampleRateHz ?: 0)
            if (rate != 0) return rate > 0
        }
        return (candidate.kbps ?: 0) > (current.kbps ?: 0)
    }

    /** The higher-quality of two streams — see [isBetter]. */
    private fun betterOf(current: SourceStream?, candidate: SourceStream): SourceStream =
        if (current == null || isBetter(candidate.format, current.format)) candidate else current

    /**
     * Whether a format has said nothing that rules lossless out.
     *
     * Unknown is not the same as lossy, and a source that reports neither a
     * codec nor a bitrate has not failed the request — it has declined to
     * describe it, and the decoder will say soon enough. A stated bitrate is
     * different: nothing states a bitrate for a FLAC.
     */
    private val StreamFormat.statesNothingLossy: Boolean
        get() = isLossless == null && kbps == null

    /**
     * Runs [block], turning any failure into null and a log line.
     *
     * Every call into a source is a call to somebody else's server, and a
     * source that throws must cost the *source* its turn, not the track its
     * playback. Cancellation is re-thrown: that is the caller giving up, and
     * swallowing it would keep walking sources for a track nobody is waiting
     * for any more.
     */
    /** Milliseconds left before [until], a [System.nanoTime] instant; never negative. */
    private fun remainingMs(until: Long): Long =
        ((until - System.nanoTime()) / 1_000_000).coerceAtLeast(0)

    private suspend fun <T> attempt(source: MusicSource, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TrackLog.w(TAG, "${source.displayName} failed: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    /**
     * How many answers per query are worth weighing.
     *
     * Wider than it needs to be for a well-behaved catalogue, because
     * [TrackMatcher.best] scores the whole list rather than taking the first
     * acceptable row: a backend that ranks the karaoke version, three covers
     * and a sped-up edit above the album cut still has the album cut in here
     * somewhere, and the extra rows cost one response body, not one request.
     */
    private const val MATCH_CANDIDATES = 15

    /**
     * How many of the matching rows are worth actually opening.
     *
     * Each one is a round trip to a stream endpoint, so this is the budget for
     * "the first copy wasn't the quality asked for" — enough to get past a
     * module whose lossless backend is down, not enough to spend a listener's
     * patience walking a whole result list.
     */
    private const val STREAM_ATTEMPTS = 3

    /**
     * How far a stand-in's runtime may sit from the recording asked for, for
     * the strict matches — a download above all. Nothing here cuts into audio
     * already playing, which is what the listener's own tolerance setting is
     * about; see [upgradeSlackSec].
     *
     * Far tighter than [TrackMatcher]'s own tolerance, and deliberately: two
     * seconds allows for a service rounding a runtime differently and nothing
     * else.
     */
    private const val UPGRADE_DRIFT_SEC = 2

    /**
     * How close two runtimes have to be to be the same cut of a song.
     *
     * Wide enough for a catalogue rounding, or a second of lead-in trimmed
     * differently. Narrow enough to separate the album track from the DJ edit
     * sitting next to it in the same search results under the same name.
     */
    private const val SAME_RECORDING_SEC = 3

    /**
     * How many kbps a lossy stream has to gain before it earns a seam in the
     * audio.
     *
     * Sized off the two rates this actually decides between: YouTube's Opus,
     * which lands around 160, and a lossy module tier, which is 320. Anything
     * much smaller would start firing on differences no one can hear.
     */
    private const val UPGRADE_MIN_GAIN_KBPS = 96
}
