package com.spacemusic.playback

import com.spacemusic.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One album listened to as a record: from its first track to its last, in its
 * own order, with its own silences, and nothing after it.
 *
 * While it is on, nothing blends one track into the next and AutoPlay adds
 * none. The settings that do so are left as they are and only not asked, so
 * whatever ends the session — the listener, another album, the app going away
 * — has nothing to put back.
 */
object AlbumSession {

    data class Listening(
        val browseId: String,
        val title: String,
        val artist: String,
        val coverUrl: String?,
        val songs: List<Song>,
        /** Whether the player has reached the album yet: until then it is still on what played before. */
        val begun: Boolean = false,
        /** The last track has ended. */
        val over: Boolean = false,
    )

    private val _state = MutableStateFlow<Listening?>(null)
    val state: StateFlow<Listening?> = _state.asStateFlow()

    val isOn: Boolean get() = _state.value != null

    fun start(listening: Listening) {
        _state.value = listening
    }

    fun end() {
        _state.value = null
    }

    /** A track became the one playing. One that is not on the album is the listener somewhere else. */
    fun onTrack(videoId: String?) {
        if (videoId == null) return
        _state.update { now ->
            when {
                now == null -> null
                now.songs.any { it.videoId == videoId } -> now.copy(begun = true, over = false)
                now.begun -> null
                else -> now
            }
        }
    }

    /** The queue ran out. */
    fun onQueueEnded() {
        _state.update { now -> now?.takeIf { it.begun }?.copy(over = true) ?: now }
    }
}
