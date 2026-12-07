package com.music.bitchord.ui.replay.year

import android.content.Context
import android.util.Log
import com.music.bitchord.data.lyrics.EmbeddedLyrics
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Songs' best parts ([BestPart]) for the Replay year story and the player's
 * best-part pill: the start worked out from the song's own synced lyrics.
 *
 * A start depends on the words, which are not stored anywhere in this app, so
 * it is worked out again each time — [known] only remembers the ones worked
 * out this run. A song with no synced lyrics has no best part to name and
 * stays on its fallback.
 */
object BestParts {

    /** Starts already worked out this run, so reopening the story doesn't ask twice. */
    private val starts = ConcurrentHashMap<String, BestPartStart>()

    /** What is already known about [videoId], without asking anything. */
    fun known(videoId: String): BestPartStart? = starts[videoId]

    /**
     * Where [song]'s best part starts.
     *
     * Asks the listener's own lyrics sources for synced words. Whatever hasn't
     * answered in time is done without, so this always returns: at worst with
     * [BestPart.fallbackMs].
     */
    suspend fun startFor(context: Context, song: Song): BestPartStart {
        starts[song.videoId]?.let { return it }
        val durationMs = song.durationText.durationMillis().takeIf { it > 0 } ?: 0L
        val lines = syncedLines(context, song, durationMs).orEmpty()
        val result = BestPart.pick(lines, durationMs)
        // A fallback is not remembered: the lyrics may be found next time.
        if (result.source != BestPartStart.Source.FALLBACK) starts[song.videoId] = result
        return result
    }

    /**
     * Synced lyrics for [song], or null.
     *
     * The same sources and order the player uses, and nothing when synced
     * lyrics are switched off: a source somebody turned off is one this app
     * doesn't contact, and that holds here too. A file's own embedded lyrics
     * come first, since they cost nothing.
     */
    private suspend fun syncedLines(context: Context, song: Song, durationMs: Long): List<LyricLine>? {
        if (!AppSettings.syncedLyrics.value) return null
        return withTimeoutOrNull(LYRICS_TIMEOUT_MS) {
            try {
                song.localUri
                    ?.let { EmbeddedLyrics.forUri(context, it) }
                    ?.takeIf(EmbeddedLyrics::isSynced)
                    ?: if (durationMs > 0) {
                        LyricsRepository.lyrics(
                            videoId = song.videoId,
                            title = song.title,
                            artist = song.artist,
                            durationMs = durationMs,
                            album = song.albumName,
                            sources = AppSettings.lyricsSources.value,
                            order = AppSettings.lyricsSourceOrder.value,
                        )?.lines?.takeIf(EmbeddedLyrics::isSynced)
                    } else {
                        null
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "no lyrics for ${song.videoId}: ${e.message}")
                null
            }
        }
    }

    /** Whether [id] is a YouTube video id rather than a file or an addon's key. */
    fun isYouTubeId(id: String): Boolean = YOUTUBE_ID.matches(id)

    private val YOUTUBE_ID = Regex("[A-Za-z0-9_-]{11}")

    private const val TAG = "BitChordBestPart"
    private const val LYRICS_TIMEOUT_MS = 6_000L
}
