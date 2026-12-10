package com.spacemusic.data

import com.spacemusic.data.settings.AudioQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The rendition of the track that is playing — one track wide.
 *
 * The ceiling the listener chose for the connection in force is what the
 * *next* bytes are asked for. It is not always what is *sounding*: a network
 * flip mid-song is a track that started as one rendition and finishes as
 * another, and in between the old one keeps playing from the bytes it already
 * holds. This is where that fact lives so every reader agrees on it — the
 * quality label shows the rendition in the speaker, and changes when the
 * continuation starts, not when the network did.
 *
 * Purely a record: the resolver is told which rendition to serve by the
 * caller that knows (PlaybackService), never by reading this back.
 */
object StreamRenditionPin {

    data class Pin(val configId: String, val trackId: String, val quality: AudioQuality)

    private val _pin = MutableStateFlow<Pin?>(null)

    /** The playing track's rendition, or null when none has been recorded. */
    val pin: StateFlow<Pin?> = _pin.asStateFlow()

    /** Records [quality] as the rendition [configId]/[trackId] is playing. */
    fun pinFor(configId: String, trackId: String, quality: AudioQuality) {
        _pin.value = Pin(configId, trackId, quality)
    }

    /**
     * The recorded rendition for [configId]/[trackId], or null when the
     * record is another track's or there is none. Reading changes nothing.
     */
    fun qualityFor(configId: String, trackId: String): AudioQuality? =
        _pin.value?.let { if (it.configId == configId && it.trackId == trackId) it.quality else null }

    /** Whether [configId]/[trackId] is the track the record names. */
    fun isPinned(configId: String, trackId: String): Boolean =
        _pin.value?.let { it.configId == configId && it.trackId == trackId } == true

    fun clear() {
        _pin.value = null
    }
}
