package com.spacemusic.data.albums

import android.content.Context
import com.spacemusic.data.Http
import com.spacemusic.data.TrackLog
import com.spacemusic.data.albums.MusicBrainz.plain
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.smb.SmbAuth
import com.spacemusic.data.smb.SmbClient
import com.spacemusic.data.smb.SmbConfig
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.webdav.WebDavClient
import com.spacemusic.data.webdav.WebDavConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale

/** One picture of a booklet, or a whole one in a PDF. */
@Serializable
data class BookletPage(val url: String, val thumbnailUrl: String? = null) {
    val isPdf: Boolean get() = url.substringBefore('?').endsWith(".pdf", ignoreCase = true)
}

/**
 * Finds what came with a record besides the music: the booklet, the back, the
 * discs.
 *
 * First in the album's own folder, where the music is also reachable as files
 * — a WebDAV server or a network share — and then in the Cover Art Archive,
 * where people scan the records they own.
 */
object Booklets {

    /** One entry of a folder, whatever the protocol. */
    internal data class Item(val name: String, val path: String, val isFolder: Boolean)

    private const val TAG = "SpaceMusic"

    /** Which places were looked in: other places, other answers. */
    internal fun places(): String = listOf(
        AppSettings.webdavUrl.value, SmbAuth.host, SmbAuth.share, SmbAuth.basePath,
    ).joinToString("|").hashCode().toString()

    suspend fun find(album: SubsonicAlbum): List<BookletPage> {
        val paths = SubsonicLibraryCache.songsOfAlbum(album.id).mapNotNull { it.path }.take(1)
        for (look in listOf(::inWebDav, ::inShare)) {
            val pages = try {
                look(album, paths)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                // A share that is away does not keep the Archive from being asked.
                TrackLog.d(TAG, "no booklet read from a share: ${failure.javaClass.simpleName}")
                emptyList()
            }
            if (pages.isNotEmpty()) return pages
        }
        return inArchive(album)
    }

    private suspend fun inWebDav(album: SubsonicAlbum, paths: List<String>): List<BookletPage> {
        val root = WebDavConfig.normalizeUrl(AppSettings.webdavUrl.value)
        if (!WebDavConfig.isConfigured(root)) return emptyList()
        return inFolders(root, album, paths, join = WebDavClient::joinUrl) { folder ->
            WebDavClient.list(folder, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value).getOrThrow()
                .map { Item(it.displayName.ifBlank { it.url }, it.url, it.isCollection) }
        }.map { BookletPage(it.path) }
    }

    private suspend fun inShare(album: SubsonicAlbum, paths: List<String>): List<BookletPage> {
        if (!SmbAuth.isConfigured()) return emptyList()
        val host = SmbConfig.normalizeHost(SmbAuth.host)
        val share = SmbAuth.share.trim().trim('/')
        return inFolders(SmbAuth.basePath, album, paths, join = { folder, name -> if (folder.isBlank()) name else "$folder/$name" }) { folder ->
            SmbClient.list(folder).map { Item(it.path.substringAfterLast('/').substringAfterLast('\\'), it.path, it.isDirectory) }
        }.map { BookletPage("smb://$host/$share/${it.path.trim('/')}") }
    }

    /**
     * The pages in the album's folder under [root]. The server's own path to
     * a track leads there when it is the real one, of which the first folders
     * may be the server's alone; without it, the folder is known by its name
     * under its artist's.
     */
    internal suspend fun inFolders(
        root: String,
        album: SubsonicAlbum,
        paths: List<String>,
        join: (String, String) -> String,
        list: suspend (String) -> List<Item>,
    ): List<Item> {
        for (path in paths) {
            val folders = path.split('/').filter { it.isNotBlank() }.dropLast(1)
            // The whole path first, then without what may be the server's own.
            for (from in 0..folders.size - 2) {
                val inside = runCatching { list(folders.drop(from).fold(root, join)) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
                return pagesIn(inside, list)
            }
        }
        val top = list(root).filter { it.isFolder }
        val artist = album.artist.plain()
        suspend fun albumUnder(folder: Item): Item? =
            named(list(folder.path).filter { it.isFolder }, album)
        // Music/Artist/Album, or with one more folder above the artists.
        top.firstOrNull { it.name.plain() == artist }?.let { return pagesOf(albumUnder(it), list) }
        named(top, album)?.let { return pagesOf(it, list) }
        for (shelf in top.take(MOST_SHELVES)) {
            val under = runCatching { list(shelf.path) }.getOrNull()?.filter { it.isFolder } ?: continue
            under.firstOrNull { it.name.plain() == artist }?.let { return pagesOf(albumUnder(it), list) }
        }
        return emptyList()
    }

    /** The folder named for [album], under whatever year, format or edition its name also carries. */
    internal fun named(folders: List<Item>, album: SubsonicAlbum): Item? {
        val full = album.name.plain()
        val base = AlbumNames.base(album.name).plain()
        if (base.isEmpty()) return null
        fun bare(name: String) = AlbumNames.base(name.replace(Regex("^\\W*(19|20)\\d{2}\\W+|\\W*[(\\[](19|20)\\d{2}[)\\]].*$"), ""))
            .replace(Regex("\\s*\\[[^\\]]*]\\s*$"), "")
        return folders.firstOrNull { it.name.plain() == full }
            ?: folders.firstOrNull { bare(it.name).plain() in setOf(full, base) }
            // "Artist - Album"
            ?: folders.firstOrNull { bare(it.name.substringAfter(" - ")).plain() in setOf(full, base) }
    }

    private suspend fun pagesOf(folder: Item?, list: suspend (String) -> List<Item>): List<Item> =
        folder?.let { pagesIn(list(it.path), list) }.orEmpty()

    private suspend fun pagesIn(inside: List<Item>, list: suspend (String) -> List<Item>): List<Item> {
        val scans = inside.filter { it.isFolder && it.name.plain() in SCAN_FOLDERS }
            .flatMap { runCatching { list(it.path) }.getOrDefault(emptyList()) }
        return pages(inside, scans)
    }

    /** The pictures worth turning, in order: the front leads them, and alone it is no booklet. */
    internal fun pages(beside: List<Item>, scans: List<Item>): List<Item> {
        val files = (beside + scans).filter { !it.isFolder }
        val pdfs = files.filter { it.name.endsWith(".pdf", ignoreCase = true) }
        if (pdfs.isNotEmpty()) return pdfs.sortedWith(compareBy { it.name.inOrder() })
        val pictures = files.filter { WebDavClient.isImageFile(it.name) }
        val covers = pictures.filter { it.name.substringBeforeLast('.').plain() in COVERS }
        val rest = (pictures - covers.toSet()).sortedWith(compareBy { it.name.inOrder() })
        return if (rest.isEmpty()) emptyList() else covers.take(1) + rest
    }

    /** "page 2" before "page 10". */
    private fun String.inOrder() = lowercase(Locale.ROOT).replace(Regex("\\d+")) { it.value.padStart(6, '0') }

    /**
     * This edition's scans. Few releases have any, so failing that another
     * edition's: the booklet of one pressing is mostly that of the next.
     */
    internal suspend fun inArchive(album: SubsonicAlbum): List<BookletPage> {
        val own = album.musicBrainzId?.takeIf { it.isNotBlank() }
        own?.let { scansOf(it) }?.takeIf { it.isNotEmpty() }?.let { return it }
        val group = AlbumDates.groupOf(album.id) ?: return emptyList()
        for (edition in MusicBrainz.scannedEditions(group).filter { it != own }.take(MOST_EDITIONS)) {
            scansOf(edition).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptyList()
    }

    private suspend fun scansOf(releaseId: String): List<BookletPage> {
        val images = MusicBrainz.read("$archive/release/$releaseId")?.list("images").orEmpty().filterIsInstance<JsonObject>()
        fun JsonObject.types() = list("types").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        fun JsonObject.place() = types().mapNotNull { type -> ARCHIVE_TYPES.indexOf(type).takeIf { it >= 0 } }.minOrNull()
        val pages = images.filter { "Front" !in it.types() }
            .mapNotNull { page -> page.place()?.let { page to it } }
            .sortedBy { it.second }.map { it.first }
        if (pages.isEmpty()) return emptyList()
        return (images.filter { "Front" in it.types() }.take(1) + pages)
            .mapNotNull { image ->
                val sizes = image.obj("thumbnails")
                // The scan itself runs to tens of megabytes; this one fills a screen and stands some zoom.
                val url = sizes?.text("1200") ?: sizes?.text("large") ?: image.text("image") ?: return@mapNotNull null
                BookletPage(url.secure(), (sizes?.text("small") ?: sizes?.text("250"))?.secure())
            }
            .take(MOST_PAGES)
    }

    /** The Archive still writes its own links the old way, and the phone refuses those. */
    private fun String.secure() = replaceFirst("http://", "https://")

    /** Where it is, but for the tests. */
    internal var archive = "https://coverartarchive.org"

    private val COVERS = setOf("cover", "folder", "front", "albumart", "album", "artwork")
    private val SCAN_FOLDERS = setOf(
        "scans", "scan", "booklet", "digitalbooklet", "artwork", "art", "covers", "cover", "images", "pictures", "encarte", "extras",
    )
    private val ARCHIVE_TYPES = listOf("Booklet", "Liner", "Back", "Tray", "Medium", "Poster", "Sticker", "Obi")
    private const val MOST_SHELVES = 12
    private const val MOST_PAGES = 40
    private const val MOST_EDITIONS = 3

    // ── a PDF, on the phone ──────────────────────────────────────────────

    private val fetching = Mutex()

    /** The PDF at [url] as a file, kept for as long as Android leaves the cache be. */
    suspend fun file(context: Context, url: String): File = fetching.withLock {
        withContext(Dispatchers.IO) {
            val folder = File(context.cacheDir, "booklets").apply { mkdirs() }
            val target = File(folder, "${url.hashCode().toUInt().toString(16)}-${url.length}.pdf")
            if (target.length() > 0) return@withContext target
            val pending = File(folder, "${target.name}.tmp")
            try {
                if (SmbConfig.isSmbUrl(url)) {
                    pending.writeBytes(SmbClient.readFully(url, LARGEST_PDF))
                } else {
                    Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        val body = response.body
                        if (!response.isSuccessful || body == null) throw IOException("HTTP ${response.code}")
                        if (body.contentLength() > LARGEST_PDF) throw IOException("too large")
                        pending.outputStream().use { out -> body.byteStream().copyTo(out) }
                    }
                }
                if (!pending.renameTo(target)) throw IOException("not kept")
            } finally {
                pending.delete()
            }
            target
        }
    }

    private const val LARGEST_PDF = 96L * 1024 * 1024
}
