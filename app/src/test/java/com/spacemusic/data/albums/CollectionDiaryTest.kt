package com.spacemusic.data.albums

import com.spacemusic.data.navidrome.NavidromePerson
import com.spacemusic.data.stats.Backup
import com.spacemusic.data.subsonic.SubsonicAlbum
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

class CollectionDiaryTest {

    @get:Rule val temporary = TemporaryFolder()
    private lateinit var file: File
    private val album = SubsonicAlbum(id = "al1", name = "Nevermind", artist = "Nirvana", created = "2025-03-02T12:00:00Z")
    private val notes get() = CollectionDiary.notes.value

    @Before
    fun start() {
        file = File(temporary.root, "diary.json")
        CollectionDiary.open(file)
    }

    @Test
    fun `a note is kept, changed in place and deleted`() = runBlocking {
        assertTrue(CollectionDiary.write(album, " First CD I bought ", 5, now = 1_000))
        assertTrue(CollectionDiary.write(album, "Again", null, now = 2_000))
        assertEquals(listOf("Again", "First CD I bought"), notes.map { it.text })
        val first = notes.last()
        assertTrue(CollectionDiary.write(album, "Changed", 4, first.id, now = 3_000))
        CollectionDiary.open(file)
        assertEquals("its day stays", 1_000L, notes.last().at)
        assertEquals(listOf("Changed" to 4, "Again" to null).toSet(), notes.map { it.text to it.rating }.toSet())
        assertTrue(CollectionDiary.delete(first.id))
        assertEquals(listOf("Again"), notes.map { it.text })
    }

    @Test
    fun `a note finds its album under another number`() = runBlocking {
        CollectionDiary.write(album, "x", null)
        val again = album.copy(id = "new")
        assertTrue(notes.single().isAbout("new", AlbumNames.exactKey(again)))
        assertFalse(notes.single().isAbout("other", AlbumNames.exactKey(album.copy(name = "Bleach"))))
    }

    @Test
    fun `a backup adds to the diary and takes nothing from it`() = runBlocking {
        CollectionDiary.write(album, "old", 3, now = 1_000)
        val backedUp = notes
        CollectionDiary.write(album, "newer words", 3, backedUp.single().id, now = 5_000)
        CollectionDiary.write(album, "since then", null, now = 6_000)
        assertTrue(CollectionDiary.merge(backedUp + backedUp.single().copy(id = "b", text = "from the other phone", at = 10)))
        assertEquals(listOf("since then", "newer words", "from the other phone"), notes.map { it.text })
    }

    @Test
    fun `a file that will not read is set aside and not written over`() = runBlocking {
        file.writeText("[{broken")
        CollectionDiary.open(file)
        assertTrue(notes.isEmpty())
        CollectionDiary.write(album, "x", null)
        assertEquals("[{broken", temporary.root.listFiles()!!.single { it.name.endsWith(".bad") }.readText())
    }

    @Test
    fun `what cannot be kept is said not to be`() = runBlocking {
        CollectionDiary.open(File(temporary.root, "nowhere/diary.json"))
        assertFalse(CollectionDiary.write(album, "x", null))
        assertTrue(notes.isEmpty())
    }

    @Test
    fun `backups carry the diary, and older ones without it still read`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val note = CollectionDiary.Note("n", "al1", "k", "Nevermind", "Nirvana", "text", 5, 1_000)
        val written = json.encodeToString(Backup.BackupFile.serializer(), Backup.BackupFile(diary = listOf(note)))
        assertEquals(listOf(note), json.decodeFromString(Backup.BackupFile.serializer(), written).diary)
        assertNull(json.decodeFromString(Backup.BackupFile.serializer(), """{"app":"spacemusic","version":1}""").diary)
    }

    @Test
    fun `the diary's days hold what was written and what came in`() = runBlocking {
        CollectionDiary.write(album, "x", null)
        val days = CollectionDiary.days(notes, listOf(album, album.copy(id = "2", created = null), album.copy(id = "3", created = "2024-01-05T12:00:00.123456789-03:00")))
        assertEquals(listOf(LocalDate.now(), LocalDate.of(2025, 3, 2), LocalDate.of(2024, 1, 5)), days.map { it.date })
        assertEquals(listOf(1, 0, 0) to listOf(0, 1, 1), days.map { it.notes.size } to days.map { it.arrivals.size })
    }

    @Test
    fun `people are listed by how much of one thing they did`() {
        fun person(id: String, name: String, songs: Int?) = NavidromePerson(id, name, songs?.let { mapOf("producer" to NavidromePerson.Count(it, 1), "total" to NavidromePerson.Count(99, 9)) })
        val listed = CreditIndex.listed(listOf(person("1", "b", 2), person("2", "A", 2), person("3", "c", 7), person("4", "[Unknown Artist]", 50), person("5", "z", null)), "producer")
        assertEquals(listOf("c" to 7, "A" to 2, "b" to 2, "z" to 0), listed.map { it.name to it.songs })
    }
}
