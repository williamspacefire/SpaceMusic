package com.spacemusic.download

import com.spacemusic.data.model.Song
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.settings.DownloadQuality
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/** How many downloads run at once, and how each one's file is asked for. */
class DownloadQueueTest {

    private val server = MockWebServer()

    @Suppress("UNCHECKED_CAST")
    private val pending = Downloads::class.java.getDeclaredField("pending")
        .apply { isAccessible = true }.get(Downloads) as MutableMap<String, Song>

    @Before
    fun start() {
        server.start()
        AppSettings.downloadQuality.value = DownloadQuality.LOSSLESS
        AppSettings.simultaneousDownloads.value = 2
    }

    @After
    fun stop() {
        server.shutdown()
        pending.clear()
        ("abcdef".map { it.toString() }).forEach(Downloads::onIdle)
        Downloads.setPaused(false)
        AppSettings.simultaneousDownloads.value = 4
        DownloadSession.clear()
    }

    private fun queue(vararg ids: String) = ids.forEach { id ->
        val song = Song(videoId = id, title = id, artist = "", thumbnailUrl = null, fromAutoplay = false)
        pending[id] = song
        DownloadSession.queued(song)
    }

    private fun landed(id: String) {
        Downloads::class.java.getDeclaredMethod("landed", String::class.java)
            .apply { isAccessible = true }.invoke(Downloads, id)
    }

    @Test
    fun `no more start than were asked for, and a finished transfer frees its place`() {
        queue("a", "b", "c", "d")
        assertEquals("a", Downloads.takeNext()?.videoId)
        assertEquals("b", Downloads.takeNext()?.videoId)
        assertNull(Downloads.takeNext())
        // Its file is down; its tags are not. The next one starts anyway.
        landed("a")
        assertEquals("c", Downloads.takeNext()?.videoId)
        assertNull(Downloads.takeNext())
        assertTrue(Downloads.busy())
        // Raised mid-queue, it applies at once.
        AppSettings.simultaneousDownloads.value = 3
        assertEquals("d", Downloads.takeNext()?.videoId)
    }

    @Test
    fun `nothing starts on hold`() {
        queue("a")
        Downloads.setPaused(true)
        assertNull(Downloads.takeNext())
        assertTrue("the queue is held, not finished", Downloads.busy())
        Downloads.setPaused(false)
        assertEquals("a", Downloads.takeNext()?.videoId)
    }

    @Test
    fun `a track can be sent to the head of the queue`() {
        queue("a", "b", "c")
        Downloads.downloadFirst("c")
        assertEquals(listOf("c", "a", "b"), DownloadSession.state.value.items.sortedBy { it.sequence }.map { it.videoId })
        assertEquals("c", Downloads.takeNext()?.videoId)
        assertEquals("a", Downloads.takeNext()?.videoId)
    }

    @Test
    fun `converted qualities keep their own ceiling`() {
        assertEquals(10, Downloads.transferLimit(10, DownloadQuality.LOSSLESS))
        assertEquals(Downloads.TRANSCODE_LIMIT, Downloads.transferLimit(10, DownloadQuality.HIGH))
        assertEquals(2, Downloads.transferLimit(2, DownloadQuality.STANDARD))
    }

    @Test
    fun `a file is identified and written from one request`() = runBlocking {
        val file = "fLaC".toByteArray() + ByteArray(300_000) { it.toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(file)))
        val opened = Downloader.open(server.url("/rest/stream.view").toString(), emptyMap())!!
        assertEquals(Downloader.Container.FLAC, (opened.probe as Downloader.Probe.File).container)
        val out = ByteArrayOutputStream()
        var last = 0L
        opened.copyTo(out) { written, _ -> last = written }
        assertArrayEquals(file, out.toByteArray())
        assertEquals(file.size.toLong(), last)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an error envelope is not a song`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"failed"}}"""))
        assertNull(Downloader.open(server.url("/").toString(), emptyMap()))
    }

    @Test
    fun `a busy server is waited for as long as it says`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))
        val busy = try {
            Downloader.open(server.url("/").toString(), emptyMap())
            null
        } catch (e: IOException) {
            e
        }
        assertEquals(7_000L, retryDelayMs(busy!!, 1))
        assertNull(retryDelayMs(busy, 6))
    }

    @Test
    fun `a dropped connection is tried again, a full disk is not`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(Buffer().write("fLaC".toByteArray() + ByteArray(500_000)))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        try {
            Downloader.fetchDirect(server.url("/").toString(), emptyMap(), ByteArrayOutputStream()) { _, _ -> }
            fail("half a file is not a download")
        } catch (e: IOException) {
            assertEquals(1_000L, retryDelayMs(e, 1))
            assertNull(retryDelayMs(e, 3))
        }
        assertNull(retryDelayMs(IOException("write failed: ENOSPC (No space left on device)"), 1))
    }

    @Test
    fun `progress is reported a few times a second, with a speed, and always at the end`() {
        var clock = 0L
        val meter = TransferMeter { clock }
        assertTrue(meter.moved(0, 1_000_000))
        clock = 100
        assertFalse(meter.moved(100_000, 1_000_000))
        clock = 500
        assertTrue(meter.moved(500_000, 1_000_000))
        assertEquals(1_000_000L, meter.bytesPerSecond)
        clock = 510
        assertTrue(meter.moved(1_000_000, 1_000_000))
    }

    @Test
    fun `a transfer of unknown length is still reported on the clock, with a speed`() {
        var clock = 0L
        val meter = TransferMeter { clock }
        assertTrue(meter.moved(0, 0))
        clock = 100
        assertFalse(meter.moved(100_000, 0))
        clock = 500
        assertTrue(meter.moved(500_000, 0))
        assertEquals(1_000_000L, meter.bytesPerSecond)
    }
}
