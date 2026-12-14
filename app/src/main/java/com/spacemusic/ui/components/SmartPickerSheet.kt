package com.spacemusic.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.spacemusic.R
import com.spacemusic.data.model.SearchFilter
import com.spacemusic.data.model.SearchResult
import com.spacemusic.data.model.UserPlaylist
import com.spacemusic.data.smartplaylist.RuleField
import com.spacemusic.data.smartplaylist.RuleFieldGroup
import com.spacemusic.data.smartplaylist.RuleFields
import com.spacemusic.data.smartplaylist.RuleOperator
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.subsonic.SubsonicLibraryCache
import com.spacemusic.data.subsonic.SubsonicRepository
import com.spacemusic.ui.screens.SmartPickerRequest
import com.spacemusic.ui.icons.SfIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The smart playlist editor's pickers — field, condition, value, playlist, and
 * the tag named by hand — as the host composes them: one full-height sheet at
 * a time, over the page, exactly where the add-to-playlist sheet has always
 * lived and worked. Every pick is applied through the view model and the
 * sheet closes through its state (see `PlaylistPickerSheet.closeAfter` for
 * why the closing order matters).
 *
 * The value window searches the listener's own library as the field asks:
 * artists for "artist", albums for "album", the years the library holds for
 * "year", its genres for "genre", the file types it stores for "filetype".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartPickerSheet(
    request: SmartPickerRequest,
    viewModel: com.spacemusic.ui.MainViewModel,
    playlists: List<UserPlaylist>,
    devicePlaylists: List<SmartPlaylists.Local>,
    /** Lets a picker hand the sheet over to its own second half — Other field… */
    onRequest: (SmartPickerRequest) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val closeAfter: (Runnable) -> Unit = { action ->
        if (!closing) {
            closing = true
            action.run()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RectangleShape,
        containerColor = MaterialTheme.colorScheme.background,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        properties = androidx.compose.material3.ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        BackHandler { closeAfter {} }
        Column(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding(),
        ) {
            SheetTopBarCompat(onClose = { closeAfter {} })
            when (request) {
                is SmartPickerRequest.Field -> FieldContent(
                    onServer = request.onServer,
                    allowRandom = request.allowRandom,
                    onPick = {
                        closeAfter {
                            viewModel.smartEditorSetField(request.path, request.sortIndex, request.path == null, it)
                        }
                    },
                    onCustom = {
                        closeAfter {
                            onRequest(SmartPickerRequest.Custom(request.path.orEmpty()))
                        }
                    },
                )

                is SmartPickerRequest.Custom -> CustomFieldContent(
                    onPick = { closeAfter { viewModel.smartEditorSetCustomField(request.path, it) } },
                )

                is SmartPickerRequest.Operator -> OperatorContent(
                    fieldId = request.fieldId,
                    onPick = { closeAfter { viewModel.smartEditorSetOperator(request.path, it) } },
                )

                is SmartPickerRequest.Playlist -> PlaylistContent(
                    playlists = playlists,
                    local = devicePlaylists,
                    onPick = { closeAfter { viewModel.smartEditorSetPlaylistReference(request.path, it) } },
                )

                is SmartPickerRequest.Value -> ValueContent(
                    fieldId = request.fieldId,
                    onPick = { closeAfter { viewModel.smartEditorSetValue(request.path, it) } },
                )
            }
        }
    }
}

/** The screen's status padding, without dragging the whole sheet module in. */


/** The sheet's own bar: the close on the left, the title beside it. */
@Composable
private fun SheetTopBarCompat(onClose: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(
                SfIcons.Close,
                contentDescription = stringResource(R.string.close),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
        Text(
            text = stringResource(R.string.smart_rules),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(48.dp))
    }
}

/** A small caption above a picker's list. */
@Composable
private fun PickerCaption(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 12.dp, bottom = 4.dp),
    )
}

/** The search box over a picker's list — the playlist sheet's own. */
@Composable
private fun PickerSearch(query: String, onQueryChange: (String) -> Unit, placeholder: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 22.dp, vertical = 8.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(11.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onBackground),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(24.dp)) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.clear),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** One row of a picker's list. */
@Composable
private fun PickerItemRow(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 11.dp),
    )
}

/** The pseudo-field a sort key can name: whatever order the server deals out. */
private val RANDOM_FIELD = RuleField(
    id = RuleFields.RANDOM,
    kind = com.spacemusic.data.smartplaylist.RuleValueKind.TEXT,
    group = RuleFieldGroup.OTHER,
    label = "Random",
)

@Composable
private fun FieldContent(
    onServer: Boolean,
    allowRandom: Boolean,
    onPick: (RuleField) -> Unit,
    onCustom: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    // A playlist the device works out can only be built from fields the
    // device can read; one the server evaluates may name any of them.
    val offered = remember(onServer, allowRandom) {
        RuleFields.all
            .filter { onServer || it.onDevice }
            .let { list -> if (allowRandom) list + RANDOM_FIELD else list }
    }
    val shown = remember(query, offered) {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) {
            offered
        } else {
            offered.filter { field -> words.all { field.label.lowercase().contains(it) || field.id.contains(it) } }
        }
    }
    val grouped = remember(shown) { shown.groupBy { it.group } }

    PickerSearch(
        query = query,
        onQueryChange = { query = it },
        placeholder = stringResource(R.string.smart_find_field),
    )
    LazyColumn(
        state = rememberLazyListState(),
        modifier = Modifier,
        contentPadding = WindowInsets.navigationBars.asPaddingValues(),
    ) {
        grouped.forEach { (group, fields) ->
            item(key = "h:${group.name}") { PickerCaption(groupTitleCompat(group)) }
            items(fields, key = { it.id }) { field ->
                PickerItemRow(field.label) { onPick(field) }
            }
        }
        if (!allowRandom) {
            item(key = "custom") {
                PickerItemRow(stringResource(R.string.smart_other_field), onCustom)
            }
        }
    }
}

@Composable
private fun groupTitleCompat(group: RuleFieldGroup): String = stringResource(
    when (group) {
        RuleFieldGroup.TRACK -> R.string.smart_group_track
        RuleFieldGroup.CREDITS -> R.string.smart_group_credits
        RuleFieldGroup.LISTENING -> R.string.smart_group_listening
        RuleFieldGroup.ALBUM -> R.string.smart_group_album
        RuleFieldGroup.ARTIST -> R.string.smart_group_artist
        RuleFieldGroup.AUDIO -> R.string.smart_group_audio
        RuleFieldGroup.FILE -> R.string.smart_group_file
        RuleFieldGroup.TAGS -> R.string.smart_group_tags
        RuleFieldGroup.MUSICBRAINZ -> R.string.smart_group_musicbrainz
        RuleFieldGroup.OTHER -> R.string.smart_group_other
    },
)

@Composable
private fun CustomFieldContent(onPick: (String) -> Unit) {
    var typed by remember { mutableStateOf("") }
    Column(Modifier.padding(horizontal = 22.dp)) {
        Text(
            text = stringResource(R.string.smart_other_field_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        PillTextField(
            value = typed,
            onValueChange = { typed = it },
            placeholder = stringResource(R.string.smart_field),
        )
        Spacer(Modifier.height(14.dp))
        androidx.compose.material3.Button(
            onClick = { if (typed.isNotBlank()) onPick(typed) },
            enabled = typed.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.save_name))
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun OperatorContent(
    fieldId: String,
    onPick: (RuleOperator) -> Unit,
) {
    val operators = RuleFields.of(fieldId)?.operators ?: RuleOperator.entries
    LazyColumn(
        state = rememberLazyListState(),
        contentPadding = WindowInsets.navigationBars.asPaddingValues(),
    ) {
        items(operators, key = { it.wire }) { operator ->
            com.spacemusic.ui.components.ActionRow(
                icon = SfIcons.FilterAlt,
                label = operatorLabelCompat(operator),
                onClick = { onPick(operator) },
            )
        }
    }
}

@Composable
private fun operatorLabelCompat(operator: RuleOperator): String = stringResource(
    when (operator) {
        RuleOperator.IS -> R.string.smart_op_is
        RuleOperator.IS_NOT -> R.string.smart_op_is_not
        RuleOperator.GREATER_THAN -> R.string.smart_op_greater
        RuleOperator.LESS_THAN -> R.string.smart_op_less
        RuleOperator.BEFORE -> R.string.smart_op_before
        RuleOperator.AFTER -> R.string.smart_op_after
        RuleOperator.CONTAINS -> R.string.smart_op_contains
        RuleOperator.DOES_NOT_CONTAIN -> R.string.smart_op_not_contains
        RuleOperator.STARTS_WITH -> R.string.smart_op_starts
        RuleOperator.ENDS_WITH -> R.string.smart_op_ends
        RuleOperator.BETWEEN -> R.string.smart_op_between
        RuleOperator.IN_THE_LAST -> R.string.smart_op_in_last
        RuleOperator.NOT_IN_THE_LAST -> R.string.smart_op_not_in_last
        RuleOperator.IN_PLAYLIST -> R.string.smart_op_in_playlist
        RuleOperator.NOT_IN_PLAYLIST -> R.string.smart_op_not_in_playlist
        RuleOperator.IS_MISSING -> R.string.smart_op_missing
        RuleOperator.IS_PRESENT -> R.string.smart_op_present
    },
)

@Composable
private fun PlaylistContent(
    playlists: List<UserPlaylist>,
    local: List<SmartPlaylists.Local>,
    onPick: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val all = remember(playlists, local) {
        playlists.map { it.playlistId to it.title } + local.map { it.id to it.name }
    }
    val shown = remember(query, all) {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) all
        else all.filter { (_, title) -> words.all { title.lowercase().contains(it) } }
    }
    PickerSearch(
        query = query,
        onQueryChange = { query = it },
        placeholder = stringResource(R.string.smart_find_field),
    )
    LazyColumn(
        state = rememberLazyListState(),
        contentPadding = WindowInsets.navigationBars.asPaddingValues(),
    ) {
        items(shown, key = { it.first }) { (id, title) ->
            PickerItemRow(title) { onPick(id) }
        }
    }
}

/**
 * The value of a rule, in one window: type it by hand, or search the
 * listener's own library as the field asks — artists for "artist", albums
 * for "album", the years the library holds for "year", its genres for
 * "genre", the file types it stores for "filetype". What the library can
 * list comes up on its own; what needs a query (artists, albums) answers
 * as it is typed. Either way the pick lands the same.
 */
@Composable
private fun ValueContent(
    fieldId: String,
    onPick: (String) -> Unit,
) {
    val id = fieldId.lowercase()
    val searchable = id in SEARCHABLE_VALUE_IDS
    var manual by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    val values by produceState<List<String>?>(null, fieldId, query) {
        when {
            id == "genre" -> {
                val genres = SubsonicLibraryCache.cachedGenres()
                val needle = query.trim().lowercase()
                value = (if (needle.isBlank()) genres else genres.filter { it.lowercase().contains(needle) }).take(20)
            }

            id == "year" -> {
                val years = SubsonicLibraryCache.cachedSongs()
                    .mapNotNull { it.year }
                    .distinct()
                    .sortedDescending()
                val needle = query.trim()
                value = (if (needle.isBlank()) years else years.filter { it.toString().contains(needle) })
                    .map { it.toString() }
                    .take(30)
            }

            id == "filetype" -> {
                val types = SubsonicLibraryCache.cachedSongs()
                    .mapNotNull { it.suffix?.lowercase() }
                    .distinct()
                    .sorted()
                val needle = query.trim().lowercase()
                value = (if (needle.isBlank()) types else types.filter { it.contains(needle) }).take(20)
            }

            // Artists and albums answer a typed search; before a single
            // keystroke the window already offers a random draw from the
            // synced library, so there is never an empty window to stare at.
            id == "artist" || id == "albumartist" -> {
                val needle = query.trim()
                if (needle.isBlank()) {
                    value = SubsonicLibraryCache.cachedArtists()
                        .map { it.name }
                        .distinct()
                        .shuffled()
                        .take(14)
                } else {
                    delay(400)
                    value = SubsonicRepository.search(needle, SearchFilter.ARTISTS)
                        .getOrDefault(emptyList())
                        .filterIsInstance<SearchResult.Browse>()
                        .map { it.item.title }
                        .distinct()
                        .take(20)
                }
            }

            id == "album" -> {
                val needle = query.trim()
                if (needle.isBlank()) {
                    value = SubsonicLibraryCache.cachedAlbums()
                        .map { it.name }
                        .distinct()
                        .shuffled()
                        .take(14)
                } else {
                    delay(400)
                    value = SubsonicRepository.search(needle, SearchFilter.ALBUMS)
                        .getOrDefault(emptyList())
                        .filterIsInstance<SearchResult.Browse>()
                        .map { it.item.title }
                        .distinct()
                        .take(20)
                }
            }

            else -> value = null
        }
    }

    Column(Modifier.fillMaxWidth().imePadding()) {
        // The manual way in, first: every field can be typed, searchable or not.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PillTextField(
                value = manual,
                onValueChange = { manual = it },
                placeholder = stringResource(R.string.smart_type_value),
                modifier = Modifier.weight(1f),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onDone = { if (manual.isNotBlank()) onPick(manual) },
                ),
            )
            androidx.compose.material3.Button(
                onClick = { if (manual.isNotBlank()) onPick(manual) },
                enabled = manual.isNotBlank(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(stringResource(R.string.smart_apply))
            }
        }

        if (searchable) {
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
            PickerSearch(
                query = query,
                onQueryChange = { query = it },
                placeholder = stringResource(R.string.smart_search_value),
            )
            when {
                values == null && query.isNotBlank() -> Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp),
                ) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                }

                values == null || values!!.isEmpty() -> Text(
                    text = stringResource(R.string.smart_no_matches),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp),
                )

                else -> LazyColumn(
                    state = rememberLazyListState(),
                    contentPadding = WindowInsets.navigationBars.asPaddingValues(),
                ) {
                    items(values!!.distinct(), key = { it }) { value ->
                        PickerItemRow(value) { onPick(value) }
                    }
                }
            }
        } else {
            Spacer(Modifier.height(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()))
        }
    }
}

/** The fields whose value the library can list outright or search for. */
private val SEARCHABLE_VALUE_IDS = setOf("artist", "albumartist", "album", "genre", "year", "filetype")

/** The fields whose list the library holds outright, no query needed. */
private fun isListable(id: String): Boolean = id in setOf("genre", "year", "filetype")
