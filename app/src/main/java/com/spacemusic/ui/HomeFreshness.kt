package com.spacemusic.ui

import com.spacemusic.data.model.HomeShelf

/**
 * What Home owes whoever comes back to it.
 *
 * The whole page used to be fetched again, spinner and library sync
 * included, on the first visit after any play — which is nearly every visit.
 * A play only moves the Recents shelf, so that is all it costs now; the page
 * itself is rebuilt when it is another day's, has grown old, or was built
 * without the server that has since come back.
 */
internal class HomeFreshness(private val today: () -> Long, private val now: () -> Long) {

    enum class Step { NOTHING, RECENTS, PAGE }

    private var recentsStale = false
    private var loading = false
    private var builtWithServer = false
    private var builtDay = 0L
    private var builtAt = 0L

    /** The day the page on screen was built, 0 for none. */
    val day: Long get() = builtDay

    /** A play was noted, or taken back. */
    fun played() {
        recentsStale = true
    }

    /** A load of the page began; it reads the plays noted so far. */
    fun loading() {
        loading = true
        recentsStale = false
    }

    /** That load ended. [withServer] is false when the server gave no answer and the old page stands. */
    fun loaded(withServer: Boolean) {
        loading = false
        builtWithServer = withServer
        if (withServer) {
            builtDay = today()
            builtAt = now()
        }
    }

    /** Home came into view. */
    fun onShown(serverOnline: Boolean): Step {
        val owed = !builtWithServer || builtDay != today() || now() - builtAt >= MAX_AGE_MS
        return when {
            // Without the server a rebuild could only fail: the page waits for it.
            owed && serverOnline && !loading -> Step.PAGE
            recentsStale -> Step.RECENTS.also { recentsStale = false }
            else -> Step.NOTHING
        }
    }

    companion object {
        const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
    }
}

/**
 * The page with [fresh] leading its Recents shelf. What the shelf already
 * held follows — the plays made on other players, which only the server knows
 * of — up to the length it is drawn at.
 */
internal fun List<HomeShelf>.withRecents(fresh: HomeShelf, rows: Int): List<HomeShelf> {
    val at = indexOfFirst { it.title == fresh.title }
    if (at < 0) return listOf(fresh) + this
    val merged = (fresh.items + this[at].items).distinctBy { it.videoId }.take(rows)
    return toMutableList().also { it[at] = this[at].copy(items = merged) }
}

/** The page with AudioMuse's shelves under its first one, where the mixes belong. */
internal fun List<HomeShelf>.withMixShelves(extra: List<HomeShelf>): List<HomeShelf> {
    val titles = extra.mapTo(HashSet()) { it.title.lowercase(java.util.Locale.ROOT) }
    return take(1) + extra + drop(1).filterNot { it.title.lowercase(java.util.Locale.ROOT) in titles }
}
