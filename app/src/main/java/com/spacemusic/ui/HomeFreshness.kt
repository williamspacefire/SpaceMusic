package com.spacemusic.ui

import com.spacemusic.data.model.HomeShelf

/**
 * What Home owes whoever comes back to it.
 *
 * The whole page used to be fetched again, spinner and library sync
 * included, on the first visit after any play — which is nearly every visit.
 * A play only moves the Recents shelf, so that is all it costs now; the page
 * itself is rebuilt when it is another day's, has grown old, or was built
 * without the server that has since come back — or when the [moment] it was
 * drawn for has passed, a page for the morning being no use at night.
 */
internal class HomeFreshness(
    private val today: () -> Long,
    private val now: () -> Long,
    private val moment: () -> Any? = { null },
) {

    enum class Step {
        NOTHING, RECENTS, PAGE,

        /** The page is another moment's and the server is away: it can be drawn again from what is stored. */
        STORED_PAGE,
    }

    private var recentsStale = false
    private var loading = false
    private var builtWithServer = false
    private var builtDay = 0L
    private var builtAt = 0L
    private var drawnFor: Any? = null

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

    /** A page for now was put on screen, wherever it was read from. */
    fun drawn() {
        drawnFor = moment()
    }

    /** That load ended. [withServer] is false when the server gave no answer and the old page stands. */
    fun loaded(withServer: Boolean) {
        loading = false
        builtWithServer = withServer
        if (withServer) {
            builtDay = today()
            builtAt = now()
            drawn()
        }
    }

    /** Home came into view. */
    fun onShown(serverOnline: Boolean): Step {
        val passed = drawnFor != moment()
        val owed = !builtWithServer || builtDay != today() || now() - builtAt >= MAX_AGE_MS || passed
        return when {
            // Without the server a rebuild could only fail: the page waits for it.
            owed && serverOnline && !loading -> Step.PAGE
            passed && !serverOnline && !loading -> Step.STORED_PAGE
            recentsStale -> Step.RECENTS.also { recentsStale = false }
            else -> Step.NOTHING
        }
    }

    companion object {
        const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
    }
}

/** The page with [fresh] in its Recents shelf's place, or leading it when it had none. */
internal fun List<HomeShelf>.withRecents(fresh: HomeShelf): List<HomeShelf> {
    val at = indexOfFirst { it.title == fresh.title }
    if (at < 0) return listOf(fresh) + this
    return toMutableList().also { it[at] = fresh }
}
