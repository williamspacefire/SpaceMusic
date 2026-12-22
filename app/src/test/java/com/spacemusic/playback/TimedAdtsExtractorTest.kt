package com.spacemusic.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A transcode that does not say how long it is, told by the track it is of. */
class TimedAdtsExtractorTest {

    /** Three frames, 20ms apart, and nothing said of the length. */
    private class Pipe : Extractor {
        private lateinit var track: TrackOutput
        private lateinit var output: ExtractorOutput
        private var frame = 0

        override fun sniff(input: ExtractorInput) = true
        override fun init(output: ExtractorOutput) {
            this.output = output
            track = output.track(0, C.TRACK_TYPE_AUDIO)
            output.endTracks()
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            if (frame == 0) output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
            if (frame == 3) return Extractor.RESULT_END_OF_INPUT
            track.sampleMetadata(frame++ * 20_000L, C.BUFFER_FLAG_KEY_FRAME, 1, 0, null)
            return Extractor.RESULT_CONTINUE
        }

        override fun seek(position: Long, timeUs: Long) = Unit
        override fun release() = Unit
    }

    private class Heard : ExtractorOutput, TrackOutput {
        val maps = ArrayList<SeekMap>()
        val samples = ArrayList<Long>()
        override fun track(id: Int, type: Int): TrackOutput = this
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { maps += seekMap }
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = length
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = Unit
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples += timeUs
        }
    }

    @Test
    fun `the track's length stands in until the stream has shown its own`() {
        val heard = Heard()
        val extractor = TimedAdtsExtractor(Pipe(), durationUs = 1_000_000L)
        extractor.init(heard)
        val input = DefaultExtractorInput(DataReader { _, _, _ -> C.RESULT_END_OF_INPUT }, 0L, C.LENGTH_UNSET.toLong())
        while (extractor.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
        extractor.read(input, PositionHolder())

        assertEquals(listOf(0L, 20_000L, 40_000L), heard.samples)
        // Known from the first read, which is what lets a dropped connection
        // resume; corrected once, at the end.
        assertEquals(listOf(1_000_000L, 60_000L), heard.maps.map { it.durationUs })
        assertFalse(heard.maps.any { it.isSeekable })
    }
}
