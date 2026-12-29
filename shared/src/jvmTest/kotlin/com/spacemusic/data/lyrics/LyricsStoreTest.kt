package com.spacemusic.data.lyrics

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.io.File
import kotlin.io.path.createTempDirectory

/** Lyrics once found stay on the phone: read back whole, and thrown out only when nobody downloaded the song. */
class LyricsStoreTest {

    private lateinit var folder: File
    private var downloaded = emptySet<String>()

    private val sung = listOf(
        LyricLine(
            timeMs = 1_000L,
            text = "enough said",
            words = listOf(
                LyricWord(1_000L, 1_800L, "enough", listOf(LyricSyllable(1_000L, 1_200L, 0, 1), LyricSyllable(1_200L, 1_800L, 1, 6))),
                LyricWord(1_800L, 2_400L, "said"),
            ),
            sungUntilMs = 2_400L,
            background = LyricLine(2_000L, "(ooh)"),
            alignment = LyricAlignment.End,
        ),
        LyricLine(5_000L, ""),
    )
    private val settings = LyricsRepository.settingsOf(LyricsSource.entries.toSet(), LyricsSource.entries, true)

    @BeforeTest
    fun setUp() {
        folder = createTempDirectory("lyrics").toFile()
        LyricsStore.open(folder) { downloaded }
    }

    @AfterTest
    fun tearDown() {
        LyricsStore.open(File(folder, "gone")) { emptySet() }
        folder.deleteRecursively()
    }

    private fun kept(at: Long = System.currentTimeMillis(), lines: List<LyricLine> = sung) =
        LyricsStore.Kept(at, settings, LyricsSource.LRCLIB.takeIf { lines.isNotEmpty() }, lines)

    @Test
    fun `lyrics are read back as they were found`() = runBlocking {
        LyricsStore.write("cfg:1", kept())
        assertEquals(sung, assertNotNull(LyricsStore.read("cfg:1")).lines)
        assertNull(LyricsStore.read("cfg:2"))
    }

    @Test
    fun `a track with lyrics kept is answered from them`() = runBlocking {
        LyricsStore.write("cfg:1", kept())
        val asked = async { LyricsRepository.lyrics("cfg:1", "No such song", "Nobody", 1_000L, prioritizeSyllableSync = true) }
        assertEquals(LyricsRepository.Result(LyricsSource.LRCLIB, sung), asked.await())
    }

    @Test
    fun `what was picked by hand answers whatever is asked`() = runBlocking {
        LyricsRepository.keepPicked("cfg:1", LyricsRepository.Result(LyricsSource.KUGOU, sung))
        val kept = assertNotNull(LyricsStore.read("cfg:1"))
        assertTrue(kept.answers(settings))
        assertTrue(kept.isFresh(System.currentTimeMillis() + 1_000L * 86_400_000L))
    }

    @Test
    fun `other settings want another answer`() {
        assertTrue(kept().answers(settings))
        // Found by the track's length, they do for someone who does not know it, and not the other way round.
        assertTrue(kept().answers(settings + LyricsRepository.UNKNOWN_LENGTH))
        assertFalse(kept().copy(settings = settings + LyricsRepository.UNKNOWN_LENGTH).answers(settings))
        assertFalse(kept().answers(LyricsRepository.settingsOf(LyricsSource.entries.toSet(), LyricsSource.entries, false)))
    }

    @Test
    fun `a song without lyrics is asked about again after a while`() = runBlocking {
        LyricsStore.write("cfg:1", kept(lines = emptyList()))
        LyricsStore.write("cfg:2", kept())
        val now = System.currentTimeMillis()
        assertEquals(listOf("cfg:3"), LyricsStore.missing(listOf("cfg:1", "cfg:2", "cfg:3"), now))
        assertEquals(listOf("cfg:1", "cfg:3"), LyricsStore.missing(listOf("cfg:1", "cfg:2", "cfg:3"), now + LyricsStore.NONE_FRESH_MS + 1_000L))
    }

    @Test
    fun `only the songs that were not downloaded make room`() = runBlocking {
        downloaded = setOf("cfg:mine")
        LyricsStore.write("cfg:mine", kept())
        folder.listFiles()!!.single().setLastModified(1_000L)
        repeat(LyricsStore.OTHERS_KEPT) { File(folder, "other$it.lyrics").apply { writeText("") }.setLastModified(2_000L + it) }
        LyricsStore.write("cfg:new", kept())
        assertNotNull(LyricsStore.read("cfg:mine"))
        assertNotNull(LyricsStore.read("cfg:new"))
        assertFalse(File(folder, "other0.lyrics").exists())
    }
}
