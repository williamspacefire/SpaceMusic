package com.spacemusic.ui

import com.spacemusic.data.model.HomeShelf
import com.spacemusic.data.model.ShelfKind

/**
 * The order Home is read in, after the Apple Music page it is modelled on:
 * where the listener left off, then their artists one at a time with a
 * different sort of suggestion between them, and the browsing at the foot.
 * No two shelves of a kind follow each other but the genres, which close it.
 */
private val HOME_ORDER = listOf(
    ShelfKind.RECENTS,
    // Find Your Mood is drawn here, under the first shelf.
    ShelfKind.MOMENT,
    ShelfKind.MORE_FROM,
    ShelfKind.BECAUSE_YOU_PLAYED,
    ShelfKind.MADE_FOR_YOU,
    ShelfKind.QUICK_PICKS,
    ShelfKind.AUTO_PLAYLISTS,
    ShelfKind.MORE_FROM,
    ShelfKind.NEW_TO_YOU,
    ShelfKind.STATIONS,
    ShelfKind.PLAYLISTS,
    ShelfKind.BECAUSE_YOU_PLAYED,
    ShelfKind.MORE_FROM,
    ShelfKind.RECENTLY_ADDED,
    ShelfKind.FORGOTTEN_FAVORITES,
    ShelfKind.ARTISTS,
    ShelfKind.GENRE,
    ShelfKind.GENRE,
    ShelfKind.GENRE,
    ShelfKind.GENRE,
    ShelfKind.MOST_PLAYED,
    ShelfKind.GENRES,
    ShelfKind.REDISCOVER,
)

/** These shelves in [HOME_ORDER], each once. What has no place of its own follows, as it came. */
internal fun List<HomeShelf>.laidOut(): List<HomeShelf> {
    val waiting = distinctBy { it.kind to it.title.lowercase(java.util.Locale.ROOT) }.toMutableList()
    val placed = HOME_ORDER.mapNotNull { kind ->
        waiting.firstOrNull { it.kind == kind }?.also { waiting -= it }
    }
    return placed + waiting
}

/** The page with [fresh] in place of the shelves of the same kinds. Kinds [fresh] lacks stay as they were. */
internal fun List<HomeShelf>.withSuggestions(fresh: List<HomeShelf>): List<HomeShelf> {
    val kinds = fresh.mapTo(HashSet()) { it.kind }
    return filterNot { it.kind in kinds } + fresh
}
