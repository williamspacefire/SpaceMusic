package com.spacemusic.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.spacemusic.R
import com.spacemusic.data.albums.AlbumNames
import com.spacemusic.data.albums.CollectionDiary
import com.spacemusic.data.albums.CollectionDiary.Note
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.ui.components.PAGE_GUTTER
import com.spacemusic.ui.theme.ArtworkPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private const val STARS = 5

/** Albums named under one day; a first import brings in hundreds at once. */
private const val ARRIVALS_SHOWN = 5

@Composable
private fun LocalDate.written(): String =
    format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(LocalConfiguration.current.locales[0]))

/** The diary, day by day: what was written, and what came into the collection. */
@Composable
fun CollectionDiaryScreen(onOpenAlbum: (browseId: String, title: String) -> Unit, contentPadding: PaddingValues) {
    val notes by CollectionDiary.notes.collectAsStateWithLifecycle()
    var onlyNotes by rememberSaveable { mutableStateOf(false) }
    val server by produceState<SubsonicClient?>(null) { value = SubsonicRepository.client() }
    val albums by produceState<List<SubsonicAlbum>?>(null) {
        value = withContext(Dispatchers.Default) {
            SubsonicLibraryCache.ensureLoaded()
            SubsonicLibraryCache.cachedAlbums()
        }
    }
    val library = albums ?: return
    val byKey = remember(library) { library.associateBy(AlbumNames::exactKey) }
    val byId = remember(library) { library.associateBy { it.id } }
    val days = remember(notes, library, onlyNotes) { CollectionDiary.days(notes, if (onlyNotes) emptyList() else library) }
    fun cover(album: SubsonicAlbum?) = album?.coverArt?.let { server?.coverArtUrl(it, SubsonicSongs.ROW_ART_PX) }
    var editing by remember { mutableStateOf<Note?>(null) }
    editing?.let { note -> NoteEditor(note.album, note, album = { byId[note.albumId] ?: SubsonicAlbum(id = note.albumId) }) { editing = null } }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "filter") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 8.dp)) {
                Chip(stringResource(R.string.diary_everything), on = !onlyNotes, onClick = { onlyNotes = false })
                Chip("${stringResource(R.string.diary_notes)} · ${notes.size}", on = onlyNotes, onClick = { onlyNotes = true })
            }
        }
        if (notes.isEmpty()) {
            item(key = "none") {
                Text(
                    stringResource(R.string.diary_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                )
            }
        }
        items(days, key = { it.date.toEpochDay() }) { day ->
            Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                Text(
                    day.date.written(),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 4.dp),
                )
                day.notes.forEach { note ->
                    val album = byId[note.albumId] ?: byKey[note.albumKey]
                    AlbumLine(note.album, note.artist, cover(album), onClick = { album?.let { onOpenAlbum(SubsonicSongs.albumBrowseId(it.id), it.name) } }) {
                        NoteText(note, MaterialTheme.colorScheme.onBackground, MaterialTheme.colorScheme.primary)
                        Text(
                            stringResource(R.string.diary_edit),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable(role = Role.Button) { editing = note }.padding(vertical = 6.dp),
                        )
                    }
                }
                if (day.arrivals.isNotEmpty()) {
                    Text(
                        pluralStringResource(R.plurals.diary_arrived, day.arrivals.size, day.arrivals.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 2.dp),
                    )
                    day.arrivals.take(ARRIVALS_SHOWN).forEach { album ->
                        AlbumLine(album.name, album.artist, cover(album), onClick = { onOpenAlbum(SubsonicSongs.albumBrowseId(album.id), album.name) })
                    }
                }
            }
        }
    }
}

/** An album in a list of them, with whatever [below] has to say of it. */
@Composable
internal fun AlbumLine(name: String, artist: String, cover: String?, onClick: () -> Unit, below: @Composable () -> Unit = {}) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = PAGE_GUTTER, vertical = 7.dp)) {
        AsyncImage(
            model = cover,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(50.dp).clip(RoundedCornerShape(6.dp)).background(scheme.onBackground.copy(alpha = 0.08f)),
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, color = scheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(artist, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            below()
        }
    }
}

@Composable
private fun NoteText(note: Note, ink: Color, accent: Color) {
    note.rating?.let { Stars(it, accent, 16.dp, Modifier.padding(top = 4.dp)) }
    if (note.text.isNotEmpty()) Text(note.text, style = MaterialTheme.typography.bodyMedium, color = ink, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun Stars(rating: Int, color: Color, size: Dp, modifier: Modifier = Modifier, onRate: ((Int) -> Unit)? = null) {
    val told = stringResource(R.string.diary_rating, rating, STARS)
    Row(if (onRate == null) modifier.semantics { contentDescription = told } else modifier) {
        for (star in 1..STARS) {
            Icon(
                if (star <= rating) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                contentDescription = if (onRate == null) null else stringResource(R.string.diary_rating, star, STARS),
                tint = color,
                modifier = Modifier.then(if (onRate == null) Modifier else Modifier.clickable(role = Role.Button) { onRate(star) }.padding(6.dp)).size(size),
            )
        }
    }
}

/** On an album's own page: what was written of it, and the way to write more. */
@Composable
internal fun AlbumDiarySection(albumId: String, name: String, artist: String, palette: ArtworkPalette) {
    val notes by CollectionDiary.notes.collectAsStateWithLifecycle()
    val album = remember(albumId, name, artist) { SubsonicLibraryCache.albumById(albumId) ?: SubsonicAlbum(id = albumId, name = name, artist = artist) }
    val own = remember(notes, album) { AlbumNames.exactKey(album).let { key -> notes.filter { it.isAbout(albumId, key) } } }
    var writing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Note?>(null) }
    if (writing || editing != null) {
        NoteEditor(album.name, editing, album = { album }) {
            writing = false
            editing = null
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 26.dp)) {
        SectionHeading(title = stringResource(R.string.collection_diary), palette = palette, horizontalPadding = ABOUT_GUTTER)
        own.forEach { note ->
            Column(Modifier.fillMaxWidth().clickable { editing = note }.padding(horizontal = ABOUT_GUTTER, vertical = 7.dp)) {
                Text(note.day.written(), style = MaterialTheme.typography.bodySmall, color = palette.onBackgroundVariant)
                NoteText(note, palette.onBackground, palette.accent)
            }
        }
        Text(
            stringResource(R.string.diary_write),
            style = MaterialTheme.typography.labelLarge,
            color = palette.accent,
            modifier = Modifier.clickable(role = Role.Button) { writing = true }.padding(horizontal = ABOUT_GUTTER, vertical = 12.dp),
        )
    }
}

/** Writes a note or changes [note]. It closes once the note is kept, and stays with the text in it when it was not. */
@Composable
private fun NoteEditor(title: String, note: Note?, album: () -> SubsonicAlbum, onDone: () -> Unit) {
    var text by rememberSaveable(note?.id) { mutableStateOf(note?.text.orEmpty()) }
    var rating by rememberSaveable(note?.id) { mutableStateOf(note?.rating) }
    var sure by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    fun keep(change: suspend () -> Boolean) {
        scope.launch { if (change()) onDone() else failed = true }
    }
    // A tap beside it must not throw away what was typed.
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(
            Modifier.imePadding().width(330.dp).clip(RoundedCornerShape(18.dp)).background(scheme.surface).verticalScroll(rememberScrollState()).padding(20.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            // The same star again takes the rating back.
            Stars(rating ?: 0, scheme.primary, 28.dp, Modifier.padding(vertical = 8.dp)) { star -> rating = star.takeIf { it != rating } }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(stringResource(R.string.diary_hint)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 130.dp, max = 260.dp),
            )
            if (failed) Text(stringResource(R.string.diary_failed), style = MaterialTheme.typography.bodySmall, color = scheme.error, modifier = Modifier.padding(top = 6.dp))
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (note != null) {
                    TextButton(onClick = { if (sure) keep { CollectionDiary.delete(note.id) } else sure = true }) {
                        Text(stringResource(if (sure) R.string.diary_delete_sure else R.string.delete), color = scheme.error)
                    }
                }
                Box(Modifier.weight(1f))
                TextButton(onClick = onDone) { Text(stringResource(R.string.cancel)) }
                TextButton(
                    onClick = { keep { CollectionDiary.write(album(), text, rating, note?.id) } },
                    enabled = text.isNotBlank() || rating != null,
                ) { Text(stringResource(R.string.save), fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}
