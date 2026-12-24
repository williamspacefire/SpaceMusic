package com.spacemusic.ui

import com.spacemusic.data.model.HomeShelf
import com.spacemusic.data.model.ShelfItem
import com.spacemusic.ui.HomeFreshness.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeFreshnessTest {

    private var day = 100L
    private var now = 1_000_000L
    private val home = HomeFreshness(today = { day }, now = { now })

    private fun build(withServer: Boolean = true) {
        home.loading()
        home.loaded(withServer)
    }

    @Test
    fun `coming back with nothing new costs nothing`() {
        build()
        repeat(5) { assertEquals(Step.NOTHING, home.onShown(serverOnline = true)) }
    }

    @Test
    fun `another moment draws the page again, from what is stored when the server is away`() {
        var moment = "morning"
        val home = HomeFreshness(today = { day }, now = { now }, moment = { moment })
        home.loading()
        home.loaded(withServer = true)
        assertEquals(Step.NOTHING, home.onShown(true))
        moment = "afternoon"
        assertEquals(Step.STORED_PAGE, home.onShown(false))
        home.drawn()
        assertEquals("once", Step.NOTHING, home.onShown(false))
        moment = "evening"
        assertEquals(Step.PAGE, home.onShown(true))
    }

    @Test
    fun `a play costs the recents shelf, once`() {
        build()
        repeat(3) { home.played() }
        assertEquals(Step.RECENTS, home.onShown(true))
        assertEquals(Step.NOTHING, home.onShown(true))
    }

    @Test
    fun `the server coming back rebuilds only a page built without it`() {
        build()
        assertEquals(Step.NOTHING, home.onShown(false))
        assertEquals("built with it, so nothing is missing", Step.NOTHING, home.onShown(true))

        build(withServer = false)
        assertEquals("no use asking while it is away", Step.NOTHING, home.onShown(false))
        assertEquals(Step.PAGE, home.onShown(true))
    }

    @Test
    fun `plays still show while the server is away`() {
        build(withServer = false)
        home.played()
        assertEquals(Step.RECENTS, home.onShown(false))
    }

    @Test
    fun `another day or an old page is rebuilt`() {
        build()
        day++
        assertEquals(Step.PAGE, home.onShown(true))
        build()
        now += HomeFreshness.MAX_AGE_MS - 1
        assertEquals(Step.NOTHING, home.onShown(true))
        now += 1
        assertEquals(Step.PAGE, home.onShown(true))
    }

    @Test
    fun `a load in flight is not started twice, and a play during it is not lost`() {
        home.loading()
        assertEquals(Step.NOTHING, home.onShown(true))
        home.played()
        home.loaded(withServer = true)
        assertEquals(Step.RECENTS, home.onShown(true))
    }

    private fun shelf(title: String, vararg ids: String) =
        HomeShelf(title, ids.map { ShelfItem(title = it, subtitle = "", thumbnailUrl = null, videoId = it, browseId = null) })

    private fun List<HomeShelf>.ids() = map { shelf -> shelf.title to shelf.items.map { it.videoId } }

    @Test
    fun `new plays lead the recents shelf and leave the rest of the page alone`() {
        val page = listOf(shelf("Recents", "a", "elsewhere", "b"), shelf("Genres", "g"))
        assertEquals(
            listOf("Recents" to listOf("new", "a"), "Genres" to listOf("g")),
            page.withRecents(shelf("Recents", "new", "a")).ids(),
        )
        assertEquals(
            listOf("Recents" to listOf("new"), "Genres" to listOf("g")),
            listOf(shelf("Genres", "g")).withRecents(shelf("Recents", "new")).ids(),
        )
    }
}
