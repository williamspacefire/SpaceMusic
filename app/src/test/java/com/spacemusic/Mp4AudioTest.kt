package com.spacemusic

import com.spacemusic.data.remote.EmbeddedArt
import com.spacemusic.data.remote.Mp4Audio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class Mp4AudioTest {

    private class MemReader(val bytes: ByteArray) : EmbeddedArt.Reader {
        val asked = mutableListOf<Long>()
        override val size: Long get() = bytes.size.toLong()
        override fun read(offset: Long, length: Int): ByteArray {
            asked += offset
            if (offset < 0 || offset >= bytes.size) return ByteArray(0)
            return bytes.copyOfRange(offset.toInt(), minOf(offset + length, size).toInt())
        }
    }

    private fun hex(text: String) = text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(type: String, vararg inside: ByteArray): ByteArray =
        inside.fold(byteArrayOf()) { all, one -> all + one }.let { u32(8 + it.size) + type.toByteArray() + it }

    private val ftyp = box("ftyp", "M4A ".toByteArray(), u32(0))

    /** The description of one track: 28 bytes of the usual figures, any [more] of QuickTime's, and its [inside]. */
    private fun track(codec: String, depth: Int, inside: ByteArray = byteArrayOf(), version: Int = 0, more: Int = 0) = box(
        "trak",
        box("tkhd", ByteArray(84)),
        box(
            "mdia",
            box("mdhd", ByteArray(24)),
            box(
                "minf",
                box(
                    "stbl",
                    box(
                        "stsd",
                        u32(0) + u32(1),
                        box(codec, ByteArray(8) + byteArrayOf(0, version.toByte()) + ByteArray(6) + byteArrayOf(0, 2, 0, depth.toByte()) + ByteArray(8), ByteArray(more), inside),
                    ),
                ),
            ),
        ),
    )

    private fun read(vararg tracks: ByteArray) =
        Mp4Audio.read(MemReader(ftyp + box("moov", box("mvhd", ByteArray(100)), *tracks) + box("mdat", ByteArray(100))))

    // 768 kbps, one stream of 3/2.1, and then for Atmos the flag and the number of its objects.
    private val plain = box("dec3", hex("18 00 20 0f 00"))
    private val atmos = box("dec3", hex("18 00 20 0f 00 01 10"))

    @Test
    fun `Atmos is told from the Dolby it is written in`() {
        assertEquals(Mp4Audio("eac3-joc", 768), read(track("ec-3", 16, atmos)))
        assertEquals(Mp4Audio("eac3", 768), read(track("ec-3", 16, plain)))
        assertEquals(Mp4Audio("eac3"), read(track("ec-3", 16)))
        assertEquals(Mp4Audio("ac4"), read(track("ac-4", 16)))
        assertEquals(Mp4Audio("ac3"), read(track("ac-3", 16)))
    }

    private fun alac(bits: Int, rate: Int) =
        box("alac", u32(0) + u32(4096) + byteArrayOf(0, bits.toByte(), 40, 10, 14, 2, 0, 0) + u32(0) + u32(rate) + u32(48_000))

    @Test
    fun `ALAC tells its depth and its rate`() {
        assertEquals(Mp4Audio("alac", 1612, 24), read(track("alac", 16, alac(24, 1_612_345))))
        assertEquals("the unpacked rate is not the file's", Mp4Audio("alac", null, 24), read(track("alac", 16, alac(24, 2_304_000))))
        assertEquals(Mp4Audio("alac", null, 16), read(track("alac", 16)))
        assertEquals("QuickTime's longer description", Mp4Audio("alac", 900, 16), read(track("alac", 16, alac(16, 900_000), version = 1, more = 16)))
    }

    @Test
    fun `the tracks that are no sound are passed over`() {
        assertEquals(Mp4Audio("aac"), read(track("text", 0), track("mp4a", 16)))
        assertEquals(Mp4Audio(""), read(track("text", 0)))
        assertEquals(Mp4Audio(""), read())
    }

    @Test
    fun `a file that ends with its description is read in two goes, not whole`() {
        val sound = box("mdat", ByteArray(3_000_000))
        val file = MemReader(ftyp + sound + box("moov", track("ec-3", 16, atmos)))
        assertEquals("eac3-joc", Mp4Audio.read(file).codec)
        assertEquals(listOf(0L, (ftyp.size + sound.size).toLong()), file.asked)
    }

    @Test
    fun `an error's page is no file, and a cut or odd one no crash`() {
        assertThrows(IOException::class.java) { Mp4Audio.read(MemReader("""{"subsonic-response":{}}""".toByteArray())) }
        assertThrows(IOException::class.java) { Mp4Audio.read(MemReader(ByteArray(0))) }
        val whole = ftyp + box("moov", track("ec-3", 16, atmos))
        for (cut in ftyp.size until whole.size) Mp4Audio.read(MemReader(whole.copyOf(cut)))
        val random = java.util.Random(7)
        repeat(3_000) {
            val bent = whole.copyOf()
            repeat(4) { bent[8 + random.nextInt(bent.size - 8)] = random.nextInt().toByte() }
            val file = MemReader(bent)
            Mp4Audio.read(file)
            assertTrue(file.asked.size < 500)
        }
    }
}
