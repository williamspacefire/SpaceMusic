package com.spacemusic.ui.screens

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.spacemusic.R
import com.spacemusic.data.albums.AlbumNotes
import com.spacemusic.data.albums.AlbumStory
import com.spacemusic.data.albums.Anniversaries
import com.spacemusic.data.albums.BookletPage
import com.spacemusic.data.albums.Copyrights
import com.spacemusic.data.albums.CreditSheet
import com.spacemusic.data.albums.CreditedRole
import com.spacemusic.data.albums.SongCredits
import com.spacemusic.data.model.AlbumDisc
import com.spacemusic.data.model.AlbumFacts
import com.spacemusic.data.model.ReleaseDay
import com.spacemusic.data.model.ShelfItem
import com.spacemusic.data.model.Song
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.ui.components.thumbnailBorder
import com.spacemusic.ui.icons.SpaceMusicIcons
import com.spacemusic.ui.theme.ArtworkPalette
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/*
 * What an album's page holds besides its tracks, in the order a record is
 * read: the discs, the back cover's small print, the booklet, the names, the
 * other editions, and where it stands among the artist's others.
 */

private val SECTION_TOP = 26.dp
private val PAGE_THUMB = 128.dp
private val TIMELINE_CARD = 116.dp
private val COVER_SHAPE = RoundedCornerShape(10.dp)

/** Roles shown before "More". */
private const val ROLES_AT_FIRST = 4

/** The line one disc starts on, with a Play for that disc alone. */
@Composable
internal fun DiscHeader(disc: AlbumDisc, palette: ArtworkPalette, onPlay: () -> Unit) {
    val name = stringResource(R.string.disc_number, disc.number)
    val play = stringResource(R.string.play_disc, disc.number)
    Row(
        Modifier.fillMaxWidth().padding(start = HEADER_GUTTER, end = 12.dp, top = 18.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics { heading() }) {
            Text(
                text = disc.title ?: name,
                style = MaterialTheme.typography.titleMedium,
                color = palette.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (disc.title != null) {
                Text(text = name, style = MaterialTheme.typography.bodySmall, color = palette.onBackgroundVariant)
            }
        }
        Box(
            Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onPlay).semantics { contentDescription = play },
            contentAlignment = Alignment.Center,
        ) {
            Icon(SpaceMusicIcons.Play, contentDescription = null, tint = palette.accent, modifier = Modifier.size(20.dp))
        }
    }
}

/** The story, two lines of it until it is asked for, and where it was written. */
@Composable
internal fun AlbumStorySection(story: AlbumStory, palette: ArtworkPalette, modifier: Modifier = Modifier) {
    val links = LocalUriHandler.current
    Column(modifier) {
        AboutSection(
            title = stringResource(R.string.about_album),
            text = story.text,
            palette = palette,
            footer = {
                val url = story.url
                Text(
                    text = story.source,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.onBackgroundVariant,
                    modifier = Modifier
                        .padding(horizontal = ABOUT_GUTTER)
                        .let { m -> if (url == null) m else m.clickable { runCatching { links.openUri(url) } } }
                        .padding(vertical = 6.dp),
                )
            },
        )
    }
}

/** The small print: when it came out, how long it is, which edition this is, who put it out and whose it is. */
@Composable
internal fun AlbumFactsFoot(
    facts: AlbumFacts,
    notes: AlbumNotes,
    songs: List<Song>,
    playtime: String?,
    palette: ArtworkPalette,
) {
    val context = LocalContext.current
    val birthday = remember(facts.released) {
        facts.released?.toLocalDate()?.let { Anniversaries.yearsOn(LocalDate.now(), it) }
    }
    val lines = listOfNotNull(
        facts.released?.written(context),
        listOfNotNull(
            songs.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.track_count_plural, it, it) },
            playtime,
        ).joinToString(" · ").takeIf { it.isNotBlank() },
        listOfNotNull(facts.version, facts.editionReleased?.written(context)).joinToString(" · ")
            .takeIf { it.isNotBlank() }?.let { stringResource(R.string.album_this_edition, it) },
        Copyrights.unnamed(facts.labels.ifEmpty { notes.labels }, notes.copyright).joinToString(" / ").takeIf { it.isNotBlank() },
    ) + notes.copyright
    if (lines.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(start = HEADER_GUTTER, end = HEADER_GUTTER, top = 18.dp)) {
        if (birthday != null) {
            Text(
                text = pluralStringResource(R.plurals.album_years_today, birthday, birthday),
                style = MaterialTheme.typography.titleSmall,
                color = palette.accent,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        lines.forEach {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = palette.onBackgroundVariant)
        }
    }
}

/** The booklet's pages side by side. One opens it there. */
@Composable
internal fun BookletSection(pages: List<BookletPage>, palette: ArtworkPalette, onOpen: (Int) -> Unit) {
    val open = stringResource(R.string.album_booklet_open)
    Column(Modifier.padding(top = SECTION_TOP)) {
        SectionHeading(title = stringResource(R.string.album_booklet), palette = palette, horizontalPadding = ABOUT_GUTTER)
        LazyRow(
            contentPadding = PaddingValues(horizontal = ABOUT_GUTTER),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(pages) { index, page ->
                Box(
                    Modifier
                        .size(PAGE_THUMB)
                        .clip(COVER_SHAPE)
                        .thumbnailBorder(COVER_SHAPE)
                        .background(palette.elevated)
                        .clickable { onOpen(index) }
                        .semantics { contentDescription = "$open ${index + 1}" },
                    contentAlignment = Alignment.Center,
                ) {
                    if (page.isPdf) {
                        PdfMark(Icons.AutoMirrored.Rounded.MenuBook, palette)
                    } else {
                        AsyncImage(
                            model = page.thumbnailUrl ?: page.url,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfMark(icon: ImageVector, palette: ArtworkPalette) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, contentDescription = null, tint = palette.accent, modifier = Modifier.size(34.dp))
        Spacer(Modifier.height(6.dp))
        Text("PDF", style = MaterialTheme.typography.labelMedium, color = palette.onBackgroundVariant)
    }
}

/** Who made the record. A name opens all they did in the library. */
@Composable
internal fun CreditsSection(
    credits: List<SongCredits>,
    songs: List<Song>,
    /** Track numbers say which songs a name is on, where there is only one of each. */
    numbered: Boolean,
    palette: ArtworkPalette,
    onPersonClick: (String, String) -> Unit,
) {
    val roles = remember(credits) { CreditSheet.of(credits) }
    if (roles.isEmpty()) return
    val tracks = remember(songs, numbered) {
        if (!numbered) emptyMap()
        else songs.mapIndexedNotNull { index, song ->
            SubsonicSongs.parsePackedId(song.videoId)?.second?.let { it to (song.trackNumber ?: (index + 1)) }
        }.toMap()
    }
    var expanded by remember(credits) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = SECTION_TOP).animateContentSize()) {
        SectionHeading(title = stringResource(R.string.album_credits), palette = palette, horizontalPadding = ABOUT_GUTTER)
        (if (expanded) roles else roles.take(ROLES_AT_FIRST)).forEach { role ->
            CreditsRow(role, tracks, palette, onPersonClick)
        }
        if (roles.size > ROLES_AT_FIRST) {
            Text(
                text = stringResource(if (expanded) R.string.less else R.string.more),
                style = MaterialTheme.typography.labelLarge,
                color = palette.accent,
                modifier = Modifier
                    .padding(horizontal = ABOUT_GUTTER)
                    .clickable { expanded = !expanded }
                    .padding(vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun CreditsRow(
    role: CreditedRole,
    tracks: Map<String, Int>,
    palette: ArtworkPalette,
    onPersonClick: (String, String) -> Unit,
) {
    val text = buildAnnotatedString {
        role.names.forEachIndexed { index, person ->
            if (index > 0) append(", ")
            val id = person.artistId
            if (id != null) {
                withLink(
                    LinkAnnotation.Clickable(id, TextLinkStyles(SpanStyle(color = palette.accent))) {
                        onPersonClick(id, person.name)
                    },
                ) { append(person.name) }
            } else {
                append(person.name)
            }
            val more = listOfNotNull(
                person.details.joinToString(", ").takeIf { it.isNotBlank() },
                if (tracks.isEmpty()) null else CreditSheet.tracks(person, tracks),
            )
            if (more.isNotEmpty()) withStyle(SpanStyle(color = palette.onBackgroundVariant)) { append(" (${more.joinToString(" · ")})") }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = ABOUT_GUTTER, vertical = 6.dp)) {
        Text(
            text = creditRole(role.role),
            style = MaterialTheme.typography.bodySmall,
            color = palette.onBackgroundVariant,
        )
        Text(text = text, style = MaterialTheme.typography.bodyLarge, color = palette.onBackground)
    }
}

/** The name of what somebody did, in the app's language. */
@Composable
internal fun creditRole(role: String): String =
    ROLE_NAMES[role]?.let { stringResource(it) } ?: role.replaceFirstChar { it.titlecase(Locale.getDefault()) }

private val ROLE_NAMES: Map<String, Int> = mapOf(
    "performer" to R.string.credit_performer,
    "composer" to R.string.credit_composer,
    "lyricist" to R.string.credit_lyricist,
    "arranger" to R.string.credit_arranger,
    "conductor" to R.string.credit_conductor,
    "producer" to R.string.credit_producer,
    "director" to R.string.credit_director,
    "engineer" to R.string.credit_engineer,
    "mixer" to R.string.credit_mixer,
    "djmixer" to R.string.credit_djmixer,
    "remixer" to R.string.credit_remixer,
)

/** A row of albums under a title. */
@Composable
internal fun AlbumShelf(@StringRes title: Int, items: List<ShelfItem>, palette: ArtworkPalette, onClick: (ShelfItem) -> Unit, onLongPress: ((ShelfItem) -> Unit)?) {
    Column(Modifier.padding(top = SECTION_TOP)) {
        SectionHeading(title = stringResource(title), palette = palette, horizontalPadding = ABOUT_GUTTER)
        LazyRow(contentPadding = PaddingValues(horizontal = ABOUT_GUTTER), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(items) { _, item ->
                SectionCard(item = item, palette = palette, onClick = { onClick(item) }, onLongPress = onLongPress?.let { { it(item) } })
            }
        }
    }
}

/** The artist's albums along the years, opened at this one. */
@Composable
internal fun TimelineSection(
    albums: List<ShelfItem>,
    current: String,
    palette: ArtworkPalette,
    onClick: (ShelfItem) -> Unit,
    onLongPress: ((ShelfItem) -> Unit)?,
) {
    val here = albums.indexOfFirst { it.browseId == current }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (here - 1).coerceAtLeast(0))
    Column(Modifier.padding(top = SECTION_TOP)) {
        SectionHeading(title = stringResource(R.string.album_discography), palette = palette, horizontalPadding = ABOUT_GUTTER)
        LazyRow(state = state, contentPadding = PaddingValues(horizontal = ABOUT_GUTTER)) {
            itemsIndexed(albums) { index, album ->
                val open = index == here
                Column(Modifier.width(TIMELINE_CARD + 14.dp)) {
                    Text(
                        text = album.subtitle.ifBlank { "–" },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (open) FontWeight.Bold else FontWeight.Normal,
                        color = if (open) palette.accent else palette.onBackgroundVariant,
                    )
                    // The line runs through the whole row, a dot for each album on it.
                    Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.CenterStart) {
                        val thread = if (index == albums.lastIndex) Modifier.width(TIMELINE_CARD) else Modifier.fillMaxWidth()
                        Box(thread.height(1.dp).background(palette.onBackgroundVariant.copy(alpha = 0.4f)))
                        Box(
                            Modifier
                                .size(if (open) 12.dp else 8.dp)
                                .clip(CircleShape)
                                .background(if (open) palette.accent else palette.onBackgroundVariant),
                        )
                    }
                    SectionCard(
                        // The year is over it already.
                        item = album.copy(subtitle = ""),
                        palette = palette,
                        onClick = { if (!open) onClick(album) },
                        onLongPress = onLongPress?.let { { it(album) } },
                        modifier = Modifier.width(TIMELINE_CARD),
                    )
                }
            }
        }
    }
}

private fun ReleaseDay.toLocalDate(): LocalDate? {
    val (year, month, day) = this
    if (month == null || day == null) return null
    return runCatching { LocalDate.of(year, month, day) }.getOrNull()
}

/** The date in the app's language, as much of it as is known. */
private fun ReleaseDay.written(context: Context): String {
    val locale = context.resources.configuration.locales[0]
    toLocalDate()?.let { return it.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale)) }
    val month = month?.takeIf { it in 1..12 } ?: return year.toString()
    return YearMonth.of(year, month).format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMMy"), locale))
}
