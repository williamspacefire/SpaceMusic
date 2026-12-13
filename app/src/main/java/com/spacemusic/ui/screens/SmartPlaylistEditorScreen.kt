package com.spacemusic.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.collectAsState
import com.spacemusic.R
import com.spacemusic.data.smartplaylist.RuleExpression
import com.spacemusic.data.smartplaylist.RuleField
import com.spacemusic.data.smartplaylist.RuleFields
import com.spacemusic.data.smartplaylist.RuleMatch
import com.spacemusic.data.smartplaylist.RuleOperator
import com.spacemusic.data.smartplaylist.RuleValueKind
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.smartplaylist.SmartRuleTree
import com.spacemusic.ui.components.IosSwitch
import com.spacemusic.ui.components.PAGE_GUTTER
import com.spacemusic.ui.components.PillSegmentedControl
import com.spacemusic.ui.components.PillTextField
import com.spacemusic.ui.icons.SfIcons

/**
 * What a rule row asks the host to open a window for. The windows themselves
 * are composed by the host, over the page — the same arrangement as the
 * add-to-playlist sheet, which is why it works — because a window hung off a
 * route's own composition proved unreliable.
 */
sealed interface SmartPickerRequest {
    /**
     * Which field a rule ([path]) or a sort key ([sortIndex]) orders by;
     * [allowRandom] is the sort key's extra option. A null [path] names a
     * sort key.
     */
    data class Field(
        val onServer: Boolean,
        val allowRandom: Boolean,
        val path: List<Int>? = null,
        val sortIndex: Int = 0,
    ) : SmartPickerRequest

    /** A tag named by hand, exactly as the server stores it. */
    data class Custom(val path: List<Int>) : SmartPickerRequest

    /** How one field's value is read. */
    data class Operator(val path: List<Int>, val fieldId: String) : SmartPickerRequest

    /** The playlist a rule looks inside. */
    data class Playlist(val path: List<Int>) : SmartPickerRequest

    /** The value of a rule, searched over the listener's own library. */
    data class Value(val path: List<Int>, val fieldId: String) : SmartPickerRequest
}

/**
 * The smart playlist editor: the rules a playlist is picked by, its order and
 * its size.
 *
 * Where the playlist lands was decided when the editor opened — see
 * `MainViewModel.openSmartEditor`. A server that holds smart playlists itself
 * stores and evaluates them (Navidrome's own API, the one the Subsonic API
 * has no equivalent of); one that doesn't leaves the playlist on this device,
 * worked out against the synced library, and the editor then shows how many
 * tracks match as it is typed into.
 *
 * The form lives in the view model (`MainViewModel.smartEditor`), so the
 * pickers — field, condition, value, playlist — can be windows composed by
 * the host over this page and still apply their picks here. The value window
 * searches the listener's own library: artists answer "artist", albums answer
 * "album", "year" offers only the years the library actually holds. Booleans
 * are a Yes/No selector; nothing asks to be typed blind that the library
 * could have answered.
 *
 * The rules are written and read in the server's own format, so a playlist
 * made here is understood by every other client of that server, and one made
 * elsewhere opens here with its rules intact.
 */
@Composable
fun SmartPlaylistEditorScreen(
    /** The playlist being edited, as a browse id — null to make a new one. */
    browseId: String?,
    viewModel: com.spacemusic.ui.MainViewModel,
    /** Unused — the editor asks through the view model. Kept for the host's call shape. */
    onRequest: (SmartPickerRequest) -> Unit = {},
    /** Opens what was saved, as the playlist page it now is, under its name. */
    onOpen: (String, String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.smartEditor.collectAsState()
    val loaded = state
    if (loaded == null) {
        Column(
            modifier
                .fillMaxSize()
                .padding(contentPadding),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(strokeWidth = 2.5.dp, modifier = Modifier.size(26.dp))
        }
        return
    }
    // The form belongs to the view model, which outlives this page; leaving
    // the page (back) closes the form, whether a save already did or not.
    DisposableEffect(Unit) {
        onDispose { viewModel.closeSmartEditor() }
    }
    SmartPlaylistEditorContent(
        state = loaded,
        viewModel = viewModel,
        onRequest = onRequest,
        onOpen = onOpen,
        contentPadding = contentPadding,
        modifier = modifier,
    )
}

@Composable
private fun SmartPlaylistEditorContent(
    state: com.spacemusic.ui.MainViewModel.SmartEditorState,
    viewModel: com.spacemusic.ui.MainViewModel,
    onRequest: (SmartPickerRequest) -> Unit,
    onOpen: (String, String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val locked = state.locked
    var error by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }

    // How many tracks match as it stands — worked out on this device, so only
    // a device's own playlist has an honest figure.
    val matches by viewModel.smartEditorMatches.collectAsState()

    // What an "in playlist" rule names, once it has chosen — every playlist
    // this account holds, by the id its rules carry.
    val accountPlaylists by viewModel.playlists.collectAsState()
    val devicePlaylists by SmartPlaylists.local.collectAsState()
    val playlistNames = remember(accountPlaylists, devicePlaylists) {
        accountPlaylists.associate { it.playlistId to it.title } +
            devicePlaylists.associate { it.id to it.name }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = PAGE_GUTTER)
            .padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = stringResource(if (state.onServer) R.string.smart_server_picks else R.string.smart_device_picks),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.8f),
        )

        if (state.unreadable) {
            Text(
                text = stringResource(R.string.smart_unreadable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (locked) {
            Text(
                text = stringResource(R.string.smart_not_editable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PillTextField(
            value = state.name,
            onValueChange = viewModel::smartEditorSetName,
            placeholder = stringResource(R.string.name),
            enabled = !locked,
        )
        PillTextField(
            value = state.comment,
            onValueChange = viewModel::smartEditorSetComment,
            placeholder = stringResource(R.string.smart_description_hint),
            enabled = !locked,
        )
        if (state.onServer && !locked) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { viewModel.smartEditorSetPublic(!state.public) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.smart_public),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = stringResource(R.string.smart_public_detail),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                IosSwitch(checked = state.public, onCheckedChange = { viewModel.smartEditorSetPublic(it) })
            }
        }

        SectionCaption(stringResource(R.string.smart_rules))
        if (!locked) {
            PillSegmentedControl(
                options = listOf(
                    stringResource(R.string.smart_match_all),
                    stringResource(R.string.smart_match_any),
                ),
                selectedIndex = if (state.root.match == RuleMatch.ANY) 1 else 0,
                onSelect = { match -> viewModel.smartEditorSetMatch(match == 1) },
            )
        }
        RulesTree(
            group = state.root,
            locked = locked,
            path = emptyList(),
            onServer = state.onServer,
            names = playlistNames,
            onGroup = viewModel::smartEditorSetGroup,
            onRemove = viewModel::smartEditorRemoveRule,
            onPick = onRequest,
            edit = { smartEdit ->
                when (smartEdit) {
                    is SmartEdit.Type -> viewModel.smartEditorTypeValue(smartEdit.path, smartEdit.text)
                    is SmartEdit.Flag -> viewModel.smartEditorToggleValueFlag(smartEdit.path, smartEdit.value)
                    is SmartEdit.Days -> viewModel.smartEditorSetDays(smartEdit.path, smartEdit.text)
                    is SmartEdit.Date -> viewModel.smartEditorSetDateText(smartEdit.path, smartEdit.text)
                    is SmartEdit.Range -> viewModel.smartEditorSetRangeBound(smartEdit.path, smartEdit.low, smartEdit.high)
                }
            },
        )
        if (!locked) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = false,
                    onClick = viewModel::smartEditorAddRule,
                    label = {
                        Icon(SfIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.smart_add_rule))
                    },
                )
                FilterChip(
                    selected = false,
                    onClick = {
                        if (SmartRuleTree.depth(state.root) >= MAX_DEPTH) {
                            error = R.string.smart_nesting_limit
                        } else {
                            viewModel.smartEditorAddGroup()
                        }
                    },
                    label = {
                        Icon(SfIcons.Groups, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.smart_add_group))
                    },
                )
            }
        }

        SectionCaption(stringResource(R.string.smart_order))
        state.sortKeys.forEachIndexed { index, key ->
            SortRow(
                key = key,
                locked = locked,
                onDirection = { descending -> viewModel.smartEditorSetSortDirection(index, descending) },
                onPickField = { onRequest(SmartPickerRequest.Field(state.onServer, allowRandom = true, sortIndex = index)) },
                onRemove = { viewModel.smartEditorRemoveSort(index) },
            )
        }
        if (!locked) {
            FilterChip(
                selected = false,
                onClick = { viewModel.requestSmartPicker(SmartPickerRequest.Field(state.onServer, allowRandom = true, sortIndex = state.sortKeys.size)) },
                label = {
                    Icon(SfIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.smart_add_sort))
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.smart_limit),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.width(84.dp),
            )
            PillSegmentedControl(
                options = listOf(
                    stringResource(R.string.smart_limit_none),
                    stringResource(R.string.smart_limit_count),
                    stringResource(R.string.smart_limit_percent),
                ),
                selectedIndex = when {
                    state.limitCount.isNotBlank() -> 1
                    state.limitPercent.isNotBlank() -> 2
                    else -> 0
                },
                onSelect = { which ->
                    when (which) {
                        0 -> viewModel.smartEditorSetLimitNone()
                        1 -> viewModel.smartEditorSetLimitCount(state.limitCount.ifBlank { "25" })
                        else -> viewModel.smartEditorSetLimitPercent(state.limitPercent.ifBlank { "10" })
                    }
                },
                enabled = !locked,
                modifier = Modifier.weight(1f),
            )
        }
        if (state.limitCount.isNotBlank() || state.limitPercent.isNotBlank() || state.offset.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (state.limitCount.isNotBlank()) {
                    PillTextField(
                        value = state.limitCount,
                        onValueChange = viewModel::smartEditorSetLimitCount,
                        placeholder = stringResource(R.string.smart_limit_count),
                        enabled = !locked,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (state.limitPercent.isNotBlank()) {
                    PillTextField(
                        value = state.limitPercent,
                        onValueChange = viewModel::smartEditorSetLimitPercent,
                        placeholder = stringResource(R.string.smart_limit_percent),
                        enabled = !locked,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                PillTextField(
                    value = state.offset,
                    onValueChange = viewModel::smartEditorSetOffset,
                    placeholder = stringResource(R.string.smart_skip),
                    enabled = !locked,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (state.onServer && !locked) {
            SectionCaption(stringResource(R.string.smart_refresh))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "" to stringResource(R.string.smart_refresh_default),
                    "1h" to "1 h",
                    "1d" to "1 d",
                    "1w" to "1 w",
                ).forEach { (value, label) ->
                    FilterChip(
                        selected = state.refresh == value,
                        onClick = { viewModel.smartEditorSetRefresh(value) },
                        label = { Text(label) },
                    )
                }
            }
        }

        matches?.let { count ->
            Text(
                text = pluralStringResource(R.plurals.smart_matches, count, count),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f),
            )
        }

        if (error != 0) {
            Text(
                text = stringResource(error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Button(
            onClick = {
                error = when {
                    state.name.isBlank() -> R.string.smart_needs_name
                    state.root.items.isEmpty() -> R.string.smart_needs_rule
                    !SmartRuleTree.valuesComplete(state.root) -> R.string.smart_invalid_value
                    !SmartRuleTree.datesValid(state.root) -> R.string.smart_invalid_date
                    else -> 0
                }
                if (error == 0 && !locked) viewModel.saveSmartEditor(onOpen)
            },
            enabled = !locked,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                stringResource(
                    when {
                        locked -> R.string.close
                        state.editing -> R.string.save_name
                        else -> R.string.create_playlist
                    },
                ),
            )
        }
    }
}

/** How deep one group may nest in another — what stays readable on a phone. */
private const val MAX_DEPTH = 3

/** A caption above a control row — the AI creator's section marks. */
@Composable
private fun SectionCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f),
    )
}

// ── The tree ────────────────────────────────────────────────────────────

/**
 * The rules as they stand, drawn as the tree they are: one group's rows, a
 * nested group indented under its parent. Every edit restates the whole tree
 * through the view model, with the path of what changed.
 */
@Composable
private fun RulesTree(
    group: RuleExpression.Group,
    locked: Boolean,
    path: List<Int>,
    onServer: Boolean,
    names: Map<String, String>,
    onGroup: (List<Int>, RuleExpression.Group) -> Unit,
    onRemove: (List<Int>) -> Unit,
    onPick: (SmartPickerRequest) -> Unit,
    edit: (SmartEdit) -> Unit,
) {
    group.items.forEachIndexed { index, item ->
        val here = path + index
        when (item) {
            is RuleExpression.Condition -> ConditionRow(
                condition = item,
                rulePath = here,
                onServer = onServer,
                locked = locked,
                indent = path.size,
                names = names,
                onPick = onPick,
                edit = { edit(it.addressedTo(here)) },
                onRemove = { onRemove(here) },
            )

            is RuleExpression.Group -> Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = (path.size * 16).dp, top = 6.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            if (item.match == RuleMatch.ANY) R.string.smart_or else R.string.smart_and,
                        ).uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    if (!locked) {
                        IconButton(onClick = { onRemove(here) }, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.smart_remove_group),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                RulesTree(item, locked, here, onServer, names, onGroup, onRemove, onPick, edit)
            }
        }
    }
}

/** One rule: what field, read how, against what — and the way out of it. */
@Composable
private fun ConditionRow(
    condition: RuleExpression.Condition,
    rulePath: List<Int>,
    onServer: Boolean,
    locked: Boolean,
    indent: Int,
    names: Map<String, String>,
    onPick: (SmartPickerRequest) -> Unit,
    edit: (SmartEdit) -> Unit,
    onRemove: () -> Unit,
) {
    val field = RuleFields.of(condition.field)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (indent * 16).dp, top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SlotButton(
            text = field?.label ?: condition.field,
            onClick = { onPick(SmartPickerRequest.Field(onServer, allowRandom = false, path = rulePath)) },
            enabled = !locked,
            modifier = Modifier.width(112.dp),
        )
        SlotButton(
            text = operatorLabel(condition.operator),
            onClick = { onPick(SmartPickerRequest.Operator(rulePath, condition.field)) },
            enabled = !locked,
            modifier = Modifier.width(104.dp),
        )
        ConditionValue(
            condition = condition,
            field = field,
            locked = locked,
            playlistName = condition.text?.let(names::get),
            onPickPlaylist = { onPick(SmartPickerRequest.Playlist(rulePath)) },
            onPickValue = { onPick(SmartPickerRequest.Value(rulePath, condition.field)) },
            edit = { edit(it.addressedTo(rulePath)) },
            modifier = Modifier.weight(1f),
        )
        if (!locked) {
            IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.smart_remove_rule),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * One value edit, addressed to [SmartEdit.path] — the one channel a rule's
 * value speaks to the view model through, however the value is asked for.
 */
sealed interface SmartEdit {
    data class Type(val text: String, val path: List<Int> = emptyList()) : SmartEdit
    data class Flag(val value: Boolean, val path: List<Int> = emptyList()) : SmartEdit
    data class Days(val text: String, val path: List<Int> = emptyList()) : SmartEdit
    data class Date(val text: String, val path: List<Int> = emptyList()) : SmartEdit
    data class Range(val low: String, val high: String, val path: List<Int> = emptyList()) : SmartEdit
}

/** Addresses [this] to the rule at [path] — how a row speaks for itself. */
private fun SmartEdit.addressedTo(path: List<Int>): SmartEdit = when (this) {
    is SmartEdit.Type -> copy(path = path)
    is SmartEdit.Flag -> copy(path = path)
    is SmartEdit.Days -> copy(path = path)
    is SmartEdit.Date -> copy(path = path)
    is SmartEdit.Range -> copy(path = path)
}

/**
 * The fields whose values are worth a search over the listener's own library
 * — anything else reads free text, and a playlist reference is its own picker.
 */
private val SEARCHABLE_VALUE_FIELDS = setOf("artist", "albumartist", "album", "genre", "year", "filetype")

private val SEARCHABLE_OPERATORS = setOf(
    RuleOperator.IS,
    RuleOperator.IS_NOT,
    RuleOperator.CONTAINS,
    RuleOperator.DOES_NOT_CONTAIN,
)

/** A value the rule reads against, in the form its kind asks for. */
@Composable
private fun ConditionValue(
    condition: RuleExpression.Condition,
    field: RuleField?,
    locked: Boolean,
    playlistName: String?,
    onPickPlaylist: () -> Unit,
    onPickValue: () -> Unit,
    edit: (SmartEdit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val text = (condition.value as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    val number = (condition.value as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()

    when {
        // A playlist reference opens the chooser, and names what it chose.
        condition.operator == RuleOperator.IN_PLAYLIST || condition.operator == RuleOperator.NOT_IN_PLAYLIST -> {
            SlotButton(
                text = playlistName ?: stringResource(R.string.smart_choose_playlist),
                onClick = onPickPlaylist,
                enabled = !locked,
                modifier = modifier,
            )
        }

        // Presence asks nothing: the operator chosen is the whole ask.
        condition.operator == RuleOperator.IS_MISSING || condition.operator == RuleOperator.IS_PRESENT -> Spacer(modifier)

        field?.kind == RuleValueKind.BOOLEAN -> Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = condition.flag == true,
                onClick = { edit(SmartEdit.Flag(true)) },
                enabled = !locked,
                label = { Text(stringResource(R.string.smart_yes)) },
            )
            FilterChip(
                selected = condition.flag == false,
                onClick = { edit(SmartEdit.Flag(false)) },
                enabled = !locked,
                label = { Text(stringResource(R.string.smart_no)) },
            )
        }

        // Days back from today, counted as the server counts them.
        condition.operator == RuleOperator.IN_THE_LAST || condition.operator == RuleOperator.NOT_IN_THE_LAST ->
            Row(
                modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PillTextField(
                    value = number,
                    onValueChange = { edit(SmartEdit.Days(it)) },
                    placeholder = "30",
                    enabled = !locked,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.smart_days),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

        condition.operator == RuleOperator.BETWEEN ->
            Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val bounds = condition.range
                PillTextField(
                    value = (bounds.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty(),
                    onValueChange = { edit(SmartEdit.Range(it, (bounds.getOrNull(1) as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty())) },
                    placeholder = stringResource(R.string.smart_from),
                    enabled = !locked,
                    keyboardOptions = if (field?.kind == RuleValueKind.NUMBER) {
                        KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    } else {
                        KeyboardOptions.Default
                    },
                    modifier = Modifier.weight(1f),
                )
                PillTextField(
                    value = (bounds.getOrNull(1) as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty(),
                    onValueChange = { edit(SmartEdit.Range((bounds.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty(), it)) },
                    placeholder = stringResource(R.string.smart_to),
                    enabled = !locked,
                    keyboardOptions = if (field?.kind == RuleValueKind.NUMBER) {
                        KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    } else {
                        KeyboardOptions.Default
                    },
                    modifier = Modifier.weight(1f),
                )
            }

        // A day, written the way the server stores one.
        field?.kind == RuleValueKind.DATE -> PillTextField(
            value = text,
            onValueChange = { edit(SmartEdit.Date(it)) },
            placeholder = stringResource(R.string.smart_date_hint),
            enabled = !locked,
            modifier = modifier,
        )

        field?.kind == RuleValueKind.NUMBER -> {
            var typed by androidx.compose.runtime.remember(condition.operator) {
                androidx.compose.runtime.mutableStateOf(number)
            }
            PillTextField(
                value = typed,
                onValueChange = {
                    typed = it
                    edit(SmartEdit.Type(it))
                },
                placeholder = "1999",
                enabled = !locked,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = modifier,
            )
        }

        // Text — with a magnifier beside it, for the fields the library can
        // answer: search "Tool" and tap the artist, "198" and tap a year the
        // library actually holds.
        else -> {
            // The keystrokes live here while they are typed, as the name
            // field's do: the tree is immutable, and rebuilding it whole per
            // keystroke costs the field the IME's commit in the frame the
            // state has not reached yet.
            var typed by androidx.compose.runtime.remember(condition.field, condition.operator) {
                androidx.compose.runtime.mutableStateOf(text)
            }
            Row(
                modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PillTextField(
                    value = typed,
                    onValueChange = {
                        typed = it
                        edit(SmartEdit.Type(it))
                    },
                    placeholder = stringResource(R.string.smart_condition),
                    enabled = !locked,
                    modifier = Modifier.weight(1f),
                )
                if (condition.field.lowercase() in SEARCHABLE_VALUE_FIELDS &&
                    condition.operator in SEARCHABLE_OPERATORS && !locked
                ) {
                    IconButton(onClick = onPickValue, modifier = Modifier.size(28.dp)) {
                        Icon(
                            Icons.Rounded.Search,
                            contentDescription = stringResource(R.string.smart_search_value),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

/** One sort key: the field it orders by, and which way. */
@Composable
private fun SortRow(
    key: com.spacemusic.data.smartplaylist.SortKey,
    locked: Boolean,
    onDirection: (Boolean) -> Unit,
    onPickField: () -> Unit,
    onRemove: () -> Unit,
) {
    val field = RuleFields.of(key.field)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SlotButton(
            text = field?.label ?: key.field,
            onClick = onPickField,
            enabled = !locked,
            modifier = Modifier.width(140.dp),
        )
        PillSegmentedControl(
            options = listOf(
                stringResource(R.string.smart_ascending),
                stringResource(R.string.smart_descending),
            ),
            selectedIndex = if (key.descending) 1 else 0,
            onSelect = { onDirection(it == 1) },
            enabled = !locked,
            modifier = Modifier.weight(1f),
        )
        if (!locked) {
            IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.smart_remove_rule),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** The small solid tile a rule's field, operator or playlist reference reads as. */
@Composable
private fun SlotButton(text: String, onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(11.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun operatorLabel(operator: RuleOperator): String = stringResource(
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
private fun groupTitle(group: com.spacemusic.data.smartplaylist.RuleFieldGroup): String = stringResource(
    when (group) {
        com.spacemusic.data.smartplaylist.RuleFieldGroup.TRACK -> R.string.smart_group_track
        com.spacemusic.data.smartplaylist.RuleFieldGroup.CREDITS -> R.string.smart_group_credits
        com.spacemusic.data.smartplaylist.RuleFieldGroup.LISTENING -> R.string.smart_group_listening
        com.spacemusic.data.smartplaylist.RuleFieldGroup.ALBUM -> R.string.smart_group_album
        com.spacemusic.data.smartplaylist.RuleFieldGroup.ARTIST -> R.string.smart_group_artist
        com.spacemusic.data.smartplaylist.RuleFieldGroup.AUDIO -> R.string.smart_group_audio
        com.spacemusic.data.smartplaylist.RuleFieldGroup.FILE -> R.string.smart_group_file
        com.spacemusic.data.smartplaylist.RuleFieldGroup.TAGS -> R.string.smart_group_tags
        com.spacemusic.data.smartplaylist.RuleFieldGroup.MUSICBRAINZ -> R.string.smart_group_musicbrainz
        com.spacemusic.data.smartplaylist.RuleFieldGroup.OTHER -> R.string.smart_group_other
    },
)
