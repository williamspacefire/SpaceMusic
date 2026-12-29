package com.spacemusic.ui.screens

import com.spacemusic.ui.icons.SfIcons
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.spacemusic.ui.components.IosSwitch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spacemusic.R
import com.spacemusic.data.settings.AppSettings
import com.spacemusic.data.smb.SmbRepository
import com.spacemusic.data.webdav.WebDavRepository
import com.spacemusic.data.sources.SourceConfig
import com.spacemusic.data.sources.SourceHealth
import com.spacemusic.data.sources.SourceKind
import com.spacemusic.data.sources.SourceRegistry
import dev.chrisbanes.haze.HazeState
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where the app gets audio from: the listener's own server, and the shares
 * their files may also sit on.
 */
@Composable
fun SourcesScreen(
    contentPadding: PaddingValues,
    /**
     * Asks the activity to open the editor for a server.
     *
     * Raised rather than drawn here, and not as a style preference: this screen
     * sits inside the subtree carrying `hazeSource`, so a frosted card drawn
     * from within it is part of the very layer it samples and comes out with no
     * background at all. Hosting it at the activity — where every other alert
     * in this app already lives — is also what lets the scrim cover the tab bar
     * and the mini player.
     */
    onEditSource: (SourceConfig) -> Unit,
    /**
     * Asks the activity to open the WebDAV editor — raised for the same
     * reason as [onEditSource]: the frosted alert cannot be drawn from inside
     * this subtree.
     */
    onEditWebDav: () -> Unit,
    /** As [onEditWebDav], for the SMB share editor. */
    onEditSmb: () -> Unit,
    /** As [onEditWebDav], for the AudioMuse-AI editor. */
    onEditAudiomuse: () -> Unit,
    /**
     * Asks the activity to open the Navidrome/Subsonic server editor, for a
     * server not configured yet — raised for the same reason as
     * [onEditSource], which is how one already here is edited.
     */
    onAddSubsonic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val configs by SourceRegistry.configs.collectAsStateWithLifecycle()
    val webdavUrl by AppSettings.webdavUrl.collectAsStateWithLifecycle()
    val webdavUsername by AppSettings.webdavUsername.collectAsStateWithLifecycle()
    val webdavPassword by AppSettings.webdavPassword.collectAsStateWithLifecycle()
    val smbHost by AppSettings.smbHost.collectAsStateWithLifecycle()
    val smbShare by AppSettings.smbShare.collectAsStateWithLifecycle()
    val smbUsername by AppSettings.smbUsername.collectAsStateWithLifecycle()
    val smbPassword by AppSettings.smbPassword.collectAsStateWithLifecycle()

    /** Last known reachability per source, filled in as the probes come back. */
    val health = remember { mutableStateMapOf<String, SourceHealth>() }

    // Every server is asked whether it answers: the only feedback that an
    // address or a password stopped being right.
    val probeKey = configs.joinToString { "${it.id}@${it.baseUrl}@${it.username}" }
    LaunchedEffect(probeKey) {
        configs.filter { it.isComplete }.forEach { config ->
            val source = SourceRegistry.instance(config.id) ?: return@forEach
            health[config.id] = withContext(Dispatchers.IO) {
                runCatching { source.health() }
                    .getOrElse { SourceHealth.Unreachable(it.message ?: "Failed") }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.source))

        SettingsGroup(header = stringResource(R.string.sources_servers)) {
            configs.forEach { config ->
                SourceRow(
                    config = config,
                    health = health[config.id],
                    onClick = { onEditSource(config) },
                    onToggle = { enabled -> SourceRegistry.setEnabled(config.id, enabled) },
                )
                RowDivider()
            }
            AddSubsonicRow(onClick = onAddSubsonic)
        }

        // A folder of files rather than a server that knows what is in them,
        // so it gets its own group. The editor is raised to the activity like
        // every other alert.
        RemoteLibrarySection(
            icon = SfIcons.Cloud,
            title = stringResource(R.string.webdav),
            description = stringResource(R.string.webdav_description),
            subtitle = if (webdavUrl.isBlank()) {
                stringResource(R.string.webdav_not_configured)
            } else if (webdavUsername.isNotBlank()) {
                "$webdavUrl · $webdavUsername"
            } else {
                webdavUrl
            },
            listSubtitle = stringResource(R.string.webdav_subtitle),
            disconnectTitle = stringResource(R.string.webdav_disconnect),
            configured = webdavUrl.isNotBlank(),
            testFailedRes = R.string.webdav_test_failed,
            onEdit = onEditWebDav,
            onTest = {
                WebDavRepository.testConnection(webdavUrl, webdavUsername, webdavPassword)
            },
            onDisconnect = { AppSettings.clearWebDav() },
        )

        // The same on a file share.
        RemoteLibrarySection(
            icon = SfIcons.Storage,
            title = stringResource(R.string.smb),
            description = stringResource(R.string.smb_description),
            subtitle = if (smbHost.isBlank() || smbShare.isBlank()) {
                stringResource(R.string.smb_not_configured)
            } else if (smbUsername.isNotBlank()) {
                "$smbHost · $smbShare · $smbUsername"
            } else {
                "$smbHost · $smbShare"
            },
            listSubtitle = stringResource(R.string.smb_subtitle),
            disconnectTitle = stringResource(R.string.smb_disconnect),
            configured = smbHost.isNotBlank() && smbShare.isNotBlank(),
            testFailedRes = R.string.smb_test_failed,
            onEdit = onEditSmb,
            onTest = {
                SmbRepository.testConnection(
                    smbHost,
                    smbShare,
                    AppSettings.smbBasePath.value,
                    smbUsername,
                    smbPassword,
                )
            },
            onDisconnect = { AppSettings.clearSmb() },
        )

        // The recommendation layer over the catalogue above: an AudioMuse-AI
        // server that has analysed the same library the app plays from. Kept
        // in its own group because it answers a different question — the
        // servers say "where do tracks come from",
        // this says "what should play next" — and it earns its place only
        // when a Subsonic source is configured, since its answers name that
        // server's tracks.
        val subsonicConfigured = configs.any { it.kind == SourceKind.SUBSONIC && it.isComplete }
        if (subsonicConfigured) {
            val audiomuseUrl by AppSettings.audiomuseUrl.collectAsStateWithLifecycle()
            val audiomuseKey by AppSettings.audiomuseApiKey.collectAsStateWithLifecycle()
            RemoteLibrarySection(
                icon = SfIcons.GraphicEq,
                title = stringResource(R.string.audiomuse),
                description = stringResource(R.string.audiomuse_detail),
                subtitle = audiomuseUrl.ifBlank { stringResource(R.string.webdav_not_configured) },
                listSubtitle = "",
                disconnectTitle = stringResource(R.string.audiomuse_disconnect),
                configured = audiomuseUrl.isNotBlank(),
                testFailedRes = R.string.webdav_test_failed,
                onEdit = onEditAudiomuse,
                onTest = {
                    runCatching {
                        com.spacemusic.data.audiomuse.AudioMuseClient(
                            baseUrl = audiomuseUrl,
                            authHeader = audiomuseKey.takeIf { it.isNotBlank() }?.let { "Bearer $it" },
                        ).health()
                    }.fold(
                        onSuccess = { healthy ->
                            if (healthy) Result.success(Unit) else Result.failure(IllegalStateException("Unhealthy"))
                        },
                        onFailure = { Result.failure(it) },
                    )
                },
                onDisconnect = { AppSettings.clearAudiomuse() },
            )
        }

        Spacer(Modifier.height(32.dp))
    }

}


/**
 * A personal library section: the server row, plus test and disconnect rows
 * once something is configured. Shared by WebDAV and SMB, which differ only
 * in what "configured" means and which repository answers the test — the
 * test state lives here rather than in the screen, so each section tracks
 * its own result.
 */
@Composable
private fun RemoteLibrarySection(
    icon: ImageVector,
    title: String,
    description: String,
    subtitle: String,
    listSubtitle: String,
    disconnectTitle: String,
    configured: Boolean,
    testFailedRes: Int,
    onEdit: () -> Unit,
    onTest: suspend () -> Result<Unit>,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    SettingsGroup(header = title, footer = description) {
        SettingsRow(icon = icon, title = title, subtitle = subtitle, onClick = onEdit)
        if (configured) {
            RowDivider()
            SettingsRow(
                icon = SfIcons.Dns,
                title = if (testing) {
                    stringResource(R.string.testing)
                } else {
                    testResult ?: stringResource(R.string.test)
                },
                subtitle = listSubtitle,
                onClick = {
                    if (testing) return@SettingsRow
                    testing = true
                    testResult = null
                    scope.launch {
                        onTest().fold(
                            onSuccess = {
                                testResult = context.getString(R.string.connected)
                            },
                            onFailure = {
                                testResult = context.getString(
                                    testFailedRes,
                                    it.message ?: context.getString(R.string.failed),
                                )
                            },
                        )
                        testing = false
                    }
                },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.DeleteSweep,
                title = disconnectTitle,
                onClick = {
                    onDisconnect()
                    testResult = null
                },
            )
        }
    }
}
/** The one row on this screen that adds a server rather than describing one. */
@Composable
private fun AddSubsonicRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 60.dp)
            .padding(horizontal = ROW_INSET, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(24.dp))
        Icon(
            imageVector = SfIcons.Dns,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(ICON_SIZE),
        )
        Spacer(Modifier.width(ICON_GAP))
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.add_subsonic),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.add_subsonic_detail),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun SourceRow(
    config: SourceConfig,
    health: SourceHealth?,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val dimmed = if (config.enabled) 1f else 0.4f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 60.dp)
            .padding(horizontal = ROW_INSET, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = when (config.kind) {
                SourceKind.SUBSONIC -> SfIcons.Dns
            },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier
                .size(ICON_SIZE)
                .alpha(dimmed),
        )
        Spacer(Modifier.width(ICON_GAP))
        Column(
            Modifier
                .weight(1f)
                .alpha(dimmed),
        ) {
            Text(
                text = config.displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = config.statusLine(health),
                style = MaterialTheme.typography.bodyMedium,
                // Only a rejection is coloured. A server that is merely down
                // will be up again without anyone doing anything, and painting
                // that red trains people to ignore the colour by the time it
                // means something.
                color = if (health is SourceHealth.Rejected) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                // No line limit: an error is only useful read in full, so the
                // row grows to fit it.
            )
        }
        Spacer(Modifier.width(8.dp))
        IosSwitch(
            checked = config.enabled,
            onCheckedChange = onToggle,
        )
    }
}

/** The second line of a row: what this server is, or what is wrong with it. */
@Composable
private fun SourceConfig.statusLine(health: SourceHealth?): String = when {
    !isComplete -> stringResource(R.string.source_setup_required)
    health is SourceHealth.Ok -> health.detail?.takeIf { it.isNotBlank() } ?: stringResource(R.string.connected)
    health is SourceHealth.Rejected -> health.reason
    health is SourceHealth.Unreachable -> stringResource(R.string.source_unreachable, health.reason)
    else -> stringResource(R.string.checking)
}

/**
 * The editor for a Navidrome/Subsonic server: address, username, password.
 *
 * Test pings the server with exactly what was typed and reports
 * the server's own version line — which is both the friendliest success
 * message available and the one that confirms the credentials work, not
 * just that something answered on that port.
 */
@Composable
internal fun SubsonicEditorAlert(
    hazeState: HazeState,
    config: SourceConfig,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onDelete: () -> Unit,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val isNew = SourceRegistry.config(config.id) == null
    var baseUrl by remember { mutableStateOf(config.baseUrl) }
    var username by remember { mutableStateOf(config.username) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsGood by remember { mutableStateOf(false) }

    val connected = stringResource(R.string.connected)
    val duplicate = stringResource(R.string.source_already_added)

    /**
     * Test and Save run the same question: a Save
     * that skipped the probe could store credentials nobody verified, and
     * the sources row would then show a wrong-password red until the next
     * visit to this screen explained it.
     */
    fun run(thenSave: Boolean) {
        busy = true
        status = null
        scope.launch {
            val candidate = config.copy(
                kind = SourceKind.SUBSONIC,
                baseUrl = baseUrl.trim().trimEnd('/'),
                username = username.trim(),
            )
            val health = withContext(Dispatchers.IO) {
                if (candidate.baseUrl.isBlank() || candidate.username.isBlank() || password.isBlank()) {
                    SourceHealth.Rejected("Server address, username and password are all needed")
                } else {
                    runCatching {
                        com.spacemusic.data.subsonic.SubsonicClient(
                            baseUrl = candidate.baseUrl,
                            username = candidate.username,
                            password = password,
                        ).ping()
                    }.fold(
                        onSuccess = { info ->
                            SourceHealth.Ok(
                                listOfNotNull(
                                    info.type.ifBlank { null },
                                    info.version.ifBlank { null },
                                ).joinToString(" ").ifBlank { connected },
                            )
                        },
                        onFailure = { failure ->
                            if (failure is com.spacemusic.data.subsonic.SubsonicException &&
                                failure.isAuthFailure
                            ) {
                                SourceHealth.Rejected(failure.message ?: "Wrong username or password")
                            } else {
                                SourceHealth.Unreachable(failure.message ?: "Couldn't reach the server")
                            }
                        },
                    )
                }
            }
            // A server already configured under this address is worth knowing
            // on Test as well as Save — twice the same library is twice the
            // search time on every track for no second answer.
            val alreadyHere = health.takeIf { it.isOk }
                ?.let { SourceRegistry.duplicateOf(candidate.baseUrl, exceptId = config.id.takeUnless { isNew }) }
                ?.let { existing -> String.format(duplicate, existing.displayName) }
            statusIsGood = health.isOk && alreadyHere == null
            status = alreadyHere
                ?: when (health) {
                    is SourceHealth.Ok -> health.detail
                    is SourceHealth.Rejected -> health.reason
                    is SourceHealth.Unreachable -> health.reason
                }
            busy = false
            if (thenSave && health.isOk && alreadyHere == null) {
                if (isNew) SourceRegistry.add(candidate) else SourceRegistry.update(candidate)
                SourceRegistry.setSubsonicPassword(candidate.id, password)
                onSaved()
            }
        }
    }

    com.spacemusic.ui.components.ServerEditorAlert(
        hazeState = hazeState,
        title = if (isNew) stringResource(R.string.add_subsonic) else config.displayName,
        description = stringResource(R.string.subsonic_url_description),
        fields = listOf(
            com.spacemusic.ui.components.EditorField(
                value = baseUrl,
                onChange = { baseUrl = it; status = null },
                placeholder = "https://music.example.com",
                keyboardType = KeyboardType.Uri,
            ),
            com.spacemusic.ui.components.EditorField(
                value = username,
                onChange = { username = it; status = null },
                placeholder = stringResource(R.string.username),
                keyboardType = KeyboardType.Text,
            ),
            com.spacemusic.ui.components.EditorField(
                value = password,
                onChange = { password = it; status = null },
                placeholder = stringResource(R.string.password),
                keyboardType = KeyboardType.Password,
                isPassword = true,
            ),
        ),
        status = status,
        statusIsGood = statusIsGood,
        testing = busy,
        canSubmit = baseUrl.isNotBlank() && username.isNotBlank(),
        onTest = { run(thenSave = false) },
        onSave = { run(thenSave = true) },
        removeLabel = stringResource(R.string.remove_source),
        onRemove = if (isNew) null else onDelete,
        onDismiss = onDismiss,
    )
}
