package com.spacemusic.data.albums

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.spacemusic.MainActivity
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A notification's request to open an album's page, relayed to the running
 * composition the same way as [com.spacemusic.playback.PlayerDeepLink]'s.
 */
object AlbumDeepLink {

    data class Target(val browseId: String, val title: String, val artist: String)

    private const val EXTRA_ID = "spacemusic.album"
    private const val EXTRA_TITLE = "spacemusic.albumTitle"
    private const val EXTRA_ARTIST = "spacemusic.albumArtist"

    private val _pending = MutableStateFlow<Target?>(null)
    val pending: StateFlow<Target?> = _pending.asStateFlow()

    /** Opens the app on [album], or as it was left when there is none. */
    internal fun intent(context: Context, album: SubsonicAlbum?): PendingIntent {
        // No action, and an explicit component: see MediaWidget.openPlayer.
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (album != null) {
            intent.putExtra(EXTRA_ID, SubsonicSongs.albumBrowseId(album.id))
                .putExtra(EXTRA_TITLE, album.name)
                .putExtra(EXTRA_ARTIST, album.artist)
        }
        return PendingIntent.getActivity(
            context,
            // Two requests that differ in their extras alone are one to Android.
            album?.id?.hashCode() ?: 0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun consume(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_ID) ?: return
        // Off the intent as well: the activity is handed the same one again
        // each time it is recreated.
        intent.removeExtra(EXTRA_ID)
        // The launcher's activity is open to every app; only an album is taken from them.
        if (!id.startsWith(SubsonicSongs.ALBUM_PREFIX)) return
        _pending.value = Target(id, intent.getStringExtra(EXTRA_TITLE).orEmpty(), intent.getStringExtra(EXTRA_ARTIST).orEmpty())
    }

    /** Called once the page is open. */
    fun handled() {
        _pending.value = null
    }
}
