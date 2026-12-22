package com.spacemusic.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * The playback pipeline's own retry clock, instead of Media3's.
 *
 * The stock policy answers its first failure immediately, then waits five
 * seconds before the second retry, ten before the third. For an ordinary
 * server hiccup that is merely slow. For a network flip it is the whole bug:
 * the flip's fetches — a handover's continuation, the re-open after a stall —
 * race a connection that is seconds old, and the transport answers them with
 * `UnknownHost`, a refused socket or a timeout while DNS and routing settle.
 * Under the stock clock the retry that would have succeeded went out five
 * seconds later, and the listener heard those five seconds as silence.
 *
 * So a failure that is the *transport's* — the socket layer saying the
 * network is not there yet, as opposed to the server saying no — is retried
 * on `0, 250, 1000, 3000` ms. A network that settles within that window
 * costs the listener nothing; one that stays down gives up in about four
 * seconds and lets the ordinary recovery take over ([PlaybackService]
 * re-opens the track whole, with the resolve's own flip-window retries still
 * in front of it). Server answers — a 404, a 403, a 416 — are not transport
 * failures and keep the stock ladder: retrying them faster changes nothing
 * but the request rate.
 */
@UnstableApi
internal class HandoverLoadErrorPolicy(
    /**
     * Whether the stream of a URI is under way — see [underWayRetryMs].
     */
    private val underWay: (Uri) -> Boolean = { false },
) : DefaultLoadErrorHandlingPolicy() {

    override fun getRetryDelayMsFor(errorInfo: LoadErrorInfo): Long {
        if (transportFailure(errorInfo.exception) == null) return super.getRetryDelayMsFor(errorInfo)
        val delayMs = transportRetryMs(errorInfo.errorCount)
        if (delayMs != C.TIME_UNSET) return delayMs
        return underWayRetryMs(underWay(errorInfo.loadEventInfo.dataSpec.uri))
    }

    /**
     * What follows the schedule. A stream that never started gives up, and the
     * queue moves on. One already under way has a buffer playing, and giving
     * up on it is final — Media3 remembers the failure and raises it when that
     * buffer runs out, though the network was back minutes before. So it keeps
     * asking, quietly, for as long as there is something to play meanwhile;
     * if the buffer does run out first, the player raises the error itself.
     */
    internal fun underWayRetryMs(underWay: Boolean): Long = if (underWay) UNDER_WAY_RETRY_MS else C.TIME_UNSET

    /**
     * Four retries are asked for before the schedule runs out, where the stock
     * policy asks for three: the immediate ones are cheap, and a network that
     * needs the fifth second of settling is commoner than one that needs the
     * stock ladder's fifteenth.
     */
    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        maxOf(super.getMinimumLoadableRetryCount(dataType), 4)

    private companion object {
        const val UNDER_WAY_RETRY_MS = 2_000L
    }

    /** How soon after retry [errorCount] a transport failure goes back out. */
    private fun transportRetryMs(errorCount: Int): Long = when (errorCount) {
        1 -> 0L
        2 -> 250L
        3 -> 1_000L
        4 -> 3_000L
        else -> C.TIME_UNSET
    }

    /**
     * Whether [failure] is the network saying it is not there yet, and how
     * deep in the cause chain it says it — a data source wraps the socket's
     * own exception at least once. `null` for everything else: HTTP status
     * answers, parsing failures and the handover's deliberate give-ups are
     * none of them retries. Visible for the tests, which replay the failure
     * classes a real flip produces.
     */
    internal fun transportFailure(failure: Exception): Exception? {
        var cause: Throwable? = failure
        while (cause != null) {
            if (cause is UnknownHostException ||
                cause is ConnectException ||
                cause is SocketTimeoutException ||
                cause is SocketException ||
                cause is NoRouteToHostException ||
                cause is SSLException ||
                cause is EOFException
            ) {
                return cause as Exception
            }
            cause = cause.cause
        }
        return null
    }
}
