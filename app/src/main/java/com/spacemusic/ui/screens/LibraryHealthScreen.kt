package com.spacemusic.ui.screens

import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.spacemusic.R
import com.spacemusic.data.albums.LibraryHealth
import com.spacemusic.data.albums.LibraryHealth.Finding
import com.spacemusic.data.albums.LibraryHealth.Issue
import com.spacemusic.data.model.AlbumQuality.Tier
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.ui.components.MessageState
import com.spacemusic.ui.components.PAGE_GUTTER
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val Issue.label: Int
    @StringRes get() = when (this) {
        Issue.NO_GENRE -> R.string.health_no_genre
        Issue.NO_YEAR -> R.string.health_no_year
        Issue.NO_TRACK -> R.string.health_no_track
        Issue.NO_ARTIST -> R.string.health_no_artist
        Issue.NO_ALBUM -> R.string.health_no_album
        Issue.FILE_NAME -> R.string.health_file_name
        Issue.GAPS -> R.string.health_gaps
        Issue.REPEATED -> R.string.health_repeated
        Issue.LOW_BITRATE -> R.string.health_low_bitrate
        Issue.UNREAD -> R.string.health_unread
    }

private val Tier?.color: Color
    get() = when (this) {
        Tier.HI_RES -> Color(0xFFAF7BFF)
        Tier.LOSSLESS -> Color(0xFF3A9BFF)
        Tier.DOLBY_ATMOS, Tier.DOLBY_AUDIO -> Color(0xFF34C759)
        Tier.LOSSY, Tier.MIXED -> Color(0xFFFF9F0A)
        null -> Color(0xFF8E8E93)
    }

@Composable
private fun Tier?.named(): String = when (this) {
    Tier.HI_RES -> "Hi-Res Lossless"
    Tier.LOSSLESS -> "Lossless"
    Tier.DOLBY_ATMOS -> "Dolby Atmos"
    Tier.DOLBY_AUDIO -> "Dolby Audio"
    Tier.LOSSY, Tier.MIXED -> stringResource(R.string.health_compressed)
    null -> stringResource(R.string.health_quality_unknown)
}

/** Read each time the page opens: a sync may have come between, and it takes a blink. */
@Composable
private fun report(): LibraryHealth.Report? = produceState<LibraryHealth.Report?>(null) {
    value = withContext(Dispatchers.Default) {
        SubsonicLibraryCache.ensureLoaded()
        SubsonicLibraryCache.ensureSongsLoaded()
        LibraryHealth.of(SubsonicLibraryCache.cachedAlbums(), SubsonicLibraryCache::songsOfAlbum)
    }
}.value

/** What the library is made of, and under it what could be put right, each a page of its own. */
@Composable
fun LibraryHealthScreen(onOpenIssue: (Issue) -> Unit, contentPadding: PaddingValues) {
    val report = report()
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun number(value: Int) = NumberFormat.getIntegerInstance(locale).format(value)
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
        if (report == null) return@LazyColumn
        if (report.songs == 0) {
            item(key = "none") { MessageState(stringResource(R.string.health_empty)) }
            return@LazyColumn
        }
        item(key = "figures") {
            val hours = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).format(Measure(report.seconds / 3600, MeasureUnit.HOUR))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Figure(number(report.songs), stringResource(R.string.songs), Modifier.weight(1f))
                    Figure(number(report.albums), stringResource(R.string.albums), Modifier.weight(1f))
                    Figure(number(report.artists), stringResource(R.string.artists), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Figure(Formatter.formatShortFileSize(context, report.bytes), stringResource(R.string.health_size), Modifier.weight(1f))
                    Figure(hours, stringResource(R.string.health_length), Modifier.weight(1f))
                }
            }
        }
        item(key = "quality") {
            Heading(stringResource(R.string.health_quality))
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = PAGE_GUTTER, vertical = 6.dp).height(12.dp).clip(CircleShape),
            ) {
                report.quality.forEach { (tier, count) -> Box(Modifier.weight(count.toFloat()).height(12.dp).background(tier.color)) }
            }
            report.quality.forEach { (tier, count) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PAGE_GUTTER, vertical = 5.dp),
                ) {
                    Box(Modifier.size(9.dp).background(tier.color, CircleShape))
                    Text(tier.named(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                    val share = NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }.format(count.toDouble() / report.songs)
                    Text("${number(count)} · $share", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        listOf(true, false).forEach { tags ->
            val found = Issue.entries.filter { it.isTag == tags && it in report.findings }
            item(key = "head:$tags") {
                Heading(stringResource(if (tags) R.string.health_tags else R.string.health_files))
                val songs = report.badlyTagged
                Text(
                    when {
                        found.isEmpty() -> stringResource(R.string.health_fine)
                        tags -> stringResource(R.string.health_tags_summary, number(songs), number(report.songs))
                        else -> stringResource(R.string.health_files_summary)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = PAGE_GUTTER).padding(bottom = 6.dp),
                )
            }
            items(found, key = { it.name }) { issue ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { onOpenIssue(issue) }.heightIn(min = 50.dp).padding(horizontal = PAGE_GUTTER),
                ) {
                    Text(stringResource(issue.label), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f))
                    Text(number(report.count(issue)), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** The albums with [issue]'s trouble, each with the songs that have it. A tap opens the album. */
@Composable
fun LibraryIssueScreen(issue: Issue, onOpenAlbum: (browseId: String, title: String) -> Unit, contentPadding: PaddingValues) {
    val report = report()
    val server by produceState<SubsonicClient?>(null) { value = SubsonicRepository.client() }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
        val found = report?.findings?.get(issue).orEmpty()
        if (report != null && found.isEmpty()) item(key = "fine") { MessageState(stringResource(R.string.health_fine)) }
        items(found, key = { it.album.id }) { finding ->
            FindingRow(finding, cover = finding.album.coverArt?.let { server?.coverArtUrl(it, SubsonicSongs.ROW_ART_PX) }) { onOpenAlbum(SubsonicSongs.albumBrowseId(finding.album.id), finding.album.name) }
        }
    }
}

@Composable
private fun FindingRow(finding: Finding, cover: String?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = PAGE_GUTTER, vertical = 8.dp)) {
        AsyncImage(
            model = cover,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(54.dp).clip(RoundedCornerShape(6.dp)).background(scheme.onBackground.copy(alpha = 0.08f)),
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(finding.album.name, style = MaterialTheme.typography.bodyLarge, color = scheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(finding.album.artist, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    finding.missing.isNotEmpty() -> stringResource(R.string.health_missing_tracks, finding.missing)
                    finding.whole -> stringResource(R.string.health_whole_album)
                    else -> pluralStringResource(R.plurals.track_count_plural, finding.songs.size, finding.songs.size)
                },
                style = MaterialTheme.typography.labelLarge,
                color = scheme.primary,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (!finding.whole) {
                finding.songs.forEach { song ->
                    Text(
                        listOfNotNull(song.track?.takeIf { it > 0 }?.let { "$it." }, song.title, song.bitRate?.takeIf { it > 0 }?.let { "· $it kbps" }).joinToString(" "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onBackground.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) = Text(
    text,
    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
    color = MaterialTheme.colorScheme.onBackground,
    modifier = Modifier.padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 22.dp, bottom = 4.dp),
)

@Composable
private fun Figure(value: String, label: String, modifier: Modifier) = Column(
    modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.07f)).padding(horizontal = 14.dp, vertical = 12.dp),
) {
    Text(value, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
