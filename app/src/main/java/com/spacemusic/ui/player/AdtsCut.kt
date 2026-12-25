package com.spacemusic.ui.player

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream

/**
 * Writes the stretch of [source] from [startMs] to [endMs] to [out], whole AAC
 * frames copied as they are. False when [source] is not a bare AAC stream or
 * holds nothing there.
 *
 * The server's transcode is AAC with no container round it, and nothing in it
 * says where a given second is: Media3 calls it unseekable and refuses to clip
 * it, and the seeking it can be talked into guesses from the average bitrate,
 * which drifts from the words being lit. Every frame does say its own length,
 * though, and each is the same few milliseconds of sound, so counting them
 * from the top finds the place exactly.
 */
internal fun cutAdts(source: File, startMs: Long, endMs: Long, out: File): Boolean {
    var written = false
    DataInputStream(BufferedInputStream(source.inputStream(), 1 shl 16)).use { input ->
        input.skipId3()
        out.outputStream().buffered().use { output ->
            val frame = ByteArray(MAX_FRAME_BYTES)
            // Counted in samples: milliseconds a frame does not divide into
            // would add up to a drift over a whole song.
            var samples = 0L
            while (true) {
                val header = input.readAdtsFrame(frame) ?: break
                if (samples * 1_000 >= endMs * header.rate) break
                samples += header.samples
                if (samples * 1_000 > startMs * header.rate) {
                    output.write(frame, 0, header.bytes)
                    written = true
                }
            }
        }
    }
    if (!written) out.delete()
    return written
}

private class AdtsHeader(val bytes: Int, val samples: Int, val rate: Int)

/** The next frame, header and all, into [into]; null at the end or at anything that is not one. */
private fun DataInputStream.readAdtsFrame(into: ByteArray): AdtsHeader? = try {
    readFully(into, 0, HEADER_BYTES)
    fun at(i: Int) = into[i].toInt() and 0xFF
    val rate = SAMPLE_RATES.getOrNull((at(2) shr 2) and 0xF)
    val bytes = ((at(3) and 0x3) shl 11) or (at(4) shl 3) or (at(5) shr 5)
    // Twelve bits of sync, and the two of a layer that is always 0.
    if (at(0) != 0xFF || (at(1) and 0xF6) != 0xF0 || rate == null || bytes <= HEADER_BYTES) {
        null
    } else {
        readFully(into, HEADER_BYTES, bytes - HEADER_BYTES)
        AdtsHeader(bytes, samples = ((at(6) and 0x3) + 1) * SAMPLES_PER_BLOCK, rate = rate)
    }
} catch (_: EOFException) {
    null
}

/** Past the tag some servers put in front of the stream. */
private fun InputStream.skipId3() {
    mark(ID3_HEADER_BYTES)
    val head = ByteArray(ID3_HEADER_BYTES)
    var read = 0
    while (read < head.size) {
        val n = read(head, read, head.size - read)
        if (n < 0) break
        read += n
    }
    if (read < head.size || String(head, 0, 3, Charsets.ISO_8859_1) != "ID3") {
        reset()
        return
    }
    var left = (6..9).fold(0L) { size, i -> (size shl 7) or (head[i].toLong() and 0x7F) }
    while (left > 0) {
        val n = skip(left)
        if (n <= 0) return
        left -= n
    }
}

private val SAMPLE_RATES =
    intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
private const val SAMPLES_PER_BLOCK = 1024
private const val HEADER_BYTES = 7
private const val ID3_HEADER_BYTES = 10

/** Thirteen bits of length in the header, so no frame is longer. */
private const val MAX_FRAME_BYTES = 1 shl 13
