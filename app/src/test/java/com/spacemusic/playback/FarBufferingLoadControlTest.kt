package com.spacemusic.playback

import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.DefaultAllocator
import kotlin.concurrent.thread
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FarBufferingLoadControlTest {

    private fun control(pool: DefaultAllocator): DefaultLoadControl = FarBufferingLoadControl(
        pool = pool,
        maxBufferMs = 1_800_000,
        startPlaybackMs = 500,
        resumePlaybackMs = 1_500,
        ceilingBytes = 64 * 1024 * 1024,
        backBufferMs = 30_000,
        isLesserContinuation = { false },
        readsFromDisk = { false },
    )

    /** Each player prepares on a playback thread of its own. */
    private fun prepareElsewhere(control: DefaultLoadControl, player: String): Throwable? {
        var failure: Throwable? = null
        thread { failure = runCatching { control.onPrepared(PlayerId(player)) }.exceptionOrNull() }.join()
        return failure
    }

    @Test
    fun `the standby can be prepared while the other player is playing`() {
        val pool = DefaultAllocator(true, 64 * 1024)
        assertNull(prepareElsewhere(control(pool), "playing"))
        assertNull(prepareElsewhere(control(pool), "standby"))
    }

    @Test
    fun `one control between the two players is what media3 refuses`() {
        val shared = control(DefaultAllocator(true, 64 * 1024))
        assertNull(prepareElsewhere(shared, "playing"))
        assertTrue(prepareElsewhere(shared, "standby") is IllegalStateException)
    }

    @Test
    fun `a song on the phone is read a minute at a time, and not again until half of it has played`() {
        assertTrue(refillsFromDisk(refilling = true, bufferedUs = 45_000_000L))
        assertFalse(refillsFromDisk(refilling = true, bufferedUs = 60_000_000L))
        assertFalse(refillsFromDisk(refilling = false, bufferedUs = 45_000_000L))
        assertTrue(refillsFromDisk(refilling = false, bufferedUs = 29_000_000L))
    }

    @Test
    fun `two songs at once share the ceiling, but the one coming in always gets enough to sound`() {
        val ceiling = 64
        assertTrue(withinPool(poolBytes = 63, ceilingBytes = ceiling, bufferedUs = 600_000_000L))
        assertFalse(withinPool(poolBytes = 64, ceilingBytes = ceiling, bufferedUs = 30_000_000L))
        assertTrue(withinPool(poolBytes = 90, ceilingBytes = ceiling, bufferedUs = 5_000_000L))
    }
}
