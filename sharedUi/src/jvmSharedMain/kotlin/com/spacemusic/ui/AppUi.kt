package com.spacemusic.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.spacemusic.data.canvas.CanvasArtwork
import com.spacemusic.data.settings.LibrarySort
import kotlinx.coroutines.flow.StateFlow

/**
 * What the shared pages — Home, Explore, Library, Search and the rows they are
 * built from — need from the app around them: a handful of the user's settings
 * and which tracks are on disk. The phone answers from `AppSettings` and
 * `Downloads`, the desktop from its own stores; the pages read the same values
 * either way. Installed once at start, beside [com.spacemusic.ui.player.PlayerPlatform].
 */
interface AppUiHost {
    /** A swipe on a track row plays it next rather than adding it to the end of the queue. */
    val swipeToPlayNext: StateFlow<Boolean>

    /** Playlist browse ids pinned to the front of the Library's Playlists shelf, in pin order. */
    val pinnedPlaylists: StateFlow<List<String>>

    /** How a Library "Show all" grid is ordered. */
    val librarySort: StateFlow<LibrarySort>

    /**
     * Where the download of [videoId] stands, for the mark on its rows — null
     * for a track that isn't downloaded and hasn't been asked for.
     */
    @Composable
    fun downloadMark(videoId: String): DownloadMark?

    /**
     * Whether a song is a favorite, for the star on its rows and the player's.
     * [localUri] is the file it plays from, where the row knows of one.
     */
    @Composable
    fun isFavorite(videoId: String, localUri: String?): Boolean

    /**
     * A release's motion cover, for Home's Top Picks — the same lookup the
     * album page makes. Null is the normal answer, and the only one where the
     * user has animated artwork off or the platform has no lookup.
     */
    suspend fun releaseMotion(album: String, artist: String): CanvasArtwork? = null

    /**
     * Apple Music's looping clip of the YouTube artist [browseId], billed as
     * [artistName], for Home's Top Picks. Null as for [releaseMotion].
     */
}

/** What a track's row says about its download. [label] is for screen readers. */
data class DownloadMark(
    val stage: Stage,
    val label: String,
    /** How much has arrived, while [Stage.RUNNING] — 0f until the size is known. */
    val fraction: Float = 0f,
) {
    enum class Stage { QUEUED, RUNNING, FAILED, SAVED }
}

object AppUi {
    @Volatile
    private var installed: AppUiHost? = null

    fun install(host: AppUiHost) {
        installed = host
    }

    val host: AppUiHost
        get() = checkNotNull(installed) { "AppUi.install was not called" }
}

/**
 * Whether the feeds answer a pull at the top with a refresh.
 *
 * On a phone that is a drag with a finger. A window has no such gesture — only
 * the mouse wheel, which scrolling up past the top of a page would turn into a
 * refresh nobody asked for — so the desktop switches it off.
 */
val LocalPullToRefreshEnabled = staticCompositionLocalOf { true }
