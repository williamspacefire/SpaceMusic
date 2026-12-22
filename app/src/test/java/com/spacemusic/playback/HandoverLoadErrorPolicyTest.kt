package com.spacemusic.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * What a network flip's fetches are retried under: the socket layer saying
 * the network is not there yet goes back out immediately; the server saying
 * no does not.
 */
class HandoverLoadErrorPolicyTest {

    private val policy = HandoverLoadErrorPolicy()

    @Test
    fun `a fresh network's unknown host is a transport failure`() {
        assertNotNull(policy.transportFailure(UnknownHostException("server.local")))
    }

    @Test
    fun `a connection refused on the new route is a transport failure`() {
        assertNotNull(policy.transportFailure(ConnectException("refused")))
    }

    @Test
    fun `a timeout racing a captive portal is a transport failure`() {
        assertNotNull(policy.transportFailure(SocketTimeoutException("connect timed out")))
    }

    @Test
    fun `a socket aborted by the network switch is a transport failure`() {
        assertNotNull(policy.transportFailure(SocketException("Software caused connection abort")))
    }

    @Test
    fun `a stream cut off mid-read is a transport failure`() {
        assertNotNull(policy.transportFailure(EOFException()))
    }

    @Test
    fun `a handshake against a portal is a transport failure`() {
        assertNotNull(policy.transportFailure(SSLException("handshake timed out")))
    }

    @Test
    fun `the transport failure is found under a data source's wrapping`() {
        val wrapped = IOException(
            "the fetch failed",
            IOException("response body closed", ConnectException("network unreachable")),
        )
        val found = policy.transportFailure(wrapped)
        assertNotNull(found)
        assertEquals("network unreachable", found?.message)
    }

    @Test
    fun `a server's no is not retried early`() {
        // The resolver's "nothing could serve this" and every HTTP status
        // answer keep the stock ladder.
        assertNull(policy.transportFailure(IOException("No enabled source could serve Track")))
    }

    @Test
    fun `a stream under way keeps asking past the schedule, one that never began gives up`() {
        assertEquals(2_000L, policy.underWayRetryMs(underWay = true))
        assertEquals(androidx.media3.common.C.TIME_UNSET, policy.underWayRetryMs(underWay = false))
    }
}
