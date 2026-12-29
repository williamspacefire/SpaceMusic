/*
 * Copyright (C) 2026 SpaceMusic Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.spacemusic.playback

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * One player's load control, over the [pool] both players buffer into.
 *
 * One each, never one between them: a load control belongs to the playback
 * thread that prepared it, and Media3 fails the second player outright. See
 * PlaybackService's `farBufferingLoadControl` for what the numbers are for.
 */
@OptIn(UnstableApi::class)
internal class FarBufferingLoadControl(
    private val pool: DefaultAllocator,
    private val maxBufferMs: Int,
    startPlaybackMs: Int,
    resumePlaybackMs: Int,
    private val ceilingBytes: Int,
    backBufferMs: Int,
    private val isLesserContinuation: (LoadControl.Parameters) -> Boolean,
    private val readsFromDisk: (Uri) -> Boolean,
) : DefaultLoadControl(
    pool,
    /* minBufferMs = */ DEFAULT_MIN_BUFFER_MS,
    /* minBufferForLocalPlaybackMs = */ DEFAULT_MIN_BUFFER_MS,
    /* maxBufferMs = */ maxBufferMs,
    /* maxBufferForLocalPlaybackMs = */ maxBufferMs,
    /* bufferForPlaybackMs = */ startPlaybackMs,
    /* bufferForPlaybackForLocalPlaybackMs = */ startPlaybackMs,
    /* bufferForPlaybackAfterRebufferMs = */ resumePlaybackMs,
    /* bufferForPlaybackAfterRebufferForLocalPlaybackMs = */ resumePlaybackMs,
    /* targetBufferBytes = */ ceilingBytes,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
    /* backBufferDurationMs = */ backBufferMs,
    /* retainBackBufferFromKeyframe = */ true,
    emptyMap(),
) {
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    /** The item asked about last, and what [readsFromDisk] said of it when. */
    private var askedOf: Any? = null
    private var askedAtMs = 0L
    private var onDisk = false

    /** Whether an item read off the disk is topping its buffer up, or living on it. */
    private var refilling = true
    private var trimmedAtMs = 0L

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) {
        super.onTracksSelected(parameters, trackGroups, trackSelections)
        // The pool's own target is how much emptied memory it may keep for
        // later, not how much it may hand out — [shouldContinueLoading] decides
        // that. Left at the ceiling, a song's worth stayed held for the rest of
        // the process once one long song had needed it.
        pool.setTargetBufferSize(SPARE_BYTES)
    }

    /**
     * Whether the item loading is read off this phone. Asked on every pass of
     * the playback thread, so the answer is kept: for good once it is yes, and
     * for [ASK_AGAIN_MS] while it is no — a stream turns into a file the moment
     * its last byte lands in the cache.
     */
    private fun loadsFromDisk(parameters: LoadControl.Parameters): Boolean {
        val uid = parameters.mediaPeriodId.periodUid
        val now = SystemClock.elapsedRealtime()
        if (uid == askedOf && (onDisk || now - askedAtMs < ASK_AGAIN_MS)) return onDisk
        askedOf = uid
        askedAtMs = now
        val index = parameters.timeline.getIndexOfPeriod(uid)
        val uri = if (index == C.INDEX_UNSET) {
            null
        } else {
            parameters.timeline.getPeriod(index, period)
            parameters.timeline.getWindow(period.windowIndex, window).mediaItem.localConfiguration?.uri
        }
        onDisk = uri != null && readsFromDisk(uri)
        return onDisk
    }

    /**
     * An item already on this phone is read a minute at a time. Reading ahead
     * to its end is what a stream needs, to outlive the network and to land
     * whole in the cache; here it would only copy the file into memory, some
     * forty megabytes of it for a lossless song.
     *
     * A lossless buffer can fill the byte ceiling on its own, and the
     * rendition that follows it would then not begin to load until enough
     * of it had been played. A capped one is a couple of megabytes a
     * minute, so it is let past the ceiling and starts at once, on a
     * network that may not be there in five minutes either.
     */
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - trimmedAtMs >= TRIM_EVERY_MS) {
            trimmedAtMs = now
            pool.trim()
        }
        if (loadsFromDisk(parameters)) {
            refilling = refillsFromDisk(refilling, parameters.bufferedDurationUs)
            return refilling && withinPool(pool.totalBytesAllocated, DISK_CEILING_BYTES, parameters.bufferedDurationUs)
        }
        return (super.shouldContinueLoading(parameters) &&
            withinPool(pool.totalBytesAllocated, ceilingBytes, parameters.bufferedDurationUs)) ||
            (parameters.bufferedDurationUs < maxBufferMs * 1_000L && isLesserContinuation(parameters))
    }
}

/** Fills to a minute, then leaves the disk alone until half of it has played. */
internal fun refillsFromDisk(refilling: Boolean, bufferedUs: Long): Boolean = when {
    bufferedUs >= DISK_FULL_US -> false
    bufferedUs < DISK_LOW_US -> true
    else -> refilling
}

private const val DISK_FULL_US = 60_000_000L
private const val DISK_LOW_US = 30_000_000L
private const val DISK_CEILING_BYTES = 24 * 1024 * 1024

/** Emptied memory the pool may keep ready for the next few seconds of song. */
private const val SPARE_BYTES = 2 * 1024 * 1024
private const val TRIM_EVERY_MS = 5_000L
private const val ASK_AGAIN_MS = 1_000L

/**
 * Whether a player holding [bufferedUs] may read on with [poolBytes] in use by
 * the two together. Media3 holds each player to the ceiling by itself, so a
 * blend could reach it twice over; past it, the pair only gets what a blend
 * needs to sound, and the rest once the other song has let its memory go.
 */
internal fun withinPool(poolBytes: Int, ceilingBytes: Int, bufferedUs: Long): Boolean =
    poolBytes < ceilingBytes || bufferedUs < BLEND_BUFFER_US

private const val BLEND_BUFFER_US = 30_000_000L
