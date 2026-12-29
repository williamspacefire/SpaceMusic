package com.spacemusic.playback

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.ListenableFuture
import com.spacemusic.data.model.PLAYER_ART_PX
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.guava.future
import java.io.IOException

/**
 * The media session's covers — the notification, the lock screen, the car —
 * through the app's own image loader.
 *
 * Left to itself Media3 downloads each one over a connection of its own and
 * keeps it nowhere, so every track's cover came over the wire twice: once for
 * the screen, once for the notification. This way the second reads the first's
 * copy off the disk, and the sync's when the server is away.
 */
@OptIn(UnstableApi::class)
internal class SessionCovers(private val context: Context, private val scope: CoroutineScope) : BitmapLoader {

    /** For what is not on a server: a file's own cover, or one carried in the metadata. */
    private val local = DataSourceBitmapLoader(context)

    override fun supportsMimeType(mimeType: String): Boolean = local.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = local.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        if (uri.scheme != "http" && uri.scheme != "https") return local.loadBitmap(uri)
        return scope.future {
            val request = ImageRequest.Builder(context)
                .data(uri.toString())
                .size(PLAYER_ART_PX)
                .allowHardware(false)
                // A bitmap of its own: the system scales, sends and lets go of
                // the ones it is handed, and the screen may be drawing the other.
                .memoryCachePolicy(CachePolicy.DISABLED)
                .build()
            when (val result = SingletonImageLoader.get(context).execute(request)) {
                is SuccessResult -> result.image.toBitmap()
                is ErrorResult -> throw IOException("no cover", result.throwable)
            }
        }
    }
}
