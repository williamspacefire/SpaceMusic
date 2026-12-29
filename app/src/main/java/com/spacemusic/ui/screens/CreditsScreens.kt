package com.spacemusic.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.spacemusic.R
import com.spacemusic.data.albums.AlbumNotebook
import com.spacemusic.data.albums.CreditIndex
import com.spacemusic.data.albums.CreditIndex.Answer
import com.spacemusic.data.albums.CreditSheet
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.ui.components.MessageState
import com.spacemusic.ui.components.PAGE_GUTTER

/** Why there is nothing, when there is not. */
@Composable
private fun NoCredits(answer: Answer<*>?, onRetry: () -> Unit) = when (answer) {
    null -> Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    Answer.NotKept -> MessageState(stringResource(R.string.credits_not_kept))
    Answer.Unreachable -> MessageState(stringResource(R.string.credits_unreachable), actionLabel = stringResource(R.string.try_again), onAction = onRetry)
    is Answer.Found -> MessageState(stringResource(R.string.credits_none))
}

/** The library's people, one role at a time. */
@Composable
fun CreditsScreen(onOpenPerson: (id: String, name: String) -> Unit, contentPadding: PaddingValues) {
    var role by rememberSaveable { mutableStateOf("producer") }
    var typed by rememberSaveable { mutableStateOf("") }
    var tries by remember { mutableIntStateOf(0) }
    val answer by produceState<Answer<List<CreditIndex.Person>>?>(null, role, tries) {
        value = null
        value = CreditIndex.people(role)
    }
    val people = (answer as? Answer.Found)?.value.orEmpty()
    val shown = remember(people, typed) { people.filter { typed.isBlank() || it.name.contains(typed.trim(), ignoreCase = true) } }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "roles") {
            ChipRow { CreditSheet.ROLES.forEach { Chip(creditRole(it), on = it == role, onClick = { role = it }) } }
        }
        item(key = "find") {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                placeholder = { Text(stringResource(R.string.credits_find)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
            )
        }
        if (shown.isEmpty()) item(key = "none") { NoCredits(answer) { tries++ } }
        items(shown, key = { it.id }) { person ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { onOpenPerson(person.id, person.name) }.padding(horizontal = PAGE_GUTTER, vertical = 9.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(person.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        pluralStringResource(R.plurals.track_count_plural, person.songs, person.songs),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** One person: the albums they produced, those they wrote for, and so on. */
@Composable
fun PersonScreen(personId: String, onOpenAlbum: (browseId: String, title: String) -> Unit, onOpenArtist: () -> Unit, contentPadding: PaddingValues) {
    var tries by remember { mutableIntStateOf(0) }
    val server by produceState<SubsonicClient?>(null) { value = SubsonicRepository.client() }
    val isArtist by produceState(false, personId) { value = AlbumNotebook.withMusic(setOf(personId)).isNotEmpty() }
    val answer by produceState<Answer<List<Pair<String, List<SubsonicAlbum>>>>?>(null, personId, tries) {
        value = null
        value = when (val works = CreditIndex.works(personId)) {
            is Answer.Found -> Answer.Found(works.value.map { it.role to CreditIndex.albums(it.albumIds) }.filter { it.second.isNotEmpty() })
            Answer.NotKept -> Answer.NotKept
            Answer.Unreachable -> Answer.Unreachable
        }
    }
    val works = (answer as? Answer.Found)?.value.orEmpty()
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
        if (isArtist) {
            item(key = "artist") {
                Text(
                    stringResource(R.string.credits_open_artist),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(role = Role.Button, onClick = onOpenArtist).padding(horizontal = PAGE_GUTTER, vertical = 12.dp),
                )
            }
        }
        if (works.isEmpty()) item(key = "none") { NoCredits(answer) { tries++ } }
        works.forEach { (role, albums) ->
            item(key = "role:$role") {
                Text(
                    "${creditRole(role)} · ${albums.size}",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 18.dp, bottom = 4.dp),
                )
            }
            items(albums, key = { "$role:${it.id}" }) { album ->
                AlbumLine(
                    name = album.name,
                    artist = listOfNotNull(album.artist, album.year?.takeIf { it > 0 }?.toString()).joinToString(" · "),
                    cover = album.coverArt?.let { server?.coverArtUrl(it, SubsonicSongs.ROW_ART_PX) },
                    onClick = { onOpenAlbum(SubsonicSongs.albumBrowseId(album.id), album.name) },
                )
            }
        }
    }
}
