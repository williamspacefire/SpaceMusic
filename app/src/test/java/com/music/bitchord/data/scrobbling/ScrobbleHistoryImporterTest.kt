package com.music.bitchord.data.scrobbling

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A history page as each service actually sends it — Last.fm's shape from
 * its own documentation, ListenBrainz's captured from the live API — so the
 * walk is proven against the real thing rather than a guess at it.
 */
class ScrobbleHistoryImporterTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun lastFm(page: String): List<ScrobbleHistoryImporter.Listen> =
        ScrobbleHistoryImporter.lastFmListens(json.parseToJsonElement(page)["recenttracks"]!!["track"])

    private fun listenBrainz(listens: String): List<ScrobbleHistoryImporter.Listen> {
        val element: JsonElement = json.parseToJsonElement(listens)
        return ScrobbleHistoryImporter.listenBrainzListens((element as JsonArray))
    }

    @Test
    fun a_Last_fm_page_yields_its_finished_listens_in_seconds_turned_to_millis() {
        val listens = lastFm(
            """{"recenttracks":{"track":[
                {"artist":{"#text":"Cher"},"name":"Believe","album":{"#text":"Believe"},
                 "date":{"uts":"1543926600","#text":"4 Dec 2018, 15:30"}},
                {"artist":{"#text":"Boney M"},"name":"Rasputin","album":{"#text":"Nightfly"},
                 "date":{"uts":"1543925400","#text":"4 Dec 2018, 15:10"}}
            ]}}""",
        )
        assertEquals(2, listens.size)
        assertEquals("Cher", listens[0].artist)
        assertEquals("Believe", listens[0].title)
        assertEquals("Believe", listens[0].album)
        assertEquals(1_543_926_600_000L, listens[0].playedAtMillis)
    }

    @Test
    fun a_track_Last_fm_says_is_still_playing_has_no_date_and_is_not_a_listen() {
        val listens = lastFm(
            """{"recenttracks":{"track":[
                {"artist":{"#text":"Cher"},"name":"Believe","@attr":{"nowplaying":"true"}},
                {"artist":{"#text":"Boney M"},"name":"Rasputin","date":{"uts":"1543925400"}}
            ]}}""",
        )
        assertEquals(1, listens.size)
        assertEquals("Rasputin", listens.single().title)
    }

    @Test
    fun a_single_listen_on_a_Last_fm_page_is_a_lone_object_not_a_list() {
        val listens = lastFm(
            """{"recenttracks":{"track":{"artist":{"#text":"Cher"},"name":"Believe","date":{"uts":"1543926600"}}}}""",
        )
        assertEquals(1, listens.size)
        assertEquals(1_543_926_600_000L, listens.single().playedAtMillis)
    }

    @Test
    fun a_Last_fm_row_with_no_artist_or_title_is_skipped() {
        val listens = lastFm(
            """{"recenttracks":{"track":[
                {"artist":{"#text":""},"name":"Believe","date":{"uts":"1543926600"}},
                {"artist":{"#text":"Cher"},"name":"","date":{"uts":"1543926600"}}
            ]}}""",
        )
        assertTrue(listens.isEmpty())
    }

    @Test
    fun a_ListenBrainz_page_yields_its_listens_read_off_the_live_shape() {
        val listens = listenBrainz(
            """[
                {"inserted_at":1771414110,"listened_at":1771414109,"recording_msid":"x",
                 "track_metadata":{"artist_name":"Röyksopp","release_name":"Profound Mysteries II",
                                   "track_name":"Some Resolve","mbid_mapping":{},"additional_info":{}}},
                {"listened_at":1771414000,
                 "track_metadata":{"artist_name":"Tool","release_name":"Ænima","track_name":"Lateralus"}}
            ]""",
        )
        assertEquals(2, listens.size)
        assertEquals("Röyksopp", listens[0].artist)
        assertEquals("Some Resolve", listens[0].title)
        assertEquals("Profound Mysteries II", listens[0].album)
        assertEquals(1_771_414_109_000L, listens[0].playedAtMillis)
        assertEquals("Lateralus", listens[1].title)
    }

    @Test
    fun a_ListenBrainz_listen_with_no_track_metadata_is_skipped() {
        val listens = listenBrainz("""[{"listened_at":1771414109}]""")
        assertTrue(listens.isEmpty())
    }

    private operator fun JsonElement.get(key: String): JsonElement? =
        (this as JsonObject)[key]
}
