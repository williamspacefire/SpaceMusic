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
 * it does not feed the library. The welcome YouTube's sign-in once offered is
 * gone with everything else of it.
 *
 * Raised over the app's own surface, full-screen, like the old welcome was.
 */
@Composable
internal fun LibraryOnboardingScreen(
    /** The server step, when no library is configured yet. */
    showServerStep: Boolean,
    /** The AudioMuse step, once the server exists and it does not. */
    showAudioMuseStep: Boolean,
    onAddServer: () -> Unit,
    onAddAudioMuse: () -> Unit,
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
                    if (showServerStep) R.string.onboarding_server_title
                    else R.string.onboarding_audiomuse_title,
                ),
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(
                    if (showServerStep) R.string.onboarding_server_detail
                    else R.string.onboarding_audiomuse_detail,
                ),
                style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(40.dp))
            Button(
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
            // No skip on the server step: the app has nothing to show without
            // it, so the only way past this screen is through it. The button
            // belongs to the optional AudioMuse step alone.
            if (!showServerStep) {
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
