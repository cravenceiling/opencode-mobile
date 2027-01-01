package ai.opencode.feature.drawer.list

import ai.opencode.core.R as CoreR
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionReduce
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.store.StoreOf
import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.RollingNumber
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.drawer.InboxSidebarFeature
import ai.opencode.feature.drawer.OtherServerAction
import ai.opencode.feature.drawer.R
import ai.opencode.feature.drawer.ServerSessionKey
import ai.opencode.feature.drawer.SidebarAction
import ai.opencode.feature.drawer.SidebarHideTarget
import ai.opencode.feature.drawer.SidebarProjection
import ai.opencode.feature.drawer.SidebarPrompt
import ai.opencode.feature.drawer.SidebarSort
import ai.opencode.feature.drawer.archivedSearchResults
import ai.opencode.feature.drawer.drawerSessions
import ai.opencode.feature.drawer.isUnread
import ai.opencode.feature.drawer.otherServerStatusSnapshot
import ai.opencode.feature.drawer.recentSessionsFirst
import ai.opencode.feature.drawer.resolveRowKey
import ai.opencode.feature.system.SessionWindowTarget
import ai.opencode.feature.system.WindowsClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp

/**
 * The drawer's selection. Holding a row chooses it; while any row is chosen, a tap adds or removes
 * one, and the header shows [DrawerSelectionBar] with the chosen sessions' actions.
 */
@Stable
class DrawerSelection {
    var ids: Set<String> by mutableStateOf(emptySet())
        private set

    /** Delete asks first when several sessions are chosen ([DeleteSelectionConfirmation]). */
    var confirmingDelete: Boolean by mutableStateOf(false)

    val isActive: Boolean get() = ids.isNotEmpty()

    fun toggle(id: String) {
        ids = if (id in ids) ids - id else ids + id
    }

    fun clear() {
        ids = emptySet()
        confirmingDelete = false
    }

    /** Where the held row's check sat (root pixels, vertical centre) as selection began: the other rows' checks follow out from it ([SelectionLead]). */
    var originY: Float? = null
}

/** The drawer's [DrawerSelection], for the rows' [SelectionLead]. */
internal val LocalDrawerSelection = staticCompositionLocalOf<DrawerSelection?> { null }

/** A chosen row's background, the same in both lists: the accent, faint. */
@Composable
internal fun checkedRowTint(): Color {
    val colors = OpenCodeTheme.colors
    return colors.signal.copy(alpha = if (colors.isDark) 0.18f else 0.10f)
}

/** The circle each row shows while the drawer selects: filled with a check when chosen, a ring when not. */
@Composable
internal fun SelectionCheck(checked: Boolean, modifier: Modifier = Modifier, size: Dp = 20.dp) {
    val colors = OpenCodeTheme.colors
    val reduce = rememberReduceMotion()
    // The fill pops in over the ring when the row is chosen, and shrinks away when it isn't.
    val fill = remember { Animatable(if (checked) 1f else 0f) }
    LaunchedEffect(checked) {
        val spec = if (checked) MotionRole.MicroIn.animation<Float>(MotionPhase.Enter, reduce)
        else MotionRole.MicroOut.animation(MotionPhase.Exit, reduce)
        fill.animateTo(if (checked) 1f else 0f, spec)
    }
    Box(modifier.size(size).border(1.5.dp, colors.tertiaryText, CircleShape)) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer {
                    alpha = fill.value.coerceIn(0f, 1f)
                    scaleX = MotionReduce.scale(fill.value, reduce)
                    scaleY = scaleX
                }
                .background(colors.signal, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            OpenCodeIcon(SFSymbol.Checkmark, contentDescription = null, size = size * 0.65f, tint = Color.White)
        }
    }
}

/** The header while rows are chosen: ✕, “N Selected”, the main actions as icons, then ⋮. */
@Composable
internal fun DrawerSelectionBar(
    count: Int,
    onClose: () -> Unit,
    actions: List<DrawerRowMenuItem>,
    overflow: List<DrawerRowMenuItem>,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    var overflowOpen by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        OpenCodeIconButton(SFSymbol.Xmark, contentDescription = stringResource(R.string.drawer_selection_cancel_description), onClick = onClose, style = OpenCodeIconButtonStyle.Standard)
        RollingNumber(
            pluralStringResource(R.plurals.drawer_selection_count, count, count),
            style = OpenCodeTextStyles.headline,
            color = colors.text,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        for (item in actions) {
            OpenCodeIconButton(
                item.symbol,
                contentDescription = item.title,
                onClick = item.action,
                style = OpenCodeIconButtonStyle.Standard,
            )
        }
        if (overflow.isEmpty()) return@Row
        // The menu hangs from ⋮'s right edge, so it stays inside the drawer.
        var buttonWidth by remember { mutableIntStateOf(0) }
        var menuWidth by remember { mutableIntStateOf(0) }
        val shift = with(LocalDensity.current) { (menuWidth - buttonWidth).coerceAtLeast(0).toDp() }
        Box(Modifier.onSizeChanged { buttonWidth = it.width }) {
            OpenCodeIconButton(SFSymbol.Ellipsis, contentDescription = stringResource(R.string.drawer_selection_more_options_description), onClick = { overflowOpen = true }, style = OpenCodeIconButtonStyle.Standard)
            DropdownMenu(
                expanded = overflowOpen,
                onDismissRequest = { overflowOpen = false },
                offset = DpOffset(-shift, 0.dp),
                modifier = Modifier.onSizeChanged { menuWidth = it.width },
            ) {
                for (item in overflow) {
                    DropdownMenuItem(
                        text = { Text(item.title) },
                        leadingIcon = { OpenCodeIcon(item.symbol, contentDescription = null) },
                        onClick = {
                            overflowOpen = false
                            item.action()
                        },
                    )
                }
            }
        }
    }
}

/** A chosen row resolved to the server and session it names. */
private data class SelectedDrawerRow(
    val rowKey: String,
    val serverID: String,
    val server: OpenCodeServer,
    val session: OpenCodeSession,
)

private fun HomeFeature.State.resolveSelectedRow(rowKey: String): SelectedDrawerRow? {
    val currentID = server.persistenceID
    val (serverID, sessionID) = ServerSessionKey.parseRowKey(currentID, rowKey)
    if (serverID == currentID) {
        val listed = drawerSessions(includingHidden = true)
        val session = (listed.pinned + listed.recents).firstOrNull { it.id == sessionID } ?: return null
        return SelectedDrawerRow(rowKey, serverID, server, session)
    }
    val (targetServer, session) = resolveRowKey(rowKey) ?: return null
    return SelectedDrawerRow(rowKey, targetServer.persistenceID, targetServer, session)
}

private fun HomeFeature.State.isRowUnread(row: SelectedDrawerRow): Boolean =
    if (row.serverID == server.persistenceID) {
        isUnread(row.session)
    } else {
        otherServers[row.serverID]?.let { otherServerStatusSnapshot(it).isUnread(row.session) } ?: false
    }

private fun HomeFeature.State.isRowHidden(row: SelectedDrawerRow): Boolean {
    val key = ServerSessionKey.encode(row.serverID, row.session.id)
    return key in hiddenSessionKeys || key in sidebar.hiddenEntries
}

/** Chosen archived sessions, this server's and any shown server's. */
private fun HomeFeature.State.selectedArchivedRows(rowKeys: Set<String>): List<Pair<OpenCodeServer, OpenCodeSession>> {
    val current = archivedSearchResults().filter { it.id in rowKeys }.map { server to it }
    val query = search.trim()
    if (query.isEmpty() || otherServers.isEmpty()) return current
    val others = otherServers.values.flatMap { other ->
        val serverID = other.server.persistenceID
        val active = other.snapshot.sessions.filter { !it.isArchived }.mapTo(HashSet()) { it.id }
        (other.archivedSearchMatches + other.archived + other.snapshot.sessions.filter { it.isArchived })
            .filter {
                it.parentID == null && it.id !in active && it.id !in other.unarchivingIDs && it.id !in other.archivedIDs &&
                    it.id !in other.recentlyDeletedIDs && it.title.contains(query, ignoreCase = true) &&
                    ServerSessionKey.encode(serverID, it.id) in rowKeys
            }
            .distinctBy { it.id }
            .sortedWith(recentSessionsFirst)
            .map { other.server to it }
    }
    return current + others
}

/**
 * The chosen sessions' actions: Mark as Read (Mark as Unread when none is unread), Archive and
 * Delete as icons; Mute or Unmute, Pin or Unpin, sections, manual order, Hide or Unhide and, for
 * one session where the device has several windows, Open in New Window behind ⋮.
 * Each action names the server its session lives on, and ends the selection.
 */
internal fun selectionActions(
    store: StoreOf<HomeFeature.State, HomeFeature.Action>,
    selection: DrawerSelection,
): Pair<List<DrawerRowMenuItem>, List<DrawerRowMenuItem>> {
    val state = store.state
    val currentID = state.server.persistenceID
    val ids = selection.ids.toList()
    val archived = state.selectedArchivedRows(selection.ids)
    if (archived.isNotEmpty()) return archivedSelectionActions(store, selection, archived) to emptyList()
    val rows = ids.mapNotNull { state.resolveSelectedRow(it) }
    fun keyOf(row: SelectedDrawerRow) = ServerSessionKey.encode(row.serverID, row.session.id)
    fun serverOf(row: SelectedDrawerRow) = row.serverID.takeIf { it != currentID }
    var anyUnread = false
    var allMuted = true
    var allPinned = true
    var allHidden = true
    for (row in rows) {
        val key = keyOf(row)
        if (state.isRowUnread(row)) anyUnread = true
        if (key !in state.mutedSessionKeys) allMuted = false
        if (key !in state.pinnedSessionKeys) allPinned = false
        if (!state.isRowHidden(row)) allHidden = false
    }

    val main = listOf(
        DrawerRowMenuItem(
            if (anyUnread) localized(R.string.drawer_mark_as_read) else localized(R.string.drawer_mark_as_unread),
            if (anyUnread) SFSymbol.EnvelopeOpen else SFSymbol.EnvelopeBadge,
        ) {
            for (row in rows) {
                if (!anyUnread) {
                    store.send(HomeFeature.Action.MarkUnread(row.session.id, serverOf(row)))
                } else if (state.isRowUnread(row)) {
                    store.send(HomeFeature.Action.MarkRead(row.session.id, serverOf(row)))
                }
            }
            selection.clear()
        },
        DrawerRowMenuItem(localized(R.string.drawer_archive), SFSymbol.Archivebox) {
            for (row in rows) {
                if (row.serverID == currentID) {
                    store.send(HomeFeature.Action.InboxSidebar(InboxSidebarFeature.Action.ArchiveTapped(row.session.id, row.session.title)))
                } else {
                    store.send(HomeFeature.Action.OtherServer(OtherServerAction.ArchiveTapped(row.serverID, row.session.id, row.session.title)))
                }
            }
            selection.clear()
        },
        DrawerRowMenuItem(localized(CoreR.string.common_delete), SFSymbol.Trash) {
            if (ids.size == 1) {
                // One session asks in the existing words ([ai.opencode.feature.drawer.HomeDeleteConfirmation]).
                val row = rows.firstOrNull()
                if (row != null) {
                    store.send(HomeFeature.Action.DeleteSessionTapped(row.session.id, serverOf(row)))
                } else {
                    store.send(HomeFeature.Action.DeleteSessionTapped(ids[0]))
                }
                selection.clear()
            } else {
                selection.confirmingDelete = true
            }
        },
    )

    val overflow = mutableListOf<DrawerRowMenuItem>()
    overflow.add(
        DrawerRowMenuItem(if (allMuted) localized(R.string.drawer_unmute) else localized(R.string.drawer_mute), if (allMuted) SFSymbol.Bell else SFSymbol.BellSlash) {
            for (row in rows) {
                if ((keyOf(row) in state.mutedSessionKeys) == allMuted) store.send(HomeFeature.Action.ToggleMute(row.session.id, serverOf(row)))
            }
            selection.clear()
        },
    )
    overflow.add(
        DrawerRowMenuItem(if (allPinned) localized(R.string.drawer_unpin) else localized(R.string.drawer_pin), if (allPinned) SFSymbol.PinSlash else SFSymbol.Pin) {
            for (row in rows) {
                if ((keyOf(row) in state.pinnedSessionKeys) == allPinned) store.send(HomeFeature.Action.TogglePin(row.session.id, serverOf(row)))
            }
            selection.clear()
        },
    )
    if (ids.size == 1) {
        overflow.add(
            DrawerRowMenuItem(localized(CoreR.string.common_rename), SFSymbol.Pencil) {
                val row = rows.firstOrNull()
                if (row != null) {
                    store.send(HomeFeature.Action.RenameSessionTapped(row.session.id, serverOf(row)))
                } else {
                    store.send(HomeFeature.Action.RenameSessionTapped(ids[0]))
                }
                selection.clear()
            },
        )
    }
    val chosen = rows.map { it.rowKey }
    val pinnedKeys = rows.mapTo(HashSet()) { keyOf(it) }
    fun sidebarItem(title: Int, symbol: SFSymbol, action: SidebarAction) = overflow.add(
        DrawerRowMenuItem(localized(title), symbol) {
            store.send(HomeFeature.Action.Sidebar(action))
            selection.clear()
        },
    )
    if (chosen.isNotEmpty() && pinnedKeys.none { it in state.pinnedSessionKeys }) {
        sidebarItem(R.string.drawer_sidebar_move_to_section, SFSymbol.Folder, SidebarAction.ShowPrompt(SidebarPrompt.PickSection(chosen)))
        if (chosen.size == 1 && state.search.isEmpty() && state.sidebar.preferences.sort == SidebarSort.Manual) {
            val siblings = SidebarProjection.manualSiblings(state, chosen[0])
            val index = siblings.indexOf(chosen[0])
            if (index > 0) sidebarItem(R.string.drawer_sidebar_move_up, SFSymbol.ArrowUp, SidebarAction.MoveManualSession(chosen[0], -1))
            if (index >= 0 && index < siblings.lastIndex) {
                sidebarItem(R.string.drawer_sidebar_move_down, SFSymbol.ArrowDown, SidebarAction.MoveManualSession(chosen[0], 1))
            }
        }
    }
    if (allHidden) {
        overflow.add(
            DrawerRowMenuItem(localized(R.string.drawer_unhide), SFSymbol.Eye) {
                for (row in rows) store.send(HomeFeature.Action.ToggleHidden(row.session.id, serverOf(row)))
                selection.clear()
            },
        )
    } else if (state.sidebar.preferences.sort == SidebarSort.Recent) {
        val hidden = rows.filter { state.isRowHidden(it) }.mapTo(HashSet()) { it.rowKey }
        val hideable = chosen.filterNot { it in hidden }
        sidebarItem(R.string.drawer_whats_new_hide, SFSymbol.EyeSlash, SidebarAction.ShowPrompt(SidebarPrompt.Hide(SidebarHideTarget.Sessions(hideable))))
    }
    val windows = dependency(WindowsClient)
    if (ids.size == 1 && windows.isAvailable()) {
        overflow.add(
            DrawerRowMenuItem(localized(R.string.drawer_open_in_new_window), SFSymbol.MacwindowBadgePlus) {
                val row = rows.firstOrNull()
                if (row != null) {
                    windows.open(SessionWindowTarget(serverID = row.serverID, sessionID = row.session.id))
                } else {
                    windows.open(SessionWindowTarget(serverID = currentID, sessionID = ids[0]))
                }
                selection.clear()
            },
        )
    }
    return main to overflow
}

/** Chosen archived sessions: Unarchive and Delete. Each action ends the selection. */
private fun archivedSelectionActions(
    store: StoreOf<HomeFeature.State, HomeFeature.Action>,
    selection: DrawerSelection,
    rows: List<Pair<OpenCodeServer, OpenCodeSession>>,
): List<DrawerRowMenuItem> {
    val currentID = store.state.server.persistenceID
    return listOf(
        DrawerRowMenuItem(localized(R.string.drawer_unarchive), SFSymbol.TrayAndArrowDown) {
            for ((server, row) in rows) {
                if (server.persistenceID == currentID) {
                    store.send(HomeFeature.Action.InboxSidebar(InboxSidebarFeature.Action.UnarchiveTapped(row.id, row.title)))
                } else {
                    store.send(HomeFeature.Action.OtherServer(OtherServerAction.UnarchiveTapped(server.persistenceID, row.id, row.title)))
                }
            }
            selection.clear()
        },
        DrawerRowMenuItem(localized(CoreR.string.common_delete), SFSymbol.Trash) {
            // Delete reads the sessions Home lists, so this server's archived ones join it first.
            for ((server, row) in rows) {
                if (server.persistenceID == currentID) store.send(HomeFeature.Action.InboxSidebar(InboxSidebarFeature.Action.ArchivedRowTapped(row.id)))
            }
            val archivedKeys = rows.mapTo(HashSet()) { (server, row) -> ServerSessionKey.rowKey(currentID, server.persistenceID, row.id) }
            for (id in selection.ids - archivedKeys) selection.toggle(id)
            if (rows.size == 1) {
                val (server, row) = rows[0]
                store.send(HomeFeature.Action.DeleteSessionTapped(row.id, server.persistenceID.takeIf { it != currentID }))
                selection.clear()
            } else {
                selection.confirmingDelete = true
            }
        },
    )
}

/** Deleting several sessions asks once, in the single delete's words (`HomeDeleteConfirmation`). */
@Composable
internal fun DeleteSelectionConfirmation(store: StoreOf<HomeFeature.State, HomeFeature.Action>, selection: DrawerSelection) {
    if (!selection.confirmingDelete) return
    OpenCodeAlertDialog(
        onDismissRequest = { selection.confirmingDelete = false },
        title = { Text(pluralStringResource(R.plurals.drawer_delete_sessions_title, selection.ids.size, selection.ids.size)) },
        text = { Text(stringResource(R.string.drawer_delete_sessions_message)) },
        confirmButton = {
            TextButton(onClick = {
                val currentID = store.state.server.persistenceID
                for (id in selection.ids) {
                    val (serverID, sessionID) = ServerSessionKey.parseRowKey(currentID, id)
                    store.send(HomeFeature.Action.DeleteSessionTapped(sessionID, serverID.takeIf { it != currentID }))
                    store.send(HomeFeature.Action.DeleteSessionConfirmed)
                }
                selection.clear()
            }) {
                Text(stringResource(CoreR.string.common_delete), color = OpenCodeTheme.colors.destructive)
            }
        },
        dismissButton = {
            TextButton(onClick = { selection.confirmingDelete = false }) { Text(stringResource(CoreR.string.common_cancel)) }
        },
    )
}
