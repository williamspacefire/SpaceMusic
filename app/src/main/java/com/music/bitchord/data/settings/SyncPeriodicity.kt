package com.music.bitchord.data.settings

/**
 * How often the library sync runs on its own — the listener's answer to
 * "how fresh must the offline copy be", which is also how much of their
 * connection it may spend. A pull on Home syncs whatever this says.
 */
enum class SyncPeriodicity(
    val hours: Int?,
    val label: String,
) {
    OFF(null, "Off"),
    EVERY_12_HOURS(12, "Every 12 h"),
    DAILY(24, "Daily"),
    WEEKLY(168, "Weekly"),
    ;
}
