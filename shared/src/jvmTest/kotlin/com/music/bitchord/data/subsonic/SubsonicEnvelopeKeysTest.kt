package com.music.bitchord.data.subsonic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The envelope's keys are the API's, not a tidy guess: a field named for any
 * other spelling decodes to null without a word, and the list it carried
 * simply never arrives. Two of them shipped that way — album lists and songs
 * by genre — and the home feed and the explore page were quietly empty.
 */
class SubsonicEnvelopeKeysTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun decode(body: String): SubsonicResponse {
        val root = json.parseToJsonElement(body).jsonObject.getValue("subsonic-response")
        return json.decodeFromJsonElement(SubsonicResponse.serializer(), root)
    }

    @Test
    fun `a mix is one of the library's own pages, or it is routed to YouTube`() {
        val id = SubsonicSongs.mixBrowseId("Energy Supermix", "clap:high energy powerful songs")
        assertEquals(true, SubsonicSongs.isSubsonicBrowseId(id))
        assertEquals("Energy Supermix" to "clap:high energy powerful songs", SubsonicSongs.mixOf(id))
    }

    @Test
    fun `getAlbumList2's list is read from the key the API sends`() {
        val response = decode(
            """{"subsonic-response":{"status":"ok","albumList2":{"album":[{"id":"a1","name":"Ultimate Volts","artist":"AC/DC"}]}}}""",
        )
        assertEquals("Ultimate Volts", assertNotNull(response.albumList2).album.single().name)
    }

    @Test
    fun `getSongsByGenre's list is read from the key the API sends`() {
        val response = decode(
            """{"subsonic-response":{"status":"ok","songsByGenre":{"song":[{"id":"s1","title":"Litanie contre la peur","artist":"Tool","duration":1}]}}}""",
        )
        assertEquals("Tool", assertNotNull(response.songsByGenre).song.single().artist)
    }

    @Test
    fun `a starred date survives, since it is a timestamp and not a flag`() {
        val response = decode(
            """{"subsonic-response":{"status":"ok","song":{"id":"s1","title":"One","starred":"2026-11-26T19:28:10Z","playCount":3}}}""",
        )
        val song = assertNotNull(response.song)
        assertEquals("2026-11-26T19:28:10Z", song.starred)
        assertEquals(3L, song.playCount)
    }
}
