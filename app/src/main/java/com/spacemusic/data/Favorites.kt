package com.spacemusic.data

import com.spacemusic.data.model.Song
import com.spacemusic.data.sources.SourceRegistry
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Whether a song is a favorite: the one answer behind every star the app draws
 * — the player, the rows, the menus, the notification, the lock screen and the
 * widgets.
 *
 * What decides is which song it is, never where its audio comes from. A
 * library song is starred on the server, whether it streams or plays from a
 * download; only a file the server knows nothing of keeps its star in the
 * device's own Liked list ([OfflinePlaylists]). Each surface used to ask
 * for itself and took any song with a file for one of the device's, so a
 * favorite opened from Downloads showed an empty star, and a tap on that star
 * never reached the server.
 */
object Favorites {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Taps are taken one at a time, so a quick second one undoes the first. */
    private val taps = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    fun isFavorite(song: Song): Boolean = isFavorite(song.videoId, song.localUri)

    fun isFavorite(videoId: String, localUri: String?): Boolean =
        decide(videoId, localUri, SubsonicLibraryCache.starredTracks.value, OfflinePlaylists.liked.value)

    /** [isFavorite], followed as it changes. */
    fun follow(videoId: String, localUri: String?): Flow<Boolean> =
        combine(SubsonicLibraryCache.starredTracks, OfflinePlaylists.liked) { starred, onDevice ->
            decide(videoId, localUri, starred, onDevice)
        }.distinctUntilChanged()

    internal fun decide(videoId: String, localUri: String?, starred: Set<String>, onDevice: Set<String>): Boolean =
        SubsonicSongs.parsePackedId(videoId)?.second?.let { it in starred } == true ||
            (localUri != null && localUri in onDevice)

    /** Whether there is a record that could hold this song's star. */
    fun canFavorite(song: Song): Boolean = song.localUri != null || SubsonicRepository.owns(song.videoId)

    /** Gives the song its star, or takes it. */
    fun toggle(song: Song) {
        taps.launch {
            if (SubsonicRepository.owns(song.videoId)) {
                SubsonicLibraryCache.ensureLoaded()
                val starred = !isFavorite(song)
                song.localUri?.let { OfflinePlaylists.unlike(setOf(it)) }
                SubsonicRepository.markStar(song.videoId, starred)
                scope.launch { SubsonicRepository.sendStars() }
            } else if (song.localUri != null) {
                OfflinePlaylists.toggleLike(song)
            }
        }
    }

    /**
     * Moves the library songs an earlier version liked on the device, when it
     * was asked to star a downloaded one, to the server where they were meant
     * to go. After the sources are loaded, which say which songs those are.
     */
    fun init() {
        scope.launch {
            combine(OfflinePlaylists.liked, SourceRegistry.configs) { _, _ -> }.collect { adopt() }
        }
    }

    private suspend fun adopt() {
        val library = OfflinePlaylists.likedSongs().filter { SubsonicRepository.owns(it.videoId) }
        if (library.isEmpty()) return
        SubsonicLibraryCache.ensureLoaded()
        // The list keeps its newest first, and so does the server's.
        library.asReversed()
            .filterNot { SubsonicRepository.isTrackStarred(it.videoId) }
            .forEach { SubsonicRepository.markStar(it.videoId, true) }
        OfflinePlaylists.unlike(library.mapNotNullTo(HashSet()) { it.localUri })
        SubsonicRepository.sendStars()
    }
}
