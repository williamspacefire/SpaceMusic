package com.spacemusic.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The forecast replayed at the link rates the phone actually saw.
 *
 * The numbers are the ones the handover's window is sized around: the
 * continuation opens a second ahead of the playhead (the landing probe), the
 * cut sits fifteen seconds out, and the coverage margin is half a second —
 * so a lead held flat, or moved by the rates below, is exactly what a real
 * flip presents.
 */
class SeamForecastTest {

    private val cutUs = 15_000_000L

    /** A lead of [slackUs] at [atMs], with the playhead [positionUs] into the song. */
    private fun SeamForecast.sample(slackUs: Long, atMs: Long, positionUs: Long = atMs * 1_000L) {
        sample(positionUs, positionUs + slackUs, atMs)
    }

    @Test
    fun `a link at the song's own pace holds a flat lead and keeps the handover`() {
        val forecast = SeamForecast()
        // The probe lead, one second, never moving: the network delivers
        // exactly as fast as the song is heard.
        var at = 0L
        while (at <= 6_000L) {
            forecast.sample(slackUs = 1_000_000L, atMs = at)
            at += 250L
        }
        assertEquals(SeamForecast.Verdict.KEEP, forecast.forecast(cutUs, 6_000_000L))
    }

    @Test
    fun `a link a shade slower than the song is given up before the playhead arrives`() {
        val forecast = SeamForecast()
        // The lead spends 100ms of probe per second: at the cut it is gone.
        var at = 0L
        while (at <= 6_000L) {
            forecast.sample(slackUs = 1_000_000L - at * 100, atMs = at)
            at += 250L
        }
        assertEquals(SeamForecast.Verdict.GIVE_UP, forecast.forecast(cutUs, 6_000_000L))
    }

    @Test
    fun `a lead below the margin close to the cut is given up without a rate to read`() {
        val forecast = SeamForecast()
        forecast.sample(slackUs = 100_000L, atMs = 0L, positionUs = 8_000_000L)
        // One sample only — no slope yet — and still the verdict is out.
        assertEquals(SeamForecast.Verdict.GIVE_UP, forecast.forecast(cutUs, 8_000_000L))
    }

    @Test
    fun `a stream that opened late but loads fast is waited for`() {
        val forecast = SeamForecast()
        // Two seconds to connect: the first samples land behind the playhead,
        // and the lead then grows by two seconds every second.
        forecast.sample(slackUs = -1_000_000L, atMs = 2_000L)
        assertNull(forecast.forecast(cutUs, 2_000_000L))
        forecast.sample(slackUs = 1_000_000L, atMs = 3_000L)
        assertEquals(SeamForecast.Verdict.KEEP, forecast.forecast(cutUs, 3_000_000L))
    }

    @Test
    fun `a stream behind the playhead that is not catching up is given up`() {
        val forecast = SeamForecast()
        forecast.sample(slackUs = -1_000_000L, atMs = 2_000L)
        forecast.sample(slackUs = -1_000_000L, atMs = 3_000L)
        assertEquals(SeamForecast.Verdict.GIVE_UP, forecast.forecast(cutUs, 3_000_000L))
    }

    @Test
    fun `no samples at all leaves the verdict to the caller's own deadline`() {
        val forecast = SeamForecast()
        assertNull(forecast.forecast(cutUs, 0L))
    }

    @Test
    fun `one sample alone is not enough to project`() {
        val forecast = SeamForecast()
        forecast.sample(slackUs = 2_000_000L, atMs = 0L)
        assertNull(forecast.forecast(cutUs, 0L))
    }

    @Test
    fun `samples closer together than a second do not produce a rate`() {
        val forecast = SeamForecast()
        forecast.sample(slackUs = 2_000_000L, atMs = 0L)
        forecast.sample(slackUs = 2_000_000L, atMs = 400L)
        assertNull(forecast.forecast(cutUs, 400_000L))
    }

    @Test
    fun `a link building the lead is kept however far the cut sits`() {
        val forecast = SeamForecast()
        // Half a second of lead gained per second: coverable, at any cut.
        var at = 0L
        while (at <= 4_000L) {
            forecast.sample(slackUs = 1_000_000L + at / 2, atMs = at)
            at += 250L
        }
        assertEquals(SeamForecast.Verdict.KEEP, forecast.forecast(cutUs, 4_000_000L))
    }

    @Test
    fun `the slope is the last window's, not the average since the flip`() {
        val forecast = SeamForecast()
        // Three seconds of a link keeping ahead comfortably, then a collapse.
        // Averaged since the flip the rates cancel to zero and the collapse
        // hides; windowed, it is what the projection answers on.
        forecast.sample(slackUs = 4_000_000L, atMs = 0L)
        forecast.sample(slackUs = 5_000_000L, atMs = 1_000L)
        forecast.sample(slackUs = 6_000_000L, atMs = 2_000L)
        forecast.sample(slackUs = 5_000_000L, atMs = 3_000L)
        forecast.sample(slackUs = 4_000_000L, atMs = 4_000L)
        // Five seconds to the cut; the lead is falling at a second per second.
        assertEquals(SeamForecast.Verdict.GIVE_UP, forecast.forecast(cutUs, 4_000_000L))
    }

    @Test
    fun `a cut the playhead has reached is judged on the lead alone`() {
        val forecast = SeamForecast()
        forecast.sample(slackUs = 1_500_000L, atMs = 0L)
        forecast.sample(slackUs = 1_500_000L, atMs = 1_200L)
        // The playhead stands at the cut; only what is held matters now.
        assertEquals(SeamForecast.Verdict.KEEP, forecast.forecast(cutUs, cutUs))
        forecast.sample(slackUs = 200_000L, atMs = 2_400L, positionUs = cutUs)
        assertEquals(SeamForecast.Verdict.GIVE_UP, forecast.forecast(cutUs, cutUs))
    }

    @Test
    fun `a lead spent behind the playhead near the cut is given up outright`() {
        val forecast = SeamForecast()
        // The playhead is inside audio the continuation has not loaded.
        forecast.sample(slackUs = -300_000L, atMs = 0L, positionUs = 10_000_000L)
        assertEquals(SeamForecast.Verdict.GIVE_UP, forecast.forecast(cutUs, 10_000_000L))
    }
}
