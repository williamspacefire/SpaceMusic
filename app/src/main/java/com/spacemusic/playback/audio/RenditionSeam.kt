package com.spacemusic.playback.audio

import androidx.media3.common.C
import androidx.media3.common.util.Util
import com.spacemusic.data.TrackLog
import com.spacemusic.data.settings.AudioQuality
import com.spacemusic.playback.RenditionHandover
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Where the two renditions of a handed-over track meet, cut to the sample.
 *
 * The continuation cannot begin where the old rendition ended. Compressed audio
 * only comes in whole frames — 23 ms of an AAC, 93 ms of a FLAC — so it lands on
 * a frame boundary near there, and the two renditions do not even count from the
 * same place: an AAC carries its encoder's run-in, a FLAC carries none. Taken as
 * it lands, the song repeats or loses tens of milliseconds, which is heard as a
 * catch right at the change of quality.
 *
 * So the continuation is landed a frame and more *before* the old rendition
 * stops (see `SpliceSampleStream`), and the seam is cut here instead, where both
 * of them are PCM. The last [TAIL_US] the old rendition played are remembered,
 * the continuation is held back until it has overlapped them, and the point at
 * which its waveform lines up with that tail is found by correlation — which
 * needs to know nothing about either encoder's delay. Everything the
 * continuation holds before that point has played already, and is dropped.
 *
 * Lives on the playback thread, like the sink that owns it.
 */
internal class RenditionSeam(
    /** The handover whose two renditions meet here. */
    val flip: RenditionHandover,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val encoding: PcmEncoding,
) {
    enum class Stage {
        /** The old rendition is still playing; only its tail is being kept. */
        LISTEN,

        /** The continuation has arrived and is being held until the seam can be cut. */
        HOLD,

        /** The seam is cut; what is left of the continuation is being played. */
        EMIT,
    }

    var stage: Stage = Stage.LISTEN
        private set

    private val tailFrames = framesOf(TAIL_US)
    private val tail = FloatArray(tailFrames * channelCount)

    /** How much of [tail] is held, oldest first; [tailFrames] once the song has played that far. */
    private var tailCount = 0

    private var stash = ByteArray(INITIAL_STASH_BYTES)
    private var stashBytes = 0

    /**
     * Where the held PCM runs out, by its own timestamps — what the next
     * buffer of the continuation is expected to carry. What arrives far from
     * it is another stream entirely, and the hold is given up.
     */
    private var holdNextUs = C.TIME_UNSET

    /** The tail remembered so far, to carry across a reset of the sink that owns this seam. */
    internal class Tail(
        internal val sampleRate: Int,
        internal val channelCount: Int,
        internal val frames: Int,
        internal val samples: FloatArray,
    )

    /** The tail as it stands, or null while the old rendition has played too little of it. */
    internal fun captureTail(): Tail? =
        if (stage == Stage.LISTEN && tailCount > 0) {
            Tail(sampleRate, channelCount, tailCount, tail.copyOf(tailCount * channelCount))
        } else {
            null
        }

    /** Takes a tail remembered before the sink this seam belongs to was reset. */
    internal fun restoreTail(saved: Tail) {
        if (stage != Stage.LISTEN) return
        if (saved.sampleRate != sampleRate || saved.channelCount != channelCount) return
        val frames = min(saved.frames, tailFrames)
        System.arraycopy(saved.samples, 0, tail, 0, frames * channelCount)
        tailCount = frames
    }

    /** What is left of the continuation once the seam is cut; [restTimeUs] is where it begins. */
    var rest: ByteBuffer? = null
        private set
    var restTimeUs: Long = C.TIME_UNSET
        private set

    /** Takes a block of the old rendition, as decoded — before the chain shapes it. */
    fun remember(block: AudioBlock) {
        val frames = block.frameCount
        if (frames == 0) return
        val width = channelCount
        val take = min(frames, tailFrames)
        val keep = min(tailCount, tailFrames - take)
        if (keep != tailCount) {
            System.arraycopy(tail, (tailCount - keep) * width, tail, 0, keep * width)
        }
        System.arraycopy(block.samples, (frames - take) * width, tail, keep * width, take * width)
        tailCount = keep + take
    }

    /**
     * Whether the PCM starting at [presentationTimeUs] opens the continuation.
     *
     * Two things give it away, and either is enough. On a codec of its own the
     * renderer configures the sink for the continuation's period first
     * ([onNewCodec] — said by `PrecisionAudioSink.configure`). On a codec the
     * old rendition was already using nothing is configured, and the clock
     * turns back instead: the continuation deliberately starts short of where
     * the old stream stopped, at [lastEndUs].
     */
    /** Whether the stream after the old one has been announced for this seam. */
    @Volatile var armed = false
        private set

    /**
     * The sink's write count when this seam was born. A period boundary that
     * arrives before anything has been written past it is the track's own
     * beginning, not the handover's continuation, and must not arm the seam —
     * the flip is one-shot, and its cut would be spent on the song's own head.
     */
    @Volatile var birthWriteTick: Long = 0L

    /**
     * Announces the continuation: the sink hears the output stream change —
     * the renderer's word for a period boundary, which no timestamp can lie
     * about — and says so here. The next buffers are the continuation's,
     * whatever their timestamps look like: mid-queue they sit in the queue's
     * own timebase, nothing like the old rendition's.
     */
    fun arm() {
        armed = true
    }

    fun follows(presentationTimeUs: Long, previousBufferUs: Long, onNewCodec: Boolean): Boolean {
        if (armed || onNewCodec) return true
        // On a codec the old rendition already used nothing is configured and
        // the clock turning back says it instead: the previous buffer of the
        // old stream began further into the song than this one does. Compared
        // against the buffer's BEGIN, not its end — the end is a buffer's
        // length ahead of every beginning, and would call every one of them a
        // jump. Only ever believed between successive buffers of one stream:
        // the one comparison a timestamp can carry across a period boundary
        // is none.
        return previousBufferUs != C.TIME_UNSET && presentationTimeUs + JUMP_US < previousBufferUs
    }

    /**
     * Where the old rendition's written PCM stopped, in the sink's timeline —
     * captured when the hold began. The cut reads the song on from here, in
     * this timeline, whatever clock the continuation's own timestamps carry.
     */
    @Volatile var continueFromUs: Long = C.TIME_UNSET
        private set

    /** The continuation starts with the next buffer. */
    fun hold(continueFromUs: Long) {
        check(stage == Stage.LISTEN) { "seam is $stage" }
        stashBytes = 0
        holdNextUs = C.TIME_UNSET
        this.continueFromUs = continueFromUs
        stage = Stage.HOLD
    }

    /**
     * Whether [presentationTimeUs] is a buffer of the stream being held — a
     * step on from the last one, not a different song the queue has moved to.
     */
    fun accepts(presentationTimeUs: Long): Boolean =
        holdNextUs == C.TIME_UNSET || abs(presentationTimeUs - holdNextUs) <= STREAM_GAP_US

    /** Takes the whole of a buffer of the continuation's PCM. */
    fun take(buffer: ByteBuffer, presentationTimeUs: Long) {
        val bytes = buffer.remaining()
        if (stashBytes + bytes > stash.size) {
            stash = stash.copyOf(maxOf(stashBytes + bytes, stash.size * 2))
        }
        val before = stashBytes
        buffer.get(stash, stashBytes, bytes)
        stashBytes += bytes
        val frames = (stashBytes - before) / encoding.bytesPerFrame(channelCount)
        holdNextUs = presentationTimeUs + Util.sampleCountToDurationUs(frames.toLong(), sampleRate)
    }

    /**
     * Whether the continuation has overlapped the tail by more than the seam
     * can be away from where the timestamps put it. Held any longer it would
     * only be holding audio for the sake of it.
     */
    fun enough(): Boolean = frames() >= expected() + framesOf(WINDOW_US) + tailFrames + 1

    /**
     * Cuts the seam. From here on the continuation is [rest].
     *
     * Only ever answers the hold: the stream ending before the continuation
     * arrived (the end-of-stream drain) reaches here while the hold is still
     * on, but so does every end-of-stream call after the cut, and re-cutting
     * would rewind [rest] and replay the frames at the seam.
     */
    /**
     * Cuts the seam. From here on the continuation is [rest], and it reads on
     * from [continueAtUs] — where the old rendition's written PCM stopped, in
     * the sink's own timeline. The rest is stamped from there, so the stream
     * the delegate hears never jumps: whatever timebase the continuation's
     * own timestamps carry, this song keeps one.
     */
    fun cut(continueAtUs: Long) {
        if (stage != Stage.HOLD) return
        val held = frames()
        val clocks = expected()
        var at = min(clocks, held)
        var match: Pair<Match, Int>? = null
        if (tailCount > 0 && held > 0) {
            match = findTail(held)
            match?.let { (found, _) -> at = found.at }
        }
        val bytes = encoding.bytesPerFrame(channelCount)
        rest = ByteBuffer.wrap(stash, at * bytes, stashBytes - at * bytes)
            .slice()
            .order(ByteOrder.LITTLE_ENDIAN)
        restTimeUs = continueAtUs
        stage = Stage.EMIT

        val back = "${clocks * 1_000L / sampleRate}ms"
        val tailRms = kotlin.math.sqrt(tail.take(tailCount * channelCount)
            .fold(0.0) { sum, v -> sum + v.toDouble() * v } / (tailCount * channelCount).coerceAtLeast(1))
        val verdict = match?.let { (found, compared) ->
            "its waveform lines up with the old one ${compared} frames in (the clocks said $clocks) — " +
                "${at} of $held frames kept back, match ${"%.2f".format(found.confidence)}"
        } ?: "nothing in it lines up with the old one — kept back to frame $at, where the clocks put the seam " +
            "(tail $tailCount frames, rms ${"%.3f".format(tailRms)}, held $held, seam ${Integer.toHexString(System.identityHashCode(this))})"
        TrackLog.d(
            "SpaceMusic",
            "rendition splice: the ${flip.to.name} stream landed $back before the ${flip.from.name} stream ended; $verdict",
            about = flip.newUri.toString(),
        )
    }

    private fun frames(): Int = stashBytes / encoding.bytesPerFrame(channelCount)

    /**
     * The frame of the continuation at which the old rendition stopped, by the
     * two streams' own clocks — where the seam would be if every encoder
     * counted from the same sample.
     */
    private fun expected(): Int {
        val landed = framesOf(flip.landingShortUs.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(1L) ?: 1L)
        return (landed + runInOf(flip.to) - runInOf(flip.from)).coerceAtLeast(1)
    }

    /**
     * The silence a rendition's stream begins with that its timestamps say
     * nothing of. An AAC encoder's first frame is its own run-in, and a bare
     * AAC stream has nowhere to state it, so everything in a transcode sounds
     * one frame later than it is labelled. Told where to expect the seam to
     * that precision, the search only has to confirm it — and in a held note,
     * where many places fit equally well, it is what picks the right one.
     */
    private fun runInOf(rendition: AudioQuality): Int =
        if (rendition == AudioQuality.LOSSLESS) 0 else AAC_RUN_IN_FRAMES

    /**
     * Where in the continuation the tail reappears, with how many frames of the
     * tail were compared — or null if nowhere believable. Only the stretch of
     * the continuation the tail can be found in is decoded for it.
     */
    private fun findTail(held: Int): Pair<Match, Int>? {
        val clocks = expected()
        val window = framesOf(WINDOW_US)
        // A short tail — the handover began a moment before the seam — cannot
        // reach back past the continuation's first frame; only as much of it as
        // can is compared.
        val compared = min(tailCount, clocks + window)
        if (compared <= 0) return null
        // Every lag within [window] of where the clocks put the tail, as the
        // continuation's own frame index.
        val firstLag = (clocks - compared - window).coerceAtLeast(0)
        val lastLag = min(held - compared, clocks - compared + window)
        if (lastLag < firstLag) return null

        val bytes = encoding.bytesPerFrame(channelCount)
        val count = lastLag - firstLag + compared
        val decoded = AudioBlock(channelCount = channelCount, capacityFrames = count)
        PcmBoundary.decode(
            inputBuffer = ByteBuffer.wrap(stash, firstLag * bytes, count * bytes)
                .slice()
                .order(ByteOrder.LITTLE_ENDIAN),
            encoding = encoding,
            destinationBlock = decoded,
            maxFrames = count,
        )
        val found = locate(
            tail = tail,
            tailFrom = tailCount - compared,
            fresh = decoded.samples,
            freshFrames = decoded.frameCount,
            freshFrom = firstLag,
            clocks = clocks,
            window = window,
            channels = channelCount,
        ) ?: return null
        return found to compared
    }

    private fun framesOf(us: Long): Int = Util.durationUsToSampleCount(us, sampleRate).toInt()

    /** A place the tail was found: [at] is an index into the continuation's PCM. */
    internal class Match(val at: Int, val confidence: Float)

    companion object {
        /**
         * How much of the old rendition's end is kept to find the continuation
         * by. A held note repeats itself every few milliseconds, and against a
         * tail of only a few of its periods the one before or after the right
         * one can look as good — the song then slips by a period, which is
         * heard. This is long enough for the note's decay to tell them apart,
         * and has to stay shorter than `RenditionSplice.SEAM_LOOKBACK_US` less
         * an encoder's run-in, or the tail begins before what was landed.
         */
        const val TAIL_US = 60_000L

        /**
         * How far either side of where the timestamps put it the true seam may
         * be — the run-in one encoder adds and the other leaves out. An MP3's
         * is ~25 ms; an AAC encoder primes about a frame and a half (~46 ms),
         * and both sides of a handover never share an encoder.
         */
        const val WINDOW_US = 120_000L

        /**
         * How far back the continuation's PCM must turn the clock to be taken
         * for it when no codec was configured for it. A frame and a look-back
         * before the old stream's end — `RenditionSplice.SEAM_LOOKBACK_US` —
         * is always further than this.
         */
        const val JUMP_US = 20_000L

        /** Below this a waveform match is not one. */
        const val MIN_CONFIDENCE = 0.5f

        /**
         * How far a held stream's next buffer may stray from where the held
         * frames run out and still be its. Far more than any frame, and far
         * less than the distance to another song's timeline.
         */
        const val STREAM_GAP_US = 1_000_000L

        /**
         * How much a candidate loses per window of distance from where the
         * timestamps put the seam. Music repeats itself; of two stretches that
         * both line up with the tail, the one the clocks agreed on is the right
         * one unless the other is a markedly better match.
         */
        private const val NEAR_BIAS = 0.1f

        /** One AAC frame. */
        internal const val AAC_RUN_IN_FRAMES = 1024

        /** How many frames the first pass of [continuation] takes for one. */
        private const val COARSE = 4

        /** A tail thinned to fewer frames than this says too little to search by. */
        private const val MIN_COARSE_FRAMES = 64

        private const val INITIAL_STASH_BYTES = 64 * 1024

        /**
         * The frame of the continuation at which the track goes on from the old
         * rendition's tail, or null where nothing in it lines up with the tail
         * well enough to be believed.
         *
         * [tail] is the old rendition's end, interleaved, compared from frame
         * [tailFrom]; [fresh] is a run of the continuation's PCM, interleaved,
         * [freshFrames] long, its first frame being frame [freshFrom] of the
         * stream the frames are counted for. [clocks] is where the two streams'
         * clocks put the seam — the frame of that stream at which the old
         * rendition stopped — and the match is looked for within [window]
         * frames of that on either side. [Match.at] answers in the same frames
         * [clocks] is counted in, whatever [freshFrom] is.
         */
        internal fun locate(
            tail: FloatArray,
            tailFrom: Int,
            fresh: FloatArray,
            freshFrames: Int,
            freshFrom: Int,
            clocks: Int,
            window: Int,
            channels: Int,
        ): Match? {
            val compared = min(tail.size / channels - tailFrom, clocks + window)
            if (compared <= 0 || freshFrames <= 0) return null
            val found = continuation(
                tail = mono(tail, tailFrom, compared, channels),
                fresh = mono(fresh, 0, min(freshFrames, fresh.size / channels), channels),
                expectedLag = clocks - compared - freshFrom,
                window = window,
            ) ?: return null
            return Match(freshFrom + found.at, found.confidence)
        }

        /** [frames] frames from [fromFrame] of interleaved PCM, the first two channels averaged. */
        private fun mono(samples: FloatArray, fromFrame: Int, frames: Int, channels: Int): FloatArray {
            val out = FloatArray(frames)
            if (channels == 1) {
                System.arraycopy(samples, fromFrame, out, 0, frames)
                return out
            }
            for (i in 0 until frames) {
                val at = (fromFrame + i) * channels
                out[i] = (samples[at] + samples[at + 1]) * 0.5f
            }
            return out
        }

        /**
         * Where [fresh] goes on from [tail]: both mono, [tail] being the last
         * frames of one rendition and [fresh] a stretch of the continuation
         * that runs past where the tail should reappear. The answer is an index
         * into [fresh] — the first frame after the last one of [tail] — or null
         * when no stretch of [fresh] lines up with [tail] well enough to be
         * believed, which is also the case for a tail of silence.
         *
         * Every lag within [window] of [expectedLag] — the lag the streams'
         * clocks put the tail at, counted into [fresh] — is considered: first at
         * a fraction of the sample rate, which finds the place at a fraction of
         * the cost, and then sample by sample around it. This runs on the
         * playback thread, with what is already in the output to work against.
         */
        internal fun continuation(
            tail: FloatArray,
            fresh: FloatArray,
            expectedLag: Int,
            window: Int,
        ): Match? {
            if (tail.size >= COARSE * MIN_COARSE_FRAMES && window > COARSE * 4) {
                val coarse = search(
                    tail = thinned(tail),
                    fresh = thinned(fresh),
                    expectedLag = expectedLag / COARSE,
                    firstLag = (expectedLag - window) / COARSE,
                    finalLag = (expectedLag + window) / COARSE,
                    bias = NEAR_BIAS * COARSE / window,
                )
                if (coarse != null) {
                    val near = (coarse.at - tail.size / COARSE) * COARSE
                    search(
                        tail, fresh, expectedLag,
                        firstLag = maxOf(expectedLag - window, near - COARSE * 2),
                        finalLag = min(expectedLag + window, near + COARSE * 2),
                        bias = NEAR_BIAS / window,
                    )?.let { return it }
                }
            }
            return search(tail, fresh, expectedLag, expectedLag - window, expectedLag + window, NEAR_BIAS / window)
        }

        /** [samples] at one [COARSE]th of the rate, each frame the mean of those it stands for. */
        private fun thinned(samples: FloatArray): FloatArray = FloatArray(samples.size / COARSE) { i ->
            var sum = 0f
            for (j in 0 until COARSE) sum += samples[i * COARSE + j]
            sum / COARSE
        }

        private fun search(
            tail: FloatArray,
            fresh: FloatArray,
            expectedLag: Int,
            firstLag: Int,
            finalLag: Int,
            bias: Float,
        ): Match? {
            val compared = tail.size
            val finalLag = min(finalLag, fresh.size - compared)
            val firstLag = firstLag.coerceAtLeast(0)
            if (compared == 0 || firstLag > finalLag) return null

            var tailEnergy = 0.0
            for (sample in tail) tailEnergy += sample.toDouble() * sample
            if (tailEnergy == 0.0) return null

            // The energy of every stretch of [fresh] the length of the tail, from running sums.
            val energy = DoubleArray(finalLag + compared + 1)
            for (i in 0 until finalLag + compared) energy[i + 1] = energy[i] + fresh[i].toDouble() * fresh[i]

            var best: Match? = null
            var bestScore = 0f
            for (lag in firstLag..finalLag) {
                var dot = 0.0
                var at = lag
                for (i in 0 until compared) {
                    dot += tail[i].toDouble() * fresh[at]
                    at++
                }
                val stretch = energy[lag + compared] - energy[lag]
                if (stretch <= 0.0) continue
                val agreement = (dot / sqrt(tailEnergy * stretch)).toFloat()
                if (agreement < MIN_CONFIDENCE) continue
                val score = agreement - abs(lag - expectedLag) * bias
                if (score > bestScore) {
                    bestScore = score
                    best = Match(lag + compared, agreement)
                }
            }
            return best
        }
    }
}
