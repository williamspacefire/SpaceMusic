package com.spacemusic.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spacemusic.ui.components.FavoriteBadge
import com.spacemusic.R
import com.spacemusic.data.model.SearchFilter
import com.spacemusic.data.model.SearchResult
import com.spacemusic.data.model.Song
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.ui.components.PAGE_GUTTER
import com.spacemusic.ui.icons.SfIcons
import com.spacemusic.ui.navigation.AppRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The AI playlist creator: AudioMuse's three ways to have a playlist made —
 * a Song Path between two tracks, a playlist from a plain-language prompt,
 * the Sonic Fingerprint — one form each, every one of them answering with a
 * playlist page whose header + can write it to the server.
 *
 * Generation runs here rather than on the page because a failure is better
 * answered where the user asked for it: the prompt pipeline can answer green
 * with zero tracks, and a walk between two tracks can simply not exist. The
 * pages stay honest anyway — path and fingerprint re-resolve live on open
 * (they answer in moments), the prompt page reads the answer this stored.
 */
@Composable
fun AiPlaylistCreatorScreen(
    mode: AppRoute.AiPlaylistMode,
    /** A prefilled path start, when opened from a song's menu. */
    startSongId: String?,
    startSongTitle: String?,
    /** Opens what was made, as the playlist page it is. */
    onOpenPlaylist: (browseId: String, title: String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var generating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = PAGE_GUTTER)
            .padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = stringResource(
                when (mode) {
                    AppRoute.AiPlaylistMode.SONG_PATH -> R.string.creator_song_path_hint
                    AppRoute.AiPlaylistMode.PROMPT -> R.string.creator_prompt_hint
                    AppRoute.AiPlaylistMode.FINGERPRINT -> R.string.creator_fingerprint_hint
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.8f),
        )

        when (mode) {
            AppRoute.AiPlaylistMode.SONG_PATH -> {
                var start by remember {
                    mutableStateOf(startSongId?.let { SongRef(it, startSongTitle.orEmpty()) })
                }
                var end by remember { mutableStateOf<SongRef?>(null) }
                var picking by remember { mutableStateOf<Endpoint?>(null) }
                var steps by remember { mutableIntStateOf(SubsonicRepository.PATH_DEFAULT_STEPS) }

                SlotRow(
                    label = stringResource(R.string.creator_start_song),
                    value = start?.title,
                    onClick = { picking = Endpoint.START },
                )
                SlotRow(
                    label = stringResource(R.string.creator_end_song),
                    value = end?.title,
                    onClick = { picking = Endpoint.END },
                )

                if (picking != null) {
                    SongSearchPicker(
                        onPick = { song ->
                            val ref = SongRef(
                                id = SubsonicSongs.parsePackedId(song.videoId)?.second ?: song.videoId,
                                title = song.title,
                            )
                            if (picking == Endpoint.START) start = ref else end = ref
                            picking = null
                        },
                    )
                }

                SectionCaption(stringResource(R.string.creator_length))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(10, 25, 40).forEach { count ->
                        FilterChip(
                            selected = steps == count,
                            onClick = { steps = count },
                            label = { Text(count.toString()) },
                        )
                    }
                }

                GenerateButton(
                    enabled = start != null && end != null && !generating,
                    generating = generating,
                    label = stringResource(R.string.creator_make_path),
                    workingLabel = stringResource(R.string.creator_working),
                ) {
                    val startRef = start ?: return@GenerateButton
                    val endRef = end ?: return@GenerateButton
                    error = null
                    generating = true
                    scope.launch {
                        val songs = SubsonicRepository.songPathSongs(startRef.id, endRef.id, steps)
                        generating = false
                        if (songs.isEmpty()) {
                            error = R.string.creator_no_path
                        } else {
                            // The label rides inside the browse id, whose
                            // separator is the pipe — a title carrying one
                            // would split the mix in half.
                            val label = "${startRef.title} → ${endRef.title}".replace('|', '/')
                            onOpenPlaylist(
                                SubsonicSongs.mixBrowseId(label, "path:${startRef.id}:${endRef.id}:$steps"),
                                label,
                            )
                        }
                    }
                }
            }

            AppRoute.AiPlaylistMode.PROMPT -> {
                var prompt by remember { mutableStateOf("") }
                var count by remember { mutableIntStateOf(25) }

                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    placeholder = { Text(stringResource(R.string.creator_prompt_placeholder)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                SectionCaption(stringResource(R.string.creator_songs))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(25, 50).forEach { n ->
                        FilterChip(
                            selected = count == n,
                            onClick = { count = n },
                            label = { Text(n.toString()) },
                        )
                    }
                }

                GenerateButton(
                    enabled = prompt.isNotBlank() && !generating,
                    generating = generating,
                    label = stringResource(R.string.creator_generate),
                    workingLabel = stringResource(R.string.creator_working),
                ) {
                    error = null
                    generating = true
                    scope.launch {
                        SubsonicRepository.generatePromptPlaylist(prompt.trim(), count)
                            .onSuccess {
                                generating = false
                                onOpenPlaylist(it.browseId, it.title)
                            }
                            .onFailure {
                                generating = false
                                error = R.string.creator_error
                            }
                    }
                }
            }

            AppRoute.AiPlaylistMode.FINGERPRINT -> {
                var count by remember { mutableIntStateOf(50) }

                SectionCaption(stringResource(R.string.creator_songs))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(25, 50, 100).forEach { n ->
                        FilterChip(
                            selected = count == n,
                            onClick = { count = n },
                            label = { Text(n.toString()) },
                        )
                    }
                }

                GenerateButton(
                    enabled = !generating,
                    generating = generating,
                    label = stringResource(R.string.creator_generate),
                    workingLabel = stringResource(R.string.creator_working),
                ) {
                    error = null
                    generating = true
                    scope.launch {
                        // Resolved here first, so a dead AudioMuse or an
                        // empty answer is an error on this screen rather
                        // than a page with zero songs.
                        val songs = SubsonicRepository.fingerprintSongs(count)
                        generating = false
                        if (songs.isEmpty()) {
                            error = R.string.creator_error
                        } else {
                            val title = context.getString(R.string.creator_fingerprint)
                            onOpenPlaylist(SubsonicSongs.mixBrowseId(title, "fp:$count"), title)
                        }
                    }
                }
            }
        }

        error?.let {
            Text(
                text = stringResource(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** A small caption above a control row — the screen's section marks. */
@Composable
private fun SectionCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f),
    )
}

/**
 * The screen's one button, in the state it can be in: ready, or working —
 * where it shows the progress instead of its name, since the prompt's
 * generation can run most of a minute.
 */
@Composable
private fun GenerateButton(
    enabled: Boolean,
    generating: Boolean,
    label: String,
    workingLabel: String,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (generating) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(10.dp))
            Text(workingLabel)
        } else {
            Text(label)
        }
    }
}

/** One song, named as the creator holds it — the server's own track id. */
private data class SongRef(val id: String, val title: String)

/** Which Song Path slot the song picker below is filling. */
private enum class Endpoint { START, END }

/** How many rows the in-screen picker shows per query. */
private const val PICKER_RESULTS = 15

/**
 * One Song Path endpoint: what it holds, or the ask when nothing does.
 * Solid surface, bright label — the same reading as the page's own tiles;
 * an earlier build drew these translucent with a tinted label and the text
 * drowned in the background.
 */
@Composable
private fun SlotRow(label: String, value: String?, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
        )
        Text(
            text = value ?: stringResource(R.string.creator_choose_song),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The library's own songs, as the picker answers them — the same server-only
 * search the search page asks, debounced so a fast typist doesn't saturate it.
 */
@Composable
private fun SongSearchPicker(onPick: (Song) -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Song>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        if (query.isBlank()) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        delay(300)
        searching = true
        results = SubsonicRepository.search(query, SearchFilter.SONGS)
            .getOrDefault(emptyList())
            .filterIsInstance<SearchResult.Track>()
            .map { it.song }
            .take(PICKER_RESULTS)
        searching = false
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text(stringResource(R.string.creator_search_songs)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        results.forEach { song ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onPick(song) }
                    .padding(horizontal = 4.dp, vertical = 8.dp),
            ) {
                Icon(
                    SfIcons.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (song.artist.isNotBlank()) {
                        Text(
                            text = song.artist,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                FavoriteBadge(song.videoId, song.localUri, MaterialTheme.colorScheme.primary)
            }
        }
        if (searching && results.isEmpty()) {
            Text(
                text = stringResource(R.string.creator_searching),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
            )
        }
    }
}

/**
 * The Radio page's creator cards — one per mode, above the mixes, only while
 * AudioMuse is connected: the one service that can answer them. Drawn as the
 * station tiles right below them: same solid tile, white mark, white name —
 * they read as one row of the page rather than a stray strip.
 */
@Composable
fun AiCreatorCards(onOpen: (AppRoute.AiPlaylistMode) -> Unit) {
    val configured = AppSettings.audiomuseUrl
        .collectAsStateWithLifecycle()
        .value
        .isNotBlank()
    if (!configured) return

    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 26.dp),
    ) {
        CreatorCard(
            icon = SfIcons.AutoAwesome,
            label = stringResource(R.string.creator_song_path),
            onClick = { onOpen(AppRoute.AiPlaylistMode.SONG_PATH) },
            modifier = Modifier.weight(1f),
        )
        CreatorCard(
            icon = SfIcons.Notes,
            label = stringResource(R.string.creator_prompt),
            onClick = { onOpen(AppRoute.AiPlaylistMode.PROMPT) },
            modifier = Modifier.weight(1f),
        )
        CreatorCard(
            icon = SfIcons.GraphicEq,
            label = stringResource(R.string.creator_fingerprint),
            onClick = { onOpen(AppRoute.AiPlaylistMode.FINGERPRINT) },
            modifier = Modifier.weight(1f),
        )
    }
}

/** One creator card, as a station tile with the feature's icon in the mark's place. */
@Composable
private fun CreatorCard(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        Column(Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(30.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .padding(bottom = 9.dp),
            )
        }
    }
}
