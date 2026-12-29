package com.spacemusic.data

import coil3.ImageLoader
import coil3.Uri
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.request.Options
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One download per picture, however many places want it at the same moment.
 *
 * A track change asks for the same cover several times at once — the player,
 * the blur behind it, the palette read off it, the mini player, the
 * notification — each at a size of its own and so none the answer to another.
 * The disk cache would serve them all, but only once the first has landed in
 * it, and by then every one of them was on the wire with the whole picture.
 * Here the others wait for the first and read what it wrote. The decoding
 * stays each one's own, at its own size and all at once.
 */
class OneDownload(private val network: Fetcher.Factory<Uri>) : Fetcher.Factory<Uri> {

    private class Gate {
        val lock = Mutex()
        var inside = 0
        /** What stopped the download the others were waiting for, which would stop theirs too. */
        var failure: Exception? = null
    }

    private val gates = HashMap<String, Gate>()

    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
        val fetcher = network.create(data, options, imageLoader) ?: return null
        val key = options.diskCacheKey ?: data.toString()
        return Fetcher { once(key) { fetcher.fetch() } }
    }

    internal suspend fun once(key: String, download: suspend () -> FetchResult?): FetchResult? {
        val gate = synchronized(gates) { gates.getOrPut(key, ::Gate).also { it.inside++ } }
        try {
            return gate.lock.withLock {
                gate.failure?.let { throw it }
                try {
                    download()
                } catch (left: CancellationException) {
                    // Scrolled away, say. Whoever is next in line downloads it.
                    throw left
                } catch (failure: Exception) {
                    gate.failure = failure
                    throw failure
                }
            }
        } finally {
            synchronized(gates) { if (--gate.inside == 0) gates.remove(key) }
        }
    }
}
