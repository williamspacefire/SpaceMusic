package com.music.bitchord.ui.replay.year

import com.music.bitchord.data.lyrics.LyricLine
import kotlin.math.abs

/** Where a song's best part starts, and what said so. */
data class BestPartStart(val startMs: Long, val source: Source) {
    enum class Source {
        /** The first time the chorus comes round in the synced lyrics. */
        LYRICS,

        /** No synced lyrics had anything to say: a fixed point a way into the song. */
        FALLBACK,
    }
}

/**
 * Where a song's best part starts, worked out from its words, never from its
 * audio.
 *
 * ## Why not listen to the song
 *
 * The app could decode a track and look for the loud, sung stretch, and Automix
 * already has the machinery. The Replay year story needs this for a dozen songs
 * at the moment it opens, though, and decoding a dozen songs to find out where to
 * start a fifteen-second clip is a lot of battery and data for a guess. The
 * chorus in the synced lyrics is a better answer anyway: it is not where the
 * song is loudest but where the words repeat, which is where the bit people
 * come for usually lives.
 *
 * No beat-grid snap: that would need a tempo scan of the audio, which is the
 * thing this is avoiding. Lyric lines are the only grid it snaps to.
 *
 * Everything here is pure, so the thresholds can be pinned by tests.
 */
object BestPart {

    /** Nothing in a song's opening seconds counts: everyone "replays" the start. */
    const val SKIP_HEAD_MS = 5_000L

    /** A best part needs some song left after it to be a clip at all. */
    const val SKIP_TAIL_MS = 30_000L

    /** Interludes and skits have no best part to skip to. */
    const val MIN_SONG_MS = 60_000L

    /** The last resort starts this far in, as a share of the song. */
    private const val FALLBACK_SHARE = 0.30

    /** …but never earlier than this, which is past almost every intro. */
    private const val FALLBACK_MIN_MS = 20_000L

    /** The last resort for a song whose length nobody knows. */
    private const val FALLBACK_UNKNOWN_MS = 45_000L

    // ── The words ───────────────────────────────────────────────────────────

    /**
     * The first time the chorus comes round, from time-synced [lines]: the
     * earliest line of the most repeated lyric, walked back over the lines of
     * its block that come before it. Null when nothing repeats.
     */
    fun chorusMs(lines: List<LyricLine>, durationMs: Long): Long? {
        if (durationMs in 1 until MIN_SONG_MS) return null
        val timed = lines.filter { it.timeMs >= 0 && !it.isGap && it.text.isNotBlank() }
        if (timed.size < 4) return null
        val keys = timed.map { normalize(it.text) }
        val counts = keys.filter { it.length >= 4 }.groupingBy { it }.eachCount()
        val most = counts.values.maxOrNull() ?: return null
        if (most < 2) return null
        val limit = if (durationMs > 0) durationMs - SKIP_TAIL_MS else Long.MAX_VALUE
        val first = keys.indices.firstOrNull { i ->
            counts[keys[i]] == most && timed[i].timeMs >= SKIP_HEAD_MS && timed[i].timeMs <= limit
        } ?: return null
        // Walk back over lines that repeat about as often: they are the same
        // block, and a chorus is heard from its first line, not its hook line.
        var start = first
        while (start - 1 >= 0) {
            val count = counts[keys[start - 1]] ?: 0
            if (count < 2 || count < most - 1) break
            if (timed[start - 1].timeMs < SKIP_HEAD_MS || first - start >= 4) break
            start--
        }
        return timed[start].timeMs
    }

    /**
     * Pulls [targetMs] back to a natural start: a lyric line beginning near it
     * (just before, or a moment after), else a second before it, so a clip
     * doesn't open mid-word.
     */
    fun snap(targetMs: Long, lineStarts: List<Long>): Long {
        lineStarts
            .filter { it in (targetMs - 4_000)..(targetMs + 1_500) }
            .minByOrNull { abs(it - targetMs) + if (it > targetMs) 1_500 else 0 }
            ?.let { return (it - 250).coerceAtLeast(0) }
        return (targetMs - 1_000).coerceAtLeast(0)
    }

    /** Somewhere past the intro for a song nothing else could place. */
    fun fallbackMs(durationMs: Long): Long = when {
        durationMs <= 0 -> FALLBACK_UNKNOWN_MS
        durationMs < MIN_SONG_MS -> 0L
        else -> maxOf(FALLBACK_MIN_MS, (durationMs * FALLBACK_SHARE).toLong())
            .coerceAtMost(durationMs - SKIP_TAIL_MS)
    }

    /**
     * The best part of a song [durationMs] long: the chorus in its synced
     * [lines], else [fallbackMs].
     */
    fun pick(lines: List<LyricLine>, durationMs: Long): BestPartStart {
        val lineStarts = lines.filter { it.timeMs >= 0 && !it.isGap }.map { it.timeMs }
        chorusMs(lines, durationMs)?.let {
            return BestPartStart(snap(it, lineStarts), BestPartStart.Source.LYRICS)
        }
        return BestPartStart(fallbackMs(durationMs), BestPartStart.Source.FALLBACK)
    }

    private fun normalize(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
}
