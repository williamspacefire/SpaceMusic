package com.spacemusic.data.settings

import androidx.annotation.StringRes
import com.spacemusic.R

/**
 * How often the library sync runs on its own — the listener's answer to
 * "how fresh must the offline copy be", which is also how much of their
 * connection it may spend. A pull on Home syncs whatever this says.
 *
 * A run where nothing has changed asks for the list of albums and stops
 * there, so even the short ones cost little.
 */
enum class SyncPeriodicity(val hours: Int?, @param:StringRes val label: Int) {
    OFF(null, R.string.off),
    HOURLY(1, R.string.sync_hourly),
    EVERY_3_HOURS(3, R.string.sync_every_3_hours),
    EVERY_6_HOURS(6, R.string.sync_every_6_hours),
    EVERY_12_HOURS(12, R.string.sync_every_12_hours),
    DAILY(24, R.string.sync_daily),
    EVERY_3_DAYS(72, R.string.sync_every_3_days),
    WEEKLY(168, R.string.sync_weekly),
    MONTHLY(720, R.string.sync_monthly),
}
