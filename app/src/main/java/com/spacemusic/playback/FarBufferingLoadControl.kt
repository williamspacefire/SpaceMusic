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

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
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
    /**
     * A lossless buffer can fill the byte ceiling on its own, and the
     * rendition that follows it would then not begin to load until enough
     * of it had been played. A capped one is a couple of megabytes a
     * minute, so it is let past the ceiling and starts at once, on a
     * network that may not be there in five minutes either.
     */
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        (super.shouldContinueLoading(parameters) &&
            withinPool(pool.totalBytesAllocated, ceilingBytes, parameters.bufferedDurationUs)) ||
            (parameters.bufferedDurationUs < maxBufferMs * 1_000L && isLesserContinuation(parameters))
}

/**
 * Whether a player holding [bufferedUs] may read on with [poolBytes] in use by
 * the two together. Media3 holds each player to the ceiling by itself, so a
 * blend could reach it twice over; past it, the pair only gets what a blend
 * needs to sound, and the rest once the other song has let its memory go.
 */
internal fun withinPool(poolBytes: Int, ceilingBytes: Int, bufferedUs: Long): Boolean =
    poolBytes < ceilingBytes || bufferedUs < BLEND_BUFFER_US

private const val BLEND_BUFFER_US = 30_000_000L
