package ai.opencode.feature.drawer.automations

import ai.opencode.core.R as CoreR
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeMinTapTarget
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSwitch
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextFieldDefaults
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.appFormattingLocale
import ai.opencode.core.ui.openCodeFieldContainer
import ai.opencode.feature.composer.OpenCodeBottomSheet
import ai.opencode.feature.drawer.R
import ai.opencode.feature.settings.SettingsSegmentedControl
import ai.opencode.server.friendlyName
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationStatus
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private const val MAX_SESSION_CHOICES = 50

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutomationsEditorSheet(
    editor: AutomationEditorState,
    servers: Map<String, ServerAutomationsState>,
    creatableServers: List<ServerAutomationsState>,
    onEditorChange: (AutomationEditorState) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val isCreate = editor is AutomationEditorState.Create

    OpenCodeBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().testTag("automations-editor-sheet")) {
            Text(
                stringResource(if (isCreate) R.string.drawer_automations_new else R.string.drawer_automations_edit),
                style = OpenCodeTextStyles.headline,
                color = colors.text,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).semantics { heading() },
            )
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (editor is AutomationEditorState.Create) {
                    DestinationFields(editor, servers, creatableServers, onEditorChange)
                }
                OpenCodeTextField(
                    value = editor.name,
                    onValueChange = { onEditorChange(editor.edited(name = it)) },
                    modifier = Modifier.fillMaxWidth().testTag("automations-editor-name"),
                    label = stringResource(R.string.drawer_automations_name_label),
                    placeholder = stringResource(R.string.drawer_automations_name_placeholder),
                    enabled = !editor.saving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                )
                if (editor is AutomationEditorState.Edit && editor.isEvent) {
                    EventTrigger(editor)
                } else {
                    ScheduleFields(editor, onEditorChange)
                }
                ExpiryFields(editor, onEditorChange)
                ActionFields(editor, onEditorChange)
            }
            editor.error?.let {
                AutomationErrorBanner(it, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
            }
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpenCodeSecondaryButton(
                    text = stringResource(CoreR.string.common_cancel),
                    enabled = !editor.saving,
                    onClick = {
                        scope.launch {
                            sheetState.hide()
                            if (!sheetState.isVisible) onDismiss()
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                OpenCodePrimaryButton(
                    onClick = onSubmit,
                    modifier = Modifier.weight(1f).testTag("automations-editor-submit"),
                    enabled = !editor.saving,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(if (isCreate) R.string.drawer_automations_create_button else CoreR.string.common_save),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.alpha(if (editor.saving) 0f else 1f),
                        )
                        if (editor.saving) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationFields(
    editor: AutomationEditorState.Create,
    servers: Map<String, ServerAutomationsState>,
    creatableServers: List<ServerAutomationsState>,
    onEditorChange: (AutomationEditorState) -> Unit,
) {
    val allServers = servers.values.map { it.server }
    val server = servers.values.firstOrNull { it.server.persistenceID == editor.serverID }
    val projects = server?.projects.orEmpty()
    val project = projects.firstOrNull { it.directory == editor.projectDirectory }

    if (creatableServers.size > 1) {
        PickerField(
            label = stringResource(R.string.drawer_automations_server),
            value = server?.server?.friendlyName(among = allServers).orEmpty(),
            options = creatableServers.map { PickerOption(it.server.persistenceID, it.server.friendlyName(among = allServers)) },
            selectedID = editor.serverID,
            enabled = !editor.saving,
            onSelect = { id ->
                if (id != null && id != editor.serverID) {
                    val directory = servers.values.firstOrNull { it.server.persistenceID == id }?.projects?.firstOrNull()?.directory
                    onEditorChange(editor.copy(serverID = id, projectDirectory = directory.orEmpty(), sessionID = null))
                }
            },
        )
    }
    if (projects.isEmpty()) {
        OpenCodeTextField(
            value = editor.projectDirectory,
            onValueChange = { onEditorChange(editor.copy(projectDirectory = it, sessionID = null)) },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.drawer_automations_project),
            enabled = !editor.saving,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
        )
    } else {
        PickerField(
            label = stringResource(R.string.drawer_automations_project),
            value = project?.pickerTitle ?: editor.projectDirectory,
            options = projects.map { PickerOption(it.directory, it.pickerTitle, it.directory) },
            selectedID = editor.projectDirectory,
            enabled = !editor.saving,
            onSelect = { directory ->
                if (directory != null && directory != editor.projectDirectory) {
                    onEditorChange(editor.copy(projectDirectory = directory, sessionID = null))
                }
            },
        )
    }
    val sessions = remember(server?.sessions, project, editor.projectDirectory) {
        server?.sessions.orEmpty().choices(project, editor.projectDirectory)
    }
    if (sessions.isNotEmpty() || editor.sessionID != null) {
        val newSession = stringResource(R.string.drawer_automations_new_session_target)
        PickerField(
            label = stringResource(R.string.drawer_automations_session),
            value = editor.sessionID?.let { id -> server?.sessions?.firstOrNull { it.id == id }?.title ?: id } ?: newSession,
            options = listOf(PickerOption(null, newSession)) + sessions.map { PickerOption(it.id, it.title) },
            selectedID = editor.sessionID,
            enabled = !editor.saving,
            onSelect = { onEditorChange(editor.copy(sessionID = it)) },
        )
    }
}

@Composable
private fun EventTrigger(editor: AutomationEditorState.Edit) {
    val colors = OpenCodeTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FieldLabel(stringResource(R.string.drawer_automations_schedule))
        Text(
            AutomationsScheduleFormat.triggerLabel(editor.original, locale = appFormattingLocale()),
            style = OpenCodeTextStyles.callout,
            color = colors.text,
        )
        Text(stringResource(R.string.drawer_automations_event_edit_note), style = OpenCodeTextStyles.footnote, color = colors.secondaryText)
    }
}

@Composable
private fun ScheduleFields(editor: AutomationEditorState, onEditorChange: (AutomationEditorState) -> Unit) {
    val enabled = !editor.saving
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FieldLabel(stringResource(R.string.drawer_automations_presets))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (preset in schedulePresets) {
                val isSelected = preset.matches(editor)
                AutomationChip(
                    title = preset.label,
                    isOn = isSelected,
                    interaction = Modifier.selectable(
                        selected = isSelected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onEditorChange(editor.applying(preset)) },
                    ),
                )
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FieldLabel(stringResource(R.string.drawer_automations_schedule))
        val titles = mapOf(
            EditorScheduleKind.Once to stringResource(R.string.drawer_automations_schedule_once),
            EditorScheduleKind.Interval to stringResource(R.string.drawer_automations_schedule_interval),
            EditorScheduleKind.Cron to stringResource(R.string.drawer_automations_schedule_cron),
        )
        SettingsSegmentedControl(
            options = EditorScheduleKind.entries,
            selected = editor.scheduleKind,
            title = { titles.getValue(it) },
            onSelect = { if (enabled) onEditorChange(editor.edited(scheduleKind = it)) },
        )
        when (editor.scheduleKind) {
            EditorScheduleKind.Once -> OpenCodeTextField(
                value = editor.onceInput,
                onValueChange = { onEditorChange(editor.edited(onceInput = it)) },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            )
            EditorScheduleKind.Interval -> IntervalFields(editor, enabled, onEditorChange)
            EditorScheduleKind.Cron -> CronField(editor, enabled, onEditorChange)
        }
    }
    if (editor.scheduleKind != EditorScheduleKind.Interval) {
        OpenCodeTextField(
            value = editor.tz,
            onValueChange = { onEditorChange(editor.edited(tz = it)) },
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.drawer_automations_timezone),
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Next,
            ),
        )
    }
}

@Composable
private fun IntervalFields(editor: AutomationEditorState, enabled: Boolean, onEditorChange: (AutomationEditorState) -> Unit) {
    val error = editor.intervalError()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OpenCodeTextField(
            value = editor.intervalAmount,
            onValueChange = { text -> onEditorChange(editor.edited(intervalAmount = text.filter { it.isDigit() })) },
            modifier = Modifier.weight(1f),
            enabled = enabled,
            isError = error != null,
            supportingText = error,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
        )
        PickerField(
            label = null,
            value = editor.intervalUnit.plural,
            options = IntervalUnit.entries.map { PickerOption(it.name, it.plural) },
            selectedID = editor.intervalUnit.name,
            enabled = enabled,
            onSelect = { id -> if (id != null) onEditorChange(editor.edited(intervalUnit = IntervalUnit.valueOf(id))) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun CronField(editor: AutomationEditorState, enabled: Boolean, onEditorChange: (AutomationEditorState) -> Unit) {
    val isValid = AutomationsScheduleFormat.validateCron(editor.cronExpr)
    val savedCron = ((editor as? AutomationEditorState.Edit)?.original?.trigger as? AutomationTrigger.Cron)?.cron
    val isError = !isValid && editor.cronExpr != savedCron
    val locale = appFormattingLocale()
    val preview = remember(editor.cronExpr, editor.tz, isValid, locale) {
        if (!isValid) return@remember null
        AutomationsScheduleFormat.triggerLabel(cronPreview(editor.cronExpr.trim(), editor.tz.trim()), locale = locale)
    }
    OpenCodeTextField(
        value = editor.cronExpr,
        onValueChange = { onEditorChange(editor.edited(cronExpr = it)) },
        modifier = Modifier.fillMaxWidth().testTag("automations-editor-cron"),
        enabled = enabled,
        isError = isError,
        supportingText = if (isError) stringResource(R.string.drawer_automations_error_invalid_cron) else preview,
        textStyle = OpenCodeTextFieldDefaults.textStyle.copy(fontFamily = OpenCodeFonts.monospace),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Next,
        ),
    )
}

@Composable
private fun ExpiryFields(editor: AutomationEditorState, onEditorChange: (AutomationEditorState) -> Unit) {
    val enabled = !editor.saving
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(
                    value = editor.hasExpiry,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = { onEditorChange(editor.edited(hasExpiry = it)) },
                )
                .heightIn(min = OpenCodeMinTapTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.drawer_automations_expires),
                style = OpenCodeTextStyles.subheadline,
                color = OpenCodeTheme.colors.text,
                modifier = Modifier.weight(1f),
            )
            OpenCodeSwitch(checked = editor.hasExpiry, onCheckedChange = null, enabled = enabled)
        }
        if (editor.hasExpiry) {
            OpenCodeTextField(
                value = editor.expiresInput,
                onValueChange = { onEditorChange(editor.edited(expiresInput = it)) },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            )
        }
    }
}

@Composable
private fun ActionFields(editor: AutomationEditorState, onEditorChange: (AutomationEditorState) -> Unit) {
    if (editor.editsPrompt) {
        OpenCodeTextField(
            value = editor.prompt,
            onValueChange = { onEditorChange(editor.edited(prompt = it)) },
            modifier = Modifier.fillMaxWidth().testTag("automations-editor-prompt"),
            label = stringResource(R.string.drawer_automations_action_prompt),
            placeholder = stringResource(R.string.drawer_automations_prompt_placeholder),
            enabled = !editor.saving,
            minLines = 4,
            maxLines = 10,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
        return
    }
    val edit = editor as? AutomationEditorState.Edit ?: return
    val action = edit.original.action
    val isEvent = edit.isEvent
    val colors = OpenCodeTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FieldLabel(automationActionTitle(action))
        when (action) {
            is AutomationAction.Prompt -> Text(action.prompt, style = OpenCodeTextStyles.callout, color = colors.text)
            is AutomationAction.Code -> AutomationCodeBlock(action.code)
            is AutomationAction.Shell -> AutomationCodeBlock(action.command)
            is AutomationAction.Unknown -> AutomationCodeBlock(action.type)
        }
        Text(
            stringResource(if (isEvent) R.string.drawer_automations_event_edit_note else R.string.drawer_automations_code_shell_edit_note),
            style = OpenCodeTextStyles.footnote,
            color = colors.secondaryText,
        )
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, style = OpenCodeTextFieldDefaults.labelStyle, color = OpenCodeTheme.colors.secondaryText)
}

private data class PickerOption(val id: String?, val title: String, val caption: String? = null)

/** A select drawn as [OpenCodeTextField]'s container, opening a Material menu. */
@Composable
private fun PickerField(
    label: String?,
    value: String,
    options: List<PickerOption>,
    selectedID: String?,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    var expanded by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) FieldLabel(label)
        Box {
            Row(
                Modifier
                    .fillMaxWidth()
                    .openCodeFieldContainer(isFocused = expanded)
                    .clip(OpenCodeShape.control)
                    .clickable(enabled = enabled, role = Role.DropdownList) { expanded = true }
                    .heightIn(min = OpenCodeTextFieldDefaults.minHeight)
                    .padding(horizontal = OpenCodeTextFieldDefaults.horizontalPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    value,
                    style = OpenCodeTextFieldDefaults.textStyle,
                    color = if (enabled) colors.text else colors.tertiaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                OpenCodeIcon(SFSymbol.ChevronDown, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.secondaryText)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (option in options) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(option.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (option.caption != null) {
                                    Text(
                                        option.caption,
                                        style = OpenCodeTextStyles.footnote,
                                        color = colors.secondaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        leadingIcon = {
                            Box(Modifier.width(20.dp)) {
                                if (option.id == selectedID) {
                                    OpenCodeIcon(SFSymbol.Checkmark, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.selection)
                                }
                            }
                        },
                        onClick = {
                            expanded = false
                            onSelect(option.id)
                        },
                    )
                }
            }
        }
    }
}

private val OpenCodeProject.pickerTitle: String
    get() = name.ifBlank { directory.trimEnd('/').substringAfterLast('/').ifBlank { directory } }

/** The project's most recent open root sessions. Folders outside a repository share the project ID "global". */
private fun List<OpenCodeSession>.choices(project: OpenCodeProject?, directory: String): List<OpenCodeSession> =
    filter { session ->
        val isInProject = session.directory == directory ||
            (project != null && project.id != "global" && session.projectID == project.id)
        isInProject && session.parentID == null && session.archivedMilliseconds == null
    }
        .sortedByDescending { it.updatedAt }
        .take(MAX_SESSION_CHOICES)

private val AutomationEditorState.editsPrompt: Boolean
    get() = when (this) {
        is AutomationEditorState.Create -> true
        is AutomationEditorState.Edit -> canEditActionBody
    }

/** A blank amount waits for Save: it can stand for a saved duration these fields can't show. */
private fun AutomationEditorState.intervalError(): String? {
    if (intervalAmount.isBlank()) return null
    val isCode = (this as? AutomationEditorState.Edit)?.original?.action is AutomationAction.Code
    return AutomationsScheduleFormat.validateInterval(intervalAmount.toIntOrNull() ?: 0, intervalUnit, isCode)
}

private fun AutomationEditorState.edited(
    name: String = this.name,
    scheduleKind: EditorScheduleKind = this.scheduleKind,
    onceInput: String = this.onceInput,
    intervalAmount: String = this.intervalAmount,
    intervalUnit: IntervalUnit = this.intervalUnit,
    cronExpr: String = this.cronExpr,
    tz: String = this.tz,
    prompt: String = this.prompt,
    hasExpiry: Boolean = this.hasExpiry,
    expiresInput: String = this.expiresInput,
): AutomationEditorState = when (this) {
    is AutomationEditorState.Create -> copy(
        name = name,
        scheduleKind = scheduleKind,
        onceInput = onceInput,
        intervalAmount = intervalAmount,
        intervalUnit = intervalUnit,
        cronExpr = cronExpr,
        tz = tz,
        prompt = prompt,
        hasExpiry = hasExpiry,
        expiresInput = expiresInput,
    )
    is AutomationEditorState.Edit -> copy(
        name = name,
        scheduleKind = scheduleKind,
        onceInput = onceInput,
        intervalAmount = intervalAmount,
        intervalUnit = intervalUnit,
        cronExpr = cronExpr,
        tz = tz,
        prompt = prompt,
        hasExpiry = hasExpiry,
        expiresInput = expiresInput,
    )
}

private fun SchedulePreset.matches(editor: AutomationEditorState): Boolean = when (val trigger = this.trigger) {
    is AutomationTrigger.At -> editor.scheduleKind == EditorScheduleKind.Once && editor.onceInput.trim() == trigger.at
    is AutomationTrigger.Every -> editor.scheduleKind == EditorScheduleKind.Interval &&
        editor.intervalAmount.toIntOrNull()?.let(editor.intervalUnit::text) == trigger.every
    is AutomationTrigger.Cron -> editor.scheduleKind == EditorScheduleKind.Cron && editor.cronExpr.trim() == trigger.cron
    is AutomationTrigger.Event, is AutomationTrigger.Unknown -> false
}

private fun AutomationEditorState.applying(preset: SchedulePreset): AutomationEditorState = when (val trigger = preset.trigger) {
    is AutomationTrigger.At -> edited(scheduleKind = EditorScheduleKind.Once, onceInput = trigger.at)
    is AutomationTrigger.Every -> {
        val (amount, unit) = trigger.every.split(' ')
        edited(
            scheduleKind = EditorScheduleKind.Interval,
            intervalAmount = amount,
            intervalUnit = IntervalUnit.entries.first { it.singular == unit || it.plural == unit },
        )
    }
    is AutomationTrigger.Cron -> edited(scheduleKind = EditorScheduleKind.Cron, cronExpr = trigger.cron)
    is AutomationTrigger.Event, is AutomationTrigger.Unknown -> this
}

/** An unsaved automation that carries only the schedule, for its label. */
private fun cronPreview(cron: String, tz: String) = OpenCodeAutomation(
    id = "",
    name = "",
    projectID = "",
    directory = "",
    trigger = AutomationTrigger.Cron(cron, tz.ifEmpty { null }),
    tz = tz,
    action = AutomationAction.Shell(""),
    status = AutomationStatus.Active,
    createdAt = 0,
    updatedAt = 0,
)
