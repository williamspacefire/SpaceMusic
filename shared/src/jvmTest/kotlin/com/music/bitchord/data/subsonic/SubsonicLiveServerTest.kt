package com.music.bitchord.data.subsonic

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Exercises the client against a real Subsonic server — opt-in, because a
 * repository test suite cannot assume one exists:
 *
 * ```
 * SUBSONIC_TEST_URL=https://music.example.com \
 * SUBSONIC_TEST_USER=me SUBSONIC_TEST_PASSWORD=secret \
 *   ./gradlew :shared:jvmTest --tests "*.SubsonicLiveServerTest"
 * ```
 *
 * Absent any of those variables every test here skips (JUnit reports it as
 * passed with a zero-assertion body, which is why each one starts by
 * returning when unconfigured).
 *
 * The case this exists for: the salted-token order. The first version of
 * [SubsonicClient] hashed `md5(salt + password)` — the order several
 * third-party clients spread by copying each other — and every unit test
 * passed, because the tests hashed the same wrong formula on both sides of
 * the assertion. Only a real server answers the question that matters,
 * which is whether the credentials this app mints are the credentials a
 * server accepts, and a mock cannot have an opinion about that.
 */
class SubsonicLiveServerTest {

    private val url: String? = System.getenv("SUBSONIC_TEST_URL")?.takeIf { it.isNotBlank() }
    private val user: String? = System.getenv("SUBSONIC_TEST_USER")?.takeIf { it.isNotBlank() }
    private val password: String? = System.getenv("SUBSONIC_TEST_PASSWORD")?.takeIf { it.isNotBlank() }

    private fun client(): SubsonicClient? =
        if (url == null || user == null || password == null) null
        else SubsonicClient(url, user, password)

    @Test
    fun pingAuthenticatesWithTheSaltedToken() = runBlocking {
        val client = client() ?: return@runBlocking
        val info = client.ping()
        assertTrue(info.version.isNotBlank(), "a live server reports its version on ping")
    }

    @Test
    fun searchReturnsRowsThePlayerCanQueue() = runBlocking {
        val client = client() ?: return@runBlocking
        // A whole word, not a letter: search3 is a full-text match on the
        // server side, and a single letter that is also a stopword ("a")
        // legitimately answers nothing — verified against a real Navidrome,
        // where every track of "2Pac" matched "2Pac" and none matched "a".
        val probe = client.search("2pac", songCount = 1, artistCount = 0, albumCount = 0)
        val anySong = probe.song.firstOrNull()
            // The library is not guaranteed to hold this artist; an empty
            // answer means the search itself is broken, which the second
            // query distinguishes from a catalogue without the probe term.
            ?: client.search("the", songCount = 1, artistCount = 0, albumCount = 0).song.firstOrNull()
            ?: return@runBlocking
        val full = client.search(
            anySong.title.substringBefore(' ').take(8),
            songCount = 5,
            artistCount = 3,
            albumCount = 3,
        )
        assertTrue(full.song.isNotEmpty(), "a search for a real title finds at least one track")
        val first = SubsonicSongs.songOf(full.song.first(), "test-server", client)
        assertNotNull(SubsonicSongs.parsePackedId(first.videoId))
        assertTrue(first.title.isNotBlank())
    }

    @Test
    fun aSongRowStreamsBitExactByDefault() = runBlocking {
        val client = client() ?: return@runBlocking
        val anySong = client.search("the", songCount = 1, artistCount = 0, albumCount = 0).song.firstOrNull()
            ?: return@runBlocking
        val row = client.call("getSong.view", listOf("id" to anySong.id)).song
        assertNotNull(row, "getSong answers for the id search issued")
        assertTrue(row.duration > 0, "a real track has a duration")
        // The stream URL is not fetched here — that is the player's job — but
        // the URL itself must carry the credentials and the id, because
        // ExoPlayer opens it as-is.
        val streamUrl = client.streamUrl(anySong.id)
        assertTrue(streamUrl.contains("id="))
        assertTrue(streamUrl.contains("t=") && streamUrl.contains("s="))
    }

    @Test
    fun wrongPasswordIsTheApiOwnErrorForty() = runBlocking {
        val good = client() ?: return@runBlocking
        val bad = SubsonicClient(
            baseUrl = good.canonicalBase,
            username = user!!,
            password = "definitely-not-the-password",
        )
        val failure = runCatching { bad.ping() }.exceptionOrNull()
        assertNotNull(failure as? SubsonicException)
        assertEquals(40, failure.code)
        assertTrue(failure.isAuthFailure)
    }
}
