package com.spacemusic

import com.spacemusic.ui.player.cutAdts
import com.spacemusic.ui.player.songPieces
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The song in a lyrics video is cut where the lines are, from a stream that cannot seek. */
class AdtsCutTest {

    @get:Rule
    val folder = TemporaryFolder()

    /** A frame of 48 kHz stereo AAC, 21.33 ms, of [payload] bytes all of [mark]. */
    private fun frame(mark: Int, payload: Int): ByteArray {
        val size = payload + 7
        val header = intArrayOf(
            0xFF, 0xF1, 0x4C, 0x80 or (size shr 11), (size shr 3) and 0xFF, ((size and 7) shl 5) or 0x1F, 0xFC,
        )
        return ByteArray(size) { i -> (if (i < 7) header[i] else mark).toByte() }
    }

    /** Frames of very different sizes, so a guess by bitrate would land elsewhere. */
    private fun frames(count: Int) = List(count) { i -> frame(mark = i % 120, payload = if (i < count / 2) 40 else 700) }

    private fun fileOf(frames: List<ByteArray>, before: ByteArray = ByteArray(0)): File =
        folder.newFile().apply { writeBytes(frames.fold(before) { all, next -> all + next }) }

    @Test
    fun `the cut is the frames sounding in that stretch and no others`() {
        val all = frames(300)
        val out = folder.newFile()
        // 3.2 s is where frame 150 begins; 100 ms more reaches into frame 154.
        assertTrue(cutAdts(fileOf(all), startMs = 3_200, endMs = 3_300, out = out))
        assertArrayEquals(all.subList(150, 155).reduce { a, b -> a + b }, out.readBytes())
    }

    @Test
    fun `a tag in front of the stream is not counted as sound`() {
        val all = frames(20)
        val tag = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 1, 2) + ByteArray(130) { 0x55 }
        val out = folder.newFile()
        assertTrue(cutAdts(fileOf(all, before = tag), startMs = 0, endMs = 20, out = out))
        assertArrayEquals(all.first(), out.readBytes())
    }

    @Test
    fun `a stretch past the end of the song, or another format, is not cut`() {
        assertFalse(cutAdts(fileOf(frames(10)), startMs = 60_000, endMs = 61_000, out = folder.newFile()))
        val flac = folder.newFile().apply { writeBytes("fLaC".toByteArray() + ByteArray(5_000)) }
        assertFalse(cutAdts(flac, startMs = 0, endMs = 1_000, out = folder.newFile()))
        val piece = songPieces(flac, listOf(4_000L to 6_000L)).single()
        assertEquals(flac, piece.file)
        assertEquals(4_000L to 6_000L, piece.startMs to piece.endMs)
    }

    @Test
    fun `each stretch becomes its own piece, played from its top`() {
        val pieces = songPieces(fileOf(frames(300)), listOf(0L to 1_000L, 3_000L to 5_000L))
        assertEquals(listOf(0L to 1_000L, 0L to 2_000L), pieces.map { it.startMs to it.endMs })
        assertEquals(2, pieces.map { it.file }.distinct().size)
    }
}
