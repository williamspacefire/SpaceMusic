package com.spacemusic.data.albums

import android.content.Context
import com.spacemusic.data.TrackLog
import com.spacemusic.data.navidrome.NavidromeAlbum
import com.spacemusic.data.navidrome.NavidromeException
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/**
 * The day each album of the library first came out.
 *
 * The server says it when the files' tags do. Many carry the year alone, or
 * the day of a reissue, and for those the day is looked for — in the plain
 * date tag, which only Navidrome's own API answers, and on MusicBrainz — a
 * few at each look, and kept.
 */
object AlbumDates {

    /** What was found for one album: the day, and the album's id on MusicBrainz. Neither, for one looked for in vain. */
    @Serializable
    internal data class Found(val day: String? = null, val group: String? = null, val at: Long = 0L)

    @Serializable
    private data class Stored(val albums: Map<String, Found> = emptyMap())

    private const val TAG = "SpaceMusic"

    /** How long a search that found nothing stands: MusicBrainz is written to every day. */
    private const val AGAIN_AFTER_MS = 90 * 86_400_000L
    private val json = Json { ignoreUnknownKeys = true }
    private var file: File? = null
    private val found = ConcurrentHashMap<String, Found>()

    fun init(context: Context) = open(File(context.filesDir, "album-dates.json"))

    internal fun open(file: File) {
        this.file = file
        found.clear()
        runCatching {
            if (file.exists()) found.putAll(json.decodeFromString(Stored.serializer(), file.readText()).albums)
        }.onFailure { TrackLog.w(TAG, "album dates unreadable: ${it.message}") }
    }

    /** The day [album] first came out, as far as is known. */
    fun dayOf(album: SubsonicAlbum): LocalDate? =
        album.originalReleaseDate?.day()
            ?: found[album.id]?.day?.toDay()
            // An edition's own day stands for the album's when nothing says
            // there was an earlier one.
            ?: album.releaseDate?.takeIf { album.originalReleaseDate?.year in setOf(null, it.year) && it.year == album.year }?.day()

    /** The album's id on MusicBrainz, once found. */
    internal fun groupOf(albumId: String): String? = found[albumId]?.group

    /** Whether there is anything to gain from looking for [album]'s day. */
    internal fun wants(album: SubsonicAlbum, now: Long = System.currentTimeMillis()): Boolean {
        if (album.originalReleaseDate?.day() != null) return false
        val known = found[album.id] ?: return true
        return known.day == null && now - known.at > AGAIN_AFTER_MS
    }

    /**
     * Looks for the days still missing, [limit] of them at most. It stops at
     * the first question that cannot be asked, and what is left is as missing
     * at the next look.
     */
    internal suspend fun fill(
        albums: List<SubsonicAlbum>,
        limit: Int,
        tagsOf: suspend (String) -> NavidromeAlbum?,
    ): Int = withContext(Dispatchers.IO) {
        val due = albums.filter { wants(it) }.take(limit)
        var done = 0
        try {
            for (album in due) {
                found[album.id] = look(album, tagsOf)
                done++
            }
        } catch (failure: IOException) {
            TrackLog.d(TAG, "album dates put off: ${failure.message}")
        } finally {
            if (done > 0) save()
        }
        done
    }

    /** Looks for one album's day, keeping it. */
    internal suspend fun find(album: SubsonicAlbum, tagsOf: suspend (String) -> NavidromeAlbum?) {
        found[album.id] = look(album, tagsOf)
        save()
    }

    private suspend fun look(album: SubsonicAlbum, tagsOf: suspend (String) -> NavidromeAlbum?): Found {
        // Other servers, and a proxy that hides Navidrome's own API, have no
        // more to say than the row did.
        val tags = try {
            tagsOf(album.id)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: NavidromeException) {
            if (failure.isTransient) throw IOException(failure.message)
            null
        }
        val now = System.currentTimeMillis()
        tags?.originalDate?.toDay()?.let { return Found(it.toString(), tags.mbzReleaseGroupId.orNull(), now) }
        val group = tags?.mbzReleaseGroupId.orNull()?.let { MusicBrainz.group(it) }
            ?: (tags?.mbzAlbumId.orNull() ?: album.musicBrainzId.orNull())?.let { MusicBrainz.groupOfRelease(it) }
            ?: MusicBrainz.findGroup(AlbumNames.base(album.name), album.artist, album.originalReleaseDate?.year ?: album.year, kindOf(album))
        val day = group?.firstRelease?.toDay()
            // The date tag last: on a reissue it is the reissue's.
            ?: listOf(tags?.date, tags?.releaseDate).firstNotNullOfOrNull { it?.toDay() }?.takeIf { group?.firstRelease == null }
        return Found(day?.toString(), group?.id, now)
    }

    /** "Album", "Single" or "EP": by its tag, or an album by its length. Null when it could be any. */
    private fun kindOf(album: SubsonicAlbum): String? =
        album.releaseTypes?.firstOrNull { it.lowercase() in setOf("album", "single", "ep") }
            ?: "Album".takeIf { album.songCount >= AlbumFactsReader.ALBUM_FROM_SONGS }

    private fun save() {
        val target = file ?: return
        runCatching {
            val pending = File(target.parentFile, "${target.name}.tmp")
            pending.writeText(json.encodeToString(Stored.serializer(), Stored(found.toMap())))
            if (!pending.renameTo(target)) throw IOException("could not replace ${target.name}")
        }.onFailure { TrackLog.w(TAG, "album dates not kept: ${it.message}") }
    }

    private fun String?.orNull() = this?.takeIf(String::isNotBlank)

    /** The whole date, or null when only the month or the year is known. */
    private fun String.toDay(): LocalDate? =
        takeIf { it.length >= 10 }?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
}

/** The whole date, or null when only the month or the year is known. */
internal fun SubsonicDate.day(): LocalDate? {
    val (year, month, day) = this
    if (year == null || month == null || day == null) return null
    return runCatching { LocalDate.of(year, month, day) }.getOrNull()
}
