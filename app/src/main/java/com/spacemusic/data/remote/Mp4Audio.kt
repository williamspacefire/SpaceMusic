package com.spacemusic.data.remote

import kotlinx.serialization.Serializable
import java.io.IOException

/** What an `.m4a` really holds, off its own header. */
@Serializable
data class Mp4Audio(
    /** `eac3-joc`, `eac3`, `ac3`, `ac4`, `alac`, `aac`, `flac`, `opus`, or empty for anything else. */
    val codec: String,
    val kbps: Int? = null,
    val bitDepth: Int? = null,
    /** The file's size when it was read, so a file put in its place is read again. */
    val size: Long? = null,
) {
    companion object {

        /** Read at a time: the whole of what is looked for, in a file that starts with it. */
        private const val WINDOW = 16 * 1024
        private const val MOST_BOXES = 400
        private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl")

        /**
         * One container holds many codecs, and the servers mostly don't tell
         * which: a library's Dolby Atmos is an `.m4a` like any other, with no
         * depth or rate to its name. The description of the sound track says
         * it, a few hundred bytes into the file or, seldom, at its very end.
         *
         * An [IOException] when what came back is no MP4 at all: some servers
         * answer an error as a page like any other.
         */
        fun read(reader: EmbeddedArt.Reader): Mp4Audio {
            val file = Window(reader)
            if (file.bytes(0, 8).decodeToString().drop(4) != "ftyp") throw IOException("not an MP4 file")
            var boxes = 0

            /** The first sound track from [from] on, going into the boxes that lead to one. */
            fun find(from: Long, until: Long): Mp4Audio? {
                var at = from
                while (at + 8 <= until && ++boxes < MOST_BOXES) {
                    val head = file.bytes(at, 16)
                    if (head.size < 8) return null
                    val long = head.int(0) == 1
                    val size = if (long && head.size == 16) (head.int(8).toLong() shl 32) or (head.int(12).toLong() and 0xFFFFFFFFL) else head.uint(0)
                    val start = at + if (long) 16 else 8
                    // Zero is "to the end of the file", which only the sound itself ever is.
                    if (size < start - at) return null
                    val type = head.decodeToString(4, 8)
                    if (type in CONTAINERS) find(start, at + size)?.let { return it }
                    if (type == "stsd") return describe(file.bytes(start + 8, minOf(at + size - start - 8, 4_096L).toInt().coerceAtLeast(0)))
                    at += size
                    if (type == "moov") return null
                }
                return null
            }
            return find(0, Long.MAX_VALUE) ?: Mp4Audio("")
        }

        /** Null for a track that is no sound: a cover, a video, the chapters' names. */
        private fun describe(entry: ByteArray): Mp4Audio? {
            if (entry.size < 36) return null
            val depth = entry.short(26)
            fun child(type: String, from: Int): ByteArray? {
                var at = from
                while (at + 8 <= entry.size) {
                    val size = entry.int(at)
                    if (size < 8) return null
                    if (entry.decodeToString(at + 4, at + 8) == type) return entry.copyOfRange(at + 8, minOf(at + size, entry.size))
                    at += size
                }
                return null
            }
            // QuickTime's later versions of the same description are longer.
            fun child(type: String) = child(type, 36) ?: child(type, 52) ?: child(type, 72)
            return when (entry.decodeToString(4, 8)) {
                "ec-3" -> child("dec3")?.let(::dolbyPlus) ?: Mp4Audio("eac3")
                "ac-3" -> Mp4Audio("ac3")
                "ac-4" -> Mp4Audio("ac4")
                "alac" -> child("alac").let { told ->
                    if (told == null || told.size < 28) return Mp4Audio("alac", bitDepth = depth.takeIf { it > 0 })
                    val bits = told[9].toInt()
                    // Some encoders write down what the sound weighs unpacked, which is no measure of the file.
                    val rate = told.uint(20).takeIf { it != told.uint(24) * told[13] * bits }
                    Mp4Audio("alac", kbps = rate?.div(1000)?.toInt()?.takeIf { it > 0 }, bitDepth = bits.takeIf { it > 0 })
                }
                "mp4a" -> Mp4Audio("aac")
                "fLaC" -> Mp4Audio("flac", bitDepth = depth.takeIf { it > 0 })
                "Opus" -> Mp4Audio("opus")
                else -> null
            }
        }

        /**
         * Atmos is Dolby Digital Plus with the places of its sounds written
         * in, and says so in the last bits of its description (ETSI TS 103 420).
         */
        private fun dolbyPlus(told: ByteArray): Mp4Audio {
            var at = 0
            fun left() = told.size * 8 - at
            fun bits(count: Int): Int {
                var value = 0
                repeat(count) {
                    value = value shl 1
                    if (left() > 0) value = value or (told[at / 8].toInt() shr (7 - at % 8) and 1)
                    at++
                }
                return value
            }
            val kbps = bits(13).takeIf { it > 0 }
            repeat(bits(3) + 1) {
                bits(19)
                if (bits(4) > 0) bits(9) else bits(1)
            }
            val atmos = left() > 7 && bits(8) and 1 == 1
            return Mp4Audio(if (atmos) "eac3-joc" else "eac3", kbps)
        }

        private fun ByteArray.short(at: Int) = (this[at].toInt() and 0xFF shl 8) or (this[at + 1].toInt() and 0xFF)
        private fun ByteArray.int(at: Int) = (short(at) shl 16) or short(at + 2)
        private fun ByteArray.uint(at: Int) = int(at).toLong() and 0xFFFFFFFFL

        private class Window(private val reader: EmbeddedArt.Reader) {
            private var from = 0L
            private var held = ByteArray(0)

            fun bytes(at: Long, length: Int): ByteArray {
                if (at < from || at + length > from + held.size) {
                    held = reader.read(at, maxOf(length, WINDOW))
                    from = at
                }
                val start = (at - from).toInt()
                return held.copyOfRange(start, minOf(start + length, held.size))
            }
        }
    }
}
