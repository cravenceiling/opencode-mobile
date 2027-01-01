package ai.opencode.feature.drawer.list

import ai.opencode.core.R as CoreR
import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.ui.OpenCodeMinTapTarget
import ai.opencode.core.ui.OpenCodeSwitch
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.feature.composer.OpenCodeBottomSheet
import ai.opencode.feature.drawer.OtherServerConnectionStatus
import ai.opencode.feature.drawer.R
import ai.opencode.feature.drawer.SidebarAction
import ai.opencode.feature.drawer.SidebarPrompt
import ai.opencode.feature.drawer.SidebarSection
import ai.opencode.feature.drawer.SidebarSort
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.SFSymbol
import androidx.compose.ui.text.style.TextOverflow
import ai.opencode.feature.settings.R as SettingsR
import ai.opencode.feature.settings.SettingsSegmentedControl
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.friendlyName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DrawerListOptionsSheet(
    sort: SidebarSort,
    sections: List<SidebarSection>,
    grouping: SessionListGrouping,
    showsTime: Boolean,
    showsProject: Boolean,
    showsCount: Boolean,
    onGroupingChange: (SessionListGrouping) -> Unit,
    onShowsTimeChange: (Boolean) -> Unit,
    onShowsProjectChange: (Boolean) -> Unit,
    onShowsCountChange: (Boolean) -> Unit,
    onSidebar: (SidebarAction) -> Unit,
    onDismiss: () -> Unit,
    servers: List<OpenCodeServer> = emptyList(),
    currentServerID: String = "",
    hiddenServerIDs: Set<String> = emptySet(),
    serverStatuses: Map<String, OtherServerConnectionStatus> = emptyMap(),
    onServerShownChange: (String, Boolean) -> Unit = { _, _ -> },
) {
    val colors = OpenCodeTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismiss = {
        scope.launch {
            sheetState.hide()
            if (!sheetState.isVisible) onDismiss()
        }
    }
    val noneTitle = stringResource(CoreR.string.core_session_list_grouping_none_title)
    val statusTitle = stringResource(CoreR.string.core_session_list_grouping_status_title)
    val projectTitle = stringResource(CoreR.string.core_session_list_grouping_project_title)
    val serverTitle = stringResource(CoreR.string.core_session_list_grouping_server_title)
    val isMultiServer = servers.size > 1
    val groupingOptions = if (isMultiServer) sort.groupings else sort.groupings.filter { it != SessionListGrouping.Server }
    val selectedGrouping = if (grouping in groupingOptions) grouping else SessionListGrouping.None

    OpenCodeBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp)
                .testTag("drawer-list-options-sheet"),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.drawer_list_options),
                    style = OpenCodeTextStyles.headline.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { dismiss() },
                    modifier = Modifier.heightIn(min = OpenCodeMinTapTarget),
                ) {
                    Text(
                        text = stringResource(CoreR.string.common_done),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.signal,
                    )
                }
            }

            Text(
                text = stringResource(R.string.drawer_sidebar_sort),
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                color = colors.tertiaryText,
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
            )
            val sortTitles = SidebarSort.entries.associateWith { it.title }
            SettingsSegmentedControl(
                options = SidebarSort.entries,
                selected = sort,
                title = { sortTitles.getValue(it) },
                onSelect = { onSidebar(SidebarAction.SetSort(it)) },
            )

            Text(
                text = stringResource(R.string.drawer_list_options_group_by),
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                color = colors.tertiaryText,
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
            )
            SettingsSegmentedControl(
                options = groupingOptions,
                selected = selectedGrouping,
                title = { option ->
                    when (option) {
                        SessionListGrouping.None -> noneTitle
                        SessionListGrouping.Status -> statusTitle
                        SessionListGrouping.Project -> projectTitle
                        SessionListGrouping.Server -> serverTitle
                    }
                },
                onSelect = onGroupingChange,
            )

            Text(
                text = stringResource(R.string.drawer_list_options_show),
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                color = colors.tertiaryText,
                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
            )
            ListOptionToggleRow(
                title = stringResource(R.string.drawer_list_options_time),
                subtitle = null,
                checked = showsTime,
                onCheckedChange = onShowsTimeChange,
            )
            HorizontalDivider(color = colors.rowDivider)
            ListOptionToggleRow(
                title = projectTitle,
                subtitle = stringResource(R.string.drawer_list_options_project_subtitle),
                checked = showsProject,
                onCheckedChange = onShowsProjectChange,
            )
            HorizontalDivider(color = colors.rowDivider)
            ListOptionToggleRow(
                title = stringResource(R.string.drawer_list_options_count),
                subtitle = stringResource(R.string.drawer_list_options_count_subtitle),
                checked = showsCount,
                onCheckedChange = onShowsCountChange,
            )

            if (isMultiServer) {
                Text(
                    text = stringResource(R.string.drawer_list_options_servers),
                    style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                    color = colors.tertiaryText,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                )
                val visibleCount = servers.count { it.persistenceID !in hiddenServerIDs }
                servers.forEachIndexed { index, server ->
                    val checked = server.persistenceID !in hiddenServerIDs
                    val subtitle = when (serverStatuses[server.persistenceID]) {
                        OtherServerConnectionStatus.Offline -> stringResource(R.string.drawer_server_offline)
                        OtherServerConnectionStatus.SignInFailed -> stringResource(R.string.drawer_server_sign_in_failed)
                        OtherServerConnectionStatus.Connecting -> stringResource(R.string.drawer_server_connecting_state)
                        OtherServerConnectionStatus.Connected -> stringResource(R.string.drawer_server_menu_connected)
                        null -> null
                    }
                    ListOptionToggleRow(
                        title = server.friendlyName(among = servers),
                        subtitle = subtitle,
                        checked = checked,
                        onCheckedChange = { on -> if (on || visibleCount > 1) onServerShownChange(server.persistenceID, on) },
                        enabled = !(checked && visibleCount <= 1),
                    )
                    if (index < servers.lastIndex) HorizontalDivider(color = colors.rowDivider)
                }
            }

            Text(
                text = stringResource(R.string.drawer_sidebar_sections),
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                color = colors.tertiaryText,
                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
            )
            for (section in sections) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = section.name,
                        style = OpenCodeTextStyles.subheadline,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    OpenCodeIconButton(
                        symbol = SFSymbol.Pencil,
                        contentDescription = stringResource(R.string.drawer_sidebar_rename_named, section.name),
                        onClick = {
                            onDismiss()
                            onSidebar(SidebarAction.ShowPrompt(SidebarPrompt.RenameSection(section.id, section.name)))
                        },
                        style = OpenCodeIconButtonStyle.Standard,
                        iconSize = 18.dp,
                        tint = colors.secondaryText,
                    )
                    OpenCodeIconButton(
                        symbol = SFSymbol.Trash,
                        contentDescription = stringResource(R.string.drawer_sidebar_remove_named, section.name),
                        onClick = { onSidebar(SidebarAction.DeleteSection(section.id)) },
                        style = OpenCodeIconButtonStyle.Standard,
                        iconSize = 18.dp,
                        tint = colors.secondaryText,
                    )
                }
                HorizontalDivider(color = colors.rowDivider)
            }
            SidebarSheetRow(stringResource(R.string.drawer_sidebar_new_section_ellipsis), SFSymbol.FolderBadgePlus) {
                onDismiss()
                onSidebar(SidebarAction.ShowPrompt(SidebarPrompt.CreateSection(emptyList())))
            }        }
    }
}

@Composable
private fun ListOptionToggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val colors = OpenCodeTheme.colors
    val stateText = if (checked) {
        stringResource(SettingsR.string.settings_value_on)
    } else {
        stringResource(SettingsR.string.settings_value_off)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = OpenCodeMinTapTarget)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .semantics { stateDescription = stateText }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = OpenCodeTextStyles.subheadline,
                color = if (enabled) colors.text else colors.tertiaryText,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = OpenCodeTextStyles.caption1,
                    color = colors.tertiaryText,
                )
            }
        }
        OpenCodeSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
