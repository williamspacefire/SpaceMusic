package com.spacemusic.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spacemusic.data.Favorites
import com.spacemusic.data.canvas.CanvasArtwork
import com.spacemusic.data.canvas.CanvasRepository
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.R
import com.spacemusic.download.DownloadState
import com.spacemusic.download.Downloads
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** The shared pages' settings and downloads, answered from the phone's own stores. */
object AndroidAppUiHost : AppUiHost {
    override val swipeToPlayNext = AppSettings.swipeToPlayNext
    override val pinnedPlaylists = AppSettings.pinnedPlaylists
    override val librarySort = AppSettings.librarySort

    @Composable
    override fun downloadMark(videoId: String): DownloadMark? {
        // Narrowed to this track before it reaches the row: the maps change
        // several times a second while anything downloads, and every row on
        // screen would be redrawn for each other's progress.
        val flow = remember(videoId) {
            combine(Downloads.active, Downloads.saved) { active, saved ->
                stageOf(active[videoId], videoId in saved)
            }.distinctUntilChanged()
        }
        val now = remember(videoId) {
            stageOf(Downloads.active.value[videoId], videoId in Downloads.saved.value)
        }
        val (stage, fraction) = flow.collectAsStateWithLifecycle(now).value ?: return null
        val label = when (stage) {
            DownloadMark.Stage.QUEUED -> stringResource(R.string.queued)
            DownloadMark.Stage.RUNNING -> stringResource(R.string.downloading_progress, (fraction * 100).toInt())
            DownloadMark.Stage.FAILED -> stringResource(R.string.failed)
            DownloadMark.Stage.SAVED -> stringResource(R.string.downloaded)
        }
        return DownloadMark(stage, label, fraction)
    }

    @Composable
    override fun isFavorite(videoId: String, localUri: String?): Boolean {
        // Narrowed to this song, as a download's mark is.
        val flow = remember(videoId, localUri) { Favorites.follow(videoId, localUri) }
        val now = remember(videoId, localUri) { Favorites.isFavorite(videoId, localUri) }
        return key(videoId, localUri) { flow.collectAsStateWithLifecycle(now).value }
    }

    private fun stageOf(state: DownloadState?, saved: Boolean): Pair<DownloadMark.Stage, Float>? = when (state) {
        is DownloadState.Queued -> DownloadMark.Stage.QUEUED to 0f
        is DownloadState.Running -> DownloadMark.Stage.RUNNING to state.fraction
        is DownloadState.Failed -> DownloadMark.Stage.FAILED to 0f
        null -> if (saved) DownloadMark.Stage.SAVED to 1f else null
    }

    override suspend fun releaseMotion(album: String, artist: String): CanvasArtwork? {
        if (!AppSettings.animatedCanvas.value || album.isBlank() || artist.isBlank()) return null
        return CanvasRepository.canvasForAlbum(album, artist)
    }

}
