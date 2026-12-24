package com.spacemusic.data.stats

import com.spacemusic.data.model.Song
import com.spacemusic.data.model.durationMillis
import kotlin.math.min

/**
 * Turns the player's ticking into the numbers [ListeningStats] keeps.
 *
 * ## Why it samples rather than measures
 *
 * The tempting implementation reads the track's position when it ends and calls
 * that the listening. It is wrong in every direction that matters: a track
 * skipped at 0:20 reports twenty seconds it did play, a track seeked back over
 * reports less than it played, a track left paused for an hour reports the same
 * as one played through, and a track the process is killed under reports
 * nothing at all.
 *
 * So this is fed from the service's existing progress sampler, which only ticks
 * while audio is actually coming out, and each tick contributes the *wall-clock*
 * time since the last one. Seeking cannot inflate it because position is never
 * consulted. Pausing cannot inflate it because no tick happens. The gap either
 * side of a pause is capped at [MAX_STEP_MS], which is what stops an hour on the
 * lock screen from arriving as an hour of listening on the first tick after
 * resume.
 *
 * The cost is that the few seconds before the first tick of each track are not
 * counted. That is a systematic undercount of at most one sample interval per
 * track, and it is the right way to be wrong: every alternative overcounts, and
 * a Replay that flatters is worth less than one that is a little shy.
 *
 * ## Minutes and plays are different questions
 *
 * Minutes accumulate continuously. A *play* is counted once, when enough of the
 * track has gone by to call it listened to — the same half-or-four-minutes rule
 * the scrobbler uses, so the two never disagree about what a play is.
 */
object ListeningRecorder {

    private var currentId: String? = null
    private var lastSampleAt: Long = 0L
    private var playedThisTrack: Long = 0L
    private var playCounted = false
    private var startedAt: Long = 0L
    private var length: Long = 0L
    private var samplesSinceFlush = 0
    private var watched: Long = 0L
    private var read: Long = 0L
    private var again = 0
    private var louder = false
    private var volumeAtFirst: Int? = null

    /** Whether the player is up on a screen that is on, and whether the track's lyrics are what it shows. */
    @Volatile var playerOnScreen = false
    @Volatile var lyricsOnScreen = false

    /** What was heard of one track, from when it began to now. */
    class Heard(
        val ms: Long,
        /** Whether that is enough to be a play. */
        val counted: Boolean,
        /** When it was first heard this time round, or 0 when it never was. */
        val since: Long = 0L,
        /** How long the track is, or 0 while nobody knows. */
        val length: Long = 0L,
        /** For how much of [ms] the player was looked at, and for how much of that the lyrics. */
        val watched: Long = 0L,
        val read: Long = 0L,
        /** How many times the listener went back to hear some of it again. */
        val again: Int = 0,
        /** Whether they turned it up. */
        val louder: Boolean = false,
    )

    /**
     * How much of [videoId] came out of the speaker this time round, pauses
     * left out. Has to be asked before [onStopped] forgets it.
     */
    @Synchronized
    fun heardOf(videoId: String): Heard =
        if (videoId == currentId) Heard(playedThisTrack, playCounted, startedAt, length, watched, read, again, louder) else Heard(0L, false)

    /**
     * One tick of the player's sampler.
     *
     * [durationMs] is the decoder's figure when it has one; the row's stated
     * runtime stands in until it does, and a track with neither simply has to
     * clear the thirty-second floor to count as a play. [volume] is the step
     * the phone's volume is at, when it is the phone that plays.
     */
    @Synchronized
    fun onSample(song: Song, durationMs: Long, now: Long = System.currentTimeMillis(), volume: Int? = null) {
        if (song.videoId != currentId) {
            // A new track anchors the clock and contributes nothing yet — see
            // the class note on undercounting.
            currentId = song.videoId
            lastSampleAt = now
            playedThisTrack = 0L
            playCounted = false
            startedAt = now
            watched = 0L
            read = 0L
            again = 0
            louder = false
            volumeAtFirst = volume
            length = lengthOf(song, durationMs)
            return
        }
        if (lastSampleAt == 0L) {
            // Back from a pause: the clock is anchored again, the count goes on.
            lastSampleAt = now
            return
        }
        val step = (now - lastSampleAt).coerceIn(0L, MAX_STEP_MS)
        lastSampleAt = now
        if (step <= 0L) return
        playedThisTrack += step
        if (playerOnScreen) watched += step
        if (playerOnScreen && lyricsOnScreen) read += step
        volumeAtFirst?.let { first -> if (volume != null && volume >= first + LOUDER_STEPS) louder = true }

        length = lengthOf(song, durationMs)
        val threshold = if (length > 0) {
            min(length / 2, PLAY_CEILING_MS).coerceAtLeast(PLAY_FLOOR_MS)
        } else {
            PLAY_FLOOR_MS
        }
        val counts = !playCounted && playedThisTrack >= threshold
        if (counts) playCounted = true

        ListeningStats.record(song, step, counts)

        if (++samplesSinceFlush >= FLUSH_EVERY) {
            samplesSinceFlush = 0
            ListeningStats.flush()
        }
    }

    private fun lengthOf(song: Song, durationMs: Long): Long = durationMs.takeIf { it > 0 } ?: song.durationMillis()

    /**
     * Playback paused, with the same track still the current one.
     *
     * Letting go of the clock is what makes the *next* tick anchor rather than
     * contribute: without it, a player paused for an afternoon would hand
     * [MAX_STEP_MS] of listening to whatever was on screen when it resumed.
     * What was heard so far stands. A track paused halfway is one listen, not
     * two halves that each fall short of a play, or two plays.
     */
    @Synchronized
    fun onPaused() {
        lastSampleAt = 0L
        samplesSinceFlush = 0
        ListeningStats.flush()
    }

    /** The listener went back in [videoId] to hear some of it again. */
    @Synchronized
    fun onAgain(videoId: String) {
        if (videoId == currentId) again++
    }

    /** The track gave way to another, or to itself again on repeat. */
    @Synchronized
    fun onStopped() {
        currentId = null
        lastSampleAt = 0L
        playedThisTrack = 0L
        playCounted = false
        samplesSinceFlush = 0
        ListeningStats.flush()
    }

    /**
     * The most a single tick may contribute.
     *
     * A shade over the sampler's interval, so an ordinary tick that arrived late
     * — a busy main thread, a device coming out of doze — is still counted in
     * full, while the unbounded gap across a pause is not.
     */
    private const val MAX_STEP_MS = 8_000L

    /** Under half a minute is not a listen, however it ended. */
    private const val PLAY_FLOOR_MS = 30_000L

    /** Past four minutes, half a track is more listening than anyone disputes. */
    private const val PLAY_CEILING_MS = 4 * 60 * 1000L

    /** One step up is a correction; two are for this track. */
    private const val LOUDER_STEPS = 2

    /** Six ticks — about half a minute of listening between disk writes. */
    private const val FLUSH_EVERY = 6
}
