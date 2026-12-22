package com.spacemusic.data.subsonic

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.SocketTimeoutException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerReachTest {
    private val server = MockWebServer().apply { start() }
    private val base = server.url("/").toString().trimEnd('/')
    private val client = SubsonicClient(base, "u", "p")
    private val heard = mutableListOf<Boolean>()

    init {
        ServerReach.reset()
        ServerReach.listener = { _, reachable -> heard += reachable }
    }

    @AfterTest
    fun stop() {
        ServerReach.listener = null
        ServerReach.reset()
        server.shutdown()
    }

    private val ok = """{"subsonic-response":{"status":"ok"}}"""

    @Test
    fun aServerThatFailedIsLeftAloneUntilAPingFindsIt(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        assertFailsWith<SubsonicException> { client.genres() }
        assertFailsWith<ServerRestingException> { client.genres() }
        assertEquals(1, server.requestCount)

        server.enqueue(MockResponse().setBody(ok))
        client.ping()
        server.enqueue(MockResponse().setBody(ok))
        client.genres()
        assertEquals(listOf(false, true, true), heard)
    }

    @Test
    fun aRefusalIsStillAnAnswer(): Unit = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"failed","error":{"code":70,"message":"no"}}}"""))
        assertFailsWith<SubsonicException> { client.album("gone") }
        assertFalse(ServerReach.isResting(base))
        assertEquals(listOf(true), heard)
    }

    @Test
    fun aCaptivePortalIsNotTheServer(): Unit = runBlocking {
        server.enqueue(MockResponse().setBody("<html>sign in to the Wi-Fi</html>"))
        assertFailsWith<SubsonicException> { client.genres() }
        assertTrue(ServerReach.isResting(base))
    }

    @Test
    fun slowIsNotAbsent() {
        ServerReach.failed(base, SocketTimeoutException("timeout"))
        assertFalse(ServerReach.isResting(base))
        ServerReach.failed(base, SocketTimeoutException("Connect timed out"))
        assertTrue(ServerReach.isResting(base))
    }
}
