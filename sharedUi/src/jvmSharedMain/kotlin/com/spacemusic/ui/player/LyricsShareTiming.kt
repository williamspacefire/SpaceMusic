package com.spacemusic.ui.player

import com.spacemusic.data.lyrics.LyricLine

/**
 * The picked lines as a share card takes them, each with the stretch of the
 * track it is sung over, and the breaks between them.
 *
 * A jump over unchosen lines, or an instrumental between two chosen ones, is
 * marked with three counting dots while the instrumental plays on into the next
 * line. Breaks have only what the lines leave of [SHARE_VIDEO_MS]: the longest
 * are shortened first, from their start, so the video always reaches the last
 * line picked.
 */
internal fun shareLines(
    lines: List<LyricLine>,
    /** The translation or romanization drawn under each line, if any. */
    subLines: List<LyricLine>?,
    picks: Set<Int>,
): List<LyricsShareLine> {
    val synced = lines.any { it.timeMs > 0L }
    val chosen = chosenLines(lines, picks)
    val windows = chosen.mapIndexed { position, index ->
        if (synced) singWindow(lines, index, chosen.getOrNull(position + 1)) else null
    }
    // The silence before each line, from the end of the one picked before it.
    val breaks = chosen.indices.map { position ->
        val from = windows.getOrNull(position - 1)?.second ?: return@map 0L
        val to = windows[position]?.first ?: return@map 0L
        (to - from).coerceIn(0L, MAX_GAP_SHARE_MS)
    }
    val longestBreak = longestThatFits(breaks, SHARE_VIDEO_MS - pickedMs(lines, picks))

    return buildList {
        chosen.forEachIndexed { position, index ->
            val window = windows[position]
            val skipped = position > 0 && index > chosen[position - 1] + 1
            if (skipped || breaks[position] >= MIN_INTERLUDE_MS) {
                // What is cut is its beginning, so it still leads into the line.
                val held = minOf(breaks[position], longestBreak)
                val until = window?.first?.takeIf { held > 0L }
                add(LyricsShareLine("", null, isGap = true, startMs = until?.minus(held), endMs = until))
            }
            val line = lines[index]
            add(
                LyricsShareLine(
                    text = line.text,
                    subText = subLines?.getOrNull(index)?.text?.takeIf { it.isNotBlank() && it != line.text },
                    startMs = window?.first,
                    endMs = window?.second,
                    timing = line.takeIf { synced },
                ),
            )
        }
    }
}

/** How much of the track the [picks] themselves play, without the breaks between them. */
internal fun pickedMs(lines: List<LyricLine>, picks: Set<Int>): Long {
    val chosen = chosenLines(lines, picks)
    var total = 0L
    var playedTo = 0L
    chosen.forEachIndexed { position, index ->
        val (start, end) = singWindow(lines, index, chosen.getOrNull(position + 1)) ?: return@forEachIndexed
        // Two lines on one stamp, a verse and its translation, play once.
        total += (end - maxOf(start, playedTo)).coerceAtLeast(0L)
        playedTo = maxOf(playedTo, end)
    }
    return total
}

private fun chosenLines(lines: List<LyricLine>, picks: Set<Int>): List<Int> =
    picks.filter { lines.getOrNull(it)?.text?.isNotBlank() == true }.sorted()

/** The length to hold [breaks] to so that they come to no more than [room] together. */
private fun longestThatFits(breaks: List<Long>, room: Long): Long {
    var left = room.coerceAtLeast(0L)
    val sorted = breaks.filter { it > 0L }.sorted()
    sorted.forEachIndexed { index, length ->
        val share = left / (sorted.size - index)
        if (length > share) return share
        left -= length
    }
    return Long.MAX_VALUE
}

/**
 * The stretch of the track line [index] of [lines] is sung over, for the share
 * video: from its stamp to the next line's, so a run of picked lines plays as
 * one unbroken take. The last line of a run (when [nextPicked] isn't the line
 * right after it) stops where the provider says it was sung until, or at the
 * next stamp — but never runs on through a long instrumental after it.
 */
internal fun singWindow(lines: List<LyricLine>, index: Int, nextPicked: Int?): Pair<Long, Long>? {
    val line = lines.getOrNull(index) ?: return null
    val start = line.timeMs.coerceAtLeast(0L)
    // The next stamp and not the next line: a file with its translation in it
    // has two lines on every stamp, and the one after a line then says nothing
    // of how long it lasts.
    val next = (index + 1..lines.lastIndex).firstOrNull { lines[it].timeMs > start }
    val nextStamp = next?.let { lines[it].timeMs }
    val sungUntil = line.endMs.takeIf { line.hasKnownEnd && it > start }
    val hasInterlude = sungUntil != null && nextStamp != null && (nextStamp - sungUntil) >= 3_000L
    val runsOn = nextPicked != null && nextStamp != null && lines[nextPicked].timeMs in start..nextStamp

    val end = if (runsOn && !hasInterlude) {
        nextStamp
    } else {
        // Only an end nobody stated is guessed at. A held last note is sung for
        // as long as it is sung.
        val tail = sungUntil?.plus(SHARE_TAIL_MS)?.coerceAtMost(start + SHARE_SUNG_MAX_MS)
            ?: minOf(nextStamp ?: (start + SHARE_LINE_FALLBACK_MS), start + SHARE_LINE_MAX_MS)
        minOf(tail, nextStamp ?: Long.MAX_VALUE)
    }
    return start to end
}

/** A beat of air after a line's own end, so its last word isn't clipped. */
private const val SHARE_TAIL_MS = 600L

/** A last line with nothing after it to time it by. */
private const val SHARE_LINE_FALLBACK_MS = 5_000L

/** Longest a line that does not say when it ends is held for: no minute-long outros. */
private const val SHARE_LINE_MAX_MS = 9_000L

/** And one that does: past this the end is the instrumental's rather than the line's. */
private const val SHARE_SUNG_MAX_MS = 25_000L

/** Shorter silences between two lines in a row are breath, and get no dots. */
private const val MIN_INTERLUDE_MS = 1_500L

/** Longest an instrumental gap between picked lines is held in the share clip. */
private const val MAX_GAP_SHARE_MS = 20_000L
