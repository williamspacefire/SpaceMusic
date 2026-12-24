package com.spacemusic.data.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class CheckedDownloadTest {

    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer()
    private val content = ByteArray(700_000) { (it * 31).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }

    @After
    fun stop() = server.shutdown()

    private fun fetch(target: File) = runCatching {
        runBlocking { CheckedDownload(server.url("/model").toString(), content.size.toLong(), sha).into(target) {} }
    }

    private fun part(of: ByteArray) = MockResponse().setBody(Buffer().write(of))

    @Test
    fun `one cut off goes on from there`() {
        val target = temporary.root.resolve("model")
        temporary.root.resolve("model.part").writeBytes(content.copyOf(300_000))
        server.enqueue(part(content.copyOfRange(300_000, content.size)).setResponseCode(206))
        assertTrue(fetch(target).isSuccess)
        assertEquals("bytes=300000-", server.takeRequest().getHeader("Range"))
        assertArrayEquals(content, target.readBytes())
        assertFalse(temporary.root.resolve("model.part").exists())
    }

    @Test
    fun `a server without ranges starts it over`() {
        val target = temporary.root.resolve("model")
        temporary.root.resolve("model.part").writeBytes(ByteArray(300_000))
        server.enqueue(part(content))
        assertTrue(fetch(target).isSuccess)
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun `another file is never taken for it`() {
        val target = temporary.root.resolve("model")
        server.enqueue(part(content.copyOf().also { it[5] = 9 }))
        server.enqueue(part(content + 1))
        server.enqueue(MockResponse().setResponseCode(404))
        repeat(3) { assertTrue(fetch(target).isFailure) }
        assertFalse(target.exists())
    }
}
