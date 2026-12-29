package com.spacemusic.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import com.spacemusic.R
import com.spacemusic.data.TrackLog
import com.spacemusic.data.albums.BookletPage
import com.spacemusic.data.albums.Booklets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import kotlin.math.abs

private const val CLOSEST = 5f
private const val TAPPED_CLOSE = 2.5f

/** Sharp under a finger's zoom, and still one page's worth of memory. */
private const val PAGE_PX = 2_400

/** What the pager turns: a picture, or one page of a PDF. */
private sealed interface Leaf {
    data class Picture(val url: String) : Leaf
    data class Sheet(val pdf: Pdf, val index: Int) : Leaf
}

/** An open PDF. Android draws one page of it at a time. */
private class Pdf(file: java.io.File) : Closeable {
    private val renderer = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
    private var closed = false
    val pages: Int = renderer.pageCount

    @Synchronized
    fun draw(index: Int): Bitmap? {
        if (closed) return null
        return renderer.openPage(index).use { page ->
            val scale = PAGE_PX.toFloat() / maxOf(page.width, page.height, 1)
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).toInt().coerceAtLeast(1),
                (page.height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            // Paper is not in the file.
            bitmap.eraseColor(android.graphics.Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        }
    }

    @Synchronized
    override fun close() {
        if (!closed) renderer.close()
        closed = true
    }
}

/** The booklet over the whole screen, opened at page [start]: swiped to turn, pinched or tapped twice to look closer. */
@Composable
internal fun BookletViewer(pages: List<BookletPage>, start: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val opened = remember(pages) { ArrayList<Pdf>() }
    DisposableEffect(pages) { onDispose { opened.forEach(Pdf::close) } }
    var failed by remember(pages) { mutableStateOf(false) }
    val book by produceState<Pair<List<Leaf>, Int>?>(null, pages) {
        value = try {
            leaves(context, pages, start, opened)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            TrackLog.d("SpaceMusic", "booklet not opened: ${failure.javaClass.simpleName}")
            failed = true
            null
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val ready = book
            when {
                failed || ready?.first?.isEmpty() == true -> Failure(Modifier.align(Alignment.Center))
                ready == null -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                else -> {
                    val (leaves, first) = ready
                    val pager = rememberPagerState(initialPage = first) { leaves.size }
                    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { index ->
                        Zoomable(active = pager.settledPage == index) { Leaf(leaves[index]) }
                    }
                    Text(
                        text = stringResource(R.string.album_booklet_page, pager.currentPage + 1, leaves.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White.copy(alpha = 0.8f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().safeDrawingPadding().padding(top = 16.dp),
                    )
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(4.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.close), tint = Color.White)
            }
        }
    }
}

/** The pages one by one, and which of them page [start] became. */
private suspend fun leaves(context: Context, pages: List<BookletPage>, start: Int, opened: MutableList<Pdf>): Pair<List<Leaf>, Int> {
    val leaves = ArrayList<Leaf>()
    var first = 0
    pages.forEachIndexed { index, page ->
        if (index == start) first = leaves.size
        if (page.isPdf) {
            val file = Booklets.file(context, page.url)
            val pdf = withContext(Dispatchers.IO) {
                try {
                    Pdf(file)
                } catch (failure: Exception) {
                    // Kept, a broken download would be broken for good.
                    file.delete()
                    throw failure
                }
            }
            opened += pdf
            repeat(pdf.pages) { leaves += Leaf.Sheet(pdf, it) }
        } else {
            leaves += Leaf.Picture(page.url)
        }
    }
    return leaves to first
}

@Composable
private fun Leaf(leaf: Leaf) {
    var failed by remember(leaf) { mutableStateOf(false) }
    var loading by remember(leaf) { mutableStateOf(true) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (leaf) {
            is Leaf.Picture -> AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(leaf.url).size(PAGE_PX).build(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                onState = {
                    loading = it is AsyncImagePainter.State.Loading
                    failed = it is AsyncImagePainter.State.Error
                },
                modifier = Modifier.fillMaxSize(),
            )
            is Leaf.Sheet -> {
                val drawn by produceState<Bitmap?>(null, leaf) {
                    value = withContext(Dispatchers.IO) { runCatching { leaf.pdf.draw(leaf.index) }.getOrNull() }
                    loading = false
                    failed = value == null
                }
                drawn?.let {
                    Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                }
            }
        }
        if (failed) Failure() else if (loading) CircularProgressIndicator(color = Color.White)
    }
}

@Composable
private fun Failure(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.album_booklet_failed),
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White.copy(alpha = 0.8f),
        textAlign = TextAlign.Center,
        modifier = modifier.padding(32.dp),
    )
}

/**
 * [content], to be looked at closer. At its own size every drag is the
 * pager's; closer, a drag moves the page until its edge, and from there turns it.
 */
@Composable
private fun Zoomable(active: Boolean, content: @Composable () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(active) {
        if (!active) {
            scale = 1f
            offset = Offset.Zero
        }
    }
    fun within(wanted: Offset, size: IntSize): Offset {
        val x = size.width * (scale - 1) / 2
        val y = size.height * (scale - 1) / 2
        return Offset(wanted.x.coerceIn(-x, x), wanted.y.coerceIn(-y, y))
    }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { at ->
                    if (scale > 1f) {
                        scale = 1f
                        offset = Offset.Zero
                    } else {
                        scale = TAPPED_CLOSE
                        offset = within((Offset(size.width / 2f, size.height / 2f) - at) * (TAPPED_CLOSE - 1), size)
                    }
                })
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pinching = event.changes.count { it.pressed } > 1
                        if (pinching || scale > 1f) {
                            scale = (scale * event.calculateZoom()).coerceIn(1f, CLOSEST)
                            val pan = event.calculatePan()
                            val moved = within(offset + pan, size)
                            val atEdge = !pinching && abs(pan.x) > abs(pan.y) && moved.x == offset.x
                            offset = moved
                            if (!atEdge) event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
    ) { content() }
}
