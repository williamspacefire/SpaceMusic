package com.spacemusic.download

import com.spacemusic.data.DebugLog as Log
import com.spacemusic.data.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Protocol
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pulls a stream onto disk.
 *
 * **One connection per track.** Ranges are served at line rate, and a
 * typical track is a few megabytes: splitting that across connections buys
 * nothing a user could perceive and costs the temp files and reassembly that a
 * cancelled download would then have to clean up.
 */
object Downloader {

    private const val TAG = "SpaceMusic"

    private const val BUFFER_BYTES = 64 * 1024

    private const val WRITE_BYTES = 256 * 1024

    /**
     * The shared client, on connections of its own.
     *
     * HTTP/1.1 on purpose: over HTTP/2 every song to one server shares a single
     * TCP connection, whose window is then what they all fit through — on a
     * link with any latency, ten downloads were as fast as one. It also keeps
     * a long queue off the connection playback and the pages are using. The
     * read timeout allows for a conversion being started before the first byte.
     */
    private val client by lazy {
        Http.client.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(10, 1, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Fetch all of [stream] into [sink].
     *
     * @param maxKbps the ceiling [stream] was resolved under, needed again for
     *   the re-resolve below. Resolving at a different one would pick a
     *   different rung of the selected audio ladder, and the length check that guards the
     *   resume would then fail a retry that had nothing wrong with it.
     * @param requireM4a whether a re-resolve must remain AAC-in-MP4 for an
     *   exported Music-folder destination.
     * @param onProgress called as bytes land, with the running total and the
     *   full size. Never called with a total of zero.
     * @return how many bytes were written.
     */
    /**
     * Fetch all of [url] into [sink].
     *
     * One GET, not ranges: a server that ignores `Range` answers 200 with the
     * whole file rather than 206 with the slice asked for, and a chunk loop
     * would then write the opening of the file into the middle of the output
     * and commit something the right length and unplayable.
     *
     * The source's own headers travel with the request — see
     * [SourceStream.headers][com.spacemusic.data.sources.SourceStream.headers]
     * — because they are whatever that server binds its links to.
     *
     * @param onProgress called as bytes land, with the running total and the
     *   stated length — or 0 for the length when the response stated none, as a
     *   transcoding server streaming a file it is still making cannot. The bytes
     *   and the speed are still worth showing; only a fraction is not.
     * @return how many bytes were written.
     */
    suspend fun fetchDirect(
        url: String,
        headers: Map<String, String>,
        sink: OutputStream,
        onProgress: (written: Long, total: Long) -> Unit,
    ): Long = withContext(Dispatchers.IO) {
        client.newCall(requestFor(url, headers)).awaitResponse().use { response ->
            response.requireOk()
            response.copyTo(sink, onProgress)
        }
    }

    private fun requestFor(url: String, headers: Map<String, String>): Request =
        Request.Builder().url(url)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .build()

    /** The server is there and has too much to do — see [retryDelayMs]. */
    internal class ServerBusyException(code: Int, val retryAfterMs: Long?) : IOException("Server busy (HTTP $code)")

    private fun Response.requireOk() {
        when (code) {
            in 200..299 -> return
            429, 503 -> throw ServerBusyException(code, header("Retry-After")?.toLongOrNull()?.times(1_000L))
            500, 502, 504 -> throw IOException("HTTP $code")
            else -> error("Download failed (HTTP $code)")
        }
    }

    private suspend fun Response.copyTo(
        sink: OutputStream,
        onProgress: (written: Long, total: Long) -> Unit,
    ): Long {
        val body = body ?: error("Download failed: empty response")
        val total = header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
        val source = body.byteStream()
        // The socket hands over a few kilobytes at a time; the file is written
        // in pieces worth a trip to it, which on shared storage is not a cheap one.
        val out = sink.buffered(WRITE_BYTES)
        val buffer = ByteArray(BUFFER_BYTES)
        var written = 0L

        while (true) {
            coroutineContext.ensureActive()
            // The pause the download surfaces offer lands here, between
            // writes: the socket stays open and the file continues where it
            // stopped, so resuming costs nothing already fetched.
            Downloads.awaitUnpaused()
            val read = source.read(buffer)
            if (read == -1) break
            out.write(buffer, 0, read)
            written += read
            onProgress(written, total ?: 0L)
        }
        out.flush()

        // A stated length that didn't all arrive is the one failure the
        // pending-row dance cannot catch on its own: nothing threw, so
        // committing would publish a file that looks whole and stops
        // halfway through the song.
        if (total != null && written < total) {
            throw IOException("Download stopped at ${written}B of $total")
        }
        if (written == 0L) error("Download failed: nothing was sent")
        Log.d(TAG, "fetched ${written}B directly")
        return written
    }

    /** A file being served, identified from its opening bytes and not read past them. */
    internal class Opened(val probe: Probe, private val response: Response) {
        /** Writes the whole file, the opening included. Once: the answer is used up. */
        suspend fun copyTo(sink: OutputStream, onProgress: (written: Long, total: Long) -> Unit): Long =
            withContext(Dispatchers.IO) { response.use { it.copyTo(sink, onProgress) } }

        fun close() = response.close()
    }

    /**
     * Ask for [url] and see what it is, keeping the answer open to be written
     * from. Null when it is nothing a download can keep; throws when the
     * server could not be reached or is busy.
     */
    internal suspend fun open(
        url: String,
        headers: Map<String, String>,
        statedCodec: String? = null,
    ): Opened? = withContext(Dispatchers.IO) {
        val response = client.newCall(requestFor(url, headers)).awaitResponse()
        var kept = false
        try {
            response.requireOk()
            val source = response.body?.source() ?: return@withContext null
            source.request(PROBE_BYTES.toLong())
            val head = source.peek().let { it.request(PROBE_BYTES.toLong()); it.readByteArray(minOf(it.buffer.size, PROBE_BYTES.toLong())) }
            val total = response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
            sniff(head, response.header("Content-Type").orEmpty(), statedCodec, total)
                ?.let { Opened(it, response) }
                .also { kept = it != null }
        } finally {
            if (!kept) response.close()
        }
    }

    /**
     * A container a source's file can be kept in, named for what its opening
     * bytes say rather than for what the source called it.
     *
     * The bytes are the only witness worth believing here. Sources label
     * loosely — `aac` for both raw ADTS and AAC-in-MP4, `flac` on an HLS
     * playlist, nothing at all on an extensionless URL — and a download has to
     * name the file before it is written. Filed under the wrong extension, a
     * file either won't open or opens as the wrong thing.
     *
     * AIFF is deliberately absent: the player has no extractor for it, so a
     * saved AIFF would be a download that can never be played back here.
     *
     * @param codec the codec this container settles on its own, or null when
     *   it can carry several and only the source's own word can say which.
     */
    internal enum class Container(val extension: String, val mimeType: String, val codec: String?) {
        FLAC("flac", "audio/flac", "flac"),
        WAV("wav", "audio/x-wav", "wav"),
        MP4("m4a", "audio/mp4", null),
        MP3("mp3", "audio/mpeg", "mp3"),
        ADTS("aac", "audio/aac", "aac"),
        OGG("ogg", "audio/ogg", null),
        WEBM("webm", "audio/webm", null),
    }

    /** What [probe] found at the end of a source's URL. */
    internal sealed interface Probe {
        /** Audio, in [container], [totalBytes] long when the server said. */
        data class File(val container: Container, val totalBytes: Long?) : Probe

        /** An index of the audio rather than the audio — HLS, or DASH when [dash]. */
        data class Manifest(val dash: Boolean) : Probe
    }

    /**
     * Read the opening of a source URL and say what is there, or null when it
     * is nothing a download can keep.
     *
     * Called on every candidate before it is allowed to win, not only on the
     * winner. Some backends label an HLS playlist as FLAC (the reference addon
     * serves one from an extensionless `/dash/{id}`), and fetched as a file
     * that is a tiny `.flac` no player can open, reported as a success. A
     * candidate that cannot be kept also must not win only to be thrown away,
     * because that sends the download to YouTube past a copy that could have
     * been kept.
     *
     * @param statedCodec what the source called it, which only breaks the tie
     *   for an ID3-prefixed file. The bytes decide everything else.
     */
    internal suspend fun probe(
        url: String,
        headers: Map<String, String>,
        statedCodec: String? = null,
    ): Probe? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(url)
                .header("Range", "bytes=0-${PROBE_BYTES - 1}")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
            // Awaited rather than executed: this runs inside the download
            // lookup's race, which has a deadline to keep, and a blocking call
            // would hold that race open past it on a server that stalled.
            client.newCall(request).awaitResponse().use { response ->
                if (response.code !in 200..299) {
                    Log.w(TAG, "probe refused (HTTP ${response.code})")
                    return@use null
                }
                // A 206 states the whole length after the slash; a 200 is a
                // server that ignored the range and is sending all of it.
                val total = if (response.code == 206) {
                    response.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull()
                } else {
                    response.header("Content-Length")?.toLongOrNull()
                }?.takeIf { it > 0 }
                val source = response.body?.source() ?: return@use null
                source.request(PROBE_BYTES.toLong())
                val head = source.buffer.readByteArray(minOf(source.buffer.size, PROBE_BYTES.toLong()))
                sniff(head, response.header("Content-Type").orEmpty(), statedCodec, total)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "could not probe source file: ${it.message}")
        }.getOrNull()
    }

    /** [Call.execute], but given up on — and the call cancelled — when the coroutine is. */
    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }

    /** [probe]'s judgement, apart from the request so it can be tested on bytes alone. */
    internal fun sniff(head: ByteArray, contentType: String, statedCodec: String?, totalBytes: Long?): Probe? {
        val type = contentType.lowercase()
        // Read byte for byte, so a UTF-8 byte-order mark arrives as its three
        // Latin-1 characters rather than as one.
        val text = String(head, Charsets.ISO_8859_1).removePrefix("ï»¿").trimStart()
        if ("mpegurl" in type || text.startsWith("#EXTM3U")) return Probe.Manifest(dash = false)
        if ("dash+xml" in type || "<MPD" in text) return Probe.Manifest(dash = true)
        return containerOf(head, statedCodec)?.let { Probe.File(it, totalBytes) }
    }

    private fun containerOf(head: ByteArray, statedCodec: String?): Container? {
        fun at(offset: Int, ascii: String) = head.size >= offset + ascii.length &&
            ascii.indices.all { head[offset + it] == ascii[it].code.toByte() }
        return when {
            at(0, "fLaC") -> Container.FLAC
            at(0, "RIFF") && at(8, "WAVE") -> Container.WAV
            at(4, "ftyp") -> Container.MP4
            at(0, "OggS") -> Container.OGG
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> Container.WEBM
            // An ID3 tag can run to megabytes of artwork, so what follows it is
            // usually out of reach. MP3 is what nearly always sits behind one;
            // a source that said AAC gets the benefit of the doubt.
            at(0, "ID3") -> if (statedCodec.equals("aac", ignoreCase = true)) Container.ADTS else Container.MP3
            head.size >= 2 && head[0] == 0xFF.toByte() -> {
                val second = head[1].toInt() and 0xFF
                when {
                    // ADTS: twelve sync bits, then layer bits that are always zero.
                    second and 0xF6 == 0xF0 -> Container.ADTS
                    // MPEG audio: eleven sync bits and a layer that isn't the reserved zero.
                    second and 0xE0 == 0xE0 && second and 0x06 != 0 -> Container.MP3
                    else -> null
                }
            }
            else -> null
        }
    }

    /** Enough to see past an XML prolog to an `<MPD`, and far more than any magic number needs. */
    private const val PROBE_BYTES = 512

}
