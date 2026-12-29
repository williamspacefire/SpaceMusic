package com.spacemusic.data.albums

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import com.spacemusic.R
import com.spacemusic.data.TrackLog
import com.spacemusic.data.subsonic.SubsonicAlbum
import com.spacemusic.data.subsonic.SubsonicClient
import com.spacemusic.ui.inAppLanguage

/** The notifications about the library's albums: one that arrived, and one whose day it is. */
internal object AlbumNotices {

    private const val TAG = "SpaceMusic"
    private const val NEW_CHANNEL = "new_albums"
    private const val ANNIVERSARY_CHANNEL = "album_anniversaries"
    private const val GROUP = "new_albums"
    private const val SUMMARY_ID = 0x5A10
    private const val ANNIVERSARY_ID = 0x5A11

    /** Up to this many arrive each with its own cover; more than that is a list. */
    private const val EACH = 3
    private const val LISTED = 6
    private const val COVER_PX = 600

    /** Whether the system lets the app post at all. */
    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    suspend fun announceNew(appContext: Context, albums: List<SubsonicAlbum>, subsonic: SubsonicClient) {
        if (albums.isEmpty() || !allowed(appContext)) return
        val context = appContext.inAppLanguage()
        val channel = channel(context, NEW_CHANNEL, R.string.notify_new_albums)
        if (albums.size > EACH) {
            val lines = NotificationCompat.InboxStyle()
            albums.take(LISTED).forEach { lines.addLine(it.line()) }
            if (albums.size > LISTED) lines.setSummaryText(context.getString(R.string.album_notice_more, albums.size - LISTED))
            post(
                context, SUMMARY_ID,
                builder(context, channel)
                    .setContentTitle(context.getString(R.string.album_notice_new_many, albums.size))
                    .setContentText(albums.joinToString(", ") { it.name })
                    .setStyle(lines)
                    .setLargeIcon(cover(context, albums.first(), subsonic))
                    .setContentIntent(AlbumDeepLink.intent(context, null))
                    .build(),
            )
            return
        }
        albums.forEach { album ->
            val cover = cover(context, album, subsonic)
            post(
                context, idOf(album),
                builder(context, channel)
                    .setContentTitle(album.name)
                    .setContentText(context.getString(R.string.album_notice_new, album.artist))
                    .pictured(cover)
                    .setContentIntent(AlbumDeepLink.intent(context, album))
                    .setGroup(GROUP.takeIf { albums.size > 1 })
                    .build(),
            )
        }
        if (albums.size > 1) {
            post(
                context, SUMMARY_ID,
                builder(context, channel)
                    .setContentTitle(context.getString(R.string.album_notice_new_many, albums.size))
                    .setContentText(albums.joinToString(", ") { it.name })
                    .setContentIntent(AlbumDeepLink.intent(context, null))
                    .setGroup(GROUP)
                    .setGroupSummary(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .build(),
            )
        }
    }

    /** One notification for the day, about the first of [turned]; the others are named under it. */
    suspend fun announceAnniversaries(appContext: Context, turned: List<Anniversaries.Turned>, subsonic: SubsonicClient?) {
        if (turned.isEmpty() || !allowed(appContext)) return
        val context = appContext.inAppLanguage()
        val channel = channel(context, ANNIVERSARY_CHANNEL, R.string.notify_anniversaries)
        val (album, years) = turned.first()
        val others = turned.drop(1)
        val text = context.resources.getQuantityString(R.plurals.album_notice_anniversary, years, album.artist, years)
        val notification = builder(context, channel)
            .setContentTitle(album.name)
            .setContentText(text)
            .setContentIntent(AlbumDeepLink.intent(context, album))
        val cover = subsonic?.let { cover(context, album, it) }
        if (others.isEmpty()) {
            notification.pictured(cover)
        } else {
            val also = others.take(LISTED).joinToString("\n") { "${it.album.line()} · ${it.years}" }
            notification.setLargeIcon(cover)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$text\n\n${context.getString(R.string.album_notice_also_today)}\n$also"))
        }
        post(context, ANNIVERSARY_ID, notification.build())
    }

    private fun SubsonicAlbum.line() = if (artist.isBlank()) name else "$name — $artist"

    private fun idOf(album: SubsonicAlbum) = album.id.hashCode() or 0x40000000

    private fun builder(context: Context, channel: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification_logo)
        .setAutoCancel(true)
        .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)

    /** The cover beside the text, and across the notification once it is pulled open. */
    private fun NotificationCompat.Builder.pictured(cover: Bitmap?) = apply {
        if (cover == null) return@apply
        setLargeIcon(cover)
        setStyle(NotificationCompat.BigPictureStyle().bigPicture(banner(cover)).bigLargeIcon(null as Bitmap?))
    }

    private fun channel(context: Context, id: String, name: Int): String {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(id, context.getString(name), NotificationManager.IMPORTANCE_DEFAULT).apply { setShowBadge(false) },
        )
        return id
    }

    private fun post(context: Context, id: Int, notification: Notification) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.notify(id, notification) }
            .onFailure { TrackLog.w(TAG, "album notice not posted: ${it.message}") }
    }

    private suspend fun cover(context: Context, album: SubsonicAlbum, subsonic: SubsonicClient): Bitmap? {
        val url = album.coverArt?.let { subsonic.coverArtUrl(it, COVER_PX) } ?: return null
        val request = ImageRequest.Builder(context).data(url).size(COVER_PX).precision(Precision.INEXACT).allowHardware(false).build()
        return (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
    }

    /**
     * The cover whole, over a wash of its own colours. A notification's
     * picture is wide, and a square one set there loses its top and bottom.
     */
    private fun banner(cover: Bitmap): Bitmap {
        val width = COVER_PX * 2
        val height = COVER_PX
        val out = createBitmap(width, height)
        val canvas = Canvas(out)
        // Shrunk to a few pixels and drawn large, a picture is its own blur.
        val wash = cover.scale(WASH_PX, WASH_PX)
        val smooth = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(wash, null, RectF(0f, -height / 2f, width.toFloat(), height * 1.5f), smooth)
        canvas.drawColor(Color.argb(70, 0, 0, 0))
        val side = height * 0.8f
        val left = (width - side) / 2f
        val top = (height - side) / 2f
        smooth.shader = BitmapShader(cover, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(
                Matrix().apply {
                    setScale(side / cover.width, side / cover.height)
                    postTranslate(left, top)
                },
            )
        }
        canvas.drawRoundRect(RectF(left, top, left + side, top + side), CORNER_PX, CORNER_PX, smooth)
        return out
    }

    private const val WASH_PX = 8
    private const val CORNER_PX = 20f
}
