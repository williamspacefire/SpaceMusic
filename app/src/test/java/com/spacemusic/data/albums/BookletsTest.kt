package com.spacemusic.data.albums

import com.spacemusic.data.albums.Booklets.Item
import com.spacemusic.data.subsonic.SubsonicAlbum
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookletsTest {

    private val album = SubsonicAlbum(id = "al", name = "Nevermind (Deluxe Edition)", artist = "Nirvana")
    private val listed = ArrayList<String>()

    /** A share, by the paths of its files. */
    private fun find(vararg files: String, root: String = "", paths: List<String> = emptyList(), album: SubsonicAlbum = this.album) = runBlocking {
        listed.clear()
        Booklets.inFolders(root, album, paths, join = { folder, name -> if (folder.isEmpty()) name else "$folder/$name" }) { folder ->
            listed += folder
            val prefix = if (folder.isEmpty()) "" else "$folder/"
            files.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
                .map { Item(it.substringBefore('/'), prefix + it.substringBefore('/'), '/' in it) }.distinct()
        }.map { it.path }
    }

    @Test
    fun `the folder is found by the artist's name and the album's`() {
        val home = "Nirvana/1991 - Nevermind [FLAC]"
        assertEquals(
            listOf("$home/cover.jpg", "$home/Scans/page 2.jpg", "$home/Scans/page 10.jpg"),
            find("$home/01.flac", "$home/cover.jpg", "$home/Scans/page 10.jpg", "$home/Scans/page 2.jpg", "Nirvana/Bleach/back.jpg"),
        )
        assertEquals(listOf("Rock/Nirvana/Nevermind/booklet.pdf"), find("Rock/Nirvana/Nevermind/booklet.pdf", "Rock/Nirvana/Nevermind/back.jpg", "Jazz/x/y.mp3"))
        assertEquals(listOf("Nirvana - Nevermind (1991)/Back.png"), find("Nirvana - Nevermind (1991)/Back.png"))
    }

    @Test
    fun `the path the server gives leads straight there`() {
        val files = arrayOf("Library/N/Never/back.jpg", "Library/N/Never/01.flac", "Nirvana/Nevermind/other.jpg")
        assertEquals(listOf("Library/N/Never/back.jpg"), find(*files, paths = listOf("/music/Library/N/Never/01.flac")))
        // Made up from the tags, it leads nowhere, and the names do.
        assertEquals(listOf("Nirvana/Nevermind/other.jpg"), find(*files, paths = listOf("Someone/Something/01.flac")))
    }

    @Test
    fun `a cover alone is no booklet, and neither is another album's`() {
        assertEquals(emptyList<String>(), find("Nirvana/Nevermind/cover.jpg", "Nirvana/Nevermind/01.flac"))
        assertEquals(emptyList<String>(), find("Nirvana/In Utero/back.jpg", "Hole/Nevermind/back.jpg"))
        assertNull(Booklets.named(listOf(Item("Nevermind Tour", "x", true)), album))
    }
}
