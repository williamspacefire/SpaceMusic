package com.spacemusic.data.subsonic

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * Which servers just failed to answer, so the next request does not wait to
 * find out again.
 *
 * With no network at all a request fails at once, but a phone that is online
 * while its server is not — away from home, a VPN switched off — waits out the
 * whole connect timeout, and a page asks for several things in a row. After
 * one failed connection the server is left alone for [REST_MS]: calls made
 * meanwhile fail immediately and the screens go straight to the synced
 * library. A ping always goes through, and any answer ends the rest.
 */
object ServerReach {

    /** How long a server that could not be connected to is not asked again. */
    const val REST_MS = 15_000L

    /** Told after every request whether that server answered it. */
    @Volatile
    var listener: ((base: String, reachable: Boolean) -> Unit)? = null

    private val restingUntil = ConcurrentHashMap<String, Long>()

    /** `nanoTime`, not the wall clock: setting the phone's time must not extend a rest. */
    private fun now(): Long = System.nanoTime() / 1_000_000L

    fun isResting(base: String): Boolean = restingUntil[base]?.let { it > now() } == true

    /** Lets every server be asked again now — the network changed, or the listener asked. */
    fun reset() = restingUntil.clear()

    internal fun answered(base: String) {
        restingUntil.remove(base)
        listener?.invoke(base, true)
    }

    internal fun failed(base: String, failure: Throwable) {
        // A read that timed out reached the server: slow is not absent, and
        // one heavy request must not stop the others from being made.
        val connected = failure is SocketTimeoutException &&
            failure.message?.contains("connect", ignoreCase = true) != true
        if (!connected) restingUntil[base] = now() + REST_MS
        listener?.invoke(base, false)
    }
}

/** Refused without being sent: the server did not answer moments ago — see [ServerReach]. */
class ServerRestingException : IOException("Server unreachable")
