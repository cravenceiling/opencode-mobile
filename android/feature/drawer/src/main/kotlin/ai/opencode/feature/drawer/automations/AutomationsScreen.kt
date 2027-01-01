package ai.opencode.feature.drawer.automations

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.ui.AlertTextFields
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeErrorText
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeMinTapTarget
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.OpenCodeTopBar
import ai.opencode.core.ui.OpenCodeTopBarBackButton
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.appFormattingLocale
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.drawer.R
import ai.opencode.feature.media.TranscriptMetrics
import ai.opencode.server.friendlyName
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationOutcome
import ai.opencode.server.model.AutomationStatus
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private val ListPaneWidth: Dp = 340.dp
private val ScreenInset: Dp = 16.dp
private const val NOW_TICK_MILLIS = 30_000L

@Composable
fun AutomationsScreen(
    store: StoreOf<AutomationsContract.State, AutomationsContract.Action>,
    modifier: Modifier = Modifier,
) {
    val state by store.collectState()
    val listState = rememberLazyListState()
    val selected = remember(state.servers, state.hiddenServerIDs, state.selectedKey) { state.selectedEntry }

    Surface(modifier.fillMaxSize(), color = OpenCodeTheme.colors.canvas, contentColor = OpenCodeTheme.colors.text) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .testTag("automations-screen"),
        ) {
            val isWide = maxWidth >= TranscriptMetrics.readableColumnWidth
            BackHandler {
                val showsDetailOnly = !isWide && selected != null
                store.send(if (showsDetailOnly) AutomationsContract.Action.ClearSelection else AutomationsContract.Action.CloseTapped)
            }
            if (isWide) {
                Row(Modifier.fillMaxSize()) {
                    AutomationsListPane(
                        state = state,
                        listState = listState,
                        highlightedKey = state.selectedKey,
                        actionError = state.actionError.takeIf { selected == null },
                        onAction = store::send,
                        modifier = Modifier.width(ListPaneWidth).fillMaxHeight(),
                    )
                    Box(Modifier.width(OpenCodeSurfaces.hairline).fillMaxHeight().background(OpenCodeTheme.colors.border))
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        if (selected != null) {
                            SelectedAutomation(state, selected, showsTopBar = false, onAction = store::send)
                        } else {
                            OpenCodeContentUnavailable(SFSymbol.Clock, stringResource(R.string.drawer_automations_title))
                        }
                    }
                }
            } else if (selected != null) {
                SelectedAutomation(state, selected, showsTopBar = true, onAction = store::send)
            } else {
                AutomationsListPane(
                    state = state,
                    listState = listState,
                    highlightedKey = null,
                    actionError = state.actionError,
                    onAction = store::send,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    state.pendingDeleteEntry?.let { entry -> DeleteAutomationDialog(entry, onAction = store::send) }
    state.editor?.let { editor ->
        AutomationsEditorSheet(
            editor = editor,
            servers = state.servers,
            creatableServers = state.creatableServers,
            onEditorChange = { store.send(AutomationsContract.Action.UpdateEditor(it)) },
            onSubmit = { store.send(AutomationsContract.Action.SubmitEditor) },
            onDismiss = { store.send(AutomationsContract.Action.DismissEditor) },
        )
    }
}

@Composable
private fun SelectedAutomation(
    state: AutomationsContract.State,
    entry: AutomationEntry,
    showsTopBar: Boolean,
    onAction: (AutomationsContract.Action) -> Unit,
) {
    key(entry.key) {
        AutomationsDetailView(
            entry = entry,
            isMultiServer = state.isMultiServer,
            isBusy = state.busyKey != null,
            actionError = state.actionError,
            showsTopBar = showsTopBar,
            onAction = onAction,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun AutomationsListPane(
    state: AutomationsContract.State,
    listState: LazyListState,
    highlightedKey: String?,
    actionError: String?,
    onAction: (AutomationsContract.Action) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entries = remember(state.servers, state.hiddenServerIDs, state.search) { state.filteredEntries }
    val active = remember(entries) { entries.filter { it.automation.status == AutomationStatus.Active } }
    val paused = remember(entries) { entries.filter { it.automation.status == AutomationStatus.Paused } }
    val done = remember(entries) { entries.filter { it.automation.status == AutomationStatus.Done } }
    val now = rememberNowMillis()
    val isSearching = state.search.isNotBlank()
    val canCreate = state.creatableServers.isNotEmpty()
    val troubled = state.shownServers.filter {
        it.phase != ServerAutomationsPhase.Loading && it.phase != ServerAutomationsPhase.Loaded
    }

    val rows: LazyListScope.(List<AutomationEntry>) -> Unit = { section ->
        items(section, key = { it.key }, contentType = { "automation" }) { entry ->
            AutomationRow(
                entry = entry,
                isMultiServer = state.isMultiServer,
                isHighlighted = entry.key == highlightedKey,
                now = now,
                onClick = { onAction(AutomationsContract.Action.SelectAutomation(entry.key)) },
            )
        }
    }

    Column(modifier.imePadding()) {
        OpenCodeTopBar(
            title = { Text(stringResource(R.string.drawer_automations_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigation = { OpenCodeTopBarBackButton(onClick = { onAction(AutomationsContract.Action.CloseTapped) }) },
            actions = {
                OpenCodeIconButton(
                    SFSymbol.ArrowClockwise,
                    contentDescription = stringResource(R.string.drawer_automations_refresh),
                    onClick = { onAction(AutomationsContract.Action.RefreshTapped) },
                    style = OpenCodeIconButtonStyle.Standard,
                )
                OpenCodeIconButton(
                    SFSymbol.Plus,
                    contentDescription = stringResource(R.string.drawer_automations_new),
                    onClick = { onAction(AutomationsContract.Action.OpenCreate) },
                    modifier = Modifier.testTag("automations-create-button"),
                    style = OpenCodeIconButtonStyle.Standard,
                    enabled = canCreate,
                )
            },
        )
        OpenCodeSearchField(
            value = state.search,
            onValueChange = { onAction(AutomationsContract.Action.SearchChanged(it)) },
            placeholder = stringResource(R.string.drawer_automations_search_placeholder),
            modifier = Modifier.fillMaxWidth().padding(start = ScreenInset, end = ScreenInset, top = 12.dp, bottom = 4.dp),
            trailingIcon = AlertTextFields.clearButton(state.search) { onAction(AutomationsContract.Action.SearchChanged("")) },
        )
        if (state.isMultiServer) ServerFilterRow(state, onAction)
        if (actionError != null) {
            AutomationErrorBanner(
                message = actionError,
                onDismiss = { onAction(AutomationsContract.Action.ClearActionError) },
                modifier = Modifier.padding(horizontal = ScreenInset, vertical = 4.dp),
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            state = listState,
            contentPadding = PaddingValues(
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp,
            ),
        ) {
            items(troubled, key = { "server|" + it.server.persistenceID + "|" }, contentType = { "server" }) { server ->
                ServerStatusBanner(
                    name = server.server.friendlyName(among = state.allServers),
                    state = server,
                    onRetry = { onAction(AutomationsContract.Action.RefreshTapped) },
                )
            }
            if (entries.isEmpty()) {
                item(key = "empty", contentType = "empty") {
                    ListPlaceholder(
                        state = state,
                        isSearching = isSearching,
                        canCreate = canCreate,
                        onCreate = { onAction(AutomationsContract.Action.OpenCreate) },
                    )
                }
            }
            if (active.isNotEmpty()) {
                item(key = "section-active", contentType = "section") { SectionHeader(stringResource(R.string.drawer_automations_status_active)) }
                rows(active)
            }
            if (paused.isNotEmpty()) {
                item(key = "section-paused", contentType = "section") { SectionHeader(stringResource(R.string.drawer_automations_status_paused)) }
                rows(paused)
            }
            if (done.isNotEmpty()) {
                val expanded = state.showDone || isSearching
                item(key = "section-done", contentType = "section") {
                    DoneSectionHeader(
                        count = done.size,
                        expanded = expanded,
                        enabled = !isSearching,
                        onToggle = { onAction(AutomationsContract.Action.ToggleDoneExpanded) },
                    )
                }
                if (expanded) rows(done)
            }
        }
    }
}

@Composable
private fun ServerFilterRow(state: AutomationsContract.State, onAction: (AutomationsContract.Action) -> Unit) {
    val shownCount = state.shownServers.size
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = ScreenInset),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (server in state.allServers) {
            val id = server.persistenceID
            val isShown = id !in state.hiddenServerIDs
            // At least one server stays shown, as in the session list's options.
            AutomationChip(
                title = server.friendlyName(among = state.allServers),
                isOn = isShown,
                interaction = Modifier.toggleable(
                    value = isShown,
                    enabled = !isShown || shownCount > 1,
                    role = Role.Checkbox,
                    onValueChange = { onAction(AutomationsContract.Action.ServerFilterToggled(id, it)) },
                ),
            )
        }
    }
}

/** A compact chip in a 48 dp target; [interaction] is its `toggleable` or `selectable`. */
@Composable
internal fun AutomationChip(title: String, isOn: Boolean, interaction: Modifier, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    Box(modifier.clip(OpenCodeShape.control).then(interaction).openCodeTapTarget()) {
        Text(
            title,
            style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
            color = if (isOn) colors.text else colors.tertiaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .background(if (isOn) OpenCodeSurfaces.neutralFill else Color.Transparent, OpenCodeShape.control)
                .openCodeHairline(OpenCodeShape.control)
                .padding(horizontal = 10.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun ServerStatusBanner(name: String, state: ServerAutomationsState, onRetry: () -> Unit) {
    val colors = OpenCodeTheme.colors
    val message = when (state.phase) {
        ServerAutomationsPhase.Unsupported -> stringResource(R.string.drawer_automations_server_unsupported)
        ServerAutomationsPhase.Disabled -> stringResource(R.string.drawer_automations_server_disabled)
        ServerAutomationsPhase.Unauthorized -> stringResource(R.string.drawer_automations_server_unauthorized)
        ServerAutomationsPhase.Failed -> state.errorMessage ?: stringResource(R.string.drawer_automations_server_offline)
        ServerAutomationsPhase.Loading, ServerAutomationsPhase.Loaded -> return
    }
    Row(
        Modifier
            .padding(horizontal = ScreenInset, vertical = 4.dp)
            .fillMaxWidth()
            .background(colors.groupedCard, OpenCodeShape.control)
            .openCodeHairline(OpenCodeShape.control)
            .heightIn(min = OpenCodeMinTapTarget)
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OpenCodeIcon(SFSymbol.ExclamationmarkTriangle, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.warning)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(name, style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium), color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(message, style = OpenCodeTextStyles.footnote, color = colors.secondaryText, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (state.phase == ServerAutomationsPhase.Failed) {
            TextButton(onClick = onRetry, shape = OpenCodeShape.control, modifier = Modifier.heightIn(min = OpenCodeMinTapTarget)) {
                Text(stringResource(CoreR.string.common_retry), color = colors.text)
            }
        }
    }
}

@Composable
internal fun AutomationErrorBanner(message: String, modifier: Modifier = Modifier, onDismiss: (() -> Unit)? = null) {
    val colors = OpenCodeTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .background(colors.diffRemovedFill, OpenCodeShape.control)
            .openCodeHairline(OpenCodeShape.control)
            .heightIn(min = OpenCodeMinTapTarget)
            .padding(start = 12.dp, end = if (onDismiss != null) 0.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OpenCodeIcon(SFSymbol.ExclamationmarkCircle, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.danger)
        OpenCodeErrorText(message, Modifier.weight(1f).padding(vertical = 8.dp))
        if (onDismiss != null) {
            OpenCodeIconButton(
                SFSymbol.Xmark,
                contentDescription = stringResource(CoreR.string.common_dismiss),
                onClick = onDismiss,
                style = OpenCodeIconButtonStyle.Standard,
                iconSize = OpenCodeIconSize.small,
            )
        }
    }
}

@Composable
private fun ListPlaceholder(state: AutomationsContract.State, isSearching: Boolean, canCreate: Boolean, onCreate: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(top = 32.dp), contentAlignment = Alignment.Center) {
        when {
            state.isLoadingInitial || state.shownServers.any { it.phase == ServerAutomationsPhase.Loading } ->
                CircularProgressIndicator(Modifier.padding(32.dp).size(24.dp), color = OpenCodeTheme.colors.secondaryText, strokeWidth = 2.dp)
            isSearching -> OpenCodeContentUnavailable(
                SFSymbol.Magnifyingglass,
                stringResource(R.string.drawer_search_no_results_title, state.search.trim()),
            )
            // Nothing loaded means the banners above say why, and "No Automations" could be wrong.
            state.shownServers.any { it.phase == ServerAutomationsPhase.Loaded } -> OpenCodeContentUnavailable(
                SFSymbol.Clock,
                stringResource(R.string.drawer_automations_empty_title),
                description = stringResource(R.string.drawer_automations_empty_message),
                action = if (canCreate) stringResource(R.string.drawer_automations_create_button) else null,
                onAction = onCreate,
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
        color = OpenCodeTheme.colors.tertiaryText,
        modifier = Modifier
            .padding(start = ScreenInset, end = ScreenInset, top = 16.dp, bottom = 6.dp)
            .semantics { heading() },
    )
}

@Composable
private fun DoneSectionHeader(count: Int, expanded: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val colors = OpenCodeTheme.colors
    val style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium)
    val stateText = stringResource(if (expanded) R.string.drawer_section_expanded_state else R.string.drawer_section_collapsed_state)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onToggle)
            .semantics {
                heading()
                stateDescription = stateText
            }
            .heightIn(min = OpenCodeMinTapTarget)
            .padding(horizontal = ScreenInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(stringResource(R.string.drawer_automations_status_done), style = style, color = colors.tertiaryText)
        Text("%d".format(appFormattingLocale(), count), style = style, color = colors.tertiaryText, modifier = Modifier.weight(1f))
        if (enabled) {
            OpenCodeIcon(
                if (expanded) SFSymbol.ChevronDown else SFSymbol.ChevronRight,
                contentDescription = null,
                size = OpenCodeIconSize.small,
                tint = colors.tertiaryText,
            )
        }
    }
}

@Composable
private fun AutomationRow(entry: AutomationEntry, isMultiServer: Boolean, isHighlighted: Boolean, now: Long, onClick: () -> Unit) {
    val colors = OpenCodeTheme.colors
    val automation = entry.automation
    val locale = appFormattingLocale()
    val place = listOfNotNull(entry.serverName.takeIf { isMultiServer }, entry.projectName).joinToString(" · ")
    Column(
        Modifier
            .fillMaxWidth()
            .background(if (isHighlighted) colors.userBubble else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (isHighlighted) selected = true }
            .testTag("automation-row-${automation.id}"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = ScreenInset, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OpenCodeIcon(
                automationActionSymbol(automation.action),
                contentDescription = automationActionTitle(automation.action),
                modifier = Modifier.padding(top = 2.dp),
                size = OpenCodeIconSize.small,
                tint = colors.secondaryText,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        automation.name,
                        style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.Medium),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    AutomationStatusBadge(entry.displayStatus)
                }
                Text(
                    AutomationsScheduleFormat.triggerLabel(automation, locale = locale),
                    style = OpenCodeTextStyles.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (place.isNotEmpty()) {
                    Text(place, style = OpenCodeTextStyles.footnote, color = colors.tertiaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val nextRun = nextRunText(entry, now)
                val lastRun = lastRunText(entry, now)
                if (nextRun != null || lastRun != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (nextRun != null) RunSummary(stringResource(R.string.drawer_automations_next_run), nextRun)
                        if (lastRun != null) {
                            RunSummary(
                                stringResource(R.string.drawer_automations_last_run),
                                lastRun,
                                isFailure = automation.lastOutcome == AutomationOutcome.Failed,
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(start = 46.dp), color = colors.rowDivider)
    }
}

@Composable
private fun RunSummary(label: String, value: String, isFailure: Boolean = false) {
    val colors = OpenCodeTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = OpenCodeTextStyles.caption1, color = colors.tertiaryText)
        Text(value, style = OpenCodeTextStyles.caption1, color = if (isFailure) colors.danger else colors.secondaryText)
    }
}

@Composable
internal fun AutomationStatusBadge(status: AutomationDisplayStatus, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    val title = stringResource(
        when (status) {
            AutomationDisplayStatus.Running -> R.string.drawer_automations_status_running
            AutomationDisplayStatus.Active -> R.string.drawer_automations_status_active
            AutomationDisplayStatus.Live -> R.string.drawer_automations_status_live
            AutomationDisplayStatus.Paused -> R.string.drawer_automations_status_paused
            AutomationDisplayStatus.Failed -> R.string.drawer_automations_status_failed
            AutomationDisplayStatus.Expired -> R.string.drawer_automations_status_expired
            AutomationDisplayStatus.Done -> R.string.drawer_automations_status_done
        },
    )
    val (foreground, fill) = when (status) {
        AutomationDisplayStatus.Live -> colors.diffAddedText to colors.diffAddedFill
        AutomationDisplayStatus.Failed -> colors.danger to colors.diffRemovedFill
        AutomationDisplayStatus.Running, AutomationDisplayStatus.Active -> colors.text to OpenCodeSurfaces.neutralFill
        AutomationDisplayStatus.Paused, AutomationDisplayStatus.Expired, AutomationDisplayStatus.Done ->
            colors.secondaryText to OpenCodeSurfaces.neutralFill
    }
    Row(
        modifier
            .background(fill, RoundedCornerShape(OpenCodeRadius.xs))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (status == AutomationDisplayStatus.Running) {
            CircularProgressIndicator(Modifier.size(10.dp), color = foreground, strokeWidth = 1.5.dp)
        }
        Text(title, style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium), color = foreground, maxLines = 1)
    }
}

@Composable
private fun DeleteAutomationDialog(entry: AutomationEntry, onAction: (AutomationsContract.Action) -> Unit) {
    OpenCodeAlertDialog(
        onDismissRequest = { onAction(AutomationsContract.Action.DeleteCancelled) },
        title = { Text(stringResource(R.string.drawer_automations_delete_title, entry.automation.name)) },
        text = { Text(stringResource(R.string.drawer_automations_delete_message)) },
        confirmButton = {
            TextButton(onClick = { onAction(AutomationsContract.Action.DeleteConfirmed) }) {
                Text(stringResource(CoreR.string.common_delete), color = OpenCodeTheme.colors.destructive)
            }
        },
        dismissButton = {
            TextButton(onClick = { onAction(AutomationsContract.Action.DeleteCancelled) }) { Text(stringResource(CoreR.string.common_cancel)) }
        },
        modifier = Modifier.testTag("automations-delete-confirmation"),
    )
}

internal fun automationActionSymbol(action: AutomationAction): SFSymbol = when (action) {
    is AutomationAction.Code -> SFSymbol.ChevronLeftForwardslashChevronRight
    is AutomationAction.Shell -> SFSymbol.Terminal
    is AutomationAction.Prompt, is AutomationAction.Unknown -> SFSymbol.Sparkles
}

@Composable
internal fun automationActionTitle(action: AutomationAction): String = when (action) {
    is AutomationAction.Prompt -> stringResource(R.string.drawer_automations_action_prompt)
    is AutomationAction.Code -> stringResource(R.string.drawer_automations_action_code)
    is AutomationAction.Shell -> stringResource(R.string.drawer_automations_action_shell)
    is AutomationAction.Unknown -> stringResource(R.string.drawer_automations_action)
}

/** When an active automation runs next, relative to [now]; an overdue slot reads as about to run. */
internal fun nextRunText(entry: AutomationEntry, now: Long): String? {
    val at = entry.automation.nextDueAt ?: return null
    if (entry.automation.status != AutomationStatus.Active) return null
    return AutomationsScheduleFormat.relativeTime(at, minOf(now, at))
}

/** When it last ran and how that went. A run newer than the last clock tick reads as just now. */
@Composable
internal fun lastRunText(entry: AutomationEntry, now: Long): String? {
    val at = entry.automation.lastRunAt ?: return null
    val time = AutomationsScheduleFormat.relativeTime(at, maxOf(now, at + 1))
    val outcome = when (entry.automation.lastOutcome) {
        AutomationOutcome.Fired, AutomationOutcome.Late -> stringResource(R.string.drawer_automations_status_done)
        AutomationOutcome.Failed -> stringResource(R.string.drawer_automations_status_failed)
        AutomationOutcome.Expired -> stringResource(R.string.drawer_automations_status_expired)
        AutomationOutcome.Skipped, AutomationOutcome.Disabled, null -> null
    }
    return listOfNotNull(time, outcome).joinToString(" · ")
}

/** The time relative labels count from, refreshed twice a minute. */
@Composable
internal fun rememberNowMillis(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(NOW_TICK_MILLIS)
            now = System.currentTimeMillis()
        }
    }
    return now
}
