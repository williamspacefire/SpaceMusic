package com.spacemusic.ui

import com.spacemusic.data.model.HomeShelf
import com.spacemusic.data.model.ShelfItem
import com.spacemusic.data.model.ShelfKind
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeLayoutTest {

    private fun shelf(kind: ShelfKind, title: String = kind.name) =
        HomeShelf(title, listOf(ShelfItem(title, "", null, videoId = null, browseId = title)), kind = kind)

    @Test
    fun `the shelves of one kind are spread through the page`() {
        val page = listOf(
            shelf(ShelfKind.GENRES), shelf(ShelfKind.MORE_FROM, "A"), shelf(ShelfKind.MORE_FROM, "B"),
            shelf(ShelfKind.PLAYLISTS), shelf(ShelfKind.MADE_FOR_YOU), shelf(ShelfKind.RECENTS), shelf(ShelfKind.OTHER, "x"),
        ).laidOut()
        assertEquals(listOf("RECENTS", "A", "MADE_FOR_YOU", "B", "PLAYLISTS", "GENRES", "x"), page.map { it.title })
    }

    @Test
    fun `nothing is lost or doubled, and shelves of no kind keep their order`() {
        val others = listOf("b", "a", "B").map { shelf(ShelfKind.OTHER, it) }
        assertEquals(listOf("b", "a"), others.laidOut().map { it.title })
        val many = (1..6).map { shelf(ShelfKind.GENRE, "g$it") }
        assertEquals(6, many.laidOut().size)
    }

    @Test
    fun `fresh suggestions take the place of the old ones of their kind`() {
        val page = listOf(shelf(ShelfKind.RECENTS), shelf(ShelfKind.BECAUSE_YOU_PLAYED, "old"), shelf(ShelfKind.NEW_TO_YOU))
        val next = page.withSuggestions(listOf(shelf(ShelfKind.BECAUSE_YOU_PLAYED, "new"))).laidOut()
        assertEquals(listOf("RECENTS", "new", "NEW_TO_YOU"), next.map { it.title })
    }
}
