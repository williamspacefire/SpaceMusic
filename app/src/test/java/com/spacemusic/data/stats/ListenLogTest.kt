package com.spacemusic.data.stats

import com.spacemusic.data.stats.ListenLog.Row
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ListenLogTest {

    @get:Rule val temporary = TemporaryFolder()
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L

    @Before
    fun open() = ListenLog.open(temporary.root)

    @Test
    fun `what is written is there after a restart, without what has aged out or cannot be read`() {
        ListenLog.add(listOf(Row(now - 500 * day, "old"), Row(now - day, "a", 1_000, 2_000, skipped = true)))
        ListenLog.add(listOf(Row(now, "b")))
        temporary.root.resolve("listens.jsonl").appendText("{\"at\":12")
        ListenLog.open(temporary.root)
        assertEquals(listOf(Row(now - day, "a", 1_000, 2_000, skipped = true), Row(now, "b")), ListenLog.rows())
        assertEquals(2, temporary.root.resolve("listens.jsonl").readLines().size)
    }

    @Test
    fun `a backup takes it along whole, and forgetting leaves nothing`() {
        val rows = listOf(
            Row(now - day, "a", 200_000, 210_000, watched = 90_000, read = 40_000, again = 2, louder = true),
            Row(now, "a", sign = ListenLog.Sign.SHARED),
        )
        ListenLog.add(rows)
        val file = Backup.BackupFile(learnt = ListenLog.rows())
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val text = json.encodeToString(Backup.BackupFile.serializer(), file)
        ListenLog.replaceAll(emptyList())
        ListenLog.open(temporary.root)
        assertEquals(emptyList<Row>(), ListenLog.rows())
        ListenLog.replaceAll(json.decodeFromString(Backup.BackupFile.serializer(), text).learnt!!)
        ListenLog.open(temporary.root)
        assertEquals(rows, ListenLog.rows())
        assertEquals("an older file has none to give", null, json.decodeFromString(Backup.BackupFile.serializer(), "{}").learnt)
    }

    @Test
    fun `stepping back is no skip of the track stepped back from`() {
        fun song(id: String) = com.spacemusic.data.model.Song(videoId = id, title = id, artist = "x", thumbnailUrl = null)
        val none = ListeningRecorder.Heard(2_000L, false, since = now, length = 200_000L)
        ListenLog.onStopped(song("a"), ListeningRecorder.Heard(200_000L, true, now, 200_000L), played = true, next = song("b"))
        ListenLog.onStopped(song("b"), none, played = false, next = song("a"))
        ListenLog.onStopped(song("a"), none, played = false, next = song("c"))
        ListenLog.onStopped(song("c"), none, played = false, next = song("d"))
        val end = System.currentTimeMillis() + 5_000
        while (ListenLog.rows().size < 4 && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals(
            listOf("a" to false, "a" to false, "a" to true, "c" to true),
            ListenLog.rows().map { it.id to it.skipped },
        )
        assertEquals(ListenLog.Sign.CHOSEN, ListenLog.rows()[1].sign)
    }

    @Test
    fun `an import adds only the listens not here`() {
        ListenLog.add(listOf(Row(now - day, "a", 200_000, 200_000)))
        val past = listOf(Row(now - day + 180_000, "a"), Row(now - 2 * day, "a"), Row(now - day, "b"), Row(now - 500 * day, "c"))
        repeat(2) { ListenLog.addPast(past) }
        assertEquals(3, ListenLog.rows().size)
    }
}
