package ai.opencode.feature.drawer.automations

import ai.opencode.core.R as CoreR
import ai.opencode.core.ui.OpenCodeButtonRole
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeMinTapTarget
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.OpenCodeTopBar
import ai.opencode.core.ui.OpenCodeTopBarBackButton
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.appFormattingLocale
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.drawer.R
import ai.opencode.feature.media.TranscriptMetrics
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationOutcome
import ai.opencode.server.model.AutomationTrigger
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun AutomationsDetailView(
    entry: AutomationEntry,
    isMultiServer: Boolean,
    isBusy: Boolean,
    actionError: String?,
    showsTopBar: Boolean,
    onAction: (AutomationsContract.Action) -> Unit,
    modifier: Modifier = Modifier,
) {
    val now = rememberNowMillis()
    Column(modifier.testTag("automation-detail")) {
        if (showsTopBar) {
            OpenCodeTopBar(
                title = { Text(stringResource(R.string.drawer_automations_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigation = { OpenCodeTopBarBackButton(onClick = { onAction(AutomationsContract.Action.ClearSelection) }) },
            )
        } else {
            Spacer(Modifier.statusBarsPadding())
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier
                    .widthIn(max = TranscriptMetrics.readableColumnWidth)
                    .fillMaxWidth()
                    .padding(16.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                DetailHeader(entry, isMultiServer)
                if (actionError != null) {
                    AutomationErrorBanner(actionError, onDismiss = { onAction(AutomationsContract.Action.ClearActionError) })
                }
                DetailActions(entry, isBusy, onAction)
                ActionCard(entry.automation.action)
                val failed = entry.automation.lastOutcome == AutomationOutcome.Failed
                if (entry.automation.lastOutput != null || failed) OutputCard(entry, failed, now)
                DetailsCard(entry, now, onAction)
            }
        }
    }
}

@Composable
private fun DetailHeader(entry: AutomationEntry, isMultiServer: Boolean) {
    val colors = OpenCodeTheme.colors
    val place = listOfNotNull(entry.serverName.takeIf { isMultiServer }, entry.projectName).joinToString(" · ")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            entry.automation.name,
            style = OpenCodeTextStyles.title2,
            color = colors.strongText,
            modifier = Modifier.semantics { heading() },
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AutomationStatusBadge(entry.displayStatus)
            if (place.isNotEmpty()) {
                Text(
                    place,
                    style = OpenCodeTextStyles.footnote,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
    }
}

@Composable
private fun DetailActions(entry: AutomationEntry, isBusy: Boolean, onAction: (AutomationsContract.Action) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!entry.isEvent) {
                OpenCodePrimaryButton(
                    onClick = { onAction(AutomationsContract.Action.RunNowTapped(entry.key)) },
                    modifier = Modifier.testTag("automation-run-now"),
                    enabled = entry.canRunNow && !isBusy,
                ) { ActionLabel(SFSymbol.PlayFill, stringResource(R.string.drawer_automations_action_run_now)) }
            }
            if (entry.canPause) {
                OpenCodeSecondaryButton(onClick = { onAction(AutomationsContract.Action.PauseTapped(entry.key)) }, enabled = !isBusy) {
                    ActionLabel(SFSymbol.PauseFill, stringResource(R.string.drawer_automations_action_pause))
                }
            }
            if (entry.canResume) {
                OpenCodeSecondaryButton(onClick = { onAction(AutomationsContract.Action.ResumeTapped(entry.key)) }, enabled = !isBusy) {
                    ActionLabel(SFSymbol.PlayFill, stringResource(R.string.drawer_automations_action_resume))
                }
            }
            OpenCodeSecondaryButton(onClick = { onAction(AutomationsContract.Action.OpenEdit(entry.key)) }, enabled = !isBusy) {
                ActionLabel(SFSymbol.Pencil, stringResource(CoreR.string.common_edit))
            }
            OpenCodeSecondaryButton(
                onClick = { onAction(AutomationsContract.Action.DeleteTapped(entry.key)) },
                enabled = !isBusy,
                role = OpenCodeButtonRole.Destructive,
            ) { ActionLabel(SFSymbol.Trash, stringResource(CoreR.string.common_delete)) }
        }
        if (entry.isEvent) {
            Text(
                stringResource(R.string.drawer_automations_event_run_note),
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.secondaryText,
            )
        }
    }
}

@Composable
private fun ActionLabel(symbol: SFSymbol, text: String) {
    OpenCodeIcon(symbol, contentDescription = null, size = OpenCodeIconSize.small)
    Spacer(Modifier.width(6.dp))
    Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun DetailCard(modifier: Modifier = Modifier, edge: Color = OpenCodeTheme.colors.border, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(OpenCodeShape.card)
            .background(OpenCodeTheme.colors.groupedCard)
            .border(OpenCodeSurfaces.hairline, edge, OpenCodeShape.card),
        content = content,
    )
}

@Composable
private fun CardTitle(text: String, color: Color = OpenCodeTheme.colors.secondaryText) {
    Text(
        text,
        style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
        color = color,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun ActionCard(action: AutomationAction) {
    val colors = OpenCodeTheme.colors
    DetailCard {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OpenCodeIcon(automationActionSymbol(action), contentDescription = null, size = OpenCodeIconSize.small, tint = colors.secondaryText)
                CardTitle(automationActionTitle(action))
            }
            when (action) {
                is AutomationAction.Prompt -> SelectionContainer {
                    Text(action.prompt, style = OpenCodeTextStyles.body, color = colors.text)
                }
                is AutomationAction.Code -> {
                    AutomationCodeBlock(action.code)
                    action.args?.let { AutomationCodeBlock("args = $it") }
                }
                is AutomationAction.Shell -> AutomationCodeBlock(action.command)
                is AutomationAction.Unknown -> AutomationCodeBlock(action.type)
            }
        }
    }
}

@Composable
internal fun AutomationCodeBlock(text: String, modifier: Modifier = Modifier) {
    SelectionContainer {
        Text(
            text,
            style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace),
            color = OpenCodeTheme.colors.text,
            modifier = modifier
                .fillMaxWidth()
                .background(OpenCodeTheme.colors.codeBand, OpenCodeShape.control)
                .openCodeHairline(OpenCodeShape.control)
                .padding(12.dp),
        )
    }
}

@Composable
private fun OutputCard(entry: AutomationEntry, failed: Boolean, now: Long) {
    val colors = OpenCodeTheme.colors
    val automation = entry.automation
    DetailCard(edge = if (failed) colors.danger else colors.border) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (failed) {
                    OpenCodeIcon(SFSymbol.ExclamationmarkCircle, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.danger)
                }
                CardTitle(
                    stringResource(if (failed) R.string.drawer_automations_status_failed else R.string.drawer_automations_last_output),
                    color = if (failed) colors.danger else colors.secondaryText,
                )
            }
            automation.lastOutput?.let { AutomationCodeBlock(it) }
            automation.lastRunAt?.let { at ->
                val relative = AutomationsScheduleFormat.relativeTime(at, maxOf(now, at + 1))
                val date = AutomationsScheduleFormat.formatDateTime(at, locale = appFormattingLocale())
                Text("$relative · $date", style = OpenCodeTextStyles.caption1, color = colors.tertiaryText)
            }
        }
    }
}

@Composable
private fun DetailsCard(entry: AutomationEntry, now: Long, onAction: (AutomationsContract.Action) -> Unit) {
    val automation = entry.automation
    val locale = appFormattingLocale()
    DetailCard {
        DetailRow(
            stringResource(R.string.drawer_automations_schedule),
            AutomationsScheduleFormat.triggerLabel(automation, locale = locale),
            detail = (automation.trigger as? AutomationTrigger.Event)
                ?.let { AutomationsScheduleFormat.eventArgsSummary(it.args) }
                ?.ifEmpty { null },
        )
        if (automation.tz.isNotBlank()) {
            DetailDivider()
            DetailRow(stringResource(R.string.drawer_automations_timezone), automation.tz)
        }
        nextRunText(entry, now)?.let { relative ->
            DetailDivider()
            DetailRow(
                stringResource(R.string.drawer_automations_next_run),
                relative,
                detail = automation.nextDueAt?.let { AutomationsScheduleFormat.formatDateTime(it, locale = locale) },
            )
        }
        lastRunText(entry, now)?.let { summary ->
            DetailDivider()
            DetailRow(
                stringResource(R.string.drawer_automations_last_run),
                summary,
                detail = automation.lastRunAt?.let { AutomationsScheduleFormat.formatDateTime(it, locale = locale) },
                isFailure = automation.lastOutcome == AutomationOutcome.Failed,
            )
        }
        DetailDivider()
        DetailRow(stringResource(R.string.drawer_automations_runs), "%,d".format(locale, automation.runCount))
        automation.expires?.let { at ->
            DetailDivider()
            DetailRow(stringResource(R.string.drawer_automations_expires), AutomationsScheduleFormat.formatDateTime(at, locale = locale))
        }
        automation.timeout?.let { timeout ->
            DetailDivider()
            DetailRow(stringResource(R.string.drawer_automations_timeout), timeout)
        }
        entry.recipientSessionID?.let { sessionID ->
            DetailDivider()
            SessionLinkRow(
                title = entry.recipientSessionTitle,
                onClick = { onAction(AutomationsContract.Action.OpenSessionTapped(entry.server, sessionID)) },
            )
        }
    }
}

@Composable
private fun DetailDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = OpenCodeTheme.colors.rowDivider)
}

@Composable
private fun DetailRow(label: String, value: String, detail: String? = null, isFailure: Boolean = false) {
    val colors = OpenCodeTheme.colors
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = OpenCodeTextStyles.subheadline, color = colors.secondaryText, modifier = Modifier.weight(1f))
        Column(Modifier.weight(2f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value, style = OpenCodeTextStyles.subheadline, color = if (isFailure) colors.danger else colors.text)
            if (detail != null) Text(detail, style = OpenCodeTextStyles.footnote, color = colors.tertiaryText)
        }
    }
}

@Composable
private fun SessionLinkRow(title: String?, onClick: () -> Unit) {
    val colors = OpenCodeTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("automation-open-session")
            .heightIn(min = OpenCodeMinTapTarget)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.drawer_automations_open_session), style = OpenCodeTextStyles.subheadline, color = colors.link)
            if (title != null) {
                Text(title, style = OpenCodeTextStyles.footnote, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        OpenCodeIcon(SFSymbol.ArrowUpRightSquare, contentDescription = null, size = OpenCodeIconSize.small, tint = colors.link)
    }
}
