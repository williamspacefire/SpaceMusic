package com.spacemusic.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AudioQuality
import com.spacemusic.data.sources.StreamFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A network flip caught mid-song, while it is in flight.
 *
 * The track that was playing when the network changed is not re-opened. It
 * keeps playing the bytes it already holds and stops where they stop; the
 * rendition the new network should carry is queued right behind it, starting
 * at that same instant, and loads while the old buffer plays out. The
 * listener hears one continuous track — [cutUs] is where the two renditions
 * meet.
 */
class RenditionHandover(
    val mediaId: String,
    val oldUri: Uri,
    /** The continuation's URI — which rendition it carries can be re-aimed while it loads. */
    var newUri: Uri,
    /** The rendition the old buffer holds. */
    val from: AudioQuality,
    /** The rendition everything after [cutUs] comes from; re-aimed with [newUri]. */
    var to: AudioQuality,
) {
    /**
     * Where the old rendition stops now, and the continuation takes over. It
     * starts at [farCutUs]; an [eager] handover brings it nearer.
     */
    @Volatile var cutUs: Long = C.TIME_END_OF_SOURCE

    /**
     * The last point the old rendition can carry the track to: the end of the
     * buffer it had at the flip. Nothing is fetched for it from the flip on,
     * so [cutUs] is never moved past this.
     */
    @Volatile var farCutUs: Long = C.TIME_END_OF_SOURCE

    /**
     * Where the continuation's stream opens, in its own time — the cut, or in
     * an [eager] handover a little ahead of the playhead, so that wherever the
     * cut lands the continuation already holds it. Samples before the seam are
     * never played.
     */
    @Volatile var startUs: Long = C.TIME_UNSET

    /**
     * Whether the seam is to come as soon as the continuation can carry it
     * rather than where the old buffer runs out. It is when the rendition
     * being moved to is the better one: there is nothing in the old bytes
     * worth hearing through first, and a long buffer would keep the listener
     * on the lesser rendition for minutes. Moving to an equal or lesser
     * rendition, the old buffer is played out as it stands.
     */
    @Volatile var eager: Boolean = false

    /** Whether [PlaybackService]'s watch is running for this handover — started once, on first becoming eager. */
    @Volatile var watched: Boolean = false

    /** Whether the continuation has taken over. */
    @Volatile var reached: Boolean = false

    /**
     * The exact instant the old stream ran out — the timestamp of the first
     * sample it gave up, published by its last read. [C.TIME_UNSET] until the
     * stream has been read to the cut.
     */
    @Volatile var oldEndUs: Long = C.TIME_UNSET

    /**
     * The furthest sample the renderer has taken from the old stream, in the
     * track's own time; [C.TIME_UNSET] until it has taken one since the flip.
     * A cut behind it would pull audio the listener has not heard yet out
     * from under the renderer.
     */
    @Volatile var oldReadUs: Long = C.TIME_UNSET

    /** How far the new rendition has buffered, in its own time; [C.TIME_UNSET] until it exists. */
    @Volatile var newBufferedUs: Long = C.TIME_UNSET

    /**
     * Where the new rendition's stream opened, before it had loaded a sample.
     * While [newBufferedUs] still stands here nothing has arrived, and there
     * is no rate to read: only a connection being made.
     */
    @Volatile var newOpenedUs: Long = C.TIME_UNSET

    /** Whether any of the new rendition has arrived. */
    val newLoading: Boolean
        get() = newEnded || (newBufferedUs != C.TIME_UNSET && newBufferedUs != newOpenedUs)

    /**
     * What the decoder was fed when the handover began. The renderer moves on
     * to the new rendition while the old one is still in the speaker, so until
     * the seam this, and not the player, says what is being heard.
     */
    @Volatile var oldFormat: Format? = null

    /** What the new rendition's source said it would send; published only once it is heard. */
    @Volatile var newFormat: StreamFormat? = null

    /** Who serves the new rendition; published with [newFormat]. */
    @Volatile var newSource: String? = null

    /** Whether the new rendition has buffered to the end of the track. */
    @Volatile var newEnded: Boolean = false

    /**
     * The timestamp of the first sample the continuation handed the renderer —
     * where it landed, in its own time. [C.TIME_UNSET] until it has. For the
     * log: the seam cut measures the landing by [landingShortUs], because the
     * two periods' timestamps sit in different timebases whenever the item is
     * not first in the queue.
     */
    @Volatile var landedUs: Long = C.TIME_UNSET

    /**
     * How far short of the old rendition's end the continuation's first frame
     * sits, in content time. Set when the stream lands; [C.TIME_UNSET] before.
     * Everything the seam cut computes about where the song goes on is
     * measured from here, never from a timestamp of the other period: two
     * periods' timestamps only share a timebase while the item is first in
     * the queue.
     */
    @Volatile var landingShortUs: Long = C.TIME_UNSET

    /** Whether the new rendition has buffered through [us] of its own time. */
    fun newCovers(us: Long): Boolean =
        newEnded || (newBufferedUs != C.TIME_UNSET && newBufferedUs >= us)

    /** Whether the new rendition has buffered past the cut. */
    fun newCoversCut(): Boolean = newCovers(cutUs + NEW_READY_MARGIN_US)
}

/** The old stream of a handed-over track fetches nothing more — see [PlaybackService]. */
object RenditionSplice {
    /** Marks a continuation that is the old stream's own rendition — see `PlaybackService.continuationUri`. */
    const val AGAIN_PARAM = "again"

    private val held = ConcurrentHashMap.newKeySet<String>()

    /**
     * Where each playing item's own stream is buffered to. The player's own
     * buffered position runs on across the items queued behind the current
     * one, and a cut has to be about this item alone.
     */
    private val bufferedTo = ConcurrentHashMap<String, Long>()

    /**
     * Where [uri]'s stream was last seen buffered to, in µs of the track's
     * own time — [C.TIME_END_OF_SOURCE] once it is buffered to its end — or
     * null while nothing has reported one.
     */
    fun bufferedTo(uri: Uri): Long? = bufferedTo[uri.toString()]

    fun noteBuffered(uri: String, positionUs: Long) {
        bufferedTo[uri] = positionUs
    }

    fun forget(uri: String) {
        bufferedTo.remove(uri)
    }

    fun hold(uri: Uri) {
        held.add(uri.toString())
    }

    fun release(uri: Uri) {
        held.remove(uri.toString())
    }

    fun isHeld(uri: Uri): Boolean = uri.toString() in held

    /**
     * How far short of where the queue reads from a continuation its stream
     * is opened and aimed, so that it holds the frames on both sides of the
     * seam: further than any audio frame.
     */
    const val LAND_PROBE_US = 1_000_000L

    /**
     * How far short of the old stream's end, on top of a whole frame, the
     * continuation is landed — see `RenditionSeam`, which cuts it to the
     * sample. It has to hold the song from before the seam by more than the
     * run-in one encoder adds and the other leaves out
     * ([RenditionSeam.WINDOW_US]), or there is a gap at the seam that nothing
     * can fill.
     */
    const val SEAM_LOOKBACK_US = 100_000L

    /** An offset is in whole seconds, so a stream begins up to this short of where it was wanted. */
    const val OFFSET_SLACK_US = 2_000_000L
}

/**
 * Whether a waiting handover's continuation is on course to hold the song
 * through its cut.
 *
 * The question the fixed deadline used to answer with a clock is really a
 * question about rates. What decides the seam is how far ahead of the
 * playhead the continuation's bytes are — its *lead* — and whether that lead
 * will still cover the cut plus its margin when the playhead arrives there.
 * The lead starts at the landing probe, one second, and moves at the
 * difference of two rates: the network's, filling the continuation, against
 * the song's, spending it. A link that delivers the rendition a shade faster
 * than it is heard builds the lead forever and will cover any cut; a link a
 * shade slower spends the probe lead and stalls wherever the playhead
 * catches it.
 *
 * So the forecast samples that lead as the loop polls, reads its slope, and
 * projects it to the cut:
 *
 *  - **The lead is below the margin, close to the cut** — the playhead is
 *    eating the hole the continuation is about to be. No projection needed;
 *    the seam is not coming. Further out it proves nothing: a stream that
 *    took two seconds to open starts behind the playhead, and on any network
 *    worth moving to it is past it again a moment later.
 *  - **Projected below the margin** — the rates say the playhead reaches the
 *    cut before the continuation covers it. Given up early, while there is
 *    still enough of the old buffer left for the lesser rendition to be
 *    fetched and land without a stop.
 *  - **Projected to cover it** — waited for, *however long the buffer
 *    lasts*. The fixed eight-second deadline used to give up here — on
 *    handovers whose lead was flat and healthy, merely needing more of the
 *    song than the clock allowed — and that re-aim is what left whole
 *    tracks playing out on the lesser rendition after a flip.
 *
 * Purely arithmetic, so the phone's own link rates can be replayed in tests.
 */
internal class SeamForecast {

    /** What the loop should do next, as of the last [forecast]. */
    enum class Verdict {
        /** Keep waiting: the seam is on course, or not yet knowable. */
        KEEP,

        /** Give the handover up: the cut will not be covered. */
        GIVE_UP,
    }

    private var firstSlackUs = C.TIME_UNSET
    private var firstAtMs = 0L
    private var lastSlackUs = C.TIME_UNSET
    private var lastAtMs = 0L

    /**
     * Records where the continuation's lead stood at [nowMs]: [bufferedUs]
     * against [positionUs], both of them the player's own reading of that
     * instant.
     */
    fun sample(positionUs: Long, bufferedUs: Long, nowMs: Long) {
        val slackUs = bufferedUs - positionUs
        if (firstSlackUs == C.TIME_UNSET) {
            firstSlackUs = slackUs
            firstAtMs = nowMs
        } else if (nowMs - firstAtMs > WINDOW_MS) {
            // The slope is read over a window that slides once it is this
            // wide: a rate averaged since the flip would carry the resolve
            // and the connect inside it, seconds of loading nothing, and
            // read a link that has since settled as one that cannot keep up.
            firstSlackUs = lastSlackUs
            firstAtMs = lastAtMs
        }
        lastSlackUs = slackUs
        lastAtMs = nowMs
    }

    /**
     * Whether a continuation whose lead stands at [lastSlackUs] will still
     * hold the song through [cutUs] when the playhead — at [positionUs] —
     * gets there. `null` until samples a [WINDOW_MS] window wide have given
     * the slope something to stand on; the caller keeps its own fixed
     * deadline for that stretch.
     */
    fun forecast(cutUs: Long, positionUs: Long): Verdict? {
        val slackUs = lastSlackUs
        if (slackUs == C.TIME_UNSET) return null
        if (slackUs < NEW_READY_MARGIN_US && cutUs - positionUs <= CATCH_UP_US) return Verdict.GIVE_UP
        if (lastAtMs - firstAtMs < WINDOW_MS || firstSlackUs == C.TIME_UNSET) return null
        val rateUsPerMs = (lastSlackUs - firstSlackUs).toDouble() / (lastAtMs - firstAtMs).toDouble()
        val remainingMs = ((cutUs - positionUs) / 1_000L).coerceAtLeast(0L)
        val projectedUs = slackUs + (rateUsPerMs * remainingMs).toLong()
        return if (projectedUs < NEW_READY_MARGIN_US + PROJECTION_SLACK_US) {
            Verdict.GIVE_UP
        } else {
            Verdict.KEEP
        }
    }

    companion object {
        /** How far apart two lead samples must be before the slope means anything. */
        const val WINDOW_MS = 1_000L

        /**
         * Room over the coverage margin the projection insists on. A rate
         * read from the last second answers for the next ten; a quarter of a
         * second of doubt on top of the margin absorbs the difference.
         */
        const val PROJECTION_SLACK_US = 250_000L

        /**
         * How near the cut a continuation still behind the playhead is given
         * up on without waiting for a rate — what the lesser rendition needs
         * to be fetched again and carry the song on without a gap.
         */
        const val CATCH_UP_US = 8_000_000L
    }
}

/**
 * Every media source the player owns, wrapped so a playing track can be cut
 * short and its continuation started mid-way — the two moves a
 * [RenditionHandover] makes, neither of which rebuilds the period that is
 * playing.
 *
 * One factory per player: the sources a player created are the only ones its
 * playback thread may touch.
 */
@UnstableApi
class SpliceMediaSourceFactory(private val base: MediaSource.Factory) : MediaSource.Factory by base {
    /**
     * Every source made for a URI. The same song can sit in the queue more
     * than once, and which copy is playing is not this factory's to know.
     */
    private val sources = ConcurrentHashMap<String, CopyOnWriteArrayList<SpliceMediaSource>>()
    private val starts = ConcurrentHashMap<String, Long>()

    /** The handover in flight, whose two sides this factory's sources may be. */
    @Volatile var handover: RenditionHandover? = null

    /** The handover whose continuation the next source for [uri] starts, in µs of its own time. */
    fun startAt(uri: Uri, positionUs: Long) {
        starts[uri.toString()] = positionUs
    }

    private fun every(uri: Uri, work: SpliceMediaSource.() -> Unit) {
        sources[uri.toString()]?.forEach(work)
    }

    /** Ends the item's period at [endUs] — see [SpliceMediaSource.cut]. */
    fun cut(uri: Uri, endUs: Long) = every(uri) { cut(endUs) }

    /** Takes that cut back — see [SpliceMediaSource.uncut]. */
    fun uncut(uri: Uri) = every(uri) { uncut() }

    /** A reached continuation is an ordinary item — see [SpliceMediaSource.clearStart]. */
    fun clearStart(uri: Uri) = every(uri) { clearStart() }

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val child = base.createMediaSource(mediaItem)
        val uri = mediaItem.localConfiguration?.uri?.toString() ?: return child
        val offsetUs = mediaItem.localConfiguration?.uri?.let(::streamOffsetUs) ?: 0L
        val source = SpliceMediaSource(child, uri, starts.remove(uri), offsetUs) { handover }
        sources.getOrPut(uri) { CopyOnWriteArrayList() }.add(source)
        return source
    }
}

/**
 * One item's source. It forwards everything to the real source and rewrites
 * only the timeline it publishes, on demand:
 *
 *  - **cut short** ([cut]): the item's *period* ends at the cut while its
 *    window keeps the track's full length, so the queue does not shift under
 *    the listener, and the continuation that follows is offset from the cut
 *    rather than from the end of the track. The period itself is told to stop
 *    reading at the cut (`setEndPositionUs`), which is what makes the player
 *    count it as fully loaded and move on to loading the next one. [uncut]
 *    takes it back, for a cut whose continuation is not coming.
 *  - **started mid-way** (`startAt`): the item's default position is the
 *    instant it continues from, so when the queue reaches it the position the
 *    listener sees does not jump back to zero.
 *  - **begun mid-way** (`offsetUs`): the stream itself holds only the end of
 *    the track — see [TranscodeOffset] — and is told in the track's time.
 *
 * Must only be touched from the player's playback thread.
 */
@UnstableApi
internal class SpliceMediaSource(
    child: MediaSource,
    private val uri: String,
    startUs: Long?,
    private val offsetUs: Long,
    private val inFlight: () -> RenditionHandover?,
) : WrappingMediaSource(child) {
    private var childTimeline: Timeline? = null
    private var cutEndUs = C.TIME_END_OF_SOURCE
    private var startUs: Long = startUs ?: C.TIME_UNSET
    private val periods = ArrayList<SpliceMediaPeriod>()

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        childTimeline = newTimeline
        refreshSourceInfo(rewritten(newTimeline))
    }

    private fun rewritten(base: Timeline): Timeline {
        val end = cutEndUs
        val start = startUs
        if (end == C.TIME_END_OF_SOURCE && start == C.TIME_UNSET && offsetUs == 0L) return base
        return object : Timeline() {
            override fun getWindowCount(): Int = base.windowCount

            override fun getPeriodCount(): Int = base.periodCount

            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
                base.getWindow(windowIndex, window, defaultPositionProjectionUs)
                if (offsetUs > 0L) {
                    if (window.durationUs != C.TIME_UNSET) window.durationUs += offsetUs
                    // The stream cannot be moved about in, but the track can:
                    // a seek opens another stream from there — see
                    // `PlaybackService.followSeek`.
                    window.isSeekable = true
                }
                if (start != C.TIME_UNSET) window.defaultPositionUs = start
                return window
            }

            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
                base.getPeriod(periodIndex, period, setIds)
                if (offsetUs > 0L && period.durationUs != C.TIME_UNSET) period.durationUs += offsetUs
                if (end != C.TIME_END_OF_SOURCE &&
                    (period.durationUs == C.TIME_UNSET || period.durationUs > end)
                ) {
                    period.durationUs = end
                }
                return period
            }

            override fun getIndexOfPeriod(uid: Any): Int = base.getIndexOfPeriod(uid)

            override fun getUidOfPeriod(periodIndex: Int): Any = base.getUidOfPeriod(periodIndex)
        }
    }

    private fun describe(flip: RenditionHandover) = "${flip.from.name} to ${flip.to.name}"

    /** The handover this source is a side of, if any. */
    private fun handoverFor() =
        inFlight()?.let { flip -> flip.takeIf { it.oldUri.toString() == uri || it.newUri.toString() == uri } }

    /**
     * Ends this item's period at [endUs] and republishes the timeline. May be
     * called again with a nearer end while the period is still playing.
     */
    fun cut(endUs: Long) {
        val flip = handoverFor() ?: return
        cutEndUs = endUs
        periods.forEach { wrapped ->
            // The period was here before the handover was, so only now do
            // its streams learn which side of it they are on.
            wrapped.handover = flip
            wrapped.inner.setEndPositionUs(endUs)
        }
        republish()
        // Said once per item, by the copy that holds its periods.
        if (periods.isNotEmpty()) {
            TrackLog.d("SpaceMusic", "rendition splice: ${describe(flip)} ends at ${endUs / 1000}ms", about = uri)
        }
    }

    /**
     * Takes the cut back: the item loads and plays out to its end again. The
     * cut only ever exists for the sake of its continuation, so a handover
     * given up before its seam leaves the track whole — including in the
     * history, where a later "previous" finds it and plays it from the top.
     */
    fun uncut() {
        if (cutEndUs == C.TIME_END_OF_SOURCE) return
        cutEndUs = C.TIME_END_OF_SOURCE
        periods.forEach { it.inner.setEndPositionUs(C.TIME_END_OF_SOURCE) }
        republish()
    }

    /** A continuation that has been reached is an ordinary item from here on. */
    fun clearStart() {
        if (startUs == C.TIME_UNSET) return
        startUs = C.TIME_UNSET
        republish()
    }

    private fun republish() {
        childTimeline?.let { refreshSourceInfo(rewritten(it)) }
    }

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        val real = super.createPeriod(id, allocator, (startPositionUs - offsetUs).coerceAtLeast(0L))
        val inner = if (offsetUs > 0L) OffsetMediaPeriod(real, offsetUs) else real
        val wrapped = SpliceMediaPeriod(inner, real, uri, landing = startUs != C.TIME_UNSET, offsetUs = offsetUs)
        wrapped.handover = handoverFor()
        if (cutEndUs != C.TIME_END_OF_SOURCE) inner.setEndPositionUs(cutEndUs)
        periods.add(wrapped)
        return wrapped
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val wrapped = mediaPeriod as? SpliceMediaPeriod ?: return super.releasePeriod(mediaPeriod)
        periods.removeAll { it === wrapped }
        if (periods.isEmpty()) RenditionSplice.forget(uri)
        super.releasePeriod(wrapped.real)
    }
}

/**
 * A media period that knows which side of a [RenditionHandover] it is on. All
 * of the period's own behaviour is the real period's; this only watches the
 * samples the renderer reads, because the one thing the handover needs that
 * nothing else can tell it is *when the old stream actually stopped*.
 */
@UnstableApi
private class SpliceMediaPeriod(
    @JvmField val inner: MediaPeriod,
    /** The period the wrapped source made, which is the one it has to be given back. */
    @JvmField val real: MediaPeriod,
    @JvmField val uri: String,
    /** Whether this is a continuation, whose stream has to hold the song from before the seam. */
    private val landing: Boolean,
    private val offsetUs: Long,
) : MediaPeriod by inner {
    private var selected = false

    /** Set on the playback thread once a handover claims this period. */
    @Volatile var handover: RenditionHandover? = null

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<out SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        // The period matches the streams it handed out last time by identity,
        // so it is handed the real ones and gets the wrappers back afterwards.
        val kept = arrayOfNulls<SpliceSampleStream>(streams.size)
        val real = arrayOfNulls<SampleStream>(streams.size)
        for (i in streams.indices) {
            val stream = streams[i]
            if (stream is SpliceSampleStream) {
                kept[i] = stream
                real[i] = stream.inner
            } else {
                real[i] = stream
            }
        }
        // A continuation's stream opens a second short of where the queue
        // reads from it, so that it holds the frames on both sides of the
        // seam — see [SpliceSampleStream]. The queue is told none of this: it
        // goes on measuring the item from where it asked, which is where the
        // old one ends, so the two share one clock and the position the
        // listener sees runs straight across. Told the truth instead, it
        // would lay the stream's first sample against the old one's last, and
        // a transcode — which can only be opened at its first byte — would
        // show the song starting over at the seam.
        val opening = !selected && selections.any { it != null }
        if (opening) selected = true
        val askUs = if (opening && landing) (positionUs - RenditionSplice.LAND_PROBE_US).coerceAtLeast(0L) else positionUs
        val answerUs = inner.selectTracks(selections, mayRetainStreamFlags, real, streamResetFlags, askUs)
        val position = when {
            opening && landing && answerUs <= positionUs -> positionUs
            // Opened on the second before the one asked for: the renderer
            // decodes up to it and plays from there.
            offsetUs > 0L && answerUs in (positionUs - RenditionSplice.OFFSET_SLACK_US)..positionUs -> positionUs
            else -> answerUs
        }
        @Suppress("UNCHECKED_CAST")
        val out = streams as Array<SampleStream?>
        for (i in streams.indices) {
            val stream = real[i] ?: continue
            val wrapper = kept[i]
            out[i] = if (wrapper != null && wrapper.inner === stream) {
                wrapper
            } else {
                // Only audio carries the song: the other tracks of the same
                // stream (its tags) say nothing about where it stopped.
                val audio = selections[i]?.getSelectedFormat()?.sampleMimeType?.startsWith("audio/") == true
                SpliceSampleStream(stream, this, audio)
            }
        }
        return position
    }

    override fun getBufferedPositionUs(): Long {
        val position = inner.getBufferedPositionUs()
        RenditionSplice.noteBuffered(uri, position)
        val flip = handover
        if (flip != null && uri == flip.newUri.toString()) {
            when {
                position == C.TIME_END_OF_SOURCE -> flip.newEnded = true
                flip.newBufferedUs == C.TIME_UNSET -> {
                    flip.newOpenedUs = position
                    flip.newBufferedUs = position
                }
                position > flip.newBufferedUs -> flip.newBufferedUs = position
            }
        }
        return position
    }
}

/**
 * One track's samples on their way to a renderer. On the old side of a
 * handover it notes the last timestamps it handed over — how far ahead of
 * the listener the renderer has read, and, once the stream ends, exactly
 * where it stopped; on the new side it skips to that instant, so the
 * continuation picks up where the old one stopped instead of repeating the
 * part of the song it fetched ahead of the seam.
 *
 * It cannot skip to the sample: frames are whole, so it lands the continuation
 * on the frame that starts just short of the old stream's end, and
 * [com.spacemusic.playback.audio.RenditionSeam] cuts the overlap away in the
 * sink, where both renditions are PCM.
 */
@UnstableApi
private class SpliceSampleStream(
    @JvmField val inner: SampleStream,
    private val owner: SpliceMediaPeriod,
    private val audio: Boolean,
) : SampleStream by inner {

    private var lastTimeUs = C.TIME_UNSET
    private var beforeLastUs = C.TIME_UNSET
    private var aligned = false
    private var aimed = false
    private var frameUs = C.TIME_UNSET

    override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        val flip = owner.handover
            ?: return inner.readData(formatHolder, buffer, readFlags)
        return when {
            owner.uri == flip.newUri.toString() -> readFromSeam(flip, formatHolder, buffer, readFlags)
            audio -> readToCut(flip, formatHolder, buffer, readFlags)
            else -> inner.readData(formatHolder, buffer, readFlags)
        }
    }

    private fun readToCut(
        flip: RenditionHandover,
        formatHolder: FormatHolder,
        buffer: DecoderInputBuffer,
        readFlags: Int,
    ): Int {
        val result = inner.readData(formatHolder, buffer, readFlags)
        if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream) {
            // A peek hands over the same timestamp twice; only a new one moves.
            if (buffer.timeUs != lastTimeUs) {
                beforeLastUs = lastTimeUs
                lastTimeUs = buffer.timeUs
                flip.oldReadUs = lastTimeUs
            }
        }
        // The stream has run out: either read to its end, or — what a renderer
        // that stops at the last sample's end-of-stream flag does — with that
        // last sample, and nothing read after it.
        val spent = result == C.RESULT_END_OF_INPUT || (result == C.RESULT_BUFFER_READ && buffer.isEndOfStream)
        if (spent && flip.oldEndUs == C.TIME_UNSET) {
            flip.oldEndUs = endedAt(flip)
            TrackLog.d(
                "SpaceMusic",
                "rendition splice: the ${flip.from.name} stream gave its last sample at ${lastTimeUs / 1000}ms",
                about = owner.uri,
            )
        }
        return result
    }

    /**
     * Where the last sample handed over ends. Frames of one audio stream are
     * all one length — a FLAC frame, an MP3 frame — so the last one is as long
     * as the one before it. Anything that does not look like that (a stream
     * that changed frame size, or gave up nothing) falls back to the cut
     * itself, which is only ever a frame early.
     */
    private fun endedAt(flip: RenditionHandover): Long {
        val last = lastTimeUs
        val before = beforeLastUs
        val frame = if (last == C.TIME_UNSET || before == C.TIME_UNSET) 0L else last - before
        return if (frame <= 0L || frame > MAX_FRAME_US) flip.cutUs else last + frame
    }

    private fun readFromSeam(
        flip: RenditionHandover,
        formatHolder: FormatHolder,
        buffer: DecoderInputBuffer,
        readFlags: Int,
    ): Int {
        if (aligned) return inner.readData(formatHolder, buffer, readFlags)
        // Where the old stream stopped: said by its last read once it has
        // ended, and until then the cut it was given.
        val from = flip.oldEndUs.takeIf { it != C.TIME_UNSET } ?: flip.cutUs
        if (from == C.TIME_END_OF_SOURCE) return inner.readData(formatHolder, buffer, readFlags)
        // Skipped in one move rather than read through — the continuation
        // may hold seconds of the song ahead of the seam — to a second short
        // of it, which is further than any frame.
        if (!aimed) {
            aimed = true
            inner.skipData(from - RenditionSplice.LAND_PROBE_US)
        }
        if (frameUs == C.TIME_UNSET) {
            // How long this stream's frames are, read off its first two. Every
            // frame of one audio stream is the same length, and two of them a
            // second short of the seam cost nothing.
            // Timestamps only: the buffer the renderer hands over at this
            // point may have no room for a sample's bytes.
            val result = inner.readData(formatHolder, buffer, SampleStream.FLAG_OMIT_SAMPLE_DATA)
            if (result != C.RESULT_BUFFER_READ) return result
            if (buffer.isEndOfStream) {
                aligned = true
                return inner.readData(formatHolder, buffer, readFlags)
            }
            val firstUs = buffer.timeUs
            val next = inner.readData(
                formatHolder, buffer, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA,
            )
            if (next != C.RESULT_BUFFER_READ) return next
            frameUs = (buffer.timeUs - firstUs).takeIf { it > 0L && it <= MAX_FRAME_US } ?: 0L
        }
        // A whole frame, and a look-back, before the old stream ended. Frames
        // begin where they begin, so the nearest one is up to half a frame
        // past the seam or short of it — the song loses or repeats that much.
        // Landed short instead, it overlaps the end of the old rendition, and
        // the sink cuts it to the sample where that one stopped; see
        // [com.spacemusic.playback.audio.RenditionSeam]. A stream can only be
        // aimed forward, so the nearest frame is the first to start at or
        // after this.
        val aimUs = from - frameUs - RenditionSplice.SEAM_LOOKBACK_US
        // And again on every read until a sample past the seam comes back: a
        // skip against a stream with nothing in it yet moves nothing.
        inner.skipData(aimUs)
        while (true) {
            val result = inner.readData(formatHolder, buffer, readFlags)
            if (result != C.RESULT_BUFFER_READ) return result
            if (buffer.timeUs >= aimUs) {
                aligned = true
                flip.landedUs = buffer.timeUs
                // Both ends are in the track's own time here: a stream's
                // samples only take on the queue's clock past this point.
                flip.landingShortUs = (from - buffer.timeUs).coerceAtLeast(0L)
                TrackLog.d(
                    "SpaceMusic",
                    "rendition splice: the ${flip.to.name} stream is landed at ${buffer.timeUs / 1000}ms " +
                        "(the old stream ended at ${from / 1000}ms)",
                    about = owner.uri,
                )
                return result
            }
            // A sample from before the seam, left behind by a skip that ran
            // past the end of what was buffered: the old rendition has played
            // this part of the song already.
            if (readFlags and SampleStream.FLAG_PEEK != 0) return C.RESULT_NOTHING_READ
            buffer.clear()
        }
    }
}

private const val NEW_READY_MARGIN_US = 500_000L

/** Longer than any audio frame; a "frame" beyond this is not one. */
private const val MAX_FRAME_US = 1_000_000L
