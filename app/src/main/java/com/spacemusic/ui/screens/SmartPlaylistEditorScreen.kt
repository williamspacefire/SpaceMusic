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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spacemusic.R
import com.spacemusic.data.model.UserPlaylist
import com.spacemusic.data.smartplaylist.RuleExpression
import com.spacemusic.data.smartplaylist.RuleField
import com.spacemusic.data.smartplaylist.RuleFieldGroup
import com.spacemusic.data.smartplaylist.RuleFields
import com.spacemusic.data.smartplaylist.RuleMatch
import com.spacemusic.data.smartplaylist.RuleOperator
import com.spacemusic.data.smartplaylist.RuleValueKind
import com.spacemusic.data.smartplaylist.SmartPlaylists
import com.spacemusic.data.smartplaylist.SmartRules
import com.spacemusic.data.smartplaylist.SortKey
import com.spacemusic.ui.components.ActionRow
import com.spacemusic.ui.components.IosSwitch
import com.spacemusic.ui.components.PAGE_GUTTER
import com.spacemusic.ui.components.PillSegmentedControl
import com.spacemusic.ui.components.PillTextField
import com.spacemusic.ui.components.SheetHeading
import com.spacemusic.ui.icons.SfIcons
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.rememberModalBottomSheetState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * The smart playlist editor: the rules a playlist is picked by, its order and
 * its size, drawn from the forms this app uses everywhere else.
 *
 * Where the playlist lands was decided before this composable ran — see
 * `MainViewModel.smartDraft`. A server that holds smart playlists itself
 * stores and evaluates them (Navidrome's own API, the one the Subsonic API
 * has no equivalent of); one that doesn't leaves the playlist on this device,
 * worked out against the synced library, and the editor then shows how many
 * tracks match as it is typed into.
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
    /** Opens what was saved, as the playlist page it now is, under its name. */
    onOpen: (String, String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    var draft by remember { mutableStateOf<com.spacemusic.ui.MainViewModel.SmartDraft?>(null) }
    LaunchedEffect(browseId) { draft = viewModel.smartDraft(browseId) }
    val loaded = draft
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
    SmartPlaylistEditorContent(
        draft = loaded,
        viewModel = viewModel,
        onOpen = onOpen,
        contentPadding = contentPadding,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SmartPlaylistEditorContent(
    draft: com.spacemusic.ui.MainViewModel.SmartDraft,
    viewModel: com.spacemusic.ui.MainViewModel,
    onOpen: (String, String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    var name by rememberSaveable { mutableStateOf(draft.name) }
    var comment by rememberSaveable { mutableStateOf(draft.comment) }
    var public by rememberSaveable { mutableStateOf(draft.public) }
    var root by remember { mutableStateOf(draft.rules.root) }
    var sortKeys by remember { mutableStateOf(draft.rules.sort) }
    var limitCount by remember(draft.rules.limit) {
        mutableStateOf(draft.rules.limit.takeIf { it > 0 }?.toString().orEmpty())
    }
    var limitPercent by remember(draft.rules.limitPercent) {
        mutableStateOf(draft.rules.limitPercent.takeIf { it > 0 }?.toString().orEmpty())
    }
    var offset by remember(draft.rules.offset) {
        mutableStateOf(draft.rules.offset.takeIf { it > 0 }?.toString().orEmpty())
    }
    var refresh by remember(draft.rules.refreshDelay) { mutableStateOf(draft.rules.refreshDelay.orEmpty()) }

    val onServer = draft.onServer
    val editing = draft.browseId != null
    val locked = draft.unreadable || !draft.editable
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    // Pickers, one at a time over the form.
    var fieldAsk by remember { mutableStateOf<FieldAsk?>(null) }
    var operatorAsk by remember { mutableStateOf<OperatorAsk?>(null) }
    var playlistAsk by remember { mutableStateOf<PlaylistAsk?>(null) }
    var customFieldAsk by remember { mutableStateOf<List<Int>?>(null) }

    // What a rule's "in playlist" names, once it has chosen — every playlist
    // this account holds, by the id its rules carry.
    val accountPlaylists by viewModel.playlists.collectAsStateWithLifecycle()
    val devicePlaylists by SmartPlaylists.local.collectAsStateWithLifecycle()
    val playlistNames = remember(accountPlaylists, devicePlaylists) {
        accountPlaylists.associate { it.playlistId to it.title } +
            devicePlaylists.associate { it.id to it.name }
    }

    fun place(ask: FieldAsk, field: RuleField) {
        if (ask.isSort) {
            sortKeys = sortKeys.toMutableList().also { list ->
                while (list.size <= ask.sortIndex) list += SmartRules.DEFAULT_SORT
                list[ask.sortIndex] = SortKey(field.id, descending = list[ask.sortIndex].descending)
            }
        } else {
            ask.path?.let { path ->
                val current = at(root, path) as? RuleExpression.Condition ?: return
                val operator = field.operators.firstOrNull { it == current.operator } ?: field.operators.first()
                root = setAt(
                    root,
                    path,
                    // A field of another kind reads a value another way: the
                    // operator and its value start over together.
                    current.copy(field = field.id, operator = operator, value = defaultValueFor(operator, field)),
                )
            }
        }
    }

    val rulesSoFar = remember(root, sortKeys, limitCount, limitPercent, offset, refresh) {
        SmartRules(
            root = root,
            sort = sortKeys,
            limit = limitCount.toIntOrNull() ?: 0,
            limitPercent = limitPercent.toIntOrNull()?.coerceIn(0, 100) ?: 0,
            offset = offset.toIntOrNull() ?: 0,
            refreshDelay = refresh.takeIf { it.isNotBlank() },
        )
    }
    // How many tracks match as it stands — worked out on this device, so only
    // a device's own playlist has an honest figure.
    val matches by produceState<Int?>(null, rulesSoFar) {
        if (onServer) {
            value = null
        } else {
            delay(350)
            value = SmartPlaylists.matching(rulesSoFar)
        }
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
            text = stringResource(if (onServer) R.string.smart_server_picks else R.string.smart_device_picks),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.8f),
        )

        if (draft.unreadable) {
            Text(
                text = stringResource(R.string.smart_unreadable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (!draft.editable) {
            Text(
                text = stringResource(R.string.smart_not_editable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        PillTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = stringResource(R.string.name),
            enabled = !locked,
        )
        PillTextField(
            value = comment,
            onValueChange = { comment = it },
            placeholder = stringResource(R.string.smart_description_hint),
            enabled = !locked,
        )
        if (onServer && !locked) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { public = !public }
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
                IosSwitch(checked = public, onCheckedChange = { public = it })
            }
        }

        SectionCaption(stringResource(R.string.smart_rules))
        if (!locked) {
            PillSegmentedControl(
                options = listOf(
                    stringResource(R.string.smart_match_all),
                    stringResource(R.string.smart_match_any),
                ),
                selectedIndex = if (root.match == RuleMatch.ALL) 0 else 1,
                onSelect = { match -> root = root.copy(match = if (match == 0) RuleMatch.ALL else RuleMatch.ANY) },
            )
        }
        RulesTree(
            group = root,
            locked = locked,
            path = emptyList(),
            names = playlistNames,
            onGroup = { path, group -> root = setAt(root, path, group) },
            onCondition = { path, condition -> root = setAt(root, path, condition) },
            onRemove = { path -> root = removeAt(root, path) },
            onPickField = { fieldAsk = it },
            onPickOperator = { operatorAsk = it },
            onPickPlaylist = { playlistAsk = it },
        )
        if (!locked) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = false,
                    onClick = { root = root.copy(items = root.items + defaultCondition()) },
                    label = {
                        Icon(SfIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.smart_add_rule))
                    },
                )
                FilterChip(
                    selected = false,
                    onClick = {
                        if (depth(root) >= MAX_DEPTH) {
                            error = R.string.smart_nesting_limit
                        } else {
                            root = root.copy(items = root.items + RuleExpression.Group(RuleMatch.ANY, listOf(defaultCondition())))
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
        sortKeys.forEachIndexed { index, key ->
            SortRow(
                key = key,
                locked = locked,
                onDirection = { descending ->
                    sortKeys = sortKeys.toMutableList().also { it[index] = key.copy(descending = descending) }
                },
                onPickField = { fieldAsk = FieldAsk(path = null, sortIndex = index, isSort = true) },
                onRemove = { sortKeys = sortKeys.filterIndexed { i, _ -> i != index } },
            )
        }
        if (!locked) {
            FilterChip(
                selected = false,
                onClick = { fieldAsk = FieldAsk(path = null, sortIndex = sortKeys.size, isSort = true) },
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
                    limitCount.isNotBlank() -> 1
                    limitPercent.isNotBlank() -> 2
                    else -> 0
                },
                onSelect = { which ->
                    when (which) {
                        0 -> {
                            limitCount = ""
                            limitPercent = ""
                        }

                        1 -> {
                            limitPercent = ""
                            if (limitCount.isBlank()) limitCount = "25"
                        }

                        else -> {
                            limitCount = ""
                            if (limitPercent.isBlank()) limitPercent = "10"
                        }
                    }
                },
                enabled = !locked,
                modifier = Modifier.weight(1f),
            )
        }
        if (limitCount.isNotBlank() || limitPercent.isNotBlank() || offset.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (limitCount.isNotBlank()) {
                    PillTextField(
                        value = limitCount,
                        onValueChange = { limitCount = it.filter(Char::isDigit) },
                        placeholder = stringResource(R.string.smart_limit_count),
                        enabled = !locked,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (limitPercent.isNotBlank()) {
                    PillTextField(
                        value = limitPercent,
                        onValueChange = { limitPercent = it.filter(Char::isDigit).take(3) },
                        placeholder = stringResource(R.string.smart_limit_percent),
                        enabled = !locked,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                PillTextField(
                    value = offset,
                    onValueChange = { offset = it.filter(Char::isDigit) },
                    placeholder = stringResource(R.string.smart_skip),
                    enabled = !locked,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (onServer && !locked) {
            SectionCaption(stringResource(R.string.smart_refresh))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "" to stringResource(R.string.smart_refresh_default),
                    "1h" to "1 h",
                    "1d" to "1 d",
                    "1w" to "1 w",
                ).forEach { (value, label) ->
                    FilterChip(
                        selected = refresh == value,
                        onClick = { refresh = value },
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

        error?.let {
            Text(
                text = stringResource(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Button(
            onClick = {
                error = when {
                    name.isBlank() -> R.string.smart_needs_name
                    root.items.isEmpty() -> R.string.smart_needs_rule
                    !valuesComplete(root) -> R.string.smart_invalid_value
                    !datesValid(root) -> R.string.smart_invalid_date
                    else -> null
                }
                if (error == null && !saving) {
                    saving = true
                    viewModel.saveSmartPlaylist(draft, name, comment.trim(), public, rulesSoFar) { result ->
                        saving = false
                        result.onSuccess { id -> onOpen(id, name.trim()) }
                            .onFailure { error = R.string.smart_save_failed }
                    }
                }
            },
            enabled = !locked && !saving,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (saving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.creator_working))
            } else {
                Text(
                    stringResource(
                        when {
                            locked -> R.string.close
                            editing -> R.string.save_name
                            else -> R.string.create_playlist
                        },
                    ),
                )
            }
        }
    }

    fieldAsk?.let { ask ->
        FieldPickerSheet(
            onServer = onServer,
            allowRandom = ask.isSort,
            onPick = {
                place(ask, it)
                fieldAsk = null
            },
            onCustom = {
                if (!ask.isSort) customFieldAsk = ask.path
                fieldAsk = null
            },
            onDismiss = { fieldAsk = null },
        )
    }
    customFieldAsk?.let { path ->
        CustomFieldSheet(
            onPick = { typed ->
                val current = at(root, path) as? RuleExpression.Condition
                if (current != null) {
                    val field = RuleField.custom(typed)
                    root = setAt(
                        root,
                        path,
                        current.copy(field = field.id, value = defaultValueFor(field.operators.first(), field)),
                    )
                }
                customFieldAsk = null
            },
            onDismiss = { customFieldAsk = null },
        )
    }
    operatorAsk?.let { ask ->
        OperatorPickerSheet(
            field = RuleFields.of((at(root, ask.path) as? RuleExpression.Condition)?.field.orEmpty()),
            onPick = { operator ->
                operatorAsk = null
                val current = at(root, ask.path) as? RuleExpression.Condition ?: return@OperatorPickerSheet
                root = setAt(
                    root,
                    ask.path,
                    // A value read one way isn't a value read another: an
                    // operator that takes none clears it, one that takes two
                    // starts over.
                    current.copy(operator = operator, value = defaultValueFor(operator, RuleFields.of(current.field))),
                )
            },
            onDismiss = { operatorAsk = null },
        )
    }
    playlistAsk?.let { ask ->
        PlaylistChooseSheet(
            playlists = accountPlaylists,
            local = devicePlaylists,
            onPick = { chosen ->
                playlistAsk = null
                val current = at(root, ask.path) as? RuleExpression.Condition ?: return@PlaylistChooseSheet
                root = setAt(root, ask.path, current.copy(field = "id", value = JsonPrimitive(chosen.playlistId)))
            },
            onDismiss = { playlistAsk = null },
        )
    }
}

/** How deep one group may nest in another — what stays readable on a phone. */
private const val MAX_DEPTH = 3

/** What a field picker was opened for — a rule's field, or a sort key's. */
private data class FieldAsk(
    /** The rule's path in the tree, or null when this names a sort key's field. */
    val path: List<Int>?,
    val sortIndex: Int,
    val isSort: Boolean,
)

private data class OperatorAsk(val path: List<Int>)

private data class PlaylistAsk(val path: List<Int>)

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
 * through the callbacks, with the path of what changed.
 */
@Composable
private fun RulesTree(
    group: RuleExpression.Group,
    locked: Boolean,
    path: List<Int>,
    names: Map<String, String>,
    onGroup: (List<Int>, RuleExpression.Group) -> Unit,
    onCondition: (List<Int>, RuleExpression.Condition) -> Unit,
    onRemove: (List<Int>) -> Unit,
    onPickField: (FieldAsk) -> Unit,
    onPickOperator: (OperatorAsk) -> Unit,
    onPickPlaylist: (PlaylistAsk) -> Unit,
) {
    group.items.forEachIndexed { index, item ->
        val here = path + index
        when (item) {
            is RuleExpression.Condition -> ConditionRow(
                condition = item,
                locked = locked,
                indent = path.size,
                names = names,
                onChange = { onCondition(here, it) },
                onPickField = { onPickField(FieldAsk(here, 0, false)) },
                onPickOperator = { onPickOperator(OperatorAsk(here)) },
                onPickPlaylist = { onPickPlaylist(PlaylistAsk(here)) },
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
                RulesTree(item, locked, here, names, onGroup, onCondition, onRemove, onPickField, onPickOperator, onPickPlaylist)
            }
        }
    }
}

/** One rule: what field, read how, against what — and the way out of it. */
@Composable
private fun ConditionRow(
    condition: RuleExpression.Condition,
    locked: Boolean,
    indent: Int,
    names: Map<String, String>,
    onChange: (RuleExpression.Condition) -> Unit,
    onPickField: () -> Unit,
    onPickOperator: () -> Unit,
    onPickPlaylist: () -> Unit,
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
            onClick = onPickField,
            enabled = !locked,
            modifier = Modifier.width(112.dp),
        )
        SlotButton(
            text = operatorLabel(condition.operator),
            onClick = onPickOperator,
            enabled = !locked,
            modifier = Modifier.width(104.dp),
        )
        ConditionValue(
            condition = condition,
            field = field,
            locked = locked,
            playlistName = condition.text?.let(names::get),
            onChange = onChange,
            onPickPlaylist = onPickPlaylist,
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

/** A value the rule reads against, in the form its kind asks for. */
@Composable
private fun ConditionValue(
    condition: RuleExpression.Condition,
    field: RuleField?,
    locked: Boolean,
    playlistName: String?,
    onChange: (RuleExpression.Condition) -> Unit,
    onPickPlaylist: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val text = (condition.value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    val number = (condition.value as? JsonPrimitive)?.content.orEmpty()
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
                onClick = { onChange(condition.copy(value = JsonPrimitive(true))) },
                enabled = !locked,
                label = { Text(stringResource(R.string.smart_yes)) },
            )
            FilterChip(
                selected = condition.flag == false,
                onClick = { onChange(condition.copy(value = JsonPrimitive(false))) },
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
                    onValueChange = { onChange(condition.copy(value = JsonPrimitive(it.filter(Char::isDigit)))) },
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
                    value = (bounds.getOrNull(0) as? JsonPrimitive)?.content.orEmpty(),
                    onValueChange = { onChange(condition.copy(value = rangeValue(it, (bounds.getOrNull(1) as? JsonPrimitive)?.content))) },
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
                    value = (bounds.getOrNull(1) as? JsonPrimitive)?.content.orEmpty(),
                    onValueChange = { onChange(condition.copy(value = rangeValue((bounds.getOrNull(0) as? JsonPrimitive)?.content, it))) },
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
        field?.kind == RuleValueKind.DATE -> {
            // The keystrokes live here while they are typed, as the name
            // field's do: the tree is immutable, and rebuilding it whole per
            // keystroke costs the field the IME's commit in the frame the
            // state has not reached yet.
            var typed by remember(condition.field, condition.operator) { mutableStateOf(text) }
            PillTextField(
                value = typed,
                onValueChange = {
                    typed = it
                    onChange(condition.copy(value = JsonPrimitive(it)))
                },
                placeholder = stringResource(R.string.smart_date_hint),
                enabled = !locked,
                modifier = modifier,
            )
        }

        field?.kind == RuleValueKind.NUMBER -> {
            var typed by remember(condition.field, condition.operator) { mutableStateOf(number) }
            PillTextField(
                value = typed,
                onValueChange = {
                    typed = it
                    onChange(condition.copy(value = JsonPrimitive(it.filter { c -> c.isDigit() || c == '.' || c == '-' })))
                },
                placeholder = "1999",
                enabled = !locked,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = modifier,
            )
        }

        else -> {
            var typed by remember(condition.field, condition.operator) { mutableStateOf(text) }
            PillTextField(
                value = typed,
                onValueChange = {
                    typed = it
                    onChange(condition.copy(value = JsonPrimitive(it)))
                },
                placeholder = stringResource(R.string.smart_condition),
                enabled = !locked,
                modifier = modifier,
            )
        }
    }
}

/** One sort key: the field it orders by, and which way. */
@Composable
private fun SortRow(
    key: SortKey,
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

// ── The pickers ─────────────────────────────────────────────────────────

/** The field a rule or a sort key names: the catalog, grouped, with a search over it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FieldPickerSheet(
    onServer: Boolean,
    allowRandom: Boolean,
    onPick: (RuleField) -> Unit,
    onCustom: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Closed through the sheet state, not by dropping it from composition:
    // a sheet lifted straight off recomposes its window away while its exit
    // animation still runs, and the window then swallows every touch until
    // the process restarts. The pickers of the playlist sheet avoid this the
    // same way — see `PlaylistPickerSheet.closeAfter`.
    val sheetState = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val closeAfter: (Runnable) -> Unit = { action ->
        if (!closing) {
            closing = true
            action.run()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }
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

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp),
        ) {
            SheetHeading(stringResource(R.string.smart_choose_field).uppercase())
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
                            text = stringResource(R.string.smart_find_field),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onBackground),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }, modifier = Modifier.size(24.dp)) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.clear),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            LazyColumn(
                modifier = Modifier.heightIn(max = 520.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                grouped.forEach { (group, fields) ->
                    item(key = "group:${group.name}") {
                        SheetHeading(groupTitle(group).uppercase())
                    }
                    items(fields, key = { it.id }) { field ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { closeAfter { onPick(field) } }
                                .padding(horizontal = 22.dp, vertical = 11.dp),
                        ) {
                            Text(
                                text = field.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                        }
                    }
                }
                if (!allowRandom) {
                    item(key = "custom") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { closeAfter { onCustom() } }
                                .padding(horizontal = 22.dp, vertical = 11.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.smart_other_field),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The pseudo-field a sort key can name: whatever order the server deals out. */
private val RANDOM_FIELD = RuleField(
    id = RuleFields.RANDOM,
    kind = RuleValueKind.TEXT,
    group = RuleFieldGroup.OTHER,
    label = "Random",
)

/** The other field, named as the server stores it — a tag this catalog doesn't carry. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomFieldSheet(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    val sheetState = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val closeAfter: (Runnable) -> Unit = { action ->
        if (!closing) {
            closing = true
            action.run()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(bottom = 28.dp)) {
            Text(
                text = stringResource(R.string.smart_other_field),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.smart_other_field_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            PillTextField(
                value = typed,
                onValueChange = { typed = it },
                placeholder = stringResource(R.string.smart_field),
            )
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = { if (typed.isNotBlank()) closeAfter { onPick(typed) } },
                enabled = typed.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.save_name))
            }
        }
    }
}

/** The ways one field can be read, as rows of the actions sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OperatorPickerSheet(
    field: RuleField?,
    onPick: (RuleOperator) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val closeAfter: (Runnable) -> Unit = { action ->
        if (!closing) {
            closing = true
            action.run()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            SheetHeading(stringResource(R.string.smart_condition).uppercase())
            (field?.operators ?: RuleOperator.entries).forEach { operator ->
                ActionRow(icon = SfIcons.FilterAlt, label = operatorLabel(operator)) {
                    closeAfter { onPick(operator) }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** The playlist a rule looks inside — the server's and this device's alike. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistChooseSheet(
    playlists: List<UserPlaylist>,
    local: List<SmartPlaylists.Local>,
    onPick: (UserPlaylist) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val closeAfter: (Runnable) -> Unit = { action ->
        if (!closing) {
            closing = true
            action.run()
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            SheetHeading(stringResource(R.string.smart_choose_playlist).uppercase())
            LazyColumn(contentPadding = PaddingValues(bottom = 12.dp)) {
                items(playlists, key = { it.playlistId }) { playlist ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { closeAfter { onPick(playlist) } }
                            .padding(horizontal = 22.dp, vertical = 11.dp),
                    ) {
                        Text(
                            text = playlist.title,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                items(local, key = { it.id }) { playlist ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { closeAfter { onPick(UserPlaylist(playlist.id, playlist.name, "", null, playlist.browseId)) } }
                            .padding(horizontal = 22.dp, vertical = 11.dp),
                    ) {
                        Text(
                            text = playlist.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

// ── Reading the tree ────────────────────────────────────────────────────

private fun at(node: RuleExpression, path: List<Int>): RuleExpression = when {
    path.isEmpty() -> node
    node is RuleExpression.Group -> at(node.items[path.first()], path.drop(1))
    else -> node
}

/** Restates [node] with [value] at [path]. Typed to [T]: the root keeps its kind. */
private fun <T : RuleExpression> setAt(node: T, path: List<Int>, value: RuleExpression): T = when {
    path.isEmpty() -> node
    node is RuleExpression.Group -> {
        val index = path.first()
        @Suppress("UNCHECKED_CAST")
        node.copy(items = node.items.mapIndexed { i, item -> if (i == index) setAt(item, path.drop(1), value) else item }) as T
    }

    else -> node
}

/** Restates [node] without the rule at [path]. Its root keeps its kind. */
private fun <T : RuleExpression> removeAt(node: T, path: List<Int>): T {
    if (path.size < 2) return node
    val parent = path.dropLast(1)
    val index = path.last()
    val parentNode = at(node, parent) as? RuleExpression.Group ?: return node
    return setAt(node, parent, parentNode.copy(items = parentNode.items.filterIndexed { i, _ -> i != index }))
}

/** How many groups a branch descends through. */
private fun depth(node: RuleExpression): Int = when (node) {
    is RuleExpression.Group -> 1 + (node.items.maxOfOrNull { child ->
        (child as? RuleExpression.Group)?.let { depth(it) - 1 } ?: 0
    } ?: 0)

    else -> 0
}

/** The rule an "Add rule" tap starts: the field most rules ask about first. */
private fun defaultCondition() = RuleExpression.Condition(
    RuleOperator.CONTAINS,
    "artist",
    JsonPrimitive(""),
)

/** What a value starts as, for an operator — empty where empty is a valid ask. */
private fun defaultValueFor(operator: RuleOperator, field: RuleField?) = when (operator) {
    RuleOperator.IS_MISSING, RuleOperator.IS_PRESENT -> JsonPrimitive(true)
    RuleOperator.BETWEEN -> JsonArray(listOf(JsonPrimitive(""), JsonPrimitive("")))
    RuleOperator.IN_PLAYLIST, RuleOperator.NOT_IN_PLAYLIST -> JsonPrimitive("")
    else -> when (field?.kind) {
        RuleValueKind.BOOLEAN -> JsonPrimitive(true)
        RuleValueKind.DATE -> JsonPrimitive(LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE))
        else -> JsonPrimitive("")
    }
}

/** One half of a range, written as `[low, high]` around whatever the other half holds. */
private fun rangeValue(low: String?, high: String?) =
    JsonArray(listOf(JsonPrimitive(low.orEmpty()), JsonPrimitive(high.orEmpty())))

/** Every rule has the value its operator reads — nothing left blank. */
private fun valuesComplete(node: RuleExpression): Boolean = when (node) {
    is RuleExpression.Group -> node.items.all(::valuesComplete)
    is RuleExpression.Condition -> when (node.operator) {
        RuleOperator.IS_MISSING, RuleOperator.IS_PRESENT -> true
        RuleOperator.IN_PLAYLIST, RuleOperator.NOT_IN_PLAYLIST -> !node.text.isNullOrBlank()
        RuleOperator.IN_THE_LAST, RuleOperator.NOT_IN_THE_LAST -> node.number != null
        RuleOperator.BETWEEN -> node.range.size == 2 && node.range.all { bound ->
            (bound as? JsonPrimitive)?.content?.isNotBlank() == true
        }

        else -> when (RuleFields.of(node.field)?.kind) {
            RuleValueKind.BOOLEAN -> node.flag != null
            else -> !(node.value as? JsonPrimitive)?.content.isNullOrBlank()
        }
    }
}

/** The dates a rule names are dates. The server would refuse these; so does the editor. */
private fun datesValid(node: RuleExpression): Boolean = when (node) {
    is RuleExpression.Group -> node.items.all(::datesValid)
    is RuleExpression.Condition -> {
        val field = RuleFields.of(node.field) ?: return true
        val asked = when (node.operator) {
            RuleOperator.BEFORE, RuleOperator.AFTER -> listOf(node.value)
            RuleOperator.BETWEEN -> node.range
            else -> emptyList()
        }
        // A date-typed field reads its bounds as days; a numeric one does not.
        val readsDays = field.kind == RuleValueKind.DATE || field.id.endsWith("played") ||
            field.id.endsWith("loved") || field.id.endsWith("added") ||
            field.id.endsWith("modified") || field.id.endsWith("rated")
        if (!readsDays) {
            true
        } else {
            asked.all { bound ->
                val content = (bound as? JsonPrimitive)?.content
                content.isNullOrBlank() || runCatching { LocalDate.parse(content.take(10)) }.isSuccess
            }
        }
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
private fun groupTitle(group: RuleFieldGroup): String = stringResource(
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
