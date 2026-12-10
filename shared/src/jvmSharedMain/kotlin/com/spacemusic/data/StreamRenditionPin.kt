package com.spacemusic.data

import com.spacemusic.data.settings.AudioQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A network handover's rendition pin, one track wide.
 *
 * When the network flips mid-song, the playing stream keeps its rendition —
 * that is what makes the handover seamless — while the ceiling the listener
 * chose for the new network waits for the next track. This is where that
 * fact lives so every reader agrees on it: the resolver serves the pinned
 * quality to the playing track and nothing else, and the quality label
 * shows the pinned quality until the track it belongs to ends.
 */
object StreamRenditionPin {

    data class Pin(val configId: String, val trackId: String, val quality: AudioQuality)

    private val _pin = MutableStateFlow<Pin?>(null)

    /** The active pin, or null — read by the quality label to follow the actual stream. */
    val pin: StateFlow<Pin?> = _pin.asStateFlow()

    /** Pins [quality] as the one rendition [configId]/[trackId] may resolve to until the track changes. */
    fun pinFor(configId: String, trackId: String, quality: AudioQuality) {
        _pin.value = Pin(configId, trackId, quality)
    }

    /**
     * The pinned quality for [configId]/[trackId], or null. A resolve for
     * any other track clears the pin: it is one track wide, and a stale pin
     * would drag the old rendition onto everything that follows.
     */
    fun qualityFor(configId: String, trackId: String): AudioQuality? {
        val held = _pin.value ?: return null
        if (held.configId != configId || held.trackId != trackId) {
            _pin.value = null
            return null
        }
        return held.quality
    }

    /** Whether [configId]/[trackId] is the track the handover pinned. */
    fun isPinned(configId: String, trackId: String): Boolean =
        _pin.value?.let { it.configId == configId && it.trackId == trackId } == true

    fun clear() {
        _pin.value = null
    }
}
