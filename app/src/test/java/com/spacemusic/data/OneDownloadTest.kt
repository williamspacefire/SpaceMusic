package com.spacemusic.data

import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.FileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OneDownloadTest {

    private val covers = OneDownload(Fetcher.Factory { _, _, _ -> null })
    private val answer: FetchResult =
        SourceFetchResult(ImageSource(Buffer(), FileSystem.SYSTEM), mimeType = null, dataSource = DataSource.NETWORK)
    private val log = mutableListOf<String>()

    @Test
    fun `the same cover is downloaded by one at a time and others are not held up`() = runBlocking {
        val landed = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            covers.once("a") { log += "a1"; landed.await(); log += "a1 done"; answer }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) { covers.once("a") { log += "a2"; answer } }
        covers.once("b") { log += "b"; answer }
        landed.complete(Unit)
        assertEquals(listOf<FetchResult?>(answer, answer), awaitAll(first, second))
        assertEquals(listOf("a1", "b", "a1 done", "a2"), log)
    }

    @Test
    fun `those waiting for a download that failed do not try it one after another`() = runBlocking {
        val landed = CompletableDeferred<Unit>()
        val all = List(3) { n ->
            async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { covers.once("a") { log += "a$n"; landed.await(); throw IOException("away") } }
            }
        }
        landed.complete(Unit)
        assertTrue(all.awaitAll().all { it.exceptionOrNull() is IOException })
        assertEquals(listOf("a0"), log)
        // The next to want it is not told of an old failure.
        assertEquals(answer, covers.once("a") { answer })
    }

    @Test
    fun `a download called off passes to the next in line`() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { covers.once("a") { CompletableDeferred<FetchResult>().await() } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { covers.once("a") { answer } }
        first.cancelAndJoin()
        assertEquals(answer, second.await())
    }
}
