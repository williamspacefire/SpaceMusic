package com.spacemusic.playback

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.AudioQuality
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug-only stand-ins for the two things a rendition-handover test needs,
 * neither of which can be driven from a shell over wireless adb: a network
 * flip (toggling the phone's Wi-Fi cuts the test's own transport) and the
 * app's own controls (with the screen locked the interface is unreachable,
 * and a bare media key goes to whichever session the system last touched).
 *
 * The flip only moves what a real one moves first: the quality ceilings and
 * the metered-connection state that the service's network collector and
 * [AppSettings.effectiveAudioQuality] read. The old stream's socket is left
 * alone, which is the one way this differs from the real thing — on a real
 * flip the old network's connection dies with it.
 *
 *     adb shell am broadcast \
 *       -a com.spacemusic.debug.NETWORK_FLIP \
 *       -n com.dev.spacemusic/com.spacemusic.playback.NetworkFlipReceiver \
 *       --es network cellular     # lossless | cellular | wifi | none (the gap between two)
 *
 * `cellular` and `lossless` put *both* ceilings on that quality, so the
 * ceiling in force is that one whichever network the phone is really on —
 * the real one keeps reporting in, and would otherwise answer with its own.
 * `wifi` puts the settings back as a phone on Wi-Fi would have them.
 *
 *     adb shell am broadcast \
 *       -a com.spacemusic.debug.PLAY \
 *       -n com.dev.spacemusic/com.spacemusic.playback.NetworkFlipReceiver \
 *       --ei next 3 --es seekTo 60000
 *                                # play the queue three tracks on, from that position
 *
 * `--ei flipAfter <ms>` flips that long into playback — to cellular, or to
 * `--es flipTo <network>` — and `--ei tail <ms>` then seeks to just that long
 * before the seam: the cut is where the buffer ended at the flip, so a tail
 * of a few seconds reaches it in seconds instead of the minute or two a full
 * buffer takes to play out.
 *
 * `--ei flipBackAfter <ms>` flips back — to cellular, or to
 * `--es flipBackTo <network>` — that long after the first flip: a handover
 * whose network changed again before its seam.
 */
class NetworkFlipReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The app's own log reaches logcat from here only: what it writes it
        // keeps to itself for Copy Log, which a shell cannot press.
        TrackLog.echo = { level, tag, message, error ->
            Log.println(LEVELS[level] ?: Log.DEBUG, tag, message + (error?.let { "\n$it" } ?: ""))
        }
        when (intent.action) {
            ACTION_FLIP -> flip(intent.getStringExtra(EXTRA_NETWORK))
            ACTION_PLAY -> play(
                context,
                intent.getStringExtra(EXTRA_SEEK_TO),
                intent.getIntExtra(EXTRA_NEXT, 0),
                intent.getIntExtra(EXTRA_FLIP_AFTER, 0),
                intent.getStringExtra(EXTRA_FLIP_TO) ?: "cellular",
                intent.getIntExtra(EXTRA_TAIL, 0),
                intent.getIntExtra(EXTRA_FLIP_BACK_AFTER, 0),
                intent.getStringExtra(EXTRA_FLIP_BACK_TO) ?: "cellular",
            )
        }
    }

    /** Plays the app's own queue through its own session — no other app's. */
    private fun play(
        context: Context,
        seekTo: String?,
        next: Int,
        flipAfterMs: Int,
        flipTo: String,
        cutTailMs: Int,
        flipBackAfterMs: Int = 0,
        flipBackTo: String = "cellular",
    ) {
        // Off the receiver's context (a receiver's may not bind to a service,
        // and binding is what a controller is), awaited off the main thread,
        // and used back on it — the controller insists on its own thread.
        val pending = goAsync()
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        Thread {
            val controller = MediaController.Builder(app, token).buildAsync().get()
            main.post {
                try {
                    // `next=<n>`: that many tracks on, where the cache is least
                    // likely to reach. `seekTo` is then either `tail:<seconds>`
                    // — that far before the track's end — or a position in ms.
                    repeat(next) { controller.seekToNextMediaItem() }
                    val tailMs = seekTo?.removePrefix("tail:")?.toLongOrNull()?.times(1000)
                    val durationMs = controller.mediaMetadata.durationMs
                    when {
                        tailMs != null && durationMs != null && durationMs > tailMs -> controller.seekTo(durationMs - tailMs)
                        tailMs == null && seekTo != null -> seekTo.toLongOrNull()?.let(controller::seekTo)
                    }
                    controller.play()
                    // `flipAfter=<ms>`: change networks this long into
                    // playback, timed in here where a shell's latency cannot
                    // stretch it past the moment being aimed at.
                    if (flipAfterMs > 0) {
                        main.postDelayed(
                            {
                                // Read a beat ahead of the flip: the service cuts
                                // where the buffer stands when it hears of it,
                                // and the buffer only ever grows.
                                val cutMs = (controller.bufferedPosition ?: 0L) - 250L
                                flip(flipTo)
                                // And the network back again this long
                                // after that — a handover re-aimed before
                                // its seam.
                                if (flipBackAfterMs > 0) {
                                    main.postDelayed({ flip(flipBackTo) }, flipBackAfterMs.toLong())
                                }
                                // Two seconds on: the cut is in, and the
                                // continuation is queued behind it. A seek back
                                // into the old buffer keeps the seam ahead.
                                if (cutTailMs > 0) {
                                    main.postDelayed(
                                        { controller.seekTo((cutMs - cutTailMs).coerceAtLeast(0L)) },
                                        2_000L,
                                    )
                                }
                            },
                            flipAfterMs.toLong(),
                        )
                    }
                    // Held for as long as the test runs: the last controller
                    // letting go is itself a pause — with the screen off or
                    // locked, the session stops the track the moment nobody
                    // is listening to it — which once read as the handover
                    // stopping playback six seconds in. The next play, or ten
                    // minutes, lets go of it.
                    holder.getAndSet(controller)?.release()
                    main.postDelayed(
                        { if (holder.compareAndSet(controller, null)) controller.release() },
                        10 * 60_000L,
                    )
                    // The receiver's own lease is what has to end here, not
                    // the controller's.
                    main.postDelayed({ pending.finish() }, 6_000L)
                } catch (failure: Throwable) {
                    controller.release()
                    pending.finish()
                }
            }
        }.start()
    }

    /**
     * Moves what a flip moves, and one thing more. The phone's real network
     * reports in every few seconds and would put the metered state straight
     * back, un-doing the flip while the handover is still in flight — so a
     * flip sets both ceilings, not just the network's own. Whichever way the
     * real network then answers, the ceiling it reads is the new one's, and
     * the handover is left alone to reach its seam.
     *
     * `wifi` only puts the settings back, and is the one to end a test with.
     */
    private fun flip(network: String?) {
        when (network) {
            "cellular" -> {
                ceilings(AudioQuality.MEDIUM)
                stepThrough(metered = true)
            }
            "lossless" -> {
                ceilings(AudioQuality.LOSSLESS)
                stepThrough(metered = false)
            }
            "wifi" -> {
                AppSettings.audioQualityWifi.value = AudioQuality.LOSSLESS
                AppSettings.audioQualityCellular.value = AudioQuality.MEDIUM
                AppSettings.meteredConnection.value = false
            }
            else -> AppSettings.meteredConnection.value = null
        }
    }

    private fun ceilings(quality: AudioQuality) {
        AppSettings.audioQualityWifi.value = quality
        AppSettings.audioQualityCellular.value = quality
    }

    /**
     * The service hears of a flip through the metered state changing, and on
     * a phone already on the kind of network being simulated that state would
     * not change at all. So it is stepped through the opposite one first and
     * brought to the simulated network's a moment later: too close together
     * and the service's collector only ever sees the value it had.
     */
    private fun stepThrough(metered: Boolean) {
        AppSettings.meteredConnection.value = !metered
        Handler(Looper.getMainLooper()).postDelayed(
            { AppSettings.meteredConnection.value = metered },
            STEP_MS,
        )
    }

    private companion object {
        val LEVELS = mapOf('D' to Log.DEBUG, 'I' to Log.INFO, 'W' to Log.WARN, 'E' to Log.ERROR)
        const val ACTION_FLIP = "com.spacemusic.debug.NETWORK_FLIP"
        const val ACTION_PLAY = "com.spacemusic.debug.PLAY"
        const val EXTRA_NETWORK = "network"
        const val EXTRA_SEEK_TO = "seekTo"
        const val EXTRA_NEXT = "next"
        const val EXTRA_FLIP_AFTER = "flipAfter"
        const val EXTRA_FLIP_TO = "flipTo"
        const val EXTRA_TAIL = "tail"
        const val EXTRA_FLIP_BACK_AFTER = "flipBackAfter"
        const val EXTRA_FLIP_BACK_TO = "flipBackTo"
        const val STEP_MS = 400L

        /** The controller of the play in flight — see [play]. */
        private val holder = AtomicReference<MediaController?>(null)
    }
}
