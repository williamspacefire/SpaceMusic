package com.spacemusic.data.albums

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.spacemusic.data.TrackLog
import com.spacemusic.data.model.AlbumQuality
import com.spacemusic.data.navidrome.NavidromeException
import com.spacemusic.data.navidrome.NavidromeSongTags
import com.spacemusic.data.remote.Mp4Audio
import com.spacemusic.data.remote.RemoteArtReader
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicAlbumCredits
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSong
import com.spacemusic.data.subsonic.SubsonicSongs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.Locale

/** One name on a record: what they did, and with what. */
@Serializable
data class Credit(
    /** As the server names it: "composer", "producer", "performer"… */
    val role: String,
    /** What a performer played. */
    val detail: String? = null,
    val name: String,
    /** The library's own page for them, when it has one. */
    val artistId: String? = null,
)

@Serializable
data class SongCredits(val songId: String, val credits: List<Credit>)

/** What was written about an album, and where. */
@Serializable
data class AlbumStory(val text: String, val source: String, val url: String? = null)

/** What is kept of an album beyond its row and its tracks. */
@Serializable
data class AlbumNotes(
    val credits: List<SongCredits> = emptyList(),
    val creditsAt: Long = 0L,
    val story: AlbumStory? = null,
    /** The language it was looked for in. */
    val storyIn: String = "",
    val storyAt: Long = 0L,
    val booklet: List<BookletPage> = emptyList(),
    val bookletAt: Long = 0L,
    /** The places it was looked for in, see [Booklets.places]. */
    val bookletFrom: String = "",
    /** The "℗ 2018 …", see [Copyrights]. */
    val copyright: List<String> = emptyList(),
    /** Who put it out, where neither the library nor [copyright] says. */
    val labels: List<String> = emptyList(),
    val copyrightAt: Long = 0L,
    /** What the album's own files say they are, by track, see [Mp4Audio]. */
    val files: Map<String, Mp4Audio> = emptyMap(),
    /** The album's quality with [files] counted in; null when they add nothing to what its page has. */
    @Transient val quality: List<AlbumQuality>? = null,
)

/**
 * The names, the story and the booklet of the albums that were opened.
 *
 * Read when an album's page is, a part at a time as each arrives, and kept: a
 * second visit has them at once, and with no connection at all.
 */
object AlbumNotebook {

    private const val TAG = "SpaceMusic"
    private const val DAY_MS = 86_400_000L

    /** Names change when the files are tagged anew. */
    private const val CREDITS_KEPT_MS = 7 * DAY_MS
    private const val FOUND_KEPT_MS = 180 * DAY_MS
    private const val MISSED_KEPT_MS = 30 * DAY_MS

    /** Of one album in one visit; the next one goes on from there. */
    private const val MOST_FILES = 100
    private const val FILES_AT_ONCE = 4

    private val json = Json { ignoreUnknownKeys = true }
    private var folder: File? = null
    private val writing = Mutex()

    fun init(context: Context) = open(File(context.filesDir, "album-notes"))

    internal fun open(folder: File) {
        this.folder = folder
    }

    /** What is known of the album, and then what is found out about it. */
    fun of(albumId: String, name: String, artist: String): Flow<AlbumNotes> = channelFlow {
        SubsonicLibraryCache.ensureLoaded()
        val album = SubsonicLibraryCache.albumById(albumId) ?: SubsonicAlbum(id = albumId, name = name, artist = artist)
        val before = read(albumId)
        send(before)
        val subsonic = SubsonicRepository.client() ?: return@channelFlow
        val now = System.currentTimeMillis()
        SubsonicLibraryCache.ensureSongsLoaded()
        val rows = SubsonicLibraryCache.songsOfAlbum(albumId)
        suspend fun tell(notes: AlbumNotes) =
            send(if (notes.files.isEmpty() || rows.isEmpty()) notes else notes.copy(quality = AlbumQualityReader.of(rows, notes.files)))
        // The page may be an older one, from before they were read.
        if (before.files.isNotEmpty()) tell(before)
        fun part(what: String, look: suspend () -> (AlbumNotes) -> AlbumNotes) = launch {
            val found = try {
                look()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                // Asked again the next time the page is opened.
                TrackLog.d(TAG, "album $what not read: ${failure.message}")
                return@launch
            }
            change(albumId, found) { tell(it) }
        }
        if (now - before.creditsAt > CREDITS_KEPT_MS) part("credits") {
            val credits = creditsOf(subsonic.albumCredits(albumId));
            { it.copy(credits = credits, creditsAt = now) }
        }
        val unread = rows.filter { AlbumQualityReader.isUnread(it, before.files) }.take(MOST_FILES)
        if (unread.isNotEmpty()) part("files") {
            val files = filesOf(unread, subsonic);
            { it.copy(files = it.files + files) }
        }
        val language = language()
        val kept = if (before.story != null) FOUND_KEPT_MS else MISSED_KEPT_MS
        val story = if (language == before.storyIn && now - before.storyAt <= kept) null else part("story") {
            val story = AlbumStories.find(album, language, subsonic);
            { it.copy(story = story, storyIn = language, storyAt = now) }
        }
        val copyrightKept = if (before.copyright.isNotEmpty()) FOUND_KEPT_MS else MISSED_KEPT_MS
        if (now - before.copyrightAt > copyrightKept) part("copyright") {
            val own = Copyrights.of(songTagsOf(albumId))
            val found = if (own.isNotEmpty()) Copyrights.Found(own) else Copyrights.find(album) {
                story?.join()
                if (AlbumDates.groupOf(albumId) == null) AlbumDates.find(album, ::tagsOf)
                AlbumDates.groupOf(albumId)
            };
            { it.copy(copyright = found.lines, labels = found.labels, copyrightAt = now) }
        }
        val bookletKept = if (before.booklet.isNotEmpty()) FOUND_KEPT_MS else MISSED_KEPT_MS
        val places = Booklets.places()
        if (places != before.bookletFrom || now - before.bookletAt > bookletKept) part("booklet") {
            // The Archive goes by MusicBrainz's ids, which the story's look finds.
            story?.join()
            val pages = Booklets.find(album);
            { it.copy(booklet = pages, bookletAt = now, bookletFrom = places) }
        }
    }.flowOn(Dispatchers.IO)

    /** Those that could be read. An [IOException] when that is none. */
    private suspend fun filesOf(songs: List<SubsonicSong>, subsonic: SubsonicClient): Map<String, Mp4Audio> = coroutineScope {
        val turns = Semaphore(FILES_AT_ONCE)
        val read = songs.map { song ->
            async {
                turns.withPermit {
                    // As it is stored: a transcode would say what the transcode is.
                    val url = subsonic.url("stream.view", mapOf("id" to song.id, "format" to "raw"))
                    try {
                        song.id to Mp4Audio.read(RemoteArtReader.http(url)).copy(size = song.size)
                    } catch (failure: IOException) {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull().toMap()
        if (read.isEmpty()) throw IOException("none of ${songs.size} files answered")
        read
    }

    /** Who made one of the library's tracks. */
    suspend fun creditsOf(videoId: String): List<Credit> {
        val (_, trackId) = SubsonicSongs.parsePackedId(videoId) ?: return emptyList()
        SubsonicLibraryCache.ensureSongsLoaded()
        val albumId = SubsonicLibraryCache.songById(trackId)?.albumId ?: return emptyList()
        var notes = read(albumId)
        if (notes.creditsAt == 0L) {
            val subsonic = SubsonicRepository.client() ?: return emptyList()
            val credits = runCatching { creditsOf(subsonic.albumCredits(albumId)) }.getOrNull() ?: return emptyList()
            notes = change(albumId, { it.copy(credits = credits, creditsAt = System.currentTimeMillis()) })
        }
        return notes.credits.firstOrNull { it.songId == trackId }?.credits.orEmpty()
    }

    internal fun creditsOf(answer: SubsonicAlbumCredits): List<SongCredits> = answer.album.song.map { song ->
        SongCredits(
            song.id,
            song.contributors.orEmpty().mapNotNull { by ->
                val name = by.artist?.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Credit(by.role.lowercase(Locale.ROOT), by.subRole?.takeIf { it.isNotBlank() }, name, by.artist?.id?.takeIf { it.isNotBlank() })
            }.distinct(),
        )
    }

    private fun language(): String =
        (AppCompatDelegate.getApplicationLocales()[0] ?: Locale.getDefault()).language.wikipediaCode()

    /** Java still answers the old codes of three languages. */
    private fun String.wikipediaCode() = when (this) {
        "iw" -> "he"
        "in" -> "id"
        "ji" -> "yi"
        else -> lowercase(Locale.ROOT)
    }

    private fun fileOf(albumId: String) = folder?.let { File(it, albumId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".json") }

    internal fun read(albumId: String): AlbumNotes =
        runCatching { json.decodeFromString(AlbumNotes.serializer(), fileOf(albumId)!!.readText()) }.getOrDefault(AlbumNotes())

    /** Which of these artists the library has music by, and so a page worth opening. */
    suspend fun withMusic(artistIds: Set<String>): Set<String> = withContext(Dispatchers.Default) {
        if (artistIds.isEmpty()) return@withContext emptySet()
        SubsonicLibraryCache.ensureSongsLoaded()
        SubsonicLibraryCache.cachedAlbums().mapNotNullTo(HashSet()) { album -> album.artistId?.takeIf { it in artistIds } } +
            SubsonicLibraryCache.cachedSongs().mapNotNull { song -> song.artistId?.takeIf { it in artistIds } }
    }

    /**
     * Read again under the lock, since the parts of one album arrive together,
     * and [told] under it too: out of order, a part would seem to go away.
     */
    private suspend fun change(
        albumId: String,
        change: (AlbumNotes) -> AlbumNotes,
        told: suspend (AlbumNotes) -> Unit = {},
    ): AlbumNotes = writing.withLock {
        val notes = change(read(albumId))
        fileOf(albumId)?.let { file ->
            runCatching {
                file.parentFile?.mkdirs()
                val pending = File(file.parentFile, "${file.name}.tmp")
                pending.writeText(json.encodeToString(AlbumNotes.serializer(), notes))
                pending.renameTo(file)
            }.onFailure { TrackLog.w(TAG, "album notes not kept: ${it.message}") }
        }
        told(notes)
        notes
    }

    /** Navidrome's own API alone has them: nothing from a server without one, or behind a proxy that hides it. */
    private suspend fun songTagsOf(albumId: String): List<NavidromeSongTags> = try {
        SmartPlaylists.nativeClient()?.songTags(albumId).orEmpty()
    } catch (failure: NavidromeException) {
        if (failure.isTransient) throw failure
        emptyList()
    }

    /** Navidrome's own word on the album's dates and ids, or nothing. */
    internal suspend fun tagsOf(albumId: String) = SmartPlaylists.nativeClient()?.album(albumId)
}

/** Finds what was written about an album. */
internal object AlbumStories {

    /**
     * Wikipedia in the listener's language, then whatever the server has, then
     * Wikipedia in English. An [java.io.IOException] when nothing was found
     * and somebody could not be asked.
     */
    suspend fun find(album: SubsonicAlbum, language: String, subsonic: SubsonicClient): AlbumStory? {
        var refused: Exception? = null
        suspend fun <T> trying(block: suspend () -> T?): T? = try {
            block()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            refused = refused ?: failure
            null
        }
        val pages = trying { pagesOf(album, language) }.orEmpty()
        pages[language]?.let { title -> trying { article(language, title) }?.let { return it } }
        trying { subsonic.albumInfo(album.id) }?.let { info ->
            val text = plain(info.notes.orEmpty())
            if (text.isNotBlank()) return AlbumStory(text, "Last.fm", info.lastFmUrl?.takeIf { it.startsWith("https://") })
        }
        if (language != "en") pages["en"]?.let { title -> trying { article("en", title) }?.let { return it } }
        refused?.let { throw it }
        return null
    }

    /** The titles of Wikipedia's articles on the album, by language. */
    private suspend fun pagesOf(album: SubsonicAlbum, language: String): Map<String, String> {
        if (AlbumDates.groupOf(album.id) == null) AlbumDates.find(album, AlbumNotebook::tagsOf)
        val group = AlbumDates.groupOf(album.id) ?: return emptyMap()
        val entity = MusicBrainz.linksOf(group)["wikidata"]?.substringAfterLast('/')?.takeIf { it.matches(Regex("Q\\d+")) }
            ?: return emptyMap()
        val sites = setOf(language, "en")
        val links = MusicBrainz.read(
            "$wikidata/w/api.php?action=wbgetentities&format=json&props=sitelinks&ids=$entity&sitefilter=" +
                with(MusicBrainz) { sites.joinToString("|") { "${it}wiki" }.encoded() },
        )?.obj("entities")?.obj(entity)?.obj("sitelinks") ?: return emptyMap()
        return sites.mapNotNull { site -> links.obj("${site}wiki")?.text("title")?.let { site to it } }.toMap()
    }

    /** The opening of one article: what comes before its first heading. */
    private suspend fun article(language: String, title: String): AlbumStory? {
        val name = with(MusicBrainz) { title.encoded() }
        val pages = MusicBrainz.read(
            "${wikipedia(language)}/w/api.php?action=query&format=json&prop=extracts&exintro=1&explaintext=1&redirects=1&titles=$name",
        )?.obj("query")?.obj("pages") ?: return null
        val text = pages.keys.firstNotNullOfOrNull { pages.obj(it)?.text("extract") }?.trim().orEmpty()
        if (text.length < SHORTEST) return null
        return AlbumStory(text.replace(Regex("\n{2,}|\n"), "\n\n"), "Wikipedia", "${wikipedia(language)}/wiki/${name.replace("+", "_")}")
    }

    /** Last.fm's notes without their tags and without the invitation they end on. */
    internal fun plain(notes: String): String = notes
        .substringBefore("<a href=\"https://www.last.fm")
        .substringBefore("<a href=\"http://www.last.fm")
        .replace(Regex("(?i)<br\\s*/?>|</p>"), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&quot;", "\"").replace("&#34;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&")
        .replace(Regex("[ \t]+"), " ").replace(Regex("\\s*\n\\s*"), "\n\n").trim()

    /** Shorter than this, an article says no more than the page's own title does. */
    private const val SHORTEST = 60

    /** Where they are, but for the tests. */
    internal var wikidata = "https://www.wikidata.org"
    internal var wikipedia: (String) -> String = { "https://$it.wikipedia.org" }
}
