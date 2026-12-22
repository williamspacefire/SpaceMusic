package com.spacemusic.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.AdtsExtractor

/**
 * The server's AAC transcodes, given the length they do not state.
 *
 * A transcode is a bare run of AAC frames off a pipe: no length in the
 * response, no duration in the file. Media3 takes a stream like that for a
 * live one, and when its connection drops it does not resume it — it waits for
 * the buffer to run dry and starts again from the first byte. On mobile data
 * a dropped connection is an ordinary event, and that is the song jumping
 * back. The track's length is known, it rides the playback URI, and with it
 * stated a dropped connection picks up at the byte it stopped at.
 *
 * The length in the URI is in whole seconds, so it is corrected to the last
 * frame's own end once the stream has been read through.
 */
@UnstableApi
internal class TimedAdtsExtractor(
    private val inner: Extractor,
    private val durationUs: Long,
) : Extractor by inner {
    private var output: ExtractorOutput? = null
    private var lastUs = C.TIME_UNSET
    private var frameUs = 0L
    private var ended = false

    override fun init(output: ExtractorOutput) {
        this.output = output
        inner.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val real = output.track(id, type)
                return if (type == C.TRACK_TYPE_AUDIO) Watched(real) else real
            }

            override fun endTracks() = output.endTracks()

            override fun seekMap(seekMap: SeekMap) =
                output.seekMap(if (seekMap.durationUs == C.TIME_UNSET) SeekMap.Unseekable(durationUs) else seekMap)
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val result = inner.read(input, seekPosition)
        if (result == Extractor.RESULT_END_OF_INPUT && !ended && lastUs != C.TIME_UNSET) {
            ended = true
            output?.seekMap(SeekMap.Unseekable(lastUs + frameUs))
        }
        return result
    }

    // Java's default methods are not part of what `by` hands over.
    override fun getSniffFailureDetails() = inner.sniffFailureDetails

    override fun getUnderlyingImplementation(): Extractor = inner.underlyingImplementation

    private inner class Watched(private val real: TrackOutput) : TrackOutput by real {
        override fun durationUs(durationUs: Long) = real.durationUs(durationUs)

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (lastUs != C.TIME_UNSET && timeUs > lastUs) frameUs = timeUs - lastUs
            lastUs = timeUs
            real.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }

    /** [delegate]'s extractors, with the AAC one timed where the URI says how long the track is. */
    class Factory(private val delegate: ExtractorsFactory) : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> = delegate.createExtractors()

        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
            val extractors = delegate.createExtractors(uri, responseHeaders)
            if (uri.authority != "source") return extractors
            val seconds = uri.getQueryParameter("d")?.toLongOrNull()?.takeIf { it > 0 } ?: return extractors
            val leftUs = seconds * C.MICROS_PER_SECOND - streamOffsetUs(uri)
            if (leftUs <= 0L) return extractors
            return Array(extractors.size) { i ->
                extractors[i].let { if (it is AdtsExtractor) TimedAdtsExtractor(it, leftUs) else it }
            }
        }
    }
}
