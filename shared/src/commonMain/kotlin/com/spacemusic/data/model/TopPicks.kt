package com.spacemusic.data.model

import kotlinx.serialization.Serializable

/**
 * A YouTube watch queue named by a page — an artist page's Mix and Shuffle
 * buttons carry a seed track and params as well, and are sent back exactly as
 * the page gave them.
 */
@Serializable
data class WatchTarget(
    val playlistId: String,
    val videoId: String? = null,
    val params: String? = null,
)

/**
 * The cards of Home's "Top Picks for You" row, in the order they're laid out.
 * Each kind has its own artwork treatment and its own line above the title.
 */
@Serializable
enum class TopPickKind {
    /** The newest addition to the library. Opens the release. */
    LATEST_RELEASE,

    /** A station of the artists played most. */
    PERSONAL_STATION,

    /** A mood station, chosen for the time of day. */
    MOOD,

    /** An artist and the people their fans also play. */
    ARTIST_AND_SIMILAR,

    /** One artist on their own, their catalogue shuffled. */
    FEATURED_ARTIST,

    /** The library's newest additions, as a running order. */
    NEW_RELEASE_MIX,

    /** Music the listener hasn't played yet. */
    DISCOVERY_STATION,
}

/**
 * The moods a Mood for You card — or a Find Your Mood tile — can be: Apple
 * Music's own set. The first seven are its "Find Your Mood" stations; the
 * rest are the activities in its Moods and Activities room. Each is played
 * from the listener's own library, read by [com.spacemusic.data.subsonic.SubsonicRepository.moodQuery]'s
 * scene words for it.
 */
@Serializable
enum class TopPickMood {
    // Find Your Mood
    ENERGY,
    RELAX,
    FEELING_BLUE,
    FEEL_GOOD,
    FOCUS,
    HEARTBREAK,
    LOVE,

    // Moods and Activities
    AFTER_HOURS,
    ALONE_TIME,
    CHILL,
    COMMUTING,
    EATING_COOKING,
    EVENING,
    FITNESS,
    GAMING,
    HOME,
    MORNING,
    MOTIVATION,
    OUTDOORS,
    PARTY,
    SLEEP,
    SOCIAL,
    SPORTS,
    SUMMERTIME,
    HOLIDAY,
    WEEKEND,
    WELLBEING,
    WORK,
    ;

    /** One of Apple's seven "Find Your Mood" stations, rather than an activity. */
    val isCoreMood: Boolean get() = ordinal <= LOVE.ordinal
}

/**
 * One card of the Top Picks row.
 *
 * Holds only what the card shows and what a tap needs. The queue behind a
 * station is kept elsewhere, by the id the card carries: AudioMuse's are
 * prepared once the row is up, the rest are fetched on the tap.
 */
@Serializable
data class TopPick(
    val kind: TopPickKind,
    /** The release, artist or mix name. Empty where the card names itself (stations, moods). */
    val title: String = "",
    /** The line under the title: the release's artist, or the artists a mix is made of. */
    val subtitle: String = "",
    /** The artist a card is billed under — "… & Similar Artists". */
    val artistName: String? = null,
    /**
     * Pictures for the artwork. The release cover or the artist photo first;
     * an artist-and-similar card follows it with up to two related artists.
     */
    val images: List<String> = emptyList(),
    /** The page a tap opens, for a card that is a release rather than a station. */
    val browseId: String? = null,
    val mood: TopPickMood? = null,
)
