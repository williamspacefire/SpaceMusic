package com.spacemusic.playback.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * The maths that cuts a rendition handover's seam to the sample:
 * [RenditionSeam.continuation] finds where a continuation goes on from the old
 * rendition's tail, [RenditionSeam.locate] maps the answer back into the
 * continuation's own frames.
 */
class RenditionSeamTest {

    private val rate = 44_100

    /** A music-like signal: three partials under a slow envelope, with a whisper of noise. */
    private fun song(frames: Int, seed: Long, pitch: Double = 1.0): FloatArray {
        val rnd = Random(seed)
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            val t = i.toDouble() / rate
            val env = 0.6 + 0.4 * sin(2 * PI * 3.1 * t)
            val v = env * (
                0.50 * sin(2 * PI * 220.0 * pitch * t) +
                    0.30 * sin(2 * PI * 587.3 * pitch * t) +
                    0.20 * sin(2 * PI * 1318.5 * pitch * t)
                ) + (rnd.nextDouble() - 0.5) * 0.02
            out[i] = v.toFloat()
        }
        return out
    }

    @Test
    fun `the continuation is found where the tail reappears`() {
        val track = song(20_000, seed = 1)
        val tailFrames = 882 // 20 ms
        val tail = track.copyOfRange(9_000, 9_000 + tailFrames)
        // The continuation landed 200 frames before the old stream stopped.
        val fresh = track.copyOfRange(8_800, 8_800 + 2_500)
        // The old stream stopped at continuation frame 1082 (9882 - 8800).
        val found = RenditionSeam.continuation(
            tail = tail,
            fresh = fresh,
            expectedLag = 1_082 - tailFrames,
            window = 300,
        )
        assertNotNull(found)
        assertEquals(1_082, found!!.at)
        assertTrue("confidence ${found.confidence}", found.confidence > 0.95f)
    }

    @Test
    fun `a run-in an encoder adds is followed past where the clocks put the seam`() {
        val track = song(20_000, seed = 2)
        val tailFrames = 882
        // The tail sits 50 frames later in the song than the clocks claim the
        // old stream stopped at: the continuation's encoder carries a run-in
        // the lossless master does not.
        val tail = track.copyOfRange(9_050, 9_050 + tailFrames)
        val fresh = track.copyOfRange(8_800, 8_800 + 2_500)
        val found = RenditionSeam.continuation(
            tail = tail,
            fresh = fresh,
            expectedLag = 1_082 - tailFrames,
            window = 300,
        )
        // The answer is where the song actually goes on — continuation frame
        // 1132 — fifty frames past what the clocks put the seam at.
        assertNotNull(found)
        assertEquals(1_132, found!!.at)
        assertTrue("confidence ${found.confidence}", found.confidence > 0.95f)
    }

    @Test
    fun `the true seam wins over a repeating stretch one period away`() {
        // A pure tone repeats exactly: the stretch one period past the seam
        // matches the tail as well as the seam itself does. The one nearer
        // where the clocks put the seam is the answer.
        val period = 441 // 100 Hz at 44.1 kHz
        val track = FloatArray(20_000) { i -> (0.6 * sin(2 * PI * 100.0 * i / rate)).toFloat() }
        val tailFrames = 2 * period
        val tail = track.copyOfRange(9_000, 9_000 + tailFrames)
        val fresh = track.copyOfRange(8_800, 8_800 + 2_500)
        val found = RenditionSeam.continuation(
            tail = tail,
            fresh = fresh,
            expectedLag = 1_082 - tailFrames,
            window = 3 * period,
        )
        assertNotNull(found)
        assertEquals(1_082, found!!.at)
    }

    @Test
    fun `a tail of silence is not matched anywhere`() {
        val fresh = song(4_000, seed = 3)
        val found = RenditionSeam.continuation(
            tail = FloatArray(882),
            fresh = fresh,
            expectedLag = 500,
            window = 300,
        )
        assertNull(found)
    }

    @Test
    fun `an unrelated continuation is not matched`() {
        val tail = song(882, seed = 4, pitch = 1.0)
        val fresh = song(4_000, seed = 5, pitch = 1.5)
        val found = RenditionSeam.continuation(
            tail = tail,
            fresh = fresh,
            expectedLag = 500,
            window = 300,
        )
        assertNull(found)
    }

    @Test
    fun `a window past the end of the continuation is cut back to fit`() {
        val track = song(20_000, seed = 6)
        val tailFrames = 882
        val tail = track.copyOfRange(9_000, 9_000 + tailFrames)
        // The continuation runs out 50 frames past the seam: the window asked
        // for would reach past its end, and the search still finds the seam.
        val fresh = track.copyOfRange(8_800, 8_800 + 1_132)
        val found = RenditionSeam.continuation(
            tail = tail,
            fresh = fresh,
            expectedLag = 1_082 - tailFrames,
            window = 3_000,
        )
        assertNotNull(found)
        assertEquals(1_082, found!!.at)
    }

    @Test
    fun `locate maps the match back into the continuation's own frames`() {
        val track = song(24_000, seed = 7)
        val channels = 2
        val tailFrames = 882
        // The old rendition stopped at frame 1_582 of the stretch the seam
        // holds, its tail being the 882 frames before that.
        val clocks = 1_582
        val tail = FloatArray(tailFrames * channels) { i -> track[i / channels + 9_700] }
        val fresh = FloatArray(2_500 * channels) { i -> track[i / channels + 9_000] }
        val found = RenditionSeam.locate(
            tail = tail,
            tailFrom = 0,
            fresh = fresh,
            freshFrames = 2_500,
            freshFrom = 0,
            clocks = clocks,
            window = 300,
            channels = channels,
        )
        assertNotNull(found)
        assertEquals(clocks, found!!.at)
        assertTrue(found.confidence > 0.95f)
    }

    @Test
    fun `a continuation entered part-way still answers in the stream's own frames`() {
        val track = song(24_000, seed = 11)
        val clocks = 1_582
        val tail = track.copyOfRange(9_700, 9_700 + 882)
        // Only what the search needs is decoded, from frame 100 of the held
        // stretch on; the answer still comes back in the held stretch's frames.
        val trimmed = track.copyOfRange(9_100, 9_100 + 2_400)
        val found = RenditionSeam.locate(
            tail = tail,
            tailFrom = 0,
            fresh = trimmed,
            freshFrames = 2_400,
            freshFrom = 100,
            clocks = clocks,
            window = 300,
            channels = 1,
        )
        assertNotNull(found)
        assertEquals(clocks, found!!.at)
    }

    @Test
    fun `locate compares only as much tail as the continuation can hold`() {
        val track = song(24_000, seed = 8)
        val tailFrames = 300
        val tail = track.copyOfRange(9_582, 9_582 + tailFrames)
        val fresh = track.copyOfRange(8_800, 8_800 + 2_500)
        val found = RenditionSeam.locate(
            tail = tail,
            tailFrom = 0,
            fresh = fresh,
            freshFrames = 2_500,
            freshFrom = 0,
            clocks = 1_082,
            window = 300,
            channels = 1,
        )
        assertNotNull(found)
        assertEquals(1_082, found!!.at)
    }

    @Test
    fun `locate refuses a tail from a different song`() {
        val channels = 2
        val tailSong = song(882, seed = 9, pitch = 1.0)
        val freshSong = song(2_500, seed = 10, pitch = 1.5)
        val tail = FloatArray(882 * channels) { i -> tailSong[i / channels] }
        val fresh = FloatArray(2_500 * channels) { i -> freshSong[i / channels] }
        val found = RenditionSeam.locate(
            tail = tail,
            tailFrom = 0,
            fresh = fresh,
            freshFrames = 2_500,
            freshFrom = 0,
            clocks = 1_082,
            window = 300,
            channels = channels,
        )
        assertNull(found)
    }
}
