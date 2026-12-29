package com.spacemusic.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.spacemusic.R
import com.spacemusic.data.albums.ReleaseCalendar
import com.spacemusic.data.albums.ReleaseCalendar.Kind
import com.spacemusic.data.albums.ReleaseCalendar.Release
import com.spacemusic.data.albums.ReleaseCalendar.Status
import com.spacemusic.data.albums.ReleaseCalendar.releasesOf
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.ui.components.MessageState
import com.spacemusic.ui.components.PAGE_GUTTER
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale

private val Status.color: Color
    get() = when (this) {
        Status.IN_LIBRARY -> Color(0xFF34C759)
        Status.MISSING -> Color(0xFFFF9F0A)
        Status.UPCOMING -> Color(0xFF3A9BFF)
    }

private val Status.label: Int
    @StringRes get() = when (this) {
        Status.IN_LIBRARY -> R.string.calendar_in_library
        Status.MISSING -> R.string.calendar_missing
        Status.UPCOMING -> R.string.calendar_upcoming
    }

private val Kind.label: Int
    @StringRes get() = when (this) {
        Kind.ALBUM -> R.string.albums
        Kind.EP -> R.string.calendar_eps
        Kind.SINGLE -> R.string.calendar_singles
        Kind.OTHER -> R.string.calendar_other
    }

private class Library(val artists: List<ReleaseCalendar.Followed>, val shelf: ReleaseCalendar.Shelf)

/** A release, the library's album it is when it is one, and where that leaves it. */
private class Entry(val release: Release, val albumId: String?, val status: Status)

/**
 * A month of what the library's artists released or will: the days it fell
 * on, and under them each release, with whether the library has it.
 *
 * One that is there opens its album; one that is not, its artist.
 */
@Composable
fun ReleaseCalendarScreen(onOpen: (browseId: String, title: String) -> Unit, contentPadding: PaddingValues) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val today = remember { LocalDate.now() }
    var shown by rememberSaveable { mutableStateOf(YearMonth.from(today).toString()) }
    var day by rememberSaveable { mutableStateOf<String?>(null) }
    var only by rememberSaveable { mutableStateOf<Status?>(null) }
    val month = YearMonth.parse(shown)
    val kinds by AppSettings.calendarKinds.collectAsStateWithLifecycle()
    val kept by ReleaseCalendar.kept.collectAsStateWithLifecycle()
    val state by ReleaseCalendar.state.collectAsStateWithLifecycle()
    val library by produceState<Library?>(null) {
        value = withContext(Dispatchers.Default) {
            ReleaseCalendar.init(context)
            SubsonicLibraryCache.ensureLoaded()
            SubsonicLibraryCache.ensureSongsLoaded()
            val albums = SubsonicLibraryCache.cachedAlbums()
            Library(ReleaseCalendar.followed(albums), ReleaseCalendar.Shelf(albums, SubsonicLibraryCache.cachedSongs()))
        }
    }
    LaunchedEffect(library, ReleaseCalendar.halfOf(month)) {
        library?.let { ReleaseCalendar.look(month, it.artists) }
    }
    fun turnTo(to: YearMonth) {
        shown = to.toString()
        day = null
    }

    val all = remember(library, kept, month) {
        library?.let { own ->
            kept.releasesOf(month).map { release ->
                val album = own.shelf.albumOf(release)
                Entry(release, album, ReleaseCalendar.statusOf(release, album != null, today))
            }
        }.orEmpty()
    }
    val entries = all.filter { it.release.kind in kinds }
    val matching = entries.filter { only == null || it.status == only }
    val listed = matching.filter { day == null || it.release.date == day }.groupBy { it.release.day }
    val failed = state == ReleaseCalendar.State.Failed
    val missingHalf = ReleaseCalendar.halfOf(month).toString() !in kept.halves

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "month") {
            MonthBar(month, locale, onTurn = ::turnTo, onToday = { turnTo(YearMonth.from(today)) }, away = month != YearMonth.from(today))
        }
        item(key = "grid") {
            MonthGrid(
                month = month,
                today = today,
                locale = locale,
                byDay = matching.groupBy { it.release.day },
                selected = day?.let(LocalDate::parse),
                onDay = { picked -> day = picked.toString().takeIf { it != day } },
            )
        }
        item(key = "filters") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 12.dp)) {
                ChipRow {
                    Status.entries.forEach { status ->
                        Chip(
                            text = "${stringResource(status.label)} · ${entries.count { it.status == status }}",
                            on = only == status,
                            dot = status.color,
                            onClick = { only = status.takeIf { it != only } },
                        )
                    }
                }
                ChipRow {
                    Kind.entries.forEach { kind ->
                        Chip(
                            // Counted off or on, so that nothing is out of sight unsaid.
                            text = "${stringResource(kind.label)} · ${all.count { it.release.kind == kind }}",
                            on = kind in kinds,
                            onClick = { AppSettings.setCalendarKinds(if (kind in kinds) kinds - kind else kinds + kind) },
                        )
                    }
                }
            }
        }
        (state as? ReleaseCalendar.State.Looking)?.let { looking ->
            item(key = "looking") {
                Column(Modifier.fillMaxWidth().padding(horizontal = PAGE_GUTTER, vertical = 8.dp)) {
                    LinearProgressIndicator(
                        progress = { looking.done.toFloat() / looking.total.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.calendar_looking),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
        listed.toSortedMap(nullsLast()).forEach { (date, rows) ->
            item(key = "day:$date") {
                Text(
                    text = date?.format(DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "EEEEdMMMM"), locale))
                        ?.replaceFirstChar { it.titlecase(locale) }
                        ?: stringResource(R.string.calendar_undated),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 18.dp, bottom = 4.dp),
                )
            }
            items(rows, key = { it.release.id }) { entry ->
                ReleaseRow(entry) {
                    if (entry.albumId != null) {
                        onOpen(SubsonicSongs.albumBrowseId(entry.albumId), entry.release.title)
                    } else {
                        val artist = entry.release.artistIds.first()
                        onOpen(SubsonicSongs.artistBrowseId(artist), library?.artists?.find { it.id == artist }?.name.orEmpty())
                    }
                }
            }
        }
        if (library != null && listed.isEmpty() && state !is ReleaseCalendar.State.Looking) {
            item(key = "none") {
                val unread = failed && missingHalf
                MessageState(
                    message = stringResource(
                        when {
                            library?.artists?.isEmpty() == true -> R.string.calendar_no_library
                            unread -> R.string.calendar_failed
                            else -> R.string.calendar_empty
                        },
                    ),
                    actionLabel = if (unread) stringResource(R.string.try_again) else null,
                    onAction = if (unread) ({ library?.let { ReleaseCalendar.look(month, it.artists) } }) else null,
                )
            }
        }
    }
}

@Composable
private fun MonthBar(month: YearMonth, locale: Locale, onTurn: (YearMonth) -> Unit, onToday: () -> Unit, away: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = PAGE_GUTTER - 8.dp)) {
        IconButton(onClick = { onTurn(month.minusMonths(1)) }) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, stringResource(R.string.calendar_previous), tint = MaterialTheme.colorScheme.primary)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
            Text(
                text = month.format(DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "LLLLy"), locale))
                    .replaceFirstChar { it.titlecase(locale) },
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            if (away) {
                Text(
                    stringResource(R.string.calendar_today),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onToday).padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
        }
        IconButton(onClick = { onTurn(month.plusMonths(1)) }) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(R.string.calendar_next), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun MonthGrid(
    month: YearMonth,
    today: LocalDate,
    locale: Locale,
    byDay: Map<LocalDate?, List<Entry>>,
    selected: LocalDate?,
    onDay: (LocalDate) -> Unit,
) {
    val firstDay = WeekFields.of(locale).firstDayOfWeek
    val lead = (month.atDay(1).dayOfWeek.value - firstDay.value + 7) % 7
    Column(Modifier.padding(horizontal = PAGE_GUTTER - 4.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            repeat(7) {
                Text(
                    firstDay.plus(it.toLong()).getDisplayName(TextStyle.NARROW_STANDALONE, locale),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        for (week in 0 until (lead + month.lengthOfMonth() + 6) / 7) {
            Row(Modifier.fillMaxWidth()) {
                repeat(7) { column ->
                    val number = week * 7 + column - lead + 1
                    if (number in 1..month.lengthOfMonth()) {
                        val date = month.atDay(number)
                        DayCell(date, date == today, date == selected, byDay[date].orEmpty(), Modifier.weight(1f)) { onDay(date) }
                    } else {
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(date: LocalDate, isToday: Boolean, isSelected: Boolean, entries: List<Entry>, modifier: Modifier, onClick: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onBackground
    val told = entries.joinToString { it.release.title }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier
            .height(48.dp)
            .padding(2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent)
            .then(if (isToday) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp)) else Modifier)
            .clickable(enabled = entries.isNotEmpty() || isSelected, role = Role.Button, onClick = onClick)
            .semantics {
                selected = isSelected
                if (told.isNotEmpty()) contentDescription = told
            },
    ) {
        Text(
            date.dayOfMonth.toString(),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (isToday || entries.isNotEmpty()) FontWeight.SemiBold else FontWeight.Normal),
            color = ink.copy(alpha = if (entries.isEmpty() && !isToday) 0.5f else 1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.padding(top = 3.dp).height(5.dp)) {
            entries.map { it.status }.distinct().sorted().forEach { Box(Modifier.size(5.dp).background(it.color, CircleShape)) }
        }
    }
}

@Composable
internal fun ChipRow(chips: @Composable () -> Unit) = Row(
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = PAGE_GUTTER),
) { chips() }

@Composable
internal fun Chip(text: String, on: Boolean, onClick: () -> Unit, dot: Color? = null) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(CircleShape)
            .background(if (on) scheme.primary.copy(alpha = 0.22f) else scheme.onBackground.copy(alpha = 0.07f))
            .clickable(role = Role.Checkbox, onClick = onClick)
            .semantics { selected = on }
            .padding(horizontal = 14.dp),
    ) {
        if (dot != null) Box(Modifier.size(8.dp).background(dot, CircleShape))
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (on) scheme.primary else scheme.onBackground, maxLines = 1)
    }
}

@Composable
private fun ReleaseRow(entry: Entry, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = PAGE_GUTTER, vertical = 7.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(54.dp).clip(RoundedCornerShape(6.dp)).background(scheme.onBackground.copy(alpha = 0.08f)),
        ) {
            // Under the cover: many a record to come has none yet.
            Icon(Icons.Rounded.Album, contentDescription = null, tint = scheme.onSurfaceVariant.copy(alpha = 0.6f), modifier = Modifier.size(24.dp))
            AsyncImage(entry.release.coverUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(entry.release.title, style = MaterialTheme.typography.bodyLarge, color = scheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(entry.release.artist, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 2.dp)) {
                Box(Modifier.size(7.dp).background(entry.status.color, CircleShape))
                Text(stringResource(entry.status.label), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}
