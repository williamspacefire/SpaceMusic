package com.spacemusic.data.settings

/**
 * The places an AI has a say in what is shown or played, each with a switch
 * of its own in Content Preferences.
 *
 * Off, the place is still there: it is filled by the server, AudioMuse and
 * the listener's own habits, and nothing in it wears the AI mark. Only
 * [WRITTEN] goes with its switch, since those playlists are nothing but an
 * AI's.
 *
 * The names are stored; see [AppSettings.aiOff].
 */
enum class AiPlace {
    /** The tracks that follow when the queue runs out. Stored under a key of its own; see [AppSettings.queueAi]. */
    QUEUE,

    /** Which of the newest albums lead the shelf. */
    RECENTLY_ADDED,

    /** New to you, and the station it opens. */
    NEW_TO_YOU,

    /** The day's mixes, and Because you played. */
    MADE_FOR_YOU,

    /** The playlist of the hour, and the weekend's. */
    MOMENT,

    /** Find Your Mood, the stations and an artist's mix. */
    MOODS,

    /** The playlists AudioMuse's own language model names and fills. */
    WRITTEN,
}
