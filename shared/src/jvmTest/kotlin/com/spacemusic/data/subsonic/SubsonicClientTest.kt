package com.spacemusic.data.subsonic

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SubsonicClientTest {
    private lateinit var server: MockWebServer

    @BeforeTest
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun stop() = server.shutdown()

    private fun url() = server.url("/").toString().trimEnd('/')

    private fun client() = SubsonicClient(url(), "arenaia", "secret")

    private fun enqueue(json: String) {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":$json}"""))
    }

    /** The recorded request's query, split into keys. */
    private fun sentQuery(): Map<String, String> = requestLine().queryOf()

    @Test
    fun authenticatesWithSaltedTokenNotThePassword() = runBlocking {
        enqueue("""{"status":"ok","version":"1.16.1","type":"navidrome"}""")
        client().ping()

        val path = requestLine()
        val query = path.queryOf()
        assertEquals("arenaia", query["u"])
        assertEquals("json", query["f"])
        assertEquals(SubsonicClient.API_VERSION, query["v"])
        assertEquals("SpaceMusic", query["c"])
        // Salt is present, non-empty, and the password never rides the wire.
        assertTrue(query["s"]!!.isNotEmpty())
        assertTrue(!path.contains("secret"), "password must not be sent in plaintext")
        // Token is md5(password + salt) — password first, per the 1.13.0
        // authentication spec. Salt-first is what several third-party clients
        // spread by copying each other; it fails with error 40 on every real
        // server, so this test pins the order that actually authenticates.
        val expected = md5("secret" + query["s"]!!)
        assertEquals(expected, query["t"])
    }

    private fun String.queryOf(): Map<String, String> =
        substringAfter('?')
            .split('&')
            .map { it.substringBefore('=') to it.substringAfter('=') }
            .toMap()

    @Test
    fun aDifferentSaltIsMintedForEachCall() = runBlocking {
        repeat(2) { enqueue("""{"status":"ok"}""") }
        val subsonic = client()
        subsonic.ping()
        val first = sentQuery()["s"]
        subsonic.ping()
        val second = sentQuery()["s"]
        assertTrue(first != second, "salts must differ between requests: $first")
    }

    @Test
    fun aFailedEnvelopeCarriesTheServerOwnCode() = runBlocking {
        enqueue("""{"status":"failed","error":{"code":40,"message":"Wrong username or password"}}""")
        val failure = assertFailsWith<SubsonicException> { client().ping() }
        assertEquals(40, failure.code)
        assertTrue(failure.isAuthFailure)
    }

    @Test
    fun aNonSubsonicBodyIsARejectedAddress() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>Sign in</html>"))
        val failure = assertFailsWith<SubsonicException> { client().ping() }
        assertEquals(-1, failure.code)
        assertTrue(failure.message!!.contains("Not a Subsonic server"))
    }

    @Test
    fun search3SendsItsCapsPerList() = runBlocking {
        enqueue(
            """{"status":"ok","searchResult3":{
                "song":[{"id":"s1","title":"Trapped","artist":"2Pac","duration":243}],
                "artist":[],"album":[]}}""",
        )
        val results = client().search("2pac", songCount = 5, artistCount = 2, albumCount = 3)

        assertEquals(1, results.song.size)
        assertEquals("Trapped", results.song.first().title)
        val query = sentQuery()
        assertEquals("2pac", query["query"])
        assertEquals("5", query["songCount"])
        assertEquals("2", query["artistCount"])
        assertEquals("3", query["albumCount"])
    }

    @Test
    fun streamUrlCarriesTheTrackIdAndCredentials() {
        val url = client().streamUrl("abc123", maxKbps = 320)
        assertTrue(url.startsWith("${url()}/rest/stream.view?"))
        assertTrue(url.contains("id=abc123"))
        assertTrue(url.contains("maxBitRate=320"))
        assertTrue(url.contains("format=aac"))
        assertTrue(url.contains("t="))
        assertTrue(url.contains("s="))
    }

    @Test
    fun anExplicitFormatWinsOverTheDefault() {
        val url = client().streamUrl("abc123", maxKbps = 320, format = "mp3")
        assertTrue(url.contains("format=mp3"))
        assertTrue(!url.contains("format=aac"))
    }

    @Test
    fun streamUrlWithoutACeilingOmitsMaxBitRate() {
        val url = client().streamUrl("abc123")
        assertTrue(!url.contains("maxBitRate="), "no ceiling should ask for the stored file")
    }

    @Test
    fun coverArtUrlSizesTheRequest() {
        val url = client().coverArtUrl("al-77", size = 300)
        assertTrue(url.contains("getCoverArt.view"))
        assertTrue(url.contains("id=al-77"))
        assertTrue(url.contains("size=300"))
    }

    @Test
    fun similarSongsFallsBackToTheLegacyEndpointWhenThe2FormHasNothing() = runBlocking {
        enqueue("""{"status":"ok","similarSongs2":{"song":[]}}""")
        enqueue(
            """{"status":"ok","similarSongs":{
                "song":[{"id":"s2","title":"Buried in the Sand","duration":257}]}}""",
        )
        val songs = client().similarSongs("s1", count = 5)
        assertEquals(1, songs.size)
        assertEquals("Buried in the Sand", songs.first().title)
    }

    @Test
    fun createPlaylistSendsRepeatedSongIdParams() = runBlocking {
        enqueue("""{"status":"ok","playlist":{"id":"pl9","name":"Mix"}}""")
        val id = client().createPlaylist("Mix", listOf("s1", "s2", "s3"))
        assertEquals("pl9", id)
        assertEquals(3, Regex("songId=").findAll(requestLine()).count())
    }

    /** The request MockWebServer recorded, as its raw path with query. */
    private fun requestLine(): String =
        server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.path!!

    private fun md5(input: String): String =
        java.security.MessageDigest.getInstance("MD5")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

class SubsonicSongsTest {

    private val client = SubsonicClient("https://listen.example.com", "user", "pass")

    private fun flacRow() = SubsonicSong(
        id = "mf-123",
        title = "This Is It",
        album = "The Illusion of Progress",
        albumId = "al-1",
        artist = "Staind",
        artistId = "ar-1",
        track = 1,
        year = 2008,
        genre = "Alternative Metal",
        coverArt = "mf-123_art",
        contentType = "audio/flac",
        suffix = "flac",
        duration = 223,
        bitRate = 1026,
        samplingRate = 44_100,
        bitDepth = 16,
        explicitStatus = "t",
    )

    @Test
    fun aFlacRowIsTaggedLossless() {
        val song = SubsonicSongs.songOf(flacRow(), "server1", client)
        assertEquals(SubsonicSongs.LOSSLESS, song.sourceQuality)
        assertEquals(false, song.sourceHiRes)
    }

    @Test
    fun aHiResRowIsMarked() {
        val song = SubsonicSongs.songOf(flacRow().copy(samplingRate = 96_000, bitDepth = 24), "server1", client)
        assertTrue(song.sourceHiRes)
    }

    @Test
    fun anMp3RowIsTaggedHigh() {
        val song = SubsonicSongs.songOf(flacRow().copy(suffix = "mp3", bitDepth = null, samplingRate = null), "s", client)
        assertEquals(SubsonicSongs.HIGH, song.sourceQuality)
    }

    @Test
    fun thePackedIdRoundTrips() {
        val song = SubsonicSongs.songOf(flacRow(), "server1", client)
        val (server, track) = SubsonicSongs.parsePackedId(song.videoId)!!
        assertEquals("server1", server)
        assertEquals("mf-123", track)
    }

    @Test
    fun aYouTubeIdIsNotASourceTrack() {
        assertEquals(null, SubsonicSongs.parsePackedId("dQw4w9WgXcQ"))
        // The shared src: form: a key minted by any source parses — which is
        // the point of using the one form the whole app understands — and
        // telling whose it is belongs to the caller that knows which
        // serverIds are its own.
        val (server, track) = SubsonicSongs.parsePackedId("src:config1::track9")!!
        assertEquals("config1", server)
        assertEquals("track9", track)
    }

    @Test
    fun secondsBecomeDisplayText() {
        assertEquals("3:43", SubsonicSongs.formatDuration(223))
        assertEquals("1:02:03", SubsonicSongs.formatDuration(3_723))
        assertEquals("0:00", SubsonicSongs.formatDuration(-5))
    }

    @Test
    fun theRowCarriesArtworkAndDurationForTheQueue() {
        val song = SubsonicSongs.songOf(flacRow(), "server1", client)
        assertEquals("3:43", song.durationText)
        assertTrue(song.thumbnailUrl!!.contains("getCoverArt.view"))
        assertTrue(song.thumbnailUrl.contains("id=mf-123_art".replace("mf-123_art", "mf-123_art")))
        assertEquals(1, song.trackNumber)
        assertEquals("The Illusion of Progress", song.albumName)
        assertEquals(true, song.isExplicit)
    }
}
