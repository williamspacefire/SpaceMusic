package com.spacemusic.data.albums

/** One name in the credits of an album, and the tracks it is on. */
data class CreditedName(val name: String, val artistId: String?, val details: List<String>, val songIds: Set<String>)

/** Everybody who did one thing on an album. */
data class CreditedRole(val role: String, val names: List<CreditedName>)

/** Turns the names of each track into the credits of the whole record, as its back would list them. */
object CreditSheet {

    /** Who plays first, then who wrote it, then who recorded it. */
    val ROLES = listOf(
        "performer", "composer", "lyricist", "arranger", "conductor", "producer", "director", "engineer", "mixer", "djmixer", "remixer",
    )

    fun of(songs: List<SongCredits>): List<CreditedRole> = songs
        .flatMap { song -> song.credits.map { song.songId to it } }
        .filter { (_, credit) -> credit.role in ROLES }
        .groupBy { (_, credit) -> credit.role }
        .toSortedMap(compareBy(ROLES::indexOf))
        .map { (role, all) ->
            CreditedRole(
                role,
                all.groupBy { (_, credit) -> credit.artistId ?: credit.name.lowercase() }.values
                    .map { by ->
                        CreditedName(
                            name = by.first().second.name,
                            artistId = by.first().second.artistId,
                            details = by.mapNotNull { it.second.detail?.lowercase() }.distinct(),
                            songIds = by.mapTo(LinkedHashSet()) { it.first },
                        )
                    }
                    // Stable: names on as many tracks stay in the record's order.
                    .sortedByDescending { it.songIds.size },
            )
        }

    /** "1–3, 7": the [tracks] a name is on, or null for one that is on all of them or on more than is worth reading. */
    fun tracks(name: CreditedName, tracks: Map<String, Int>): String? {
        if (tracks.keys.all { it in name.songIds }) return null
        val numbers = name.songIds.mapNotNull { tracks[it] }.sorted()
        if (numbers.isEmpty()) return null
        val runs = ArrayList<IntRange>()
        for (number in numbers) {
            val last = runs.lastOrNull()
            if (last != null && number <= last.last + 1) runs[runs.lastIndex] = last.first..number else runs += number..number
        }
        if (runs.size > MOST_RUNS) return null
        return runs.joinToString(", ") { if (it.first == it.last) "${it.first}" else "${it.first}–${it.last}" }
    }

    private const val MOST_RUNS = 6
}
