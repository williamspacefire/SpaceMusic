package com.spacemusic.data.smartplaylist

import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicSong
import kotlinx.serialization.json.Json
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SmartPlaylistEvaluatorTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 13)

    private fun song(
        id: String,
        title: String = id,
        artist: String = "Someone",
        album: String = "Album",
        albumId: String? = null,
        artistId: String? = null,
        genre: String? = "Rock",
        year: Int? = 2000,
        track: Int? = null,
        playCount: Long? = null,
        played: String? = null,
        duration: Int = 200,
    ) = SubsonicSong(
        id = id, title = title, artist = artist, album = album, albumId = albumId, artistId = artistId,
        genre = genre, year = year, track = track, playCount = playCount, played = played, duration = duration,
    )

    private fun rules(text: String) = SmartRules.parse(Json.parseToJsonElement(text))!!

    private fun env(
        loved: Set<String> = emptySet(),
        dateLoved: Map<String, String> = emptyMap(),
        albums: List<SubsonicAlbum> = emptyList(),
        albumsLoved: Set<String> = emptySet(),
        artistsLoved: Set<String> = emptySet(),
        playlists: Map<String, Set<String>> = emptyMap(),
        seed: Int = 7,
    ) = RuleEnvironment(
        today = today,
        loved = { it.id in loved },
        dateLoved = { dateLoved[it.id] },
        albumOf = { id -> albums.firstOrNull { it.id == id } },
        albumLoved = { it.id in albumsLoved },
        artistLoved = { it in artistsLoved },
        playlistTracks = { playlists[it].orEmpty() },
        random = Random(seed),
    )

    @Test
    fun lovedTracksByOneArtistTheWayARealPlaylistAsks() {
        val rules = rules("""{"all":[{"contains":{"artist":"2Pac"}},{"is":{"loved":true}}],"sort":"-playcount"}""")
        val library = listOf(
            song("a", artist = "2Pac", playCount = 3),
            song("b", artist = "2Pac", playCount = 9),
            song("c", artist = "2Pac"),
            song("d", artist = "Adele", playCount = 9),
        )
        val result = SmartPlaylistEvaluator.apply(rules, library, env(loved = setOf("a", "b", "d")))

        assertEquals(listOf("b", "a"), result.map { it.id })
    }

    @Test
    fun isIsExactWhileContainsIgnoresCase() {
        val library = listOf(song("a", artist = "ReoNa"), song("b", artist = "reona"))
        val exact = rules("""{"all":[{"is":{"artist":"ReoNa"}}]}""")
        val loose = rules("""{"all":[{"contains":{"artist":"reona"}}]}""")

        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(exact, library, env()).map { it.id })
        assertEquals(listOf("a", "b"), SmartPlaylistEvaluator.apply(loose, library, env()).map { it.id })
    }

    @Test
    fun aYearRangeIsBothItsBounds() {
        val rules = rules("""{"all":[{"gt":{"year":1959}},{"lt":{"year":2000}},{"is":{"genre":"Rock"}}]}""")
        val library = listOf(
            song("a", year = 1960), song("b", year = 1999), song("c", year = 1959),
            song("d", year = 2000), song("e", year = 1980, genre = "Pop"), song("f", year = null),
        )
        assertEquals(listOf("a", "b"), SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id })
    }

    @Test
    fun anUnplayedTrackCountsAsPlayedZeroTimes() {
        val rules = rules("""{"all":[{"gt":{"playcount":0}}]}""")
        val library = listOf(song("a"), song("b", playCount = 0), song("c", playCount = 2))
        assertEquals(listOf("c"), SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id })

        val never = rules("""{"all":[{"is":{"playcount":0}}]}""")
        assertEquals(listOf("a", "b"), SmartPlaylistEvaluator.apply(never, library, env()).map { it.id })
    }

    @Test
    fun neverPlayedIsNotLately() {
        val library = listOf(
            song("a", played = "2026-12-10T00:59:27.251964344Z"),
            song("b", played = "2026-10-01T10:00:00Z"),
            song("c"),
        )
        val lately = rules("""{"all":[{"inTheLast":{"lastplayed":30}}]}""")
        val notLately = rules("""{"all":[{"notInTheLast":{"lastplayed":30}}]}""")

        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(lately, library, env()).map { it.id })
        assertEquals(listOf("b", "c"), SmartPlaylistEvaluator.apply(notLately, library, env()).map { it.id })
    }

    @Test
    fun groupsAreJoinedAsTheyAreWritten() {
        val library = listOf(
            song("a", artist = "Tool", genre = "Metal"),
            song("b", artist = "Adele", genre = "Pop"),
            song("c", artist = "Tool", genre = "Pop"),
        )
        val nested = rules(
            """{"all":[
                {"any":[{"is":{"genre":"Metal"}},{"is":{"genre":"Blues"}}]},
                {"is":{"artist":"Tool"}}]}""",
        )
        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(nested, library, env()).map { it.id })

        val any = rules("""{"any":[{"is":{"genre":"Metal"}},{"is":{"artist":"Adele"}}]}""")
        assertEquals(listOf("a", "b"), SmartPlaylistEvaluator.apply(any, library, env()).map { it.id })
    }

    @Test
    fun starsReadOffTheFreshListsNotTheStaleRow() {
        // The row says neither: the star lives in the environment.
        val rules = rules("""{"all":[{"is":{"loved":true}},{"gt":{"dateloved":"2026-12-01"}}]}""")
        val library = listOf(song("a"), song("b"))
        val env = env(loved = setOf("a", "b"), dateLoved = mapOf("a" to "2026-12-10T00:59:27Z", "b" to "2026-11-02T00:00:00Z"))
        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(rules, library, env).map { it.id })
    }

    @Test
    fun albumAndArtistFactsComeFromTheirOwnRecords() {
        val rules = rules("""{"all":[{"is":{"albumloved":true}},{"gt":{"albumsongcount":10}}]}""")
        val library = listOf(song("a", albumId = "al1", artistId = "ar1"), song("b", albumId = "al2", artistId = "ar1"))
        val env = env(
            albums = listOf(SubsonicAlbum(id = "al1", songCount = 12), SubsonicAlbum(id = "al2", songCount = 12)),
            albumsLoved = setOf("al1"),
        )
        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(rules, library, env).map { it.id })

        val byArtist = rules("""{"all":[{"is":{"artistloved":true}}]}""")
        val artistEnv = env(artistsLoved = setOf("ar1"))
        assertEquals(listOf("a", "b"), SmartPlaylistEvaluator.apply(byArtist, library, artistEnv).map { it.id })
    }

    @Test
    fun aPlaylistReferenceLooksUpThatPlaylistsTracks() {
        val rules = rules("""{"all":[{"inPlaylist":{"id":"pl1"}}]}""")
        val library = listOf(song("a"), song("b"), song("c"))
        val env = env(playlists = mapOf("pl1" to setOf("b", "c")))
        assertEquals(listOf("b", "c"), SmartPlaylistEvaluator.apply(rules, library, env).map { it.id })

        val outside = rules("""{"all":[{"notInPlaylist":{"id":"pl1"}}]}""")
        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(outside, library, env).map { it.id })
    }

    @Test
    fun presenceIsAskedOfTags() {
        val rules = rules("""{"all":[{"isMissing":{"genre":true}}]}""")
        val present = rules("""{"all":[{"isPresent":{"genre":true}}]}""")
        val library = listOf(song("a", genre = "Rock"), song("b", genre = ""), song("c", genre = null))
        assertEquals(listOf("b", "c"), SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id })
        assertEquals(listOf("a"), SmartPlaylistEvaluator.apply(present, library, env()).map { it.id })
    }

    @Test
    fun aFieldTheDeviceCantReadNeverHolds() {
        val rules = rules("""{"all":[{"gt":{"rating":3}}]}""")
        val library = listOf(song("a"), song("b"))
        assertEquals(emptyList(), SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id })
    }

    @Test
    fun aLimitCutsTheSortedMatchesAndAnOffsetSkipsIntoThem() {
        val rules = rules("""{"all":[{"gt":{"playcount":-1}}],"sort":"title","limit":2,"offset":1}""")
        val library = listOf(song("d"), song("a"), song("c"), song("b"))
        assertEquals(listOf("b", "c"), SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id })
    }

    @Test
    fun aShareKeepsThatShareOfTheMatches() {
        val rules = rules("""{"all":[{"gt":{"playcount":-1}}],"sort":"title","limitPercent":50}""")
        val library = (1..4).map { song("s$it") }
        assertEquals(listOf("s1", "s2"), SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id })
    }

    @Test
    fun randomIsAShuffleAndKeepsTheLibraryWhole() {
        val rules = rules("""{"all":[{"gt":{"playcount":-1}}],"sort":"random","limit":50}""")
        val library = (1..60).map { song("s${it.toString().padStart(2, '0')}") }
        val first = SmartPlaylistEvaluator.apply(rules, library, env(seed = 1)).map { it.id }
        val second = SmartPlaylistEvaluator.apply(rules, library, env(seed = 1)).map { it.id }
        val third = SmartPlaylistEvaluator.apply(rules, library, env(seed = 2)).map { it.id }

        assertEquals(50, first.size)
        assertEquals(50, first.toSet().size)
        assertEquals(first, second, "the same seed deals the same playlist")
        assertTrue(first != third, "another seed deals another one")
    }

    @Test
    fun theDefaultOrderIsTitleAscendingAndTiesKeepTheirRunningOrder() {
        val library = listOf(song("2", title = "Same", album = "B", track = 1), song("1", title = "Same", album = "A", track = 1), song("3", title = "Alpha"))
        val rules = rules("""{"all":[{"gt":{"playcount":-1}}]}""")
        // Reversed in, the same list out: the library's map order must not leak into the playlist.
        val forward = SmartPlaylistEvaluator.apply(rules, library, env()).map { it.id }
        val backward = SmartPlaylistEvaluator.apply(rules, library.reversed(), env()).map { it.id }
        assertEquals(listOf("3", "1", "2"), forward)
        assertEquals(forward, backward)
    }

    @Test
    fun matchingOneTrackAnswersWithoutOrdering() {
        val rules = rules("""{"all":[{"is":{"loved":true}}]}""")
        val env = env(loved = setOf("a"))
        assertTrue(SmartPlaylistEvaluator.matches(rules, song("a"), env))
        assertTrue(!SmartPlaylistEvaluator.matches(rules, song("b"), env))
    }
}
