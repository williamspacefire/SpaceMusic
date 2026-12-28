package com.spacemusic.data.subsonic

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.spacemusic.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Keeps [SubsonicRepository.serverOnline] true to the server.
 *
 * It used to be set by whichever page was read last, and pages that swallow
 * their failures said "online" with the phone in airplane mode; nothing ever
 * asked again on its own either. Now every request reports how it went (see
 * [ServerReach]), the network coming or going is noticed as it happens, and
 * while the server is away it is pinged now and then with the app on screen —
 * so rows grey out and come back by themselves, and a sync that was owed runs
 * when the server returns.
 */
object SubsonicReach {

    private const val TAG = "SpaceMusic"
    private const val RETRY_MS = 20_000L
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** Main thread: it registers a lifecycle observer. After the sources are loaded. */
    fun init(context: Context) {
        ServerReach.listener = { base, reachable ->
            // The scrobbler and the sources screen may be talking to another server.
            if (base == activeBase()) SubsonicRepository.serverOnline.value = reachable
        }
        watchNetwork(context)
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                scope.launch { probe() }
            }
        })
        // Taken for reachable until it fails, so a launch hears of no return.
        scope.launch { SubsonicRepository.sendStars() }
        scope.launch {
            while (true) {
                delay(RETRY_MS)
                if (!SubsonicRepository.serverOnline.value &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) probe()
            }
        }
        scope.launch {
            SubsonicRepository.serverOnline.drop(1).collect { online ->
                TrackLog.d(TAG, "library server ${if (online) "reachable" else "out of reach"}")
                if (online) {
                    SubsonicSync.startIfDue(context)
                    SubsonicScrobbler.flush()
                    SubsonicRepository.sendStars()
                }
            }
        }
    }

    private fun activeBase(): String? =
        SubsonicRepository.activeSource()?.config?.baseUrl?.trim()?.trimEnd('/')

    /** Asks the server whether it is there; the answer arrives through [ServerReach.listener]. */
    private suspend fun probe() {
        runCatching { SubsonicRepository.client()?.ping() }
    }

    private fun watchNetwork(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        fun lost() {
            if (SubsonicRepository.activeSource() != null) SubsonicRepository.serverOnline.value = false
        }
        // No callback comes for a network that was never there.
        if (runCatching { manager.activeNetwork }.getOrNull() == null) lost()
        runCatching {
            manager.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    // A different network, a VPN included, can reach what the last one could not.
                    override fun onAvailable(network: Network) {
                        ServerReach.reset()
                        scope.launch { probe() }
                    }

                    override fun onLost(network: Network) = lost()
                },
            )
        }.onFailure { TrackLog.d(TAG, "connectivity callback unavailable: ${it.message}") }
    }
}
