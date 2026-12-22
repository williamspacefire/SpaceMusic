package com.spacemusic.playback

import androidx.media3.common.C
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection

/**
 * A stream that begins [offsetUs] into its track, told in the track's own time.
 *
 * The transcode behind it counts from zero (see [TranscodeOffset]). Shifted
 * here, everything above — the queue, the seam, the seek bar — sees one song
 * with one clock, whichever stream of it is playing. Media3 has the same class
 * and keeps it to itself.
 */
@UnstableApi
internal class OffsetMediaPeriod(
    @JvmField val inner: MediaPeriod,
    private val offsetUs: Long,
) : MediaPeriod, MediaPeriod.Callback {
    private var callback: MediaPeriod.Callback? = null

    private fun toInner(us: Long) = (us - offsetUs).coerceAtLeast(0L)

    private fun toTrack(us: Long) = if (us == C.TIME_UNSET || us == C.TIME_END_OF_SOURCE) us else us + offsetUs

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        this.callback = callback
        inner.prepare(this, toInner(positionUs))
    }

    override fun maybeThrowPrepareError() = inner.maybeThrowPrepareError()

    override fun getTrackGroups(): TrackGroupArray = inner.trackGroups

    override fun getStreamKeys(trackSelections: List<ExoTrackSelection>): List<StreamKey> =
        inner.getStreamKeys(trackSelections)

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<out SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        val real = arrayOfNulls<SampleStream>(streams.size)
        for (i in streams.indices) real[i] = (streams[i] as? Shifted)?.inner
        val position = inner.selectTracks(selections, mayRetainStreamFlags, real, streamResetFlags, toInner(positionUs))
        @Suppress("UNCHECKED_CAST")
        val out = streams as Array<SampleStream?>
        for (i in streams.indices) {
            val stream = real[i]
            if (stream == null) {
                out[i] = null
            } else if ((out[i] as? Shifted)?.inner !== stream) {
                out[i] = Shifted(stream)
            }
        }
        return toTrack(position)
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) =
        inner.discardBuffer(positionUs - offsetUs, toKeyframe)

    override fun setUsesStreamPrerollFlags() = inner.setUsesStreamPrerollFlags()

    override fun readDiscontinuity(): Long = toTrack(inner.readDiscontinuity())

    override fun seekToUs(positionUs: Long): Long = toTrack(inner.seekToUs(toInner(positionUs)))

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
        toTrack(inner.getAdjustedSeekPositionUs(toInner(positionUs), seekParameters))

    override fun getBufferedPositionUs(): Long = toTrack(inner.bufferedPositionUs)

    override fun getNextLoadPositionUs(): Long = toTrack(inner.nextLoadPositionUs)

    override fun continueLoading(loadingInfo: LoadingInfo): Boolean = inner.continueLoading(
        loadingInfo.buildUpon().setPlaybackPositionUs(loadingInfo.playbackPositionUs - offsetUs).build(),
    )

    override fun isLoading(): Boolean = inner.isLoading

    override fun reevaluateBuffer(positionUs: Long) = inner.reevaluateBuffer(positionUs - offsetUs)

    override fun setEndPositionUs(endPositionUs: Long): Long = toTrack(
        inner.setEndPositionUs(
            if (endPositionUs == C.TIME_END_OF_SOURCE) endPositionUs else endPositionUs - offsetUs,
        ),
    )

    override fun onPrepared(mediaPeriod: MediaPeriod) {
        callback?.onPrepared(this)
    }

    override fun onContinueLoadingRequested(source: MediaPeriod) {
        callback?.onContinueLoadingRequested(this)
    }

    private inner class Shifted(@JvmField val inner: SampleStream) : SampleStream {
        override fun isReady(): Boolean = inner.isReady

        override fun maybeThrowError() = inner.maybeThrowError()

        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            val result = inner.readData(formatHolder, buffer, readFlags)
            if (result == C.RESULT_BUFFER_READ) buffer.timeUs += offsetUs
            return result
        }

        override fun skipData(positionUs: Long): Int = inner.skipData(positionUs - offsetUs)

        override fun getFlags(): Int = inner.flags
    }
}
