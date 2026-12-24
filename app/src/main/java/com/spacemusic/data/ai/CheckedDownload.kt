package com.spacemusic.data.ai

import com.spacemusic.data.Http
import kotlinx.coroutines.ensureActive
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** One large file whose size and SHA-256 are known beforehand, so that nothing else is ever taken for it. */
internal class CheckedDownload(private val url: String, private val bytes: Long, private val sha256: String) {

    /**
     * Puts the file at [target], which exists only once all of it is there and
     * right. Cut off, by the network or by being cancelled, the next try goes
     * on from there.
     */
    suspend fun into(target: File, progress: (Long) -> Unit) {
        val part = File(target.path + ".part")
        if (part.length() > bytes) part.delete()
        if (part.length() < bytes) receive(part, progress)
        if (part.length() < bytes) throw IOException("cut short at ${part.length()} of $bytes")
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) digest.update(buffer, 0, input.read(buffer).takeIf { it >= 0 } ?: break)
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != sha256) {
            part.delete()
            throw IOException("not the file that was asked for")
        }
        if (!part.renameTo(target)) throw IOException("could not be put in place")
    }

    private suspend fun receive(part: File, progress: (Long) -> Unit) {
        val from = part.length()
        val request = Request.Builder().url(url).apply { if (from > 0L) header("Range", "bytes=$from-") }.build()
        Http.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            // A server that knows nothing of ranges sends it all again.
            val resumed = response.code == 206
            var read = if (resumed) from else 0L
            (response.body ?: throw IOException("nothing came")).byteStream().use { input ->
                FileOutputStream(part, resumed).use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        read += n
                        if (read > bytes) throw IOException("larger than expected")
                        output.write(buffer, 0, n)
                        progress(read)
                    }
                }
            }
        }
    }

    private companion object {
        const val BUFFER = 128 * 1024
    }
}
