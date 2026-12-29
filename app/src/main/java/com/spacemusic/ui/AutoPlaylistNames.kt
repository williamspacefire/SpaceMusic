package com.spacemusic.ui

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import com.spacemusic.R
import com.spacemusic.data.subsonic.AutoPlaylists
import com.spacemusic.data.subsonic.AutoPlaylists.Kind
import com.spacemusic.data.subsonic.DayPart
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle

/**
 * This context speaking the language chosen in the app, for text put together
 * outside an activity: before Android 13 the choice reaches activities alone.
 */
internal fun Context.inAppLanguage(): Context = AppCompatDelegate.getApplicationLocales()[0]?.let { chosen ->
    createConfigurationContext(Configuration(resources.configuration).apply { setLocale(chosen) })
} ?: this

/** What one of [AutoPlaylists] is called: "Friday evening", "Your week", "Your December". */
internal fun autoPlaylistName(appContext: Context, made: AutoPlaylists.Made): String {
    val context = appContext.inAppLanguage()
    val locale = context.resources.configuration.locales[0]
    val name = when (made.kind) {
        Kind.MOMENT -> {
            val day = LocalDate.ofEpochDay(made.day).dayOfWeek.getDisplayName(TextStyle.FULL_STANDALONE, locale)
            when (made.part ?: DayPart.EVENING) {
                DayPart.MORNING -> context.getString(R.string.auto_morning, day)
                DayPart.AFTERNOON -> context.getString(R.string.auto_afternoon, day)
                DayPart.EVENING -> context.getString(R.string.auto_evening, day)
                DayPart.LATE -> context.getString(R.string.auto_late)
            }
        }
        Kind.WEEKEND -> context.getString(R.string.auto_weekend)
        Kind.WEEK -> context.getString(R.string.auto_week)
        Kind.MONTH -> {
            val month = made.month?.let(YearMonth::parse) ?: YearMonth.from(LocalDate.ofEpochDay(made.day))
            context.getString(R.string.auto_month, month.month.getDisplayName(TextStyle.FULL_STANDALONE, locale))
        }
        Kind.LAST_YEAR -> context.getString(R.string.auto_last_year)
    }
    return name.replaceFirstChar { it.titlecase(locale) }
}
