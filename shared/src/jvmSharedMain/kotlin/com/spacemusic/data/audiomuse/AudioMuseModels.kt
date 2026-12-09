package com.spacemusic.data.audiomuse

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The wire objects of the AudioMuse-AI API, as this app consumes them.
 *
 * AudioMuse-AI is a self-hosted recommendation engine that reads a music
 * server's library (Navidrome among others) and answers with sonic-analysis
 * results: similar tracks, CLAP text-to-audio search, mood playlists, and an
 * LLM-driven chat that turns a plain-language request into a track list.
 * Every result row carries the *media server's own* item id, which is what
 * makes the integration natural: a row from AudioMuse is a row from the
 * user's own library, already resolved.
 *
 * Defaults everywhere for the same reason as the Subsonic models: a response
 * this app cannot fully parse must still yield the rows it can, rather than
 * take the whole answer down with one field the installed version stopped
 * sending. `ignoreUnknownKeys` covers the fields no code here reads.
 */
@Serializable
data class AudioMuseTrack(
    /** The media server's item id — plays through the Subsonic source. */
    @SerialName("item_id") val itemId: String = "",
    val title: String = "",
    val author: String = "",
    val album: String? = null,
    /** Distance from the seed, for song-seeded queries; lower is closer. */
    val distance: Double? = null,
    /** Similarity for text-seeded queries; higher is closer. */
    val similarity: Double? = null,
    /** The track's dominant genre, as AudioMuse tags it. */
    @SerialName("top_genre") val topGenre: String? = null,
    /** The track's dominant mood, as AudioMuse tags it. */
    @SerialName("top_mood") val topMood: String? = null,
    /** Comma-joined "tag:weight" pairs — display-only, never parsed back. */
    @SerialName("mood_vector") val moodVector: String? = null,
    @SerialName("other_features") val otherFeatures: String? = null,
)

/** /api/similar_tracks and friends answer a bare JSON array of these. */
typealias AudioMuseTrackList = List<AudioMuseTrack>

/**
 * /api/similar_artists row: an artist the server's tracks place near the
 * seed. `artist` is a raw track credit ("X feat. Y") — the app collapses
 * credits to their primary artist before showing anything — and `artistId`
 * is null unless the credit exactly matches an indexed artist.
 */
@Serializable
data class AudioMuseSimilarArtist(
    val artist: String = "",
    @SerialName("artist_id") val artistId: String? = null,
    /** Sonic distance from the seed; lower is closer. */
    val divergence: Double = Double.MAX_VALUE,
    @SerialName("track_count") val trackCount: Int = 0,
)

/** /api/clap/search's envelope: the query echoed with its results. */
@Serializable
data class AudioMuseSearchResponse(
    val count: Int = 0,
    val query: String = "",
    val results: List<AudioMuseTrack> = emptyList(),
)

/**
 * /api/find_path's answer: the ordered tracks of the walk from the start
 * song to the end one, with how far the whole path reaches sonically.
 */
@Serializable
data class AudioMusePathResponse(
    val path: List<AudioMuseTrack> = emptyList(),
    @SerialName("total_distance") val totalDistance: Double? = null,
)

/** /api/alchemy's row: the track plus its centroid, for saving as an anchor. */
@Serializable
data class AudioMuseAlchemyRow(
    @SerialName("item_id") val itemId: String = "",
    val title: String = "",
    val author: String = "",
    val album: String? = null,
)

/** /api/alchemy's answer. */
@Serializable
data class AudioMuseAlchemyResponse(
    val results: List<AudioMuseAlchemyRow> = emptyList(),
)

/** /api/mood_centroids: one mood's clusters, for the mood-playlist picker. */
@Serializable
data class AudioMuseMoodCentroid(
    @SerialName("cluster_id") val clusterId: Int = 0,
    val index: Int = 0,
    @SerialName("n_songs") val nSongs: Int = 0,
    @SerialName("top_tags") val topTags: List<String> = emptyList(),
)

/** /api/mood_centroids: the whole catalogue, keyed by mood name. */
typealias AudioMuseMoods = Map<String, List<AudioMuseMoodCentroid>>

/**
 * /chat/api/chatPlaylist's answer. The `message` is the model's full
 * reasoning trace — long, and useful only for a debugging view — while
 * [queryResults] is the list the player queues.
 */
@Serializable
data class AudioMuseChatResponse(
    val response: AudioMuseChatBody = AudioMuseChatBody(),
)

@Serializable
data class AudioMuseChatBody(
    @SerialName("ai_model_selected") val aiModelSelected: String? = null,
    @SerialName("ai_provider_used") val aiProviderUsed: String? = null,
    @SerialName("executed_query") val executedQuery: String? = null,
    @SerialName("original_request") val originalRequest: String? = null,
    val message: String = "",
    @SerialName("query_results") val queryResults: List<AudioMuseTrack> = emptyList(),
)

/** /api/models: which feature backends the server has, and their coverage. */
@Serializable
data class AudioMuseModelsResponse(
    @SerialName("server_id") val serverId: String = "",
    val models: Map<String, AudioMuseModelState> = emptyMap(),
)

@Serializable
data class AudioMuseModelState(
    val enabled: Boolean = false,
    /** Fraction of the library analysed, 0-100, when the server reports one. */
    val local: AudioMuseCoverage? = null,
    val global: AudioMuseCoverage? = null,
)

@Serializable
data class AudioMuseCoverage(
    val count: Long? = null,
    val total: Long? = null,
    val percentage: Double? = null,
)

/** /api/health: the cheapest probe. */
@Serializable
data class AudioMuseHealth(
    val status: String = "",
)

/** /api/version: what the server calls itself. */
@Serializable
data class AudioMuseVersion(
    @SerialName("app_version") val appVersion: String = "",
)
