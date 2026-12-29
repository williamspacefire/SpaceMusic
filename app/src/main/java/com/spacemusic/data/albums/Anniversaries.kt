package com.spacemusic.data.albums

import com.spacemusic.data.subsonic.SubsonicAlbum
import java.time.LocalDate
import java.time.MonthDay
import kotlin.math.ln

/** The albums that came out on a day like today. */
object Anniversaries {

    /** [album] turns [years] today. */
    data class Turned(val album: SubsonicAlbum, val years: Int)

    /** How many years [released] turns on [day]: null on any other day of the year, and on the first one. */
    fun yearsOn(day: LocalDate, released: LocalDate): Int? {
        // An album out on 29 February is remembered the day before in the years without one.
        val birthday = MonthDay.from(released).atYear(day.year)
        return (day.year - released.year).takeIf { it > 0 && birthday == day }
    }

    /**
     * The albums turning a year older on [day], the ones that matter most to
     * the listener first: [plays] counts an album's songs played, and round
     * numbers weigh a little more. Editions of one album are one anniversary,
     * and singles are left out — their album has one of its own.
     */
    fun on(
        day: LocalDate,
        albums: List<SubsonicAlbum>,
        dayOf: (SubsonicAlbum) -> LocalDate?,
        plays: (SubsonicAlbum) -> Long,
        starred: (SubsonicAlbum) -> Boolean,
    ): List<Turned> {
        fun worth(turned: Turned): Double {
            val round = when {
                turned.years % 10 == 0 -> 1.5
                turned.years % 5 == 0 -> 0.75
                else -> 0.0
            }
            return ln(1.0 + plays(turned.album)) + round + if (starred(turned.album)) 2.0 else 0.0
        }
        return albums.asSequence()
            .filterNot { album -> album.releaseTypes.orEmpty().any { it.equals("single", ignoreCase = true) } }
            .mapNotNull { album -> dayOf(album)?.let { yearsOn(day, it) }?.let { Turned(album, it) } }
            .toList()
            .sortedWith(compareByDescending(::worth).thenBy { it.album.name })
            .distinctBy { AlbumNames.key(it.album) }
    }
}
