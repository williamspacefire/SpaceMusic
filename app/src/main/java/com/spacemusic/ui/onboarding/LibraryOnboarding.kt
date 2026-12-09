package com.spacemusic.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spacemusic.R

/**
 * The first-run welcome, rebuilt around what this app is: a player for the
 * listener's own server. The Navidrome/Subsonic server step is the whole app
 * answering and cannot be skipped — no server, no app. The AudioMuse-AI step
 * that follows it is optional and skippable: it improves what gets suggested,
 * it does not feed the library. The last step is not a question at all: the
 * first sync, which carries the whole catalogue onto the device and holds
 * the welcome up until it has — the screens behind this one read the cache,
 * and a fresh install with nothing in it is every feed a skeleton. The
 * welcome YouTube's sign-in once offered is gone with everything else of it.
 *
 * Raised over the app's own surface, full-screen, like the old welcome was.
 */
@Composable
internal fun LibraryOnboardingScreen(
    /** The server step, when no library is configured yet. */
    showServerStep: Boolean,
    /** The AudioMuse step, once the server exists and it does not. */
    showAudioMuseStep: Boolean,
    /** The first sync, once the questions are over and the catalogue is not yet on the device. */
    showSyncStep: Boolean,
    /** The running sync's progress — [syncDone] of [syncTotal] items through the current phase. */
    syncDone: Int,
    syncTotal: Int,
    /** The sync answered with a failure; [onRetrySync] starts it again. */
    syncFailed: Boolean,
    onAddServer: () -> Unit,
    onAddAudioMuse: () -> Unit,
    onRetrySync: () -> Unit,
    /** Only ever offered on the AudioMuse step — the server step has no skip. */
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            Modifier
                .align(Alignment.Center)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(
                    when {
                        showServerStep -> R.string.onboarding_server_title
                        showAudioMuseStep -> R.string.onboarding_audiomuse_title
                        else -> R.string.onboarding_sync_title
                    },
                ),
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(
                    when {
                        showServerStep -> R.string.onboarding_server_detail
                        showAudioMuseStep -> R.string.onboarding_audiomuse_detail
                        else -> R.string.onboarding_sync_detail
                    },
                ),
                style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(40.dp))
            when {
                // The sync is not a question to answer but a thing to watch:
                // a hairline bar and the counts stand where the other steps'
                // buttons sit, and a failed walk offers the retry.
                showSyncStep -> {
                    if (syncFailed) {
                        Text(
                            text = stringResource(R.string.onboarding_sync_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = onRetrySync,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            Text(text = stringResource(R.string.try_again), fontSize = 16.sp)
                        }
                    } else {
                        LinearProgressIndicator(
                            progress = {
                                if (syncTotal > 0) (syncDone.toFloat() / syncTotal).coerceIn(0f, 1f) else 0f
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp),
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.onboarding_sync_progress, syncDone, syncTotal),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                showAudioMuseStep || showServerStep -> Button(
                    onClick = if (showServerStep) onAddServer else onAddAudioMuse,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(
                        text = stringResource(
                            if (showServerStep) R.string.onboarding_add_server
                            else R.string.onboarding_add_audiomuse,
                        ),
                        fontSize = 16.sp,
                    )
                }
            }
            // No skip on the server step: the app has nothing to show without
            // it, so the only way past this screen is through it. No skip on
            // the sync step either — it is not asking anything. The button
            // belongs to the optional AudioMuse step alone.
            if (showAudioMuseStep) {
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onSkip) {
                    Text(
                        text = stringResource(R.string.onboarding_skip),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 15.sp,
                    )
                }
            }
        }
        // The app's own wordmark sits where the old welcome's did, so the
        // first screen still names the app.
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge.copy(
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
            ),
            color = Color.White.copy(alpha = 0.85f),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 44.dp, top = 190.dp),
        )
    }
}
