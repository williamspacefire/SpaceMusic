package com.spacemusic.data.navidrome

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavidromeClientTest {
    private lateinit var server: MockWebServer
    private lateinit var sessions: MemoryStore

    private class MemoryStore : NavidromeSessionStore {
        var token: String? = null
        var writes = 0
        override fun read(): String? = token
        override fun write(token: String?) {
            writes++
            this.token = token
        }
    }

    @BeforeTest
    fun start() {
        server = MockWebServer()
        server.start()
        sessions = MemoryStore()
    }

    @AfterTest
    fun stop() = server.shutdown()

    private fun url() = server.url("/").toString().trimEnd('/')

    private fun client() = NavidromeClient(url(), "doctor", "secret", sessions)

    private fun loginOk(token: String = "tok-1", id: String = "u-1", admin: Boolean = false) = MockResponse()
        .setResponseCode(200)
        .setBody("""{"id":"$id","name":"Doc","username":"doctor","isAdmin":$admin,"token":"$token"}""")

    private fun api(body: String, code: Int = 200, renewed: String? = null): MockResponse {
        val response = MockResponse().setResponseCode(code).setBody(body)
        renewed?.let { response.setHeader(NavidromeClient.AUTH_HEADER, it) }
        return response
    }

    @Test
    fun `people are asked for by what they did, and their albums too`() = runBlocking {
        server.enqueue(loginOk())
        server.enqueue(api("""[{"id":"p1","name":"Butch Vig","stats":{"producer":{"songCount":12,"albumCount":1,"size":9},"total":{"songCount":12}}},{"id":"p2","name":"Old Row"}]"""))
        server.enqueue(api("""[{"id":"al1","name":"Nevermind"}]"""))
        server.enqueue(api("""{"error":"not found"}""", code = 404))
        val client = client()
        val people = client.people("producer", 50)
        assertEquals(12, people.first().stats?.get("producer")?.songCount)
        assertEquals(null, people.last().stats)
        assertEquals(listOf("al1"), client.albumsBy("producer", "p1").map { it.id })
        assertEquals(null, client.person("gone"))
        server.takeRequest()
        assertEquals("/api/artist?_start=0&_end=50&_sort=song_count&_order=DESC&role=producer", server.takeRequest().path)
        assertTrue("role_producer_id=p1" in server.takeRequest().path.orEmpty())
    }

    @Test
    fun signingInSendsTheCredentialsAndKeepsTheSession() = runBlocking {
        server.enqueue(loginOk(token = "tok-9", id = "u-77", admin = true))

        val login = client().login()

        assertEquals("tok-9", login.token)
        assertEquals("u-77", login.userId)
        assertTrue(login.isAdmin)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/auth/login", request.path)
        assertEquals("""{"username":"doctor","password":"secret"}""", request.body.readUtf8())
        assertEquals("tok-9", sessions.token)
    }

    @Test
    fun aWrongPasswordIsARejectedCredential() = runBlocking {
        server.enqueue(api("""{"error":"Invalid username or password"}""", code = 401))

        val failure = assertFailsWith<NavidromeException> { client().login() }

        assertEquals(NavidromeException.Kind.AUTH_REJECTED, failure.kind)
        assertTrue(!failure.isTransient)
        assertNull(sessions.token)
    }

    @Test
    fun anAddressThatAnswersAWebPageHasNoNativeApi() = runBlocking {
        server.enqueue(api("<html><body>Sign in</body></html>"))

        val failure = assertFailsWith<NavidromeException> { client().login() }

        assertEquals(NavidromeException.Kind.NOT_AN_API, failure.kind)
        assertTrue(!failure.isTransient, "the address will answer the same way tomorrow")
    }

    @Test
    fun tooManySignInsIsRateLimited() = runBlocking {
        server.enqueue(api("""{"error":"too many requests"}""", code = 429))

        val failure = assertFailsWith<NavidromeException> { client().login() }

        assertEquals(NavidromeException.Kind.RATE_LIMITED, failure.kind)
    }

    @Test
    fun aStoredSessionIsUsedWithoutSigningInAgain() = runBlocking {
        sessions.token = "tok-stored"
        server.enqueue(api("""[{"id":"p1","name":"2PAC","ownerId":"u-1"}]"""))

        val playlists = client().playlists()

        assertEquals("2PAC", playlists.single().name)
        val request = server.takeRequest()
        assertEquals("Bearer tok-stored", request.getHeader(NavidromeClient.AUTH_HEADER))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun theRenewedSessionAnAnswerCarriesIsKept() = runBlocking {
        sessions.token = "tok-old"
        server.enqueue(api("[]", renewed = "tok-renewed"))

        client().playlists()

        assertEquals("tok-renewed", sessions.token)
    }

    @Test
    fun anExpiredSessionSignsInAgainAndSendsTheCallOnceMore() = runBlocking {
        sessions.token = "tok-expired"
        server.enqueue(api("""{"error":"Not authenticated"}""", code = 401))
        server.enqueue(loginOk(token = "tok-fresh"))
        server.enqueue(api("""[{"id":"p1","name":"A"}]"""))

        val playlists = client().playlists()

        assertEquals("p1", playlists.single().id)
        assertEquals("tok-fresh", sessions.token)
        val retried = server.takeRequest()
        server.takeRequest() // the sign-in
        assertEquals("Bearer tok-fresh", server.takeRequest().getHeader(NavidromeClient.AUTH_HEADER))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun smartPlaylistsArriveWithTheirRulesAndOwner() = runBlocking {
        sessions.token = "tok"
        server.enqueue(
            api(
                """[
                    {"id":"p1","name":"2PAC","comment":"","ownerId":"u-1","ownerName":"doctor","public":true,
                     "songCount":7,"duration":2090.55,"path":"","sync":false,
                     "rules":{"all":[{"contains":{"artist":"2Pac"}},{"is":{"loved":true}}],"sort":"-playcount"},
                     "evaluatedAt":"2026-12-13T11:07:07Z","updatedAt":"2026-12-13T11:07:07Z"},
                    {"id":"p2","name":"Teste","ownerId":"u-1","public":true,"songCount":50,"rules":null,"evaluatedAt":null}
                ]""",
            ),
        )

        val playlists = client().playlists()

        assertEquals(listOf("p1", "p2"), playlists.map { it.id })
        val smart = playlists[0]
        assertTrue(smart.isSmart)
        assertEquals("u-1", smart.ownerId)
        assertTrue(!playlists[1].isSmart)
    }

    @Test
    fun creatingASmartPlaylistSendsItsRulesAndReadsItBack() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("""{"id":"p-new"}"""))
        server.enqueue(api("""{"id":"p-new","name":"Mine","comment":"","public":false,"ownerId":"u-1","rules":{"all":[{"is":{"loved":true}}]}}"""))

        val rules = kotlinx.serialization.json.Json.parseToJsonElement("""{"all":[{"is":{"loved":true}}]}""") as kotlinx.serialization.json.JsonObject
        val made = client().createPlaylist("Mine", comment = "c", public = true, rules = rules)

        assertEquals("p-new", made.id)
        assertTrue(made.isSmart)
        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/api/playlist", create.path)
        assertEquals("""{"name":"Mine","comment":"c","public":true,"rules":{"all":[{"is":{"loved":true}}]}}""", create.body.readUtf8())
        assertEquals("application/json; charset=utf-8", create.getHeader("Content-Type"))
        assertEquals("/api/playlist/p-new", server.takeRequest().path)
    }

    @Test
    fun anUpdateCarriesOnlyWhatChanged() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("""{"id":"p1","name":"Mine","comment":"new","public":true,"rules":{"all":[{"is":{"loved":true}}]}}"""))

        val rules = kotlinx.serialization.json.Json.parseToJsonElement("""{"all":[{"is":{"loved":true}}]}""") as kotlinx.serialization.json.JsonObject
        client().updatePlaylist("p1", PlaylistPatch.empty().comment("new").public(true).rules(rules))

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/playlist/p1", request.path)
        assertEquals("""{"comment":"new","public":true,"rules":{"all":[{"is":{"loved":true}}]}}""", request.body.readUtf8())
    }

    @Test
    fun someoneElsesPlaylistIsForbidden() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("""{"error":"Updating Playlist: Permission denied"}""", code = 403))

        val failure = assertFailsWith<NavidromeException> {
            client().updatePlaylist("p1", PlaylistPatch.empty().name("x"))
        }

        assertEquals(NavidromeException.Kind.FORBIDDEN, failure.kind)
    }

    @Test
    fun rulesTheServerRefusesAreInvalid() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("""{"error":"Invalid request payload"}""", code = 422))

        val failure = assertFailsWith<NavidromeException> {
            client().updatePlaylist("p1", PlaylistPatch.empty().comment("x"))
        }

        assertEquals(NavidromeException.Kind.INVALID, failure.kind)
    }

    @Test
    fun aPlaylistThisAccountCannotSeeIsNotFound() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("""{"error":"Playlist(id:p9) not found"}""", code = 404))

        assertNull(client().playlist("p9"))
    }

    @Test
    fun deletingAsksOnceAndAcceptsOneAlreadyGone() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("{}"))
        server.enqueue(api("""{"error":"Playlist(id:p1) not found"}""", code = 404))

        client().deletePlaylist("p1")
        client().deletePlaylist("p1")

        assertEquals("DELETE", server.takeRequest().method)
        assertEquals("DELETE", server.takeRequest().method)
    }

    @Test
    fun anUnreachableServerIsUnavailable() {
        server.shutdown()
        val failure = runBlocking { assertFailsWith<NavidromeException> { client().login() } }
        assertEquals(NavidromeException.Kind.UNREACHABLE, failure.kind)
        assertTrue(failure.isTransient)
    }

    @Test
    fun anAlbumsTracksAnswerWithTheirTags() = runBlocking {
        sessions.token = "tok"
        server.enqueue(api("""[{"id":"s1","title":"One","tags":{"copyright":["2018 Columbia"],"mood":["Calm","Slow"]}},{"id":"s2","title":"Two"}]"""))

        val songs = client().songTags("al 1")

        assertEquals("/api/song?_start=0&_end=300&album_id=al+1", server.takeRequest().path)
        assertEquals(listOf("2018 Columbia"), songs.first().tags?.get("copyright"))
        assertNull(songs.last().tags)
    }
}
