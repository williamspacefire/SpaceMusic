package com.music.bitchord.data.subsonic

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The library tracks this app played most recently, newest first.
 *
 * The Subsonic API remembers when an *album* was last played and nothing
 * finer, so "Recents" had to be built from albums — and took the whole of
 * the three latest, which is a shelf of one artist's album with two more
 * behind it. What a Recents list is for is the tracks themselves, one row
 * per play and in the order they happened; only the player knows that, so
 * the player's own announcements are what this keeps. See
 * [SubsonicScrobbler.onPlaying], which is called on every track change.
 *
 * Ids only: each row is read back from the server when the feed is built, so
 * a retagged or removed track is described as it now is, or left out.
 */
object SubsonicRecents {

    private const val PREFS = "bitchord_subsonic_recents"
    private const val KEY = "recent"
    private const val LIMIT = 40

    private lateinit var prefs: SharedPreferences
    private val json = Json

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /**
     * Bumped on every note, so a listener reading Home can tell the shelf it
     * was built from is stale — the same role the playback tracker's counter
     * plays for the YouTube history, and the same courtesy: the page is
     * refetched when next opened, not under whoever is reading it.
     */
    private val _changed = MutableStateFlow(0)
    val changed: StateFlow<Int> = _changed.asStateFlow()

    /** Puts [videoId] at the head of the list, and nowhere else in it. */
    @Synchronized
    fun note(videoId: String) {
        if (!::prefs.isInitialized) return
        val next = (listOf(videoId) + ids().filterNot { it == videoId }).take(LIMIT)
        prefs.edit()
            .putString(KEY, json.encodeToString(ListSerializer(String.serializer()), next))
            .apply()
        _changed.value += 1
    }

    /** Takes [videoId] back out of the record — a play withdrawn. */
    @Synchronized
    fun remove(videoId: String) {
        if (!::prefs.isInitialized) return
        val current = ids()
        if (videoId !in current) return
        prefs.edit()
            .putString(KEY, json.encodeToString(ListSerializer(String.serializer()), current - videoId))
            .apply()
        _changed.value += 1
    }

    /** The remembered track ids, the latest play first. */
    @Synchronized
    fun ids(): List<String> {
        if (!::prefs.isInitialized) return emptyList()
        val stored = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(String.serializer()), stored) }
            .getOrDefault(emptyList())
    }
}
