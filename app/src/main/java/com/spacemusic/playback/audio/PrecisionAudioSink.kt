package com.spacemusic.playback.audio

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.spacemusic.BuildConfig
import com.spacemusic.playback.AudioOutputStatus
import com.spacemusic.playback.RenditionHandover
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Precision audio sink intercepting decoder PCM buffers before Media3's internal
 * processing pipeline can bypass SpaceMusic's custom DSP chain.
 *
 * Architecture:
 * - In Precision Mode (for all supported linear PCM sources):
 *   decoder PCM -> PcmBoundary.decode -> AudioBlock (Float32) -> DspChain (Spatial -> EQ -> Transition)
 *   -> PcmBoundary.encode -> delegate [DefaultAudioSink].
 *   Internal DSP precision and AudioTrack output precision are independent:
 *   - Float-capable route ([enableFloatOutput] is true and the delegate opens float natively):
 *     encodes to Float32 PCM -> delegate [DefaultAudioSink] (configured for Float32).
 *   - PCM16-only route ([enableFloatOutput] is false or unsupported by route/hardware):
 *     encodes to PCM16 -> delegate [DefaultAudioSink] (configured for PCM16).
 *
 *   Downstream, custom processors are excluded from [DefaultAudioSink]'s internal processor chain,
 *   guaranteeing ZERO duplicate processing, while SilenceSkipping and Sonic processors remain functional.
 *
 * - At the seam of a network handover, where the track being played changes
 *   rendition mid-song: the decoded PCM of both renditions passes through here
 *   on its way to the delegate, so this is where the continuation is cut to
 *   the sample the old rendition stopped at — see [RenditionSeam]. The bit-perfect
 *   output ([com.spacemusic.playback.audio.bitperfect.BitPerfectRoutingSink]) takes
 *   its PCM from elsewhere, and a seam on it goes uncut.
 *
 * - In Fallback/Legacy Mode (for non-linear PCM sources — a passthrough or offload
 *   bitstream): decoder buffers pass straight through to [DefaultAudioSink]. Nothing
 *   here can process a compressed stream, and nothing here pretends to.
 *
 * ## Output encoding
 *
 * [DefaultAudioSink] has exactly two linear-PCM output encodings: float, and 16-bit.
 * Its `configure` puts `ToInt16PcmAudioProcessor` in the chain for every input
 * encoding whenever float output is off, and `ToFloatPcmAudioProcessor` when it is
 * on. There is no 24-bit or 32-bit AudioTrack path through it, so asking for one
 * gets a silent downconvert rather than what was asked for — which is why
 * [resolveTargetEncoding] only ever answers float or 16-bit, however high-res the
 * route claims to be.
 *
 * Float is checked with [AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY] rather than
 * `supportsFormat`, which is too weak to be a gate: with float output disabled,
 * `getFormatSupport` rewrites a float format to 16-bit and still answers
 * SUPPORTED_WITH_TRANSCODING, so `supportsFormat` says "yes" about a track it is
 * going to downconvert.
 *
 * Threading & Buffer Contract:
 * - Steady-state execution avoids heap allocations by reusing an audio-thread-owned [AudioBlock]
 *   and a native-order [outputByteBuffer].
 * - Partial delegate consumption is fully supported: when [delegate] returns false, the exact same
 *   [outputByteBuffer] instance is retained and drained on subsequent ticks before accepting new input.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PrecisionAudioSink(
    private val delegate: AudioSink,
    val dspChain: DspChain,
    private val enableFloatOutput: Boolean,
    private val preferredOutputEncodingProvider: ((Format) -> PcmEncoding?)? = null,
    /**
     * Whether this sink is the one the listener can currently hear.
     *
     * A crossfade keeps two players alive, each with its own sink, both writing
     * into the process-wide [AudioOutputStatus]. Without this the idle one wins
     * the race regularly — its `reset` publishes "not exact" over the audible
     * player's verdict, and its `configure` publishes the *next* track's format
     * as though it were the playing one. Telemetry is therefore the audible
     * sink's to write; the spare stays quiet.
     */
    private val isAudible: () -> Boolean = { true },
    /**
     * The handover in flight on the player this sink belongs to, while there is
     * one — its renditions meet at a [RenditionSeam] in this sink.
     */
    private val handover: () -> RenditionHandover? = { null },
) : ForwardingAudioSink(delegate) {

    /** Whether the precision Float32 DSP path is currently active for the configured format. */
    var isPrecisionActive: Boolean = false
        private set

    /** The PCM encoding format of the incoming decoder buffers when precision mode is active. */
    var inputPcmEncoding: PcmEncoding? = null
        private set

    /** The target PCM encoding format written to [delegate] when precision mode is active. */
    var targetOutputEncoding: PcmEncoding? = null
        private set

    /** The format passed to the most recent [configure] invocation. */
    var activeFormat: Format? = null
        private set

    private var processCounter: Long = 0L

    /** The rate and layout [targetOutputEncoding] was last chosen for. */
    private var activeOutputRate = 0
    private var activeOutputChannels = 0

    /** Sample rate of the configured format, for timestamping split sub-blocks. */
    private var configuredSampleRate: Int = 0

    private var audioBlock: AudioBlock = AudioBlock(
        channelCount = AudioBlock.DEFAULT_CHANNELS,
        capacityFrames = DEFAULT_CAPACITY_FRAMES,
    )

    private var outputByteBuffer: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    private var pendingPresentationTimeUs: Long = C.TIME_UNSET
    private var pendingAccessUnitCount: Int = 0

    /**
     * Frames already emitted from the decoder buffer currently being drained,
     * and the timestamp that identifies it.
     *
     * Kept across calls rather than per call because backpressure splits one
     * buffer over several: when the delegate refuses a sub-block, the renderer
     * hands the same partially-consumed buffer back with its *original*
     * presentation time, and a per-call counter would restart at zero and
     * re-issue a timestamp already used.
     */
    private var timestampedInputTimeUs: Long = C.TIME_UNSET
    private var framesEmittedForInput: Long = 0L

    /**
     * Whether audio has flowed since the last flush — which is what tells a
     * gapless track boundary apart from a skip. Both reach [setOutputStreamOffsetUs],
     * but only a boundary arrives mid-stream, and only there is the chain's
     * "next track" the one actually starting.
     */
    private var streaming = false

    /**
     * End of the last block the DSP chain processed, in the renderer's
     * timebase — the same one [getCurrentPositionUs] answers in, so the gap
     * between the two is how far ahead of the speaker the chain is running.
     */
    private var processedEndUs: Long = C.TIME_UNSET

    /** The seam of the handover this sink is following — see [seamFollowing]. */
    private var seam: RenditionSeam? = null

    /** Whether [configure] last spoke for the continuation's period; said once. */
    private var continuationArrived = false

    /** A seam's tail, kept across a [reset] so the cut can still be made after one. */
    private var savedTail: RenditionSeam.Tail? = null

    /**
     * The last frames this sink wrote, as decoded. A seam born at any moment
     * inherits them: the tail it wants is the old rendition's end, and the
     * sink may write nothing between the handover arming and the continuation
     * landing — a decoder holds its output whole — so the tail cannot wait
     * inside the seam to be filled.
     */
    private var tailRing: FloatArray = FloatArray(0)
    private var tailRingCount = 0
    private var tailRingRate = 0
    private var tailRingChannels = 0
    private val tailRingFrames: Int
        get() = Util.durationUsToSampleCount(RenditionSeam.TAIL_US, tailRingRate).toInt()
            .coerceAtLeast(1)

    /** Counts the blocks this sink has written; a seam records it at birth. */
    private var writeTick: Long = 0L

    /**
     * The handovers this sink has already seamed. A handover's cut happens
     * once; everything its streams feed after that is the continuation itself,
     * which must flow untouched — a second seam would compare the song
     * against itself and cut it a second time every time its timeline was
     * republished.
     */
    private val seamedFlips = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RenditionHandover, Boolean>())

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val format = audioSinkConfig.format
        activeFormat = format

        if (shouldActivatePrecision(format)) {
            val encoding = mapToPcmEncoding(format.pcmEncoding)
            if (encoding != null) {
                val sampleRate = format.sampleRate
                val channelCount = format.channelCount

                // The chain keeps its filters' memory while the layout is the same. A
                // stream arriving in an unchanged PCM shape carries the same sound
                // on — the other rendition of the track at a handover's seam, or
                // the next track played gaplessly — and reconfiguring the stages
                // there zeroes them mid-signal: the equaliser restarts, the
                // spatial stage's delay line is wiped. That is a cut in the audio.
                val sameLayout = isPrecisionActive && configuredSampleRate == sampleRate &&
                    audioBlock.channelCount == channelCount && inputPcmEncoding == encoding
                if (!sameLayout && seam != null) {
                    com.spacemusic.data.TrackLog.d(
                        "SpaceMusic",
                        "rendition splice: a seam was dropped by a reconfigure in sink " +
                            "${Integer.toHexString(System.identityHashCode(this))}",
                    )
                }
                if (!sameLayout) {
                    // 1. Configure the Float32 DSP chain
                    dspChain.configure(sampleRate, channelCount)

                    // 2. Ensure internal buffers are sized for max frames and channel count
                    ensureBuffers(channelCount)
                    // A seam is followed by comparing decoded audio, and across a
                    // change of layout there is nothing to compare.
                    seam = null
                }
                configuredSampleRate = sampleRate

                // 3. Determine target output encoding
                val floatFormat = format.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                    .build()
                val pcm16Format = format.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_16BIT)
                    .build()

                // A handover's continuation goes on in the encoding the old
                // rendition was being written in. A 24-bit file and the 16-bit
                // transcode that follows it would each be given their own,
                // and moving between them reopens the output: a gap, in the
                // one place there must not be one.
                val targetEncoding = targetOutputEncoding
                    ?.takeIf {
                        isPrecisionActive && activeOutputRate == sampleRate &&
                            activeOutputChannels == channelCount && isContinuation(audioSinkConfig)
                    }
                    ?: resolveTargetEncoding(
                        preferred = preferredOutputEncodingProvider?.invoke(format),
                        floatFormat = floatFormat,
                    )
                activeOutputRate = sampleRate
                activeOutputChannels = channelCount

                // 4. Configure delegate DefaultAudioSink
                val delegateFormat = format.buildUpon()
                    .setPcmEncoding(targetEncoding.toMedia3PcmEncoding())
                    .build()

                val delegateConfig = AudioSink.AudioSinkConfig.Builder(delegateFormat)
                    .setPreferredBufferSizeOverride(audioSinkConfig.preferredBufferSizeOverride)
                    .setOutputChannelMapping(audioSinkConfig.outputChannelMapping)
                    .setTimeline(audioSinkConfig.timeline)
                    .setMediaPeriodId(audioSinkConfig.mediaPeriodId)
                    .build()

                try {
                    delegate.configure(delegateConfig)
                    inputPcmEncoding = encoding
                    targetOutputEncoding = targetEncoding
                    isPrecisionActive = true
                    continuationArrived = speaksForContinuation(audioSinkConfig)
                    publishTelemetry(encoding, targetEncoding)
                    logConfig(
                        precisionActive = true,
                        inputEncoding = encoding.name,
                        sampleRate = sampleRate,
                        channelCount = channelCount,
                        targetOutputEncoding = targetEncoding.name,
                        enableFloatOutput = enableFloatOutput,
                        delegateEncoding = delegateFormat.pcmEncoding,
                    )
                    return
                } catch (e: Exception) {
                    // If the Float32 delegate config failed, try PCM16 before aborting precision
                    if (targetEncoding != PcmEncoding.PCM_16BIT) {
                        try {
                            val fallbackPcm16Config = AudioSink.AudioSinkConfig.Builder(pcm16Format)
                                .setPreferredBufferSizeOverride(audioSinkConfig.preferredBufferSizeOverride)
                                .setOutputChannelMapping(audioSinkConfig.outputChannelMapping)
                                .setTimeline(audioSinkConfig.timeline)
                                .setMediaPeriodId(audioSinkConfig.mediaPeriodId)
                                .build()
                            delegate.configure(fallbackPcm16Config)
                            inputPcmEncoding = encoding
                            targetOutputEncoding = PcmEncoding.PCM_16BIT
                            isPrecisionActive = true
                            continuationArrived = speaksForContinuation(audioSinkConfig)
                            publishTelemetry(encoding, PcmEncoding.PCM_16BIT)
                            logConfig(
                                precisionActive = true,
                                inputEncoding = encoding.name,
                                sampleRate = sampleRate,
                                channelCount = channelCount,
                                targetOutputEncoding = PcmEncoding.PCM_16BIT.name,
                                enableFloatOutput = enableFloatOutput,
                                delegateEncoding = pcm16Format.pcmEncoding,
                            )
                            return
                        } catch (e2: Exception) {
                            // Delegate configuration failed completely; fall back safely
                        }
                    }
                    isPrecisionActive = false
                    inputPcmEncoding = null
                    targetOutputEncoding = null
                    seam = null
                }
            }
        }

        // Fallback / legacy mode: forward configuration unchanged. A passthrough
        // or offload bitstream reaches here, in which case nothing of ours is
        // altering samples — but nothing of ours can vouch for them either, and
        // no DSP stage can run on a stream that was never decoded to PCM.
        isPrecisionActive = false
        inputPcmEncoding = null
        targetOutputEncoding = null
        configuredSampleRate = 0
        if (isAudible()) {
            AudioOutputStatus.publishOutputExactness(
                exact = false,
                detail = "${encodingLabel(format.pcmEncoding)} is not linear PCM",
            )
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = null,
                dspFormat = "Legacy PCM",
                dspAvailable = false,
            )
        }
        delegate.configure(audioSinkConfig)
        logConfig(
            precisionActive = false,
            inputEncoding = format.pcmEncoding.toString(),
            sampleRate = format.sampleRate,
            channelCount = format.channelCount,
            targetOutputEncoding = "NONE",
            enableFloatOutput = enableFloatOutput,
            delegateEncoding = format.pcmEncoding,
        )
    }

    override fun handleBuffer(
        inputBuffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (!isPrecisionActive) {
            return delegate.handleBuffer(inputBuffer, presentationTimeUs, encodedAccessUnitCount)
        }

        val inEncoding = inputPcmEncoding ?: return delegate.handleBuffer(
            inputBuffer,
            presentationTimeUs,
            encodedAccessUnitCount,
        )
        val outEncoding = targetOutputEncoding ?: return delegate.handleBuffer(
            inputBuffer,
            presentationTimeUs,
            encodedAccessUnitCount,
        )

        val channelCount = audioBlock.channelCount
        val bytesPerFrame = inEncoding.bytesPerFrame(channelCount)
        if (bytesPerFrame <= 0) return true
        streaming = true

        // 1. Drain pending output from previous cycle if delegate had backpressure
        if (outputByteBuffer.hasRemaining()) {
            val consumed = delegate.handleBuffer(
                outputByteBuffer,
                pendingPresentationTimeUs,
                pendingAccessUnitCount,
            )
            if (!consumed || outputByteBuffer.hasRemaining()) {
                // Delegate still busy; backpressure to renderer
                return false
            }
        }

        // 2. The continuation of a handed-over track — see [RenditionSeam]. It is held
        //    back until the sample it goes on from is found, and what is left of it
        //    after that goes through the chain like any other input.
        seamFollowing()?.let { held ->
            if (held.stage == RenditionSeam.Stage.LISTEN &&
                held.follows(presentationTimeUs, timestampedInputTimeUs, continuationArrived)
            ) {
                held.hold(processedEndUs)
            }
            if (held.stage == RenditionSeam.Stage.HOLD) {
                if (!held.accepts(presentationTimeUs)) {
                    // What is flowing now is not the stream that was held — the
                    // queue moved on, and what the seam kept belongs to neither
                    // rendition any more.
                    seam = null
                } else {
                    held.take(inputBuffer, presentationTimeUs)
                    if (!held.enough()) return true
                    held.cut(held.continueFromUs)
                    seamedFlips.add(held.flip)
                }
            }
            // What is left of the continuation goes out, and only a seam that
            // has given all of it up is done. A seam still listening, or one
            // holding the continuation while the cut is found, has to live
            // across calls: nulling it here would drop the tail the cut is
            // made by and re-hold the continuation from scratch on every
            // buffer — the glitch a handover used to carry.
            if (held.stage == RenditionSeam.Stage.EMIT) {
                held.rest?.let { rest ->
                    if (!through(rest, held.restTimeUs, 0, inEncoding, outEncoding)) return false
                }
                seam = null
            }
        }
        continuationArrived = false

        // 3. Process available input in blocks.
        //    A decoder buffer larger than the block capacity is split, and each
        //    sub-block carries its own timestamp: handing the delegate the same
        //    presentation time for every piece makes its expected-position check
        //    drift by one block each time, and past 200ms of accumulated drift it
        //    raises UnexpectedDiscontinuityException and resyncs the clock.
        through(inputBuffer, presentationTimeUs, encodedAccessUnitCount, inEncoding, outEncoding)

        // Drop any incomplete trailing frame bytes so we don't stall
        return !inputBuffer.hasRemaining() && !outputByteBuffer.hasRemaining()
    }

    /**
     * Runs [source] through the chain in blocks until it is spent or the delegate
     * refuses more of it. `false` for the latter, with the chain's output of it
     * — and what is left of [source] — still to be handed over.
     *
     * [encodedAccessUnitCount] describes the whole of the buffer [source] is a
     * piece of, and is reported once, on the first piece of it.
     */
    private fun through(
        source: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
        inEncoding: PcmEncoding,
        outEncoding: PcmEncoding,
    ): Boolean {
        val bytesPerFrame = inEncoding.bytesPerFrame(audioBlock.channelCount)
        if (presentationTimeUs != timestampedInputTimeUs) {
            timestampedInputTimeUs = presentationTimeUs
            framesEmittedForInput = 0L
        }
        while (source.remaining() >= bytesPerFrame) {
            val availableFrames = source.remaining() / bytesPerFrame
            if (availableFrames <= 0) break

            val framesToRead = minOf(availableFrames, audioBlock.capacityFrames)
            val decodedFrames = PcmBoundary.decode(
                inputBuffer = source,
                encoding = inEncoding,
                destinationBlock = audioBlock,
                maxFrames = framesToRead,
            )
            if (decodedFrames <= 0) break

            if (BuildConfig.DEBUG) {
                processCounter++
                if (processCounter == 1L || processCounter % 500L == 0L) {
                    try {
                        val count = processCounter
                        val active = isPrecisionActive
                        val inEnc = inEncoding.name
                        val outEnc = outEncoding.name
                        val frames = decodedFrames
                        Log.d(
                            TAG,
                            "handleBuffer() #$count precisionActive=$active inEnc=$inEnc outEnc=$outEnc frames=$frames",
                        )
                    } catch (_: Throwable) {
                    }
                }
            }

            // As decoded, before the chain shapes it: the sink keeps the end of
            // what it wrote, which is the tail a handover's seam cuts by.
            writeTick++
            keepTail(audioBlock)

            // Process normalized Float32 samples through custom DSP chain
            dspChain.process(audioBlock)

            // Encode processed samples to target PCM output buffer (Float32 or PCM16)
            outputByteBuffer.clear()
            PcmBoundary.encode(
                sourceBlock = audioBlock,
                encoding = outEncoding,
                outputBuffer = outputByteBuffer,
                dither = outEncoding == PcmEncoding.PCM_16BIT && inEncoding != PcmEncoding.PCM_16BIT,
            )
            outputByteBuffer.flip()

            val blockTimeUs = advanceTimestamp(presentationTimeUs, framesEmittedForInput)
            if (blockTimeUs != C.TIME_UNSET && configuredSampleRate > 0) {
                processedEndUs = blockTimeUs + Util.sampleCountToDurationUs(decodedFrames.toLong(), configuredSampleRate)
            }
            // The access-unit count describes the whole decoder buffer, so it is
            // reported once, on the first piece of it.
            val blockAccessUnits = if (framesEmittedForInput == 0L) encodedAccessUnitCount else 0
            pendingPresentationTimeUs = blockTimeUs
            pendingAccessUnitCount = blockAccessUnits
            framesEmittedForInput += decodedFrames

            val consumed = delegate.handleBuffer(
                outputByteBuffer,
                pendingPresentationTimeUs,
                blockAccessUnits,
            )

            if (!consumed || outputByteBuffer.hasRemaining()) {
                // Delegate could not accept all output frames in this cycle
                return false
            }
        }

        // Drop any incomplete trailing frame bytes so we don't stall
        if (source.remaining() in 1 until bytesPerFrame) {
            source.position(source.limit())
        }
        return true
    }

    /** [presentationTimeUs] moved on by [frames], or left alone when the rate is unknown. */
    private fun advanceTimestamp(presentationTimeUs: Long, frames: Long): Long {
        if (frames <= 0L || configuredSampleRate <= 0 || presentationTimeUs == C.TIME_UNSET) {
            return presentationTimeUs
        }
        return presentationTimeUs + Util.sampleCountToDurationUs(frames, configuredSampleRate)
    }

    /**
     * Called by the renderer as the output side moves onto the next stream —
     * after the outgoing track's last buffer, before the incoming one's first.
     * That is the one moment the DSP chain can switch per-track state on the
     * right sample, so a gapless boundary is passed on; a skip, which flushed
     * first, is not.
     */
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        if (streaming) dspChain.onStreamBoundary()
        // The renderer's word for a period boundary. A handover's continuation
        // is a period of its own: if a seam here is listening, what follows is
        // it, whatever its timestamps look like — they sit in the queue's
        // timebase, which for a track mid-queue is nothing like the old
        // rendition's. The seam works in frames and in this sink's own
        // timeline from here, and needs no more than the announcement.
        seam?.takeIf { it.stage == RenditionSeam.Stage.LISTEN }
            ?.takeIf { writeTick > it.birthWriteTick }
            ?.arm()
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    /**
     * Passed straight through, noting on the way how far the DSP chain is
     * running ahead of it — see
     * [com.spacemusic.playback.TransitionFilterProcessor.leadUs]. The
     * fader polls this on every clock tick, so the lead stays current for free.
     */
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val position = super.getCurrentPositionUs(sourceEnded)
        if (position == AudioSink.CURRENT_POSITION_NOT_SET) return position
        val processed = processedEndUs
        if (processed != C.TIME_UNSET) {
            dspChain.transition.leadUs = (processed - position).coerceAtLeast(0L)
        }
        return position
    }

    override fun flush() {
        processedEndUs = C.TIME_UNSET
        dspChain.transition.leadUs = 0L
        streaming = false
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        // What a seam was holding belongs where the renderer read it, not where
        // it reads now; it hands the song over again from there.
        if (seam != null) {
            com.spacemusic.data.TrackLog.d(
                "SpaceMusic",
                "rendition splice: a seam was flushed out of sink ${Integer.toHexString(System.identityHashCode(this))}",
            )
        }
        seam = null
        savedTail = null
        continuationArrived = false
        if (isPrecisionActive) {
            dspChain.flush()
        }
        delegate.flush()
    }

    override fun reset() {
        processedEndUs = C.TIME_UNSET
        dspChain.transition.leadUs = 0L
        streaming = false
        processCounter = 0L
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        // A reset between the two renditions of a handover — the codec being
        // rebuilt — must not lose the tail the cut is made by.
        seam?.let { held -> if (held.stage == RenditionSeam.Stage.LISTEN) savedTail = held.captureTail() }
        seam = null
        tailRingCount = 0
        writeTick = 0L
        continuationArrived = false
        if (isPrecisionActive) {
            dspChain.reset()
        }
        isPrecisionActive = false
        inputPcmEncoding = null
        targetOutputEncoding = null
        activeFormat = null
        configuredSampleRate = 0
        if (isAudible()) {
            AudioOutputStatus.publishOutputExactness(exact = false, detail = null)
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = null,
                dspFormat = "Float32",
                dspAvailable = true,
            )
        }
        delegate.reset()
    }

    override fun handleDiscontinuity() {
        delegate.handleDiscontinuity()
    }

    override fun playToEndOfStream() {
        if (isPrecisionActive) {
            // A continuation still waiting for its seam has no more coming behind
            // it: the seam is cut on what there is, and the rest goes out now —
            // as far as the delegate takes it this time.
            seam?.let { held ->
                if (held.stage == RenditionSeam.Stage.LISTEN) return@let
                if (held.stage == RenditionSeam.Stage.HOLD) {
                    held.cut(held.continueFromUs)
                    seamedFlips.add(held.flip)
                }
                val inEncoding = inputPcmEncoding
                val outEncoding = targetOutputEncoding
                if (inEncoding != null && outEncoding != null) {
                    through(held.rest ?: return@let, held.restTimeUs, 0, inEncoding, outEncoding)
                }
                if (held.rest?.hasRemaining() != true) seam = null
            }
            if (seam == null && outputByteBuffer.hasRemaining()) {
                delegate.handleBuffer(outputByteBuffer, pendingPresentationTimeUs, pendingAccessUnitCount)
            }
            // The delegate is told the stream is over only once the seam has let
            // everything it held through.
            if (seam != null) return
        }
        delegate.playToEndOfStream()
    }

    override fun isEnded(): Boolean {
        if (seam != null) return false
        if (isPrecisionActive && outputByteBuffer.hasRemaining()) {
            return false
        }
        return delegate.isEnded()
    }

    override fun hasPendingData(): Boolean {
        if (seam != null) return true
        if (isPrecisionActive && outputByteBuffer.hasRemaining()) {
            return true
        }
        return delegate.hasPendingData()
    }

    /**
     * The seam this sink is following, if the handover in flight has one for it.
     *
     * A seam that is holding or playing the continuation is carried through to
     * its end whatever the handover does meanwhile — what it holds is the only
     * copy of that stretch of the song.
     */
    /** Rolls [block]'s last frames into the ring the seams are born with. */
    private fun keepTail(block: AudioBlock) {
        if (block.frameCount == 0) return
        val channels = block.channelCount
        if (tailRingRate != configuredSampleRate || tailRingChannels != channels) {
            tailRingRate = configuredSampleRate
            tailRingChannels = channels
            tailRingCount = 0
            tailRing = FloatArray(tailRingFrames * channels)
        }
        val frames = minOf(block.frameCount, tailRingFrames)
        val width = channels
        val keep = minOf(tailRingCount, tailRingFrames - frames)
        if (keep != tailRingCount) {
            System.arraycopy(tailRing, (tailRingCount - keep) * width, tailRing, 0, keep * width)
        }
        System.arraycopy(
            block.samples,
            (block.frameCount - frames) * width,
            tailRing,
            keep * width,
            frames * width,
        )
        tailRingCount = keep + frames
    }

    private fun seamFollowing(): RenditionSeam? {
        seam?.let { held -> if (held.stage != RenditionSeam.Stage.LISTEN) return held }
        // A seam still listening outlives its handover: the moment it is needed
        // most — the continuation taking over — is the moment the handover is
        // retired (`onHandoverReached` lets go of it as the continuation becomes
        // current, which is its first buffers arriving here). What ends it is
        // staleness: the song playing on well past the seam without a hold means
        // the continuation went somewhere else, and the tail with it.
        // A listening seam lives while its handover does. Comparing it against
        // anything else ends in tears: the old rendition's end and the
        // continuation's progress are timestamps from two different timebases
        // — the queue offsets every period by where it sits, and a track
        // mid-queue is hundreds of seconds away from its own numbers. What
        // ends the seam is the handover going away, said by the factory; what
        // resolves it is the period boundary, armed on its word.
        seam?.let { held ->
            val live = handover()
            if (live == null || live !== held.flip) {
                seam = null
                continuationArrived = false
            } else {
                return held
            }
        }
        val flip = handover() ?: return null
        if (flip.reached || flip in seamedFlips) {
            seam = null
            return null
        }
        val encoding = inputPcmEncoding ?: return null
        return RenditionSeam(flip, configuredSampleRate, audioBlock.channelCount, encoding).also { created ->
            created.birthWriteTick = writeTick
            seam = created
            if (tailRingCount > 0 && tailRingRate == configuredSampleRate &&
                tailRingChannels == audioBlock.channelCount
            ) {
                created.restoreTail(
                    RenditionSeam.Tail(tailRingRate, tailRingChannels, tailRingCount, tailRing.copyOf()),
                )
            }
            savedTail?.let { created.restoreTail(it) }
            savedTail = null
            com.spacemusic.data.TrackLog.d(
                "SpaceMusic",
                "rendition splice: a seam opened in sink ${Integer.toHexString(System.identityHashCode(this))} " +
                    "for the ${flip.from.name} to ${flip.to.name} handover",
                about = flip.newUri.toString(),
            )
        }
    }


    /**
     * Whether [config] speaks for the continuation of the handover in flight —
     * the item the handover queued behind the one playing. The renderer configures
     * the sink for a period before handing over any of its PCM, so a continuation
     * decoding on a codec of its own is announced here; one on a shared codec is
     * recognised by its clock instead, see [RenditionSeam.follows].
     */
    private fun speaksForContinuation(config: AudioSink.AudioSinkConfig): Boolean =
        isContinuation(config, seamFollowing()?.flip)

    private fun isContinuation(config: AudioSink.AudioSinkConfig, flip: RenditionHandover? = handover()): Boolean {
        if (flip == null) return false
        val periodId = config.mediaPeriodId ?: return false
        val timeline = config.timeline
        return try {
            val period = timeline.getPeriodByUid(periodId.periodUid, Timeline.Period())
            val window = timeline.getWindow(period.windowIndex, Timeline.Window())
            window.mediaItem.localConfiguration?.uri?.toString() == flip.newUri.toString()
        } catch (_: Exception) {
            false
        }
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    /**
     * How well this sink can carry [format], which Media3 reads for more than a
     * yes/no: `MediaCodecAudioRenderer.getMediaFormat` asks about a PCM-float
     * format and requests float decoder output *only* when the answer is
     * [AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY].
     *
     * So answering SUPPORTED_DIRECTLY for float on a route that cannot open a
     * float track is not a harmless overstatement — it makes every decoder emit
     * float, including on the 16-bit speaker path. A 16-bit source then arrives
     * here as Float32 and is reported as converted-on-the-way-out, when in fact
     * the round trip through the float block recovers it exactly. The float
     * answer therefore tracks what [resolveTargetEncoding] will really do.
     */
    override fun getFormatSupport(format: Format): Int {
        if (shouldActivatePrecision(format)) {
            val pcm16Format = format.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .build()
            val floatFormat = format.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                .build()
            val pcm16Playable =
                delegate.getFormatSupport(pcm16Format) != AudioSink.SINK_FORMAT_UNSUPPORTED
            val floatIsNative = floatIsNative(floatFormat)

            if (format.pcmEncoding == C.ENCODING_PCM_FLOAT) {
                return when {
                    floatIsNative -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                    pcm16Playable -> AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
                    else -> AudioSink.SINK_FORMAT_UNSUPPORTED
                }
            }
            if (floatIsNative || pcm16Playable) {
                // PrecisionAudioSink natively consumes every supported linear PCM input
                // encoding (Float32, PCM16, PCM24, PCM32) straight into its canonical
                // Float32 AudioBlock, without requiring Media3 to transcode first.
                return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            }
        }
        return delegate.getFormatSupport(format)
    }

    /**
     * Whether the delegate will open a genuine float AudioTrack for [floatFormat].
     *
     * [enableFloatOutput] is checked first because `getFormatSupport` alone cannot
     * answer it: with float output off the delegate rewrites the format to 16-bit
     * and reports SUPPORTED_WITH_TRANSCODING, which is a different claim than the
     * one being made here.
     */
    private fun floatIsNative(floatFormat: Format): Boolean =
        enableFloatOutput &&
            delegate.getFormatSupport(floatFormat) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY

    /**
     * The encoding handed to the delegate, which is only ever float or 16-bit.
     *
     * [OutputNegotiator] can name PCM_24BIT_PACKED when a route advertises packed
     * 24-bit, and that used to be passed straight through. It cannot be honoured:
     * [DefaultAudioSink] has no 24-bit AudioTrack path, so it quietly converted the
     * result again — to 16-bit whenever float output was off — leaving a needless
     * extra quantization in the middle and a route summary claiming 24 bits that
     * were never written. A preference for more than 16 bits is therefore read as
     * what it is, a request for float, and honoured only where float is real.
     */
    private fun resolveTargetEncoding(preferred: PcmEncoding?, floatFormat: Format): PcmEncoding {
        val wantsAbove16Bit = when (preferred) {
            PcmEncoding.PCM_16BIT -> return PcmEncoding.PCM_16BIT
            PcmEncoding.PCM_FLOAT, PcmEncoding.PCM_24BIT_PACKED, PcmEncoding.PCM_32BIT -> true
            null -> enableFloatOutput
        }
        return if (wantsAbove16Bit && floatIsNative(floatFormat)) {
            PcmEncoding.PCM_FLOAT
        } else {
            PcmEncoding.PCM_16BIT
        }
    }

    private fun shouldActivatePrecision(format: Format): Boolean {
        val sampleMimeType = format.sampleMimeType
        if (sampleMimeType != null && sampleMimeType != MimeTypes.AUDIO_RAW) return false
        if (!Util.isEncodingLinearPcm(format.pcmEncoding)) return false
        if (mapToPcmEncoding(format.pcmEncoding) == null) return false
        // Any channel layout the decoder produces, not just mono and stereo. A
        // Dolby (E-AC-3 JOC) stream decodes to 5.1, and capping this at two
        // channels was what silently dropped the whole DSP chain — equaliser
        // included — for every immersive track. Each stage handles an arbitrary
        // channel count already; the ones that are inherently stereo, like
        // spatial widening, bow out on their own.
        if (format.channelCount !in 1..MAX_CHANNELS) return false
        if (format.sampleRate <= 0) return false
        return true
    }

    private fun ensureBuffers(channelCount: Int) {
        if (audioBlock.channelCount != channelCount) {
            audioBlock = AudioBlock(channelCount = channelCount, capacityFrames = DEFAULT_CAPACITY_FRAMES)
        } else {
            audioBlock.reset(0)
        }

        val requiredCapacity = audioBlock.capacityFrames * channelCount * PcmEncoding.PCM_FLOAT.bytesPerSample
        if (outputByteBuffer.capacity() < requiredCapacity) {
            outputByteBuffer = ByteBuffer.allocateDirect(requiredCapacity).order(ByteOrder.nativeOrder())
        }
        outputByteBuffer.clear()
        outputByteBuffer.flip()
    }

    /**
     * Reports whether the decoder's samples survive the trip to AudioTrack.
     *
     * This is the *encoding* half of bit-exactness — whether anything is being
     * lost between [PcmBoundary] and the track. Whether the listener also has a
     * DSP stage switched on is a separate question, and the readout combines the
     * two; see `AudioPipelineDialog.bitExactVerdict`.
     *
     * The combinations that are genuinely lossless:
     *
     * - 16-bit source to a 16-bit track. [PcmBoundary] scales by 32768, a power
     *   of two, so the float round trip recovers every original integer.
     * - 24-bit source to a float track. Scaled by 8388608, likewise exact, and
     *   float32 has the 24 bits of significand to hold the result.
     * - A float source to a float track, which is a copy.
     *
     * Everything else is inexact, and there are two of those worth naming. A
     * hi-res source on a route that will not open a float track gets 16-bit,
     * because Media3 offers nothing between. And **32-bit integer PCM cannot be
     * delivered exactly at all** — float32 carries 24 bits of significand, so
     * eight bits go regardless of route, and no setting in this app can change
     * that while [DefaultAudioSink] is doing the writing.
     */
    private fun publishOutputExactness(source: PcmEncoding, target: PcmEncoding) {
        val exact = when (source) {
            PcmEncoding.PCM_16BIT -> target == PcmEncoding.PCM_16BIT
            PcmEncoding.PCM_24BIT_PACKED -> target == PcmEncoding.PCM_FLOAT
            PcmEncoding.PCM_FLOAT -> target == PcmEncoding.PCM_FLOAT
            // 24 bits of significand cannot hold 32.
            PcmEncoding.PCM_32BIT -> false
        }
        val sourceLabel = encodingLabel(mapFromPcmEncoding(source))
        val detail = when {
            exact -> "$sourceLabel → ${encodingLabel(mapFromPcmEncoding(target))}"
            source == PcmEncoding.PCM_32BIT ->
                "32-bit PCM exceeds what AudioTrack can carry; 8 bits lost"
            else -> "$sourceLabel → 16-bit; this route cannot open a float track"
        }
        AudioOutputStatus.publishOutputExactness(exact = exact, detail = detail)
    }

    private fun publishTelemetry(inEncoding: PcmEncoding, outEncoding: PcmEncoding) {
        if (!isAudible()) return
        publishOutputExactness(inEncoding, outEncoding)
        AudioOutputStatus.publishDsp(
            decoderOutputEncoding = encodingLabel(mapFromPcmEncoding(inEncoding)),
            dspFormat = "Float32",
            dspAvailable = true,
        )
    }

    private fun logConfig(
        precisionActive: Boolean,
        inputEncoding: String,
        sampleRate: Int,
        channelCount: Int,
        targetOutputEncoding: String,
        enableFloatOutput: Boolean,
        delegateEncoding: Int,
    ) {
        if (BuildConfig.DEBUG) {
            try {
                Log.d(
                    TAG,
                    "configure() precisionActive=$precisionActive inputEncoding=$inputEncoding sr=$sampleRate ch=$channelCount targetOutputEncoding=$targetOutputEncoding enableFloatOutput=$enableFloatOutput delegateEncoding=$delegateEncoding",
                )
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "PrecisionAudioSink"
        const val DEFAULT_CAPACITY_FRAMES: Int = 4096

        /**
         * Widest channel layout the precision path will take on. Eight covers
         * 7.1, which is the most any decoder here produces; the cap exists so a
         * nonsense channel count cannot size a buffer without bound.
         */
        const val MAX_CHANNELS: Int = 8

        /** Human-readable name for a Media3 PCM encoding constant. */
        fun encodingLabel(pcmEncoding: Int): String = when (pcmEncoding) {
            C.ENCODING_PCM_16BIT -> "16-bit PCM"
            C.ENCODING_PCM_24BIT -> "24-bit PCM"
            C.ENCODING_PCM_32BIT -> "32-bit PCM"
            C.ENCODING_PCM_FLOAT -> "Float32"
            else -> "Non-PCM"
        }

        fun mapToPcmEncoding(pcmEncoding: Int): PcmEncoding? = when (pcmEncoding) {
            C.ENCODING_PCM_16BIT -> PcmEncoding.PCM_16BIT
            C.ENCODING_PCM_24BIT -> PcmEncoding.PCM_24BIT_PACKED
            C.ENCODING_PCM_32BIT -> PcmEncoding.PCM_32BIT
            C.ENCODING_PCM_FLOAT -> PcmEncoding.PCM_FLOAT
            else -> null
        }

        fun mapFromPcmEncoding(pcmEncoding: PcmEncoding): Int = when (pcmEncoding) {
            PcmEncoding.PCM_16BIT -> C.ENCODING_PCM_16BIT
            PcmEncoding.PCM_24BIT_PACKED -> C.ENCODING_PCM_24BIT
            PcmEncoding.PCM_32BIT -> C.ENCODING_PCM_32BIT
            PcmEncoding.PCM_FLOAT -> C.ENCODING_PCM_FLOAT
        }

        fun PcmEncoding.toMedia3PcmEncoding(): Int = mapFromPcmEncoding(this)
    }
}
