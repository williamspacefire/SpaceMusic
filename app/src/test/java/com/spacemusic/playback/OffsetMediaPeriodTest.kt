package com.spacemusic.playback

import androidx.media3.common.C
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A stream that begins at 90s of its track, seen from the queue. */
class OffsetMediaPeriodTest {

    private class Transcode : MediaPeriod {
        var bufferedUs = 0L
        var endUs = C.TIME_UNSET
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) = callback.onPrepared(this)
        override fun maybeThrowPrepareError() = Unit
        override fun getTrackGroups(): TrackGroupArray = TrackGroupArray.EMPTY
        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<out SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long,
        ) = 0L
        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = Unit
        override fun readDiscontinuity() = C.TIME_UNSET
        override fun seekToUs(positionUs: Long) = 0L
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) = 0L
        override fun getBufferedPositionUs() = bufferedUs
        override fun getNextLoadPositionUs() = bufferedUs
        override fun continueLoading(loadingInfo: LoadingInfo) = true
        override fun isLoading() = true
        override fun reevaluateBuffer(positionUs: Long) = Unit
        override fun setEndPositionUs(endPositionUs: Long): Long = endPositionUs.also { endUs = it }
    }

    private val transcode = Transcode()
    private val period = OffsetMediaPeriod(transcode, 90_000_000L)

    @Test
    fun `positions are the track's own`() {
        transcode.bufferedUs = 5_000_000L
        assertEquals(95_000_000L, period.bufferedPositionUs)
        assertEquals(95_000_000L, period.nextLoadPositionUs)
        assertEquals(C.TIME_UNSET, period.readDiscontinuity())
        transcode.bufferedUs = C.TIME_END_OF_SOURCE
        assertEquals(C.TIME_END_OF_SOURCE, period.bufferedPositionUs)
    }

    @Test
    fun `a cut lands where the track says, and can be taken back`() {
        assertEquals(120_000_000L, period.setEndPositionUs(120_000_000L))
        assertEquals(30_000_000L, transcode.endUs)
        period.setEndPositionUs(C.TIME_END_OF_SOURCE)
        assertEquals(C.TIME_END_OF_SOURCE, transcode.endUs)
    }

    @Test
    fun `an answer is taken for a transcode only when it cannot be the file`() {
        assertTrue(TranscodeOffset.isTranscode("audio/aac", "flac"))
        assertTrue(TranscodeOffset.isTranscode("audio/aac; charset=x", "mp3"))
        assertFalse(TranscodeOffset.isTranscode("audio/flac", "flac"))
        assertFalse(TranscodeOffset.isTranscode("audio/mpeg", "mp3"))
        assertTrue(TranscodeOffset.isTranscoded(921, 192))
        assertFalse(TranscodeOffset.isTranscoded(128, 192))
        assertFalse(TranscodeOffset.isTranscoded(null, 192))
    }
}
