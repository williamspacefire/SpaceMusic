package com.spacemusic.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The lyrics each track was given, on disk, one file per track.
 *
 * They are what [LyricsRepository] answers with from then on, so a song asks
 * the lyric services once rather than at every play, and one that was
 * downloaded has its words with no connection at all. That a service was
 * asked and had nothing is kept too, for a shorter while.
 *
 * Downloaded tracks keep theirs for good; of the others, the [OTHERS_KEPT]
 * last seen do.
 */
object LyricsStore {

    /**
     * @property settings what was asked, and in which order; see
     *   [LyricsRepository.settingsOf]. Another setting deserves another answer.
     * @property source who had them, or null for nobody.
     * @property picked whether the listener chose this one by hand, which no
     *   setting and no later lookup overrules.
     */
    @Serializable
    internal data class Kept(
        val at: Long,
        val settings: String,
        val source: LyricsSource? = null,
        val lines: List<LyricLine> = emptyList(),
        val picked: Boolean = false,
    ) {
        val result: LyricsRepository.Result?
            get() = source?.takeIf { lines.isNotEmpty() }?.let { LyricsRepository.Result(it, lines) }

        fun answers(asked: String): Boolean =
            picked || settings == asked || settings + LyricsRepository.UNKNOWN_LENGTH == asked

        /**
         * Whether there is no use in asking again yet. Words timed one by one
         * are as good as lyrics get; anything less may have been the best to
         * be had on a day the better source was down.
         */
        fun isFresh(now: Long): Boolean = picked || now - at in 0 until when {
            lines.isEmpty() -> NONE_FRESH_MS
            lines.any { it.isWordSynced } -> TIMED_FRESH_MS
            else -> PLAIN_FRESH_MS
        }
    }

    @Volatile private var folder: File? = null
    private var downloaded: () -> Set<String> = { emptySet() }
    private val json = Json { ignoreUnknownKeys = true }

    /** [downloaded] are the ids of the tracks whose lyrics are never to be thrown out. */
    fun open(directory: File, downloaded: () -> Set<String>) {
        this.downloaded = downloaded
        folder = directory
    }

    /**
     * Those of [videoIds] nothing is kept for: no lyrics, nor word that there
     * are none from less than [NONE_FRESH_MS] ago.
     */
    fun missing(videoIds: Collection<String>, now: Long = System.currentTimeMillis()): List<String> {
        val there = folder?.listFiles()?.associateBy { it.name }.orEmpty()
        return videoIds.filter { id ->
            val name = nameOf(id)
            name + FOUND !in there && there[name + NONE]?.let { now - it.lastModified() in 0 until NONE_FRESH_MS } != true
        }
    }

    internal suspend fun read(videoId: String): Kept? = withContext(Dispatchers.IO) {
        val at = folder ?: return@withContext null
        val name = nameOf(videoId)
        listOf(FOUND, NONE).firstNotNullOfOrNull { kind ->
            val file = File(at, name + kind)
            if (!file.isFile) return@firstNotNullOfOrNull null
            runCatching {
                GZIPInputStream(file.inputStream()).use { json.decodeFromString(Kept.serializer(), it.readBytes().decodeToString()) }
            }.getOrNull()?.also { if (kind == FOUND) file.setLastModified(System.currentTimeMillis()) }
        }
    }

    internal suspend fun write(videoId: String, kept: Kept) = withContext(Dispatchers.IO) {
        val at = folder ?: return@withContext
        runCatching {
            at.mkdirs()
            val (kind, other) = if (kept.result == null) NONE to FOUND else FOUND to NONE
            val name = nameOf(videoId)
            // Beside it first: a write cut short must not cost what was there.
            val part = File.createTempFile(name, PART, at)
            GZIPOutputStream(part.outputStream()).use { it.write(json.encodeToString(Kept.serializer(), kept).encodeToByteArray()) }
            if (!part.renameTo(File(at, name + kind))) part.delete()
            File(at, name + other).delete()
            prune(at)
        }
        Unit
    }

    private fun prune(at: File) {
        val all = at.listFiles().orEmpty()
        if (all.size <= OTHERS_KEPT) return
        val held = downloaded().mapTo(HashSet(), ::nameOf)
        all.filter { it.name.substringBefore('.') !in held }
            .sortedByDescending { it.lastModified() }
            .drop(OTHERS_KEPT)
            .forEach { it.delete() }
    }

    private fun nameOf(videoId: String): String =
        MessageDigest.getInstance("SHA-1").digest(videoId.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    private const val FOUND = ".lyrics"
    private const val NONE = ".none"
    private const val PART = ".part"
    internal const val OTHERS_KEPT = 2_000
    private const val DAY_MS = 86_400_000L
    internal const val NONE_FRESH_MS = 3 * DAY_MS
    private const val PLAIN_FRESH_MS = 7 * DAY_MS
    private const val TIMED_FRESH_MS = 90 * DAY_MS
}
