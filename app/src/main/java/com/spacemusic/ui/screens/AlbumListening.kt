package com.spacemusic.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.spacemusic.R
import com.spacemusic.data.albums.AlbumNotebook
import com.spacemusic.data.albums.AlbumNotes
import com.spacemusic.data.albums.CreditSheet
import com.spacemusic.data.model.AlbumDisc
import com.spacemusic.data.model.Song
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.data.subsonic.SubsonicSongs
import com.spacemusic.playback.AlbumSession
import com.spacemusic.playback.PlayerState
import com.spacemusic.ui.components.BookletViewer
import com.spacemusic.ui.theme.ArtworkPalette
import com.spacemusic.ui.theme.rememberArtworkPalette

private val COLUMN_WIDTH = 520.dp
private val COVER_CORNER = RoundedCornerShape(14.dp)

/** The cover's largest share of the window's height, with the title and the controls under it. */
private const val COVER_HEIGHT = 0.42f

/**
 * An album being listened to from end to end: the cover, the track it is at,
 * who made that track, and the story and the running order further down.
 *
 * It covers the whole app, which is the point. Leaving it ends the session,
 * and the music goes on as any other.
 */
@Composable
internal fun AlbumListening(
    listening: AlbumSession.Listening,
    player: PlayerState,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onAgain: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = rememberArtworkPalette(listening.coverUrl)
    val notes by produceState(AlbumNotes(), listening.browseId) {
        val albumId = SubsonicRepository.entityOf(listening.browseId) ?: return@produceState
        AlbumNotebook.of(albumId, listening.title, listening.artist).collect { value = it }
    }
    val discs by produceState(emptyList<AlbumDisc>(), listening.browseId) {
        value = SubsonicRepository.albumFacts(listening.browseId)?.discs.orEmpty()
    }
    // What was playing before stays the player's until the album's first track is in.
    val at = listening.songs.indexOfFirst { it.videoId == player.song?.videoId }.coerceAtLeast(0)
    val song = listening.songs.getOrNull(at) ?: return
    var booklet by remember { mutableStateOf(false) }
    if (booklet) BookletViewer(notes.booklet, start = 0, onDismiss = { booklet = false })
    BackHandler(onBack = onClose)

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(palette.wash, palette.background)))
            // Nothing under it is to be touched through it.
            .pointerInput(Unit) { detectTapGestures {} },
        contentAlignment = Alignment.TopCenter,
    ) {
        val cover = (maxWidth - 64.dp).coerceAtMost(maxHeight * COVER_HEIGHT).coerceAtMost(COLUMN_WIDTH)
        Column(
            Modifier.widthIn(max = COLUMN_WIDTH).fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.close), tint = palette.onBackground)
                }
                Text(
                    text = stringResource(R.string.album_listening),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.onBackgroundVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                if (notes.booklet.isEmpty()) {
                    Spacer(Modifier.size(48.dp))
                } else {
                    IconButton(onClick = { booklet = true }) {
                        Icon(Icons.AutoMirrored.Rounded.MenuBook, contentDescription = stringResource(R.string.album_booklet), tint = palette.onBackground)
                    }
                }
            }
            Cover(listening.coverUrl, cover, palette)
            Spacer(Modifier.height(24.dp))
            if (listening.over) {
                Text(
                    text = stringResource(R.string.album_listening_over),
                    style = MaterialTheme.typography.headlineSmall,
                    color = palette.onBackground,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
                TextButton(onClick = onAgain, modifier = Modifier.padding(vertical = 12.dp)) {
                    Text(stringResource(R.string.album_listening_again), color = palette.accent)
                }
            } else {
                NowPlaying(song, at, listening, discs.firstOrNull { song.videoId in it.videoIds }, palette)
                Progress(player, palette)
                Controls(player, palette, onPlayPause, onPrevious, onNext)
                Text(
                    text = stringResource(R.string.album_listening_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onBackgroundVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                )
                TrackCredits(notes, song, palette)
            }
            notes.story?.let { AlbumStorySection(it, palette, Modifier.padding(top = 22.dp)) }
            RunningOrder(listening.songs, at.takeIf { !listening.over }, discs, palette)
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun Cover(url: String?, size: Dp, palette: ArtworkPalette) {
    AsyncImage(
        model = url,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.size(size).shadow(22.dp, COVER_CORNER).clip(COVER_CORNER).background(palette.elevated),
    )
}

@Composable
private fun NowPlaying(song: Song, at: Int, listening: AlbumSession.Listening, disc: AlbumDisc?, palette: ArtworkPalette) {
    AnimatedContent(
        targetState = Triple(song, at, disc),
        transitionSpec = { fadeIn(tween(600)) togetherWith fadeOut(tween(400)) },
        contentKey = { it.first.videoId },
        label = "listening-track",
    ) { (current, index, on) ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = listOfNotNull(
                    on?.let { it.title ?: stringResource(R.string.disc_number, it.number) },
                    stringResource(R.string.album_booklet_page, index + 1, listening.songs.size),
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelLarge,
                color = palette.accent,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = current.title,
                style = MaterialTheme.typography.headlineMedium,
                color = palette.onBackground,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${current.artist} · ${listening.title}",
                style = MaterialTheme.typography.bodyLarge,
                color = palette.onBackgroundVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** How far the track is, to be seen and not dragged. */
@Composable
private fun Progress(player: PlayerState, palette: ArtworkPalette) {
    LinearProgressIndicator(
        progress = {
            val length = player.durationMs
            if (length <= 0) 0f else (player.position.positionMs.toFloat() / length).coerceIn(0f, 1f)
        },
        color = palette.accent,
        trackColor = palette.divider,
        drawStopIndicator = {},
        modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 20.dp).height(3.dp),
    )
}

@Composable
private fun Controls(player: PlayerState, palette: ArtworkPalette, onPlayPause: () -> Unit, onPrevious: () -> Unit, onNext: () -> Unit) {
    @Composable
    fun Control(icon: ImageVector, name: Int, size: Dp, onClick: () -> Unit) = IconButton(onClick = onClick, modifier = Modifier.size(size + 20.dp)) {
        Icon(icon, contentDescription = stringResource(name), tint = palette.onBackground, modifier = Modifier.size(size))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Control(Icons.Rounded.SkipPrevious, R.string.widget_previous, 36.dp, onPrevious)
        if (player.isPlaying) Control(Icons.Rounded.Pause, R.string.pause, 56.dp, onPlayPause)
        else Control(Icons.Rounded.PlayArrow, R.string.play, 56.dp, onPlayPause)
        Control(Icons.Rounded.SkipNext, R.string.widget_next, 36.dp, onNext)
    }
}

/** Who made the track that is playing. */
@Composable
private fun TrackCredits(notes: AlbumNotes, song: Song, palette: ArtworkPalette) {
    val roles = remember(notes.credits, song.videoId) {
        val id = SubsonicSongs.parsePackedId(song.videoId)?.second
        CreditSheet.of(notes.credits.filter { it.songId == id })
    }
    if (roles.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = ABOUT_GUTTER, vertical = 8.dp)) {
        roles.forEach { role ->
            Row(Modifier.padding(vertical = 3.dp)) {
                Text(
                    text = creditRole(role.role),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onBackgroundVariant,
                    modifier = Modifier.width(118.dp).padding(top = 2.dp),
                )
                Text(
                    text = role.names.joinToString(", ") { by ->
                        if (by.details.isEmpty()) by.name else "${by.name} (${by.details.joinToString(", ")})"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onBackground,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** The tracks as the sleeve lists them: what has been heard, what is on, and what is to come. */
@Composable
private fun RunningOrder(songs: List<Song>, at: Int?, discs: List<AlbumDisc>, palette: ArtworkPalette) {
    val starts = remember(songs, discs) {
        discs.mapNotNull { disc -> songs.firstOrNull { it.videoId in disc.videoIds }?.let { it.videoId to disc } }.toMap()
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = ABOUT_GUTTER, vertical = 24.dp)) {
        songs.forEachIndexed { index, song ->
            starts[song.videoId]?.let { disc ->
                Text(
                    text = disc.title ?: stringResource(R.string.disc_number, disc.number),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.onBackground,
                    modifier = Modifier.padding(top = if (index == 0) 0.dp else 14.dp, bottom = 4.dp),
                )
            }
            val on = index == at
            Row(Modifier.padding(vertical = 5.dp)) {
                Text(
                    text = "${song.trackNumber ?: (index + 1)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.onBackgroundVariant,
                    modifier = Modifier.width(34.dp),
                )
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                    color = when {
                        on -> palette.accent
                        at == null || index < at -> palette.onBackgroundVariant
                        else -> palette.onBackground
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
