package com.spacemusic.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.spacemusic.data.albums.AlbumNotices
import com.spacemusic.data.settings.AppSettings

/** Whether Android lets the library's notifications through, and the way to have it do so. */
class AlbumNoticeAccess internal constructor(val blocked: Boolean, private val ask: () -> Unit) {
    /** Asks, when they are not let through yet. */
    fun allow() {
        if (blocked) ask()
    }
}

@Composable
fun rememberAlbumNotices(): AlbumNoticeAccess {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(AlbumNotices.allowed(context)) }
    // The answer may also be given in Android's own settings.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = AlbumNotices.allowed(context) }
    var askedAt by remember { mutableLongStateOf(0L) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = granted
        // Refused for good, the question is not put again: Android answers no
        // by itself, faster than anyone could. Its settings are the way then.
        if (!granted && SystemClock.elapsedRealtime() - askedAt < UNASKED_MS) openNotificationSettings(context)
    }
    return AlbumNoticeAccess(!allowed) {
        askedAt = SystemClock.elapsedRealtime()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private const val UNASKED_MS = 400L

/** Asks, once ever, when there is a library to have news about. A no is taken for one. */
@Composable
fun AskForAlbumNotices() {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (AppSettings.askedForNotices || AlbumNotices.allowed(context)) return@LaunchedEffect
        if (!AppSettings.notifyNewAlbums.value && !AppSettings.notifyAnniversaries.value) return@LaunchedEffect
        AppSettings.askedForNotices = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private fun openNotificationSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    }
}
