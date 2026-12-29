package com.spacemusic.data.settings

/**
 * How much of a server's file to ask for: a ceiling it transcodes down to, or
 * the file as it is kept. The rates are the ones a Subsonic server takes as
 * `maxBitRate`, thinnest first, and are compared by their order.
 *
 * [LOW], [MEDIUM], [HIGH] and [LOSSLESS] keep the names they were stored under
 * when they were the only ones.
 */
enum class AudioQuality(val maxKbps: Int) {
    LOW(64),
    KBPS_96(96),
    KBPS_128(128),
    KBPS_160(160),
    MEDIUM(192),
    KBPS_256(256),
    HIGH(320),
    LOSSLESS(Int.MAX_VALUE),
    ;

    /** What an hour of listening costs in data, in MB, or null for a file of whatever size it is. */
    val megabytesPerHour: Int? get() = if (this == LOSSLESS) null else (maxKbps * 0.45).toInt()

    /** What a song of four minutes takes up, in MB, or null for a file of whatever size it is. */
    val megabytesPerSong: Int? get() = if (this == LOSSLESS) null else maxOf(1, (maxKbps * 0.03 + 0.5).toInt())
}

/** What the phone's main player stands on, below the artwork. */
enum class PlayerTheme {
    /** The artwork's own colours hung off its bottom edge, as a mesh. */
    DEFAULT,

    /** v1.5's four quantised blobs, drifting behind the whole screen. */
    LEGACY,

    /** The cover blurred across the whole screen, as the lyrics and queue are. */
    SIMPLE,
}

/** The surface that was last open inside the expanded player. */
enum class LastPlayerScreen {
    MAIN,
    LYRICS,
    QUEUE,
}
