package com.spacemusic.playback

import android.net.Uri
import androidx.media3.common.C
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
import java.util.concurrent.ConcurrentHashMap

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
    /** Where the old rendition stops: the end of the buffer it had at the flip. */
    @Volatile var cutUs: Long = C.TIME_END_OF_SOURCE

    /** Whether the continuation has taken over. */
    @Volatile var reached: Boolean = false

    /**
     * The exact instant the old stream ran out — the timestamp of the first
     * sample it gave up, published by its last read. [C.TIME_UNSET] until the
     * stream has been read to the cut.
     */
    @Volatile var oldEndUs: Long = C.TIME_UNSET

    /** How far the new rendition has buffered, in its own time; [C.TIME_UNSET] until it exists. */
    @Volatile var newBufferedUs: Long = C.TIME_UNSET

    /** Whether the new rendition has buffered past the cut. */
    fun newCoversCut(): Boolean =
        newBufferedUs != C.TIME_UNSET && newBufferedUs >= cutUs + NEW_READY_MARGIN_US
}

/** The old stream of a handed-over track fetches nothing more — see [PlaybackService]. */
object RenditionSplice {
    private val held = ConcurrentHashMap.newKeySet<String>()

    fun hold(uri: Uri) {
        held.add(uri.toString())
    }

    fun release(uri: Uri) {
        held.remove(uri.toString())
    }

    fun isHeld(uri: Uri): Boolean = uri.toString() in held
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
    private val sources = ConcurrentHashMap<String, SpliceMediaSource>()
    private val starts = ConcurrentHashMap<String, Long>()

    /** The handover in flight, whose two sides this factory's sources may be. */
    @Volatile var handover: RenditionHandover? = null

    /** The handover whose continuation the next source for [uri] starts, in µs of its own time. */
    fun startAt(uri: Uri, positionUs: Long) {
        starts[uri.toString()] = positionUs
    }

    internal fun source(uri: Uri): SpliceMediaSource? = sources[uri.toString()]

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val child = base.createMediaSource(mediaItem)
        val uri = mediaItem.localConfiguration?.uri?.toString() ?: return child
        val source = SpliceMediaSource(child, uri, starts.remove(uri)) { handover }
        sources[uri] = source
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
 *
 * Must only be touched from the player's playback thread.
 */
@UnstableApi
internal class SpliceMediaSource(
    child: MediaSource,
    private val uri: String,
    startUs: Long?,
    private val inFlight: () -> RenditionHandover?,
) : WrappingMediaSource(child) {
    private var childTimeline: Timeline? = null
    private var cutEndUs = C.TIME_END_OF_SOURCE
    private var startUs: Long = startUs ?: C.TIME_UNSET
    private val periods = ArrayList<Pair<SpliceMediaPeriod, MediaPeriod>>()

    override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
        childTimeline = newTimeline
        refreshSourceInfo(rewritten(newTimeline))
    }

    private fun rewritten(base: Timeline): Timeline {
        val end = cutEndUs
        val start = startUs
        if (end == C.TIME_END_OF_SOURCE && start == C.TIME_UNSET) return base
        return object : Timeline() {
            override fun getWindowCount(): Int = base.windowCount

            override fun getPeriodCount(): Int = base.periodCount

            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
                base.getWindow(windowIndex, window, defaultPositionProjectionUs)
                if (start != C.TIME_UNSET) window.defaultPositionUs = start
                return window
            }

            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
                base.getPeriod(periodIndex, period, setIds)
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

    /** Ends this item's period at [endUs] and republishes the timeline. */
    fun cut(endUs: Long) {
        val flip = handoverFor() ?: return
        cutEndUs = endUs
        periods.forEach { (wrapped, inner) -> inner.setEndPositionUs(endUs) }
        republish()
        TrackLog.d("SpaceMusic", "rendition splice: ${describe(flip)} ends at ${endUs / 1000}ms", about = uri)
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
        periods.forEach { (_, inner) -> inner.setEndPositionUs(C.TIME_END_OF_SOURCE) }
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
        val inner = super.createPeriod(id, allocator, startPositionUs)
        val wrapped = SpliceMediaPeriod(inner, uri)
        wrapped.handover = handoverFor()
        if (cutEndUs != C.TIME_END_OF_SOURCE) inner.setEndPositionUs(cutEndUs)
        periods.add(wrapped to inner)
        return wrapped
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val wrapped = mediaPeriod as? SpliceMediaPeriod ?: return super.releasePeriod(mediaPeriod)
        periods.removeAll { it.first === wrapped }
        super.releasePeriod(wrapped.inner)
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
    @JvmField val uri: String,
) : MediaPeriod by inner {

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
        val position = inner.selectTracks(selections, mayRetainStreamFlags, real, streamResetFlags, positionUs)
        @Suppress("UNCHECKED_CAST")
        val out = streams as Array<SampleStream?>
        for (i in streams.indices) {
            val stream = real[i] ?: continue
            val wrapper = kept[i]
            out[i] = if (wrapper != null && wrapper.inner === stream) wrapper else SpliceSampleStream(stream, this)
        }
        return position
    }

    override fun getBufferedPositionUs(): Long {
        val position = inner.getBufferedPositionUs()
        val flip = handover
        if (flip != null && uri == flip.newUri.toString() && position != C.TIME_END_OF_SOURCE &&
            (flip.newBufferedUs == C.TIME_UNSET || position > flip.newBufferedUs)
        ) {
            flip.newBufferedUs = position
        }
        return position
    }
}

/**
 * One track's samples on their way to a renderer. On the old side of a
 * handover it notes the last timestamps it handed over, so that when the
 * stream ends it can say exactly where; on the new side it withholds samples
 * until that instant, so the continuation picks up where the old one stopped
 * instead of repeating the first frames it fetched.
 */
@UnstableApi
private class SpliceSampleStream(
    @JvmField val inner: SampleStream,
    private val owner: SpliceMediaPeriod,
) : SampleStream by inner {

    private var lastTimeUs = C.TIME_UNSET
    private var beforeLastUs = C.TIME_UNSET
    private var aligned = false

    override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        val flip = owner.handover
            ?: return inner.readData(formatHolder, buffer, readFlags)
        return if (owner.uri == flip.newUri.toString()) {
            readFromSeam(flip, formatHolder, buffer, readFlags)
        } else {
            readToCut(flip, formatHolder, buffer, readFlags)
        }
    }

    private fun readToCut(
        flip: RenditionHandover,
        formatHolder: FormatHolder,
        buffer: DecoderInputBuffer,
        readFlags: Int,
    ): Int {
        val result = inner.readData(formatHolder, buffer, readFlags)
        if (result == C.RESULT_BUFFER_READ) {
            // A peek hands over the same timestamp twice; only a new one moves.
            if (buffer.timeUs != lastTimeUs) {
                beforeLastUs = lastTimeUs
                lastTimeUs = buffer.timeUs
            }
        } else if (result == C.RESULT_END_OF_INPUT && flip.oldEndUs == C.TIME_UNSET) {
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
        while (true) {
            val result = inner.readData(formatHolder, buffer, readFlags)
            if (result != C.RESULT_BUFFER_READ || aligned) return result
            val from = flip.oldEndUs.takeIf { it != C.TIME_UNSET } ?: flip.cutUs
            if (buffer.timeUs >= from) {
                aligned = true
                TrackLog.d(
                    "SpaceMusic",
                    "rendition splice: the ${flip.to.name} stream takes over at ${buffer.timeUs / 1000}ms",
                    about = owner.uri,
                )
                return result
            }
            buffer.clear()
        }
    }
}

private const val NEW_READY_MARGIN_US = 500_000L

/** Longer than any audio frame; a "frame" beyond this is not one. */
private const val MAX_FRAME_US = 1_000_000L
