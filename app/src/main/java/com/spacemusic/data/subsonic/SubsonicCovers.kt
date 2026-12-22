package com.spacemusic.data.subsonic

import android.content.Context
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.spacemusic.data.Http
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * One small cover per album, artist and playlist, kept on the device for good.
 *
 * The image loader's cache holds only what has been displayed, at the size it
 * was displayed, until something newer pushes it out, the system wants the
 * space or the app is updated — so a library browsed offline was rows of blank
 * squares wherever the listener had not been lately. These are fetched with
 * the library, on unmetered networks only, and [Fallback] draws them when the
 * cover asked for cannot be had.
 */
object SubsonicCovers {

    private const val TAG = "SpaceMusic"
    private const val ENDPOINT = "/rest/getCoverArt"

    private lateinit var folder: File

    fun init(context: Context) = open(File(context.filesDir, "subsonic-covers"))

    internal fun open(directory: File) {
        folder = directory
    }

    private fun fileOf(coverArt: String) =
        File(folder, coverArt.replace(Regex("[^A-Za-z0-9_-]"), "_"))

    /** Fetches the covers the synced library names and the device lacks, and drops the ones it no longer names. */
    suspend fun fill(
        subsonic: SubsonicClient,
        allowed: () -> Boolean = { AppSettings.meteredConnection.value == false },
    ) = withContext(Dispatchers.IO) {
        if (!::folder.isInitialized) return@withContext
        folder.mkdirs()
        val wanted = (
            SubsonicLibraryCache.cachedAlbums().mapNotNull { it.coverArt } +
                SubsonicLibraryCache.cachedArtists().mapNotNull { it.coverArt } +
                SubsonicLibraryCache.cachedPlaylists().mapNotNull { it.coverArt }
            ).filter { it.isNotBlank() }.distinct()
        val missing = wanted.filterNot { fileOf(it).exists() }
        val gate = Semaphore(3)
        coroutineScope {
            missing.map { id ->
                async {
                    // Asked before each one: a long fill outlives the Wi-Fi it began on.
                    gate.withPermit { if (allowed()) fetch(subsonic, id) }
                }
            }.awaitAll()
        }
        val names = wanted.mapTo(HashSet()) { fileOf(it).name }
        folder.listFiles().orEmpty().forEach { if (it.name !in names) it.delete() }
        TrackLog.d(TAG, "covers kept: ${folder.list().orEmpty().size} of ${wanted.size}")
    }

    /** One cover to disk. A lost connection ends the whole fill; a cover the server lacks is left out. */
    private fun fetch(subsonic: SubsonicClient, id: String) {
        val request = Request.Builder()
            .url(subsonic.coverArtUrl(id, SubsonicSongs.ROW_ART_PX))
            .build()
        Http.client.newCall(request).execute().use { response ->
            val body = response.body
            // A refusal arrives as a 200 with an error envelope in it.
            if (!response.isSuccessful || body?.contentType()?.type != "image") return
            val file = fileOf(id)
            val pending = File(folder, "${file.name}.tmp")
            pending.outputStream().use { body.byteStream().copyTo(it) }
            if (!pending.renameTo(file)) throw IOException("could not keep ${file.name}")
        }
    }

    /** Whether [url] is a cover of the library's, as opposed to any other image. */
    internal fun isCover(url: String): Boolean =
        ENDPOINT in url || SubsonicLibraryCache.artistCoverFor(url) != null

    /** The kept cover standing in for the one at [url]: its own, or its album's when it is a track's. */
    internal fun find(url: String): File? {
        if (!::folder.isInitialized) return null
        val id = if (ENDPOINT in url) url.toHttpUrlOrNull()?.queryParameter("id")
        else SubsonicLibraryCache.artistCoverFor(url)
        id ?: return null
        return sequenceOf(id, SubsonicLibraryCache.albumCoverFor(id))
            .filterNotNull()
            .map(::fileOf)
            .firstOrNull { it.exists() }
    }

    /**
     * Draws the kept cover where the one asked for cannot be loaded. With the
     * server out of reach the network is not tried at all: every cover on the
     * screen would wait out its own connect timeout first.
     */
    class Fallback : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val request = chain.request
            val url = request.data.toString()
            if (!url.startsWith("http") || !isCover(url)) return chain.proceed()
            val result = if (SubsonicRepository.serverOnline.value) {
                chain.proceed()
            } else {
                chain.withRequest(request.newBuilder().networkCachePolicy(CachePolicy.DISABLED).build()).proceed()
            }
            if (result !is ErrorResult) return result
            val kept = withContext(Dispatchers.IO) { find(url) } ?: return result
            return chain.withRequest(request.newBuilder().data(kept).build()).proceed()
        }
    }
}
