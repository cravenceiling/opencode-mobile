package ai.opencode.feature.drawer.list

import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.strings.localized
import ai.opencode.feature.drawer.DrawerListFooter
import ai.opencode.feature.drawer.DrawerOtherServer
import ai.opencode.feature.drawer.DrawerServerGroup
import ai.opencode.feature.drawer.DrawerServerIssue
import ai.opencode.feature.drawer.HomeConnectionFeature
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.drawer.HomeFeature.State.Indicator
import ai.opencode.feature.drawer.HomeFeature.State.StatusSnapshot
import ai.opencode.feature.drawer.HomeFeature.State.StatusVisibility
import ai.opencode.feature.drawer.OtherServerConnectionStatus
import ai.opencode.feature.drawer.OtherServerState
import ai.opencode.feature.drawer.R
import ai.opencode.feature.drawer.ServerSessionKey
import ai.opencode.feature.drawer.ServerSwapTarget
import ai.opencode.feature.drawer.ServerSwitchNote
import ai.opencode.feature.drawer.SidebarHideRules
import ai.opencode.feature.drawer.SidebarHiddenEntry
import ai.opencode.feature.drawer.SidebarProjection
import ai.opencode.feature.drawer.SidebarSection
import ai.opencode.feature.drawer.SidebarSectionID
import ai.opencode.feature.drawer.SidebarSort
import ai.opencode.feature.drawer.archivedSearchResults
import ai.opencode.feature.drawer.drawerListFooter
import ai.opencode.feature.drawer.placeholderSession
import ai.opencode.feature.drawer.recentSessionsFirst
import ai.opencode.feature.drawer.statusSnapshot
import ai.opencode.feature.drawer.style.DrawerSectionHeaderKind
import ai.opencode.feature.drawer.switcher.localizedStandardCompare
import ai.opencode.feature.drawer.visibleSessions
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.friendlyName
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.SessionActivity
import java.time.Duration
import java.time.Instant

/*
 * What the drawer's list shows, built from Home's state in one pass. Rows get these values, never a
 * store. Pure: the list view keys a `LazyColumn` by [DrawerListItem.key] and compares
 * [DrawerListRow]s to decide what recomposes.
 *
 * `DrawerTunables` are constants here, so rows read them directly.
 */

enum class DrawerListSection { top, pinned, recents }

sealed interface DrawerListItem {
    data object CatchUp : DrawerListItem
    data object WhatsNew : DrawerListItem
    data class Header(val kind: DrawerSectionHeaderKind) : DrawerListItem
    data class Session(val id: String) : DrawerListItem
    data object Empty : DrawerListItem
    /** Under the last row while more sessions can be read ([DrawerListFooter]). */
    data object Footer : DrawerListItem
    /** Server Flow: a row's place while the server picked answers. */
    data class Ghost(val index: Int) : DrawerListItem
    /** Server Flow: a switch went back on its own. */
    data object ServerNote : DrawerListItem
    /** Session List Options: a project over its sessions. */
    data class ProjectHeader(val projectID: String) : DrawerListItem
    /** Session List Options: under a project's first sessions while it has more. */
    data class ShowMore(val projectID: String, val count: Int) : DrawerListItem
    data class UserSectionHeader(val sectionID: String) : DrawerListItem
    /** Group by Server: a saved server header over its sessions. */
    data class ServerHeader(val serverID: String) : DrawerListItem
    /** Non-blocking inline status notice for an offline or sign-in-failed shown server. */
    data class ServerIssue(val serverID: String) : DrawerListItem

    /** A stable `LazyColumn` key. */
    val key: String
        get() = when (this) {
            CatchUp -> "catch-up"
            WhatsNew -> "whats-new"
            is Header -> "header-${kind.name}"
            is Session -> "session-$id"
            Empty -> "empty"
            Footer -> "footer"
            is Ghost -> "ghost-$index"
            ServerNote -> "server-note"
            is ProjectHeader -> "project-$projectID"
            is ShowMore -> "show-more-$projectID"
            is UserSectionHeader -> "header-section-$sectionID"
            is ServerHeader -> "server-header-$serverID"
            is ServerIssue -> "server-issue-$serverID"
        }
}

/** The most important status mark among a folded section's hidden rows. */
enum class DrawerHiddenMark { Attention, Unread, Working }

/** How a session row lays out. */
data class DrawerRowDesign(
    val showTime: Boolean,
    val showProject: Boolean,
    val twoLine: Boolean,
    val showTile: Boolean,
) {
    companion object {
        fun of(options: DrawerSessionListOptions, underProject: Boolean): DrawerRowDesign {
            val showProject = options.showsProject && !underProject
            return DrawerRowDesign(
                showTime = options.showsTime,
                showProject = showProject,
                twoLine = showProject,
                showTile = !showProject && !underProject,
            )
        }
    }
}

/** One session row, compared to decide which rows to recompose. */
data class DrawerListRow(
    val session: OpenCodeSession,
    val isPinnedSection: Boolean,
    val selected: Boolean,
    val indicator: Indicator,
    val muted: Boolean,
    /** Shown in the Hidden section, or found by a search. */
    val hidden: Boolean = false,
    val unread: Boolean,
    val isLifted: Boolean,
    val time: String,
    val project: OpenCodeProject?,
    val server: OpenCodeServer,
    val reducedMotion: Boolean,
    val increasedContrast: Boolean,
    /** Whether the row is chosen while the drawer selects rows ([DrawerSelection]); null when it isn't. */
    val checked: Boolean? = null,
    /** A new session whose first message only this phone has; null for a session the server has. */
    val unsent: Unsent? = null,
    /** A hold can drag the row to pin it or move its pin. */
    val draggable: Boolean = true,
    /** Session List Options: the row sits under its project's header, behind the project's rail. */
    val grouped: Boolean = false,
    /** First or last item behind a project's rail, for its end insets. */
    val isFirstInGroup: Boolean = false,
    val isLastInGroup: Boolean = false,
    /** Row layout. */
    val design: DrawerRowDesign,
    val hiddenUntilReply: Boolean = false,
    val canHide: Boolean = false,
    val canUnhide: Boolean = hidden,
    val isPinned: Boolean = isPinnedSection,
    val canMoveUp: Boolean = false,
    val canMoveDown: Boolean = false,
    val archived: Boolean = false,
    /** Key in DrawerListModel.rows and DrawerListItem.Session (bare sessionID for current server, serverID|sessionID for others). */
    val rowKey: String = session.id,
    /** Non-null when multiple servers are saved and the row is not under a ServerHeader. */
    val serverLabel: String? = null,
    /** Non-null when the row's server is offline or failed sign-in. */
    val serverStatus: OtherServerConnectionStatus? = null,
    val isMultiServerGroup: Boolean = serverLabel != null,
) {
    enum class Unsent { Sending, Failed }

    val groupID: String?
        get() = project?.let { ServerSessionKey.projectGroupKey(isMultiServerGroup, server.persistenceID, it.id) }

    /** What the row's mark and status group show: a failed unsent message outranks all but attention. */
    internal val shownIndicator: Indicator
        get() = if (unsent == Unsent.Failed && indicator != Indicator.attention) Indicator.failed else indicator

    /** TalkBack's state for the row. */
    val accessibilityValue: String
        get() {
            val parts = mutableListOf<String>()
            if (isPinned) parts += localized(R.string.drawer_row_pinned_state)
            if (muted) parts += localized(R.string.drawer_row_muted_state)
            if (hidden) parts += localized(if (hiddenUntilReply) R.string.drawer_sidebar_hidden_until_reply else R.string.drawer_row_hidden_state)
            if (archived) parts += localized(R.string.drawer_archived)
            if (unsent == Unsent.Failed) parts += localized(R.string.drawer_row_unsent_failed_state)
            if (unsent == Unsent.Sending) parts += localized(R.string.drawer_row_unsent_sending_state)
            val status = when (indicator) {
                Indicator.attention -> localized(R.string.drawer_row_needs_input_state)
                Indicator.running -> if (unsent == null) localized(R.string.drawer_row_working_state) else ""
                Indicator.failed -> localized(R.string.drawer_row_failed_state)
                Indicator.unread -> localized(R.string.drawer_row_unread_state)
                Indicator.none -> ""
            }
            if (status.isNotEmpty()) parts += status
            if (serverLabel != null) parts += serverLabel
            when (serverStatus) {
                OtherServerConnectionStatus.Offline -> parts += localized(R.string.drawer_server_offline)
                OtherServerConnectionStatus.SignInFailed -> parts += localized(R.string.drawer_server_sign_in_failed)
                else -> Unit
            }
            if (design.showProject && project != null) parts += project.name
            if (time.isNotEmpty()) parts += time
            return parts.joinToString(", ")
        }
}

/** What the list shows besides its rows. */
data class DrawerListShortcuts(
    val catchUpCount: Int = 0,
    /** Catch Up just finished with nothing left: the finish's identity (`CatchUpFeature.State.finishes`), played once. */
    val catchUpFinish: Int? = null,
    val canMarkAllRead: Boolean = false,
    val showsWhatsNew: Boolean = false,
) {
    val catchUpFinished: Boolean get() = catchUpFinish != null
    val showsCatchUp: Boolean get() = catchUpCount > 0 || catchUpFinished
}

/** The list's view-local inputs beyond Home's state. */
data class DrawerListInputs(
    val selectedSessionID: String?,
    val reducedMotion: Boolean,
    val increasedContrast: Boolean,
    /** Server Flow: the server the drawer shows, which may still be connecting. */
    val serverSwap: ServerSwapTarget? = null,
    /** The rows chosen in selection mode ([DrawerSelection]). */
    val checkedIDs: Set<String> = emptySet(),
    val sessionList: DrawerSessionListOptions = DrawerSessionListOptions(),
)

data class DrawerSessionListOptions(
    val grouping: SessionListGrouping = SessionListGrouping.None,
    val showsTime: Boolean = false,
    val showsProject: Boolean = false,
    val showsCount: Boolean = true,
    val collapsedSections: Set<String> = emptySet(),
    val expandedProjects: Set<String> = emptySet(),
    val otherServers: List<DrawerOtherServer> = emptyList(),
    val savedServers: List<OpenCodeServer> = emptyList(),
    val hiddenServerIDs: Set<String> = emptySet(),
)

/** Session List Options: a section header's fold state and trailing controls. */
data class DrawerSectionHeaderState(
    val sectionID: String,
    val isFirst: Boolean,
    val isStatic: Boolean = false,
    val collapsed: Boolean = false,
    val hiddenCount: Int = 0,
    val showsCount: Boolean = true,
    val hiddenMark: DrawerHiddenMark? = null,
    val hasOptions: Boolean = false,
    val manual: Boolean = false,
    val hideableIDs: List<String> = emptyList(),
)

data class DrawerUserSection(val id: String, val name: String, val header: DrawerSectionHeaderState)

/** A project over its sessions. */
data class DrawerProjectGroup(
    val project: OpenCodeProject,
    val server: OpenCodeServer,
    val sectionID: String,
    val serverLabel: String? = null,
    val isFirst: Boolean = false,
    val collapsed: Boolean = false,
    val hiddenCount: Int = 0,
    val showsCount: Boolean = true,
    val hiddenMark: DrawerHiddenMark? = null,
    val hideableIDs: List<String> = emptyList(),
)

data class DrawerListModel(
    val sections: Map<DrawerListSection, List<DrawerListItem>> = emptyMap(),
    val rows: Map<String, DrawerListRow> = emptyMap(),
    val headers: Map<DrawerSectionHeaderKind, DrawerSectionHeaderState> = emptyMap(),
    val shortcuts: DrawerListShortcuts = DrawerListShortcuts(),
    val serverNote: ServerSwitchNote? = null,
    val search: String = "",
    val footer: DrawerListFooter? = null,
    /** Page answers read: each one checks the footer again. */
    val pagesRead: Int = 0,
    val serverID: String = "",
    val reducedMotion: Boolean = false,
    val increasedContrast: Boolean = false,
    /** Session List Options: the projects with a header, by [DrawerListRow.groupID]. */
    val projects: Map<String, DrawerProjectGroup> = emptyMap(),
    val userSections: Map<String, DrawerUserSection> = emptyMap(),
    val servers: Map<String, DrawerServerGroup> = emptyMap(),
    val serverIssues: Map<String, DrawerServerIssue> = emptyMap(),
) {
    /** Every item in display order. */
    val items: List<DrawerListItem> get() = order.flatMap { sections[it].orEmpty() }

    companion object {
        val order = listOf(DrawerListSection.top, DrawerListSection.pinned, DrawerListSection.recents)

        const val SECTION_PINNED = "pinned"
        const val SECTION_UNREAD = "needs"
        const val SECTION_RUNNING = "running"
        const val SECTION_RECENT = "recent"
        const val SECTION_PROJECTS = "projects-top"
        const val SECTION_SERVERS = "servers-top"
        const val SECTION_ARCHIVED = "archived"

        fun projectSectionID(serverID: String, projectID: String): String = "proj:$serverID|$projectID"

        /** Session List Options: the sessions a project shows before Show N more. */
        const val projectGroupSize = 4
        const val ghostCount = 5

        /**
         * Home's state as the drawer shows it: shortcuts, then Pinned and Recents with their
         * headers. [project] resolves a row's project. Every row has a project: a session in the
         * home folder or at the server's root gets one derived from its directory, so its tile is
         * stable from the first frame.
         */
        fun build(
            state: HomeFeature.State,
            inputs: DrawerListInputs,
            liftedID: String?,
            now: Instant,
            timestamp: (date: Instant, now: Instant) -> String,
            project: (OpenCodeSession, List<OpenCodeProject>) -> OpenCodeProject?,
        ): DrawerListModel {
            val options = inputs.sessionList
            val currentID = state.server.persistenceID
            val allKnownServers = mutableListOf<OpenCodeServer>()
            val knownServerIDs = HashSet<String>()
            fun addKnownServer(server: OpenCodeServer) {
                if (knownServerIDs.add(server.persistenceID)) allKnownServers += server
            }
            addKnownServer(state.server)
            for (server in options.savedServers) addKnownServer(server)
            for (other in state.otherServers.values) addKnownServer(other.server)
            for (other in options.otherServers) addKnownServer(other.server)
            val isMultiServer = allKnownServers.size > 1
            val serverNames: Map<String, String> = if (isMultiServer) {
                allKnownServers.associate { it.persistenceID to it.friendlyName(among = allKnownServers) }
            } else {
                emptyMap()
            }

            var serverNote: ServerSwitchNote? = null
            val swap = inputs.serverSwap
            if (swap != null) {
                if (swap.isConnecting) {
                    val alreadyShown = isMultiServer &&
                        (swap.id in state.otherServers || options.otherServers.any { it.server.persistenceID == swap.id })
                    if (!alreadyShown) {
                        // Ghost rows hold the other server's place until it answers.
                        return DrawerListModel(
                            sections = mapOf(
                                DrawerListSection.top to emptyList(),
                                DrawerListSection.pinned to emptyList(),
                                DrawerListSection.recents to listOf(DrawerListItem.Header(DrawerSectionHeaderKind.Recent)) +
                                    (0 until ghostCount).map { DrawerListItem.Ghost(it) },
                            ),
                            headers = mapOf(
                                DrawerSectionHeaderKind.Recent to DrawerSectionHeaderState(
                                    sectionID = SECTION_RECENT,
                                    isFirst = true,
                                    isStatic = true,
                                ),
                            ),
                            search = state.search,
                            serverID = swap.id,
                            reducedMotion = inputs.reducedMotion,
                            increasedContrast = inputs.increasedContrast,
                        )
                    }
                } else {
                    serverNote = state.serverSwitchNote
                }
            }
            val status = state.statusSnapshot()
            // Sessions being archived leave the count at once, as they leave the list.
            val archiving = state.inboxSidebarStatus.archivedIDs
            val catchUpSessions = state.sessions.filter { it.id !in archiving && status.needsCatchUp(it) }
            val catchUpCount = catchUpSessions.size
            val shortcuts = DrawerListShortcuts(
                catchUpCount = catchUpCount,
                catchUpFinish = if (state.catchUpState.justFinished && catchUpCount == 0) state.catchUpState.finishes else null,
                canMarkAllRead = catchUpSessions.any { status.indicator(it).isUnreadLike },
                showsWhatsNew = state.showsWhatsNewButton,
            )
            val searching = state.search.isNotEmpty()
            val query = state.search.trim()
            val sort = state.sidebar.preferences.sort
            val manual = !searching && sort == SidebarSort.Manual
            val requestedGrouping = if (searching) SessionListGrouping.None else state.sidebar.preferences.grouping(options.grouping)
            val grouping = if (isMultiServer || requestedGrouping != SessionListGrouping.Server) requestedGrouping else SessionListGrouping.None
            val flatDesign = DrawerRowDesign.of(options, underProject = false)
            val projectDesign = DrawerRowDesign.of(options, underProject = true)

            fun hiddenEntriesFor(serverID: String): Map<String, SidebarHiddenEntry> {
                if (state.hiddenSessionKeys.isEmpty() && state.sidebar.hiddenEntries.isEmpty()) return emptyMap()
                val prefix = "$serverID|"
                val entries = HashMap<String, SidebarHiddenEntry>()
                for (key in state.hiddenSessionKeys) if (key.startsWith(prefix)) entries[key.removePrefix(prefix)] = SidebarHiddenEntry.Forever
                for ((key, entry) in state.sidebar.hiddenEntries) if (key.startsWith(prefix)) entries[key.removePrefix(prefix)] = entry
                return entries
            }

            fun isFresh(capturedAt: Instant?): Boolean = capturedAt != null &&
                Duration.between(capturedAt, now).toMillis() < HomeFeature.lastKnownActivityLifetime.inWholeMilliseconds

            fun otherStatusSnapshot(other: OtherServerState): StatusSnapshot = StatusSnapshot(
                serverID = other.server.persistenceID,
                visibility = if (other.status == OtherServerConnectionStatus.Connected || other.isEventStreamLive || isFresh(other.capturedAt)) {
                    StatusVisibility.Live
                } else {
                    StatusVisibility.Cached
                },
                busy = SessionActivity.ancestors(other.snapshot.activeSessionIDs, other.activeSessionParents),
                attention = other.attentionSessionIDs,
                mutedKeys = state.mutedSessionKeys,
                manuallyUnreadKeys = state.manuallyUnreadSessionKeys,
                readDates = state.sessionReadDates,
            )

            fun cachedStatusSnapshot(other: DrawerOtherServer): StatusSnapshot = StatusSnapshot(
                serverID = other.server.persistenceID,
                visibility = if (other.status == OtherServerConnectionStatus.Connected || isFresh(other.capturedAt)) {
                    StatusVisibility.Live
                } else {
                    StatusVisibility.Cached
                },
                busy = SessionActivity.ancestors(other.snapshot.activeSessionIDs, other.snapshot.activeSessionParents.orEmpty()),
                attention = other.attentionSessionIDs,
                mutedKeys = state.mutedSessionKeys,
                manuallyUnreadKeys = state.manuallyUnreadSessionKeys,
                readDates = state.sessionReadDates,
            )

            fun otherListedSessions(
                snapshotSessions: List<OpenCodeSession>,
                searchMatches: List<OpenCodeSession>,
                searchQuery: String,
                recentlyDeletedIDs: Set<String>,
                archivingIDs: Set<String>,
            ): List<OpenCodeSession> {
                val root = snapshotSessions.filter {
                    it.parentID == null && !it.isArchived && it.id !in recentlyDeletedIDs && it.id !in archivingIDs
                }
                if (!searching) return root
                val local = root.filter { it.title.contains(state.search, ignoreCase = true) }
                if (searchMatches.isEmpty()) return local
                val known = snapshotSessions.mapTo(HashSet()) { it.id }
                val currentQuery = searchQuery == query
                val extra = searchMatches.filter { result ->
                    if (result.id in known || result.parentID != null || result.isArchived || result.id in recentlyDeletedIDs) {
                        false
                    } else {
                        currentQuery || result.title.contains(state.search, ignoreCase = true)
                    }
                }
                return (local + extra).distinctBy { it.id }
            }

            fun otherArchivedResults(
                snapshotSessions: List<OpenCodeSession>,
                archived: List<OpenCodeSession>,
                archivedMatches: List<OpenCodeSession>,
                searchQuery: String,
                unarchivingIDs: Set<String>,
                archivingIDs: Set<String>,
                recentlyDeletedIDs: Set<String>,
            ): List<OpenCodeSession> {
                if (query.isEmpty()) return emptyList()
                val matches = if (searchQuery == query) archivedMatches else emptyList()
                val local = (archived + archivedMatches + snapshotSessions.filter { it.isArchived })
                    .filter { it.title.contains(query, ignoreCase = true) }
                if (matches.isEmpty() && local.isEmpty()) return emptyList()
                val active = HashSet<String>()
                for (session in snapshotSessions) if (!session.isArchived) active += session.id
                return (matches + local)
                    .filter {
                        it.parentID == null && it.id !in active && it.id !in unarchivingIDs &&
                            it.id !in archivingIDs && it.id !in recentlyDeletedIDs
                    }
                    .distinctBy { it.id }
                    .sortedWith(recentSessionsFirst)
            }

            val currentConnectionStatus: OtherServerConnectionStatus? = when {
                !isMultiServer -> null
                state.connectionStatus != HomeConnectionFeature.State.ConnectionStatus.disconnected -> null
                state.credentialsRejected -> OtherServerConnectionStatus.SignInFailed
                else -> OtherServerConnectionStatus.Offline
            }

            fun currentPanel(): DrawerServerPanel {
                val listed = if (searching) state.visibleSessions else state.sessions.filter { it.parentID == null && !it.isArchived }
                val sessions = if (archiving.isEmpty()) listed else listed.filter { it.id !in archiving }
                return DrawerServerPanel(
                    server = state.server,
                    name = serverNames[currentID].orEmpty(),
                    status = status,
                    projects = state.projects,
                    connectionStatus = currentConnectionStatus,
                    hidden = hiddenEntriesFor(currentID),
                    listed = sessions,
                    questionSessionIDs = state.questionSessionIDs,
                    archivedSearchResults = if (searching) state.archivedSearchResults() else emptyList(),
                    isCurrent = true,
                )
            }

            val otherPanels = if (!isMultiServer) emptyList<DrawerServerPanel>() else run {
                val seen = HashSet<String>()
                seen += currentID
                val list = mutableListOf<DrawerServerPanel>()
                for (other in state.otherServers.values) {
                    val id = other.server.persistenceID
                    if (!seen.add(id) || id in options.hiddenServerIDs) continue
                    list += DrawerServerPanel(
                        server = other.server,
                        name = serverNames[id].orEmpty(),
                        status = otherStatusSnapshot(other),
                        projects = other.snapshot.projects,
                        connectionStatus = other.status.issueStatus(),
                        hidden = hiddenEntriesFor(id),
                        listed = otherListedSessions(
                            snapshotSessions = other.snapshot.sessions,
                            searchMatches = other.searchMatches,
                            searchQuery = other.searchQuery,
                            recentlyDeletedIDs = other.recentlyDeletedIDs,
                            archivingIDs = other.archivedIDs,
                        ),
                        questionSessionIDs = other.questionSessionIDs,
                        archivedSearchResults = if (searching) {
                            otherArchivedResults(
                                snapshotSessions = other.snapshot.sessions,
                                archived = other.archived,
                                archivedMatches = other.archivedSearchMatches,
                                searchQuery = other.searchQuery,
                                unarchivingIDs = other.unarchivingIDs,
                                archivingIDs = other.archivedIDs,
                                recentlyDeletedIDs = other.recentlyDeletedIDs,
                            )
                        } else {
                            emptyList()
                        },
                        isCurrent = false,
                    )
                }
                for (other in options.otherServers) {
                    val id = other.server.persistenceID
                    if (!seen.add(id) || id in options.hiddenServerIDs) continue
                    list += DrawerServerPanel(
                        server = other.server,
                        name = serverNames[id].orEmpty(),
                        status = cachedStatusSnapshot(other),
                        projects = other.snapshot.projects,
                        connectionStatus = other.status.issueStatus(),
                        hidden = hiddenEntriesFor(id),
                        listed = otherListedSessions(
                            snapshotSessions = other.snapshot.sessions,
                            searchMatches = emptyList(),
                            searchQuery = "",
                            recentlyDeletedIDs = emptySet(),
                            archivingIDs = emptySet(),
                        ),
                        questionSessionIDs = other.questionSessionIDs,
                        archivedSearchResults = emptyList(),
                        isCurrent = false,
                    )
                }
                list
            }

            val panels: List<DrawerServerPanel> = if (!isMultiServer) {
                listOf(currentPanel())
            } else {
                val listed = mutableListOf<DrawerServerPanel>()
                if (currentID !in options.hiddenServerIDs) listed += currentPanel()
                listed += otherPanels
                listed
            }
            val panelsByID: Map<String, DrawerServerPanel> = panels.associateBy { it.serverID }

            val serverIssues = LinkedHashMap<String, DrawerServerIssue>()
            val issueIDs = mutableListOf<String>()
            if (isMultiServer && !searching && grouping != SessionListGrouping.Server) {
                for (panel in panels) {
                    if (panel.isCurrent) continue
                    val issue = panel.connectionStatus ?: continue
                    serverIssues[panel.serverID] = DrawerServerIssue(server = panel.server, serverName = panel.name, status = issue)
                    issueIDs += panel.serverID
                }
            }

            val top = buildList {
                if (serverNote != null && !searching) add(DrawerListItem.ServerNote)
                for (id in issueIDs) add(DrawerListItem.ServerIssue(id))
                if (!searching) {
                    add(DrawerListItem.CatchUp)
                    add(DrawerListItem.WhatsNew)
                }
            }

            val rows = LinkedHashMap<String, DrawerListRow>()
            val headers = HashMap<DrawerSectionHeaderKind, DrawerSectionHeaderState>()
            val serverGroups = HashMap<String, DrawerServerGroup>()

            fun hides(panel: DrawerServerPanel, session: OpenCodeSession) =
                !searching && panel.hidden.isNotEmpty() && SidebarProjection.isHidden(session.id, panel.hidden, panel.status, sort)

            fun entryOf(panel: DrawerServerPanel, session: OpenCodeSession) =
                DrawerSessionEntry(panel, session, ServerSessionKey.rowKey(currentID, panel.serverID, session.id))

            val pinnedKeys = HashSet<String>()
            val pinnedEntries = mutableListOf<DrawerSessionEntry>()
            for (key in state.pinnedSessionKeys) {
                val (serverID, sessionID) = ServerSessionKey.decode(key) ?: continue
                val panel = panelsByID[serverID] ?: continue
                val session = panel.byID[sessionID] ?: continue
                if (hides(panel, session)) continue
                val entry = entryOf(panel, session)
                if (!pinnedKeys.add(entry.rowKey)) continue
                pinnedEntries += entry
            }

            val hiddenSessions: List<DrawerSessionEntry> = if (searching) emptyList() else {
                val hidden = mutableListOf<DrawerSessionEntry>()
                for (panel in panels) {
                    if (panel.hidden.isEmpty()) continue
                    for (session in panel.listed) {
                        if (hides(panel, session)) hidden += entryOf(panel, session)
                    }
                }
                hidden.sortedWith(drawerRecentFirst)
            }

            val recentEntries = mutableListOf<DrawerSessionEntry>()
            for (panel in panels) {
                for (session in panel.listed) {
                    val entry = entryOf(panel, session)
                    if (entry.rowKey in pinnedKeys) continue
                    if (hides(panel, session)) continue
                    recentEntries += entry
                }
            }
            recentEntries.sortWith(drawerRecentFirst)

            val (claimed, unclaimed) = if (searching) {
                emptyList<Pair<SidebarSection, List<DrawerSessionEntry>>>() to recentEntries
            } else {
                claimSectionsAcrossServers(state.sidebar.sections, recentEntries, sort)
            }

            val canDragPins = !searching &&
                !manual &&
                claimed.isEmpty() &&
                grouping == SessionListGrouping.None &&
                SECTION_PINNED !in options.collapsedSections &&
                SECTION_RECENT !in options.collapsedSections

            fun row(
                panel: DrawerServerPanel,
                session: OpenCodeSession,
                pinned: Boolean,
                isHidden: Boolean = searching && session.id in panel.hidden,
                serverLabel: String? = if (isMultiServer) panel.name else null,
            ): DrawerListRow {
                val untilReply = isHidden && panel.hidden[session.id] is SidebarHiddenEntry.UntilReply
                val rowKey = ServerSessionKey.rowKey(currentID, panel.serverID, session.id)
                return DrawerListRow(
                    session = session,
                    isPinnedSection = pinned,
                    selected = panel.isCurrent && inputs.selectedSessionID == session.id,
                    indicator = panel.status.indicator(session),
                    muted = panel.status.isMuted(session.id),
                    hidden = isHidden,
                    unread = panel.status.isUnread(session),
                    isLifted = liftedID == rowKey,
                    time = timestamp(session.updatedAt, now),
                    project = project(session, panel.projects),
                    server = panel.server,
                    reducedMotion = inputs.reducedMotion,
                    increasedContrast = inputs.increasedContrast,
                    checked = if (inputs.checkedIDs.isEmpty()) null else rowKey in inputs.checkedIDs,
                    draggable = canDragPins,
                    design = if (untilReply || serverLabel != null) flatDesign.copy(twoLine = true) else flatDesign,
                    hiddenUntilReply = untilReply,
                    canHide = sort == SidebarSort.Recent && session.id !in panel.hidden,
                    canUnhide = session.id in panel.hidden,
                    rowKey = rowKey,
                    serverLabel = serverLabel,
                    serverStatus = if (isMultiServer) panel.connectionStatus else null,
                    isMultiServerGroup = isMultiServer,
                )
            }

            val pinnedRows = pinnedEntries.map { row(it.panel, it.session, pinned = true) }

            // Unsent sessions lead Recent: they wait on you, and the server can't order them.
            val open = if (state.catchUp == null) state.sessionDetail else null
            val unsentRows = mutableListOf<DrawerListRow>()
            val unsentServerLabel = if (isMultiServer && grouping != SessionListGrouping.Server) serverNames[currentID] else null
            val unsentDesign = if (unsentServerLabel != null) flatDesign.copy(twoLine = true) else flatDesign
            if (currentID !in options.hiddenServerIDs) {
                for (draft in state.unsentDrafts) {
                    val session = draft.placeholderSession
                    if (session.id in pinnedKeys || state.sessions.any { it.id == session.id }) continue
                    if (searching && !session.title.contains(query, ignoreCase = true)) continue
                    unsentRows += DrawerListRow(
                        session = session,
                        isPinnedSection = false,
                        selected = open != null && open.session == null && open.outboxDraftID == draft.draftID,
                        indicator = if (draft.isFailed) Indicator.none else Indicator.running,
                        muted = false,
                        unread = false,
                        isLifted = false,
                        time = timestamp(session.updatedAt, now),
                        project = project(session, state.projects),
                        server = state.server,
                        reducedMotion = inputs.reducedMotion,
                        increasedContrast = inputs.increasedContrast,
                        unsent = if (draft.isFailed) DrawerListRow.Unsent.Failed else DrawerListRow.Unsent.Sending,
                        draggable = false,
                        design = unsentDesign,
                        serverLabel = unsentServerLabel,
                        isMultiServerGroup = isMultiServer,
                    )
                }
            }

            val pinnedItems = mutableListOf<DrawerListItem>()
            val recentItems = mutableListOf<DrawerListItem>()
            val projects = HashMap<String, DrawerProjectGroup>()
            val userSections = HashMap<String, DrawerUserSection>()

            val history = mutableListOf<DrawerListRow>()
            history += unsentRows
            val ordered = when {
                !manual -> unclaimed
                isMultiServer -> {
                    val ranked = HashMap<String, Int>()
                    for ((index, key) in state.sidebar.multiServerManualOrder.withIndex()) ranked.putIfAbsent(key, index)
                    val fallbacks = HashMap<String, Map<String, Int>>()
                    fun rankOf(entry: DrawerSessionEntry): Int {
                        ranked[entry.sectionKey]?.let { return it }
                        val fallback = fallbacks.getOrPut(entry.panel.serverID) {
                            val order = HashMap<String, Int>()
                            for ((position, id) in state.sidebar.manualOrder[entry.panel.serverID].orEmpty().withIndex()) order.putIfAbsent(id, position)
                            order
                        }
                        return fallback[entry.session.id] ?: Int.MAX_VALUE
                    }
                    unclaimed.sortedWith(Comparator<DrawerSessionEntry> { a, b ->
                        val byRank = rankOf(a).compareTo(rankOf(b))
                        if (byRank != 0) byRank else drawerRecentFirst.compare(a, b)
                    })
                }
                else -> {
                    val base = SidebarProjection.manualComparator(state.sidebar.manualOrder[currentID].orEmpty())
                    unclaimed.sortedWith(Comparator<DrawerSessionEntry> { a, b -> base.compare(a.session, b.session) })
                }
            }
            for (entry in ordered) {
                history += row(entry.panel, entry.session, pinned = false)
            }

            fun movable(entries: List<DrawerListRow>): List<DrawerListRow> {
                if (!manual) return entries
                val first = entries.indexOfFirst { it.unsent == null }
                return entries.mapIndexed { i, entry ->
                    if (entry.unsent != null) entry else entry.copy(canMoveUp = i > first, canMoveDown = i < entries.lastIndex)
                }
            }

            fun hideable(entries: List<DrawerListRow>): List<String> {
                if (searching || manual) return emptyList()
                return entries.filter {
                    val panelStatus = panelsByID[it.server.persistenceID]?.status ?: status
                    it.unsent == null && it.canHide && it.session.id !in panelStatus.busy && it.session.id !in panelStatus.attention &&
                        SidebarHideRules.canHideInBulk(it.indicator, grouping)
                }.map { it.rowKey }
            }

            fun fold(entries: List<DrawerListRow>, collapsed: Boolean, keepSelected: Boolean): FoldedRows {
                val folded = foldRows(entries, collapsed, keepSelected)
                return if (manual && collapsed && entries.any { !it.selected && it.shownIndicator == Indicator.running }) {
                    folded.copy(hiddenMark = DrawerHiddenMark.Working)
                } else {
                    folded
                }
            }

            var firstSection = pinnedRows.isEmpty()
            var placedOptions = false

            fun header(
                sectionID: String,
                folded: FoldedRows,
                collapsed: Boolean,
                hideableIDs: List<String> = emptyList(),
                hasOptions: Boolean = false,
            ) =
                DrawerSectionHeaderState(
                    sectionID = sectionID,
                    isFirst = firstSection,
                    isStatic = searching,
                    collapsed = collapsed,
                    hiddenCount = folded.hiddenCount,
                    showsCount = options.showsCount,
                    hiddenMark = folded.hiddenMark,
                    hasOptions = hasOptions,
                    manual = manual,
                    hideableIDs = hideableIDs,
                )

            fun place(folded: FoldedRows) {
                firstSection = false
                for (entry in folded.visible) {
                    rows[entry.rowKey] = entry
                    recentItems += DrawerListItem.Session(entry.rowKey)
                }
            }

            fun addSection(
                kind: DrawerSectionHeaderKind,
                sectionID: String,
                entries: List<DrawerListRow>,
                keepSelected: Boolean,
            ) {
                if (entries.isEmpty()) return
                val collapsed = !searching && sectionID in options.collapsedSections
                val folded = fold(movable(entries), collapsed, keepSelected)
                val hideableIDs = if (kind == DrawerSectionHeaderKind.Recent) hideable(entries) else emptyList()
                headers[kind] = header(sectionID, folded, collapsed, hideableIDs, hasOptions = !searching && !placedOptions)
                recentItems += DrawerListItem.Header(kind)
                placedOptions = true
                place(folded)
            }

            for ((section, members) in claimed) {
                val sectionID = SidebarSectionID.user(section.id)
                val collapsed = sectionID in options.collapsedSections
                val folded = fold(movable(members.map { row(it.panel, it.session, pinned = false) }), collapsed, keepSelected = true)
                userSections[section.id] = DrawerUserSection(section.id, section.name, header(sectionID, folded, collapsed))
                recentItems += DrawerListItem.UserSectionHeader(section.id)
                place(folded)
            }

            when (grouping) {
                SessionListGrouping.None -> {
                    addSection(DrawerSectionHeaderKind.Recent, SECTION_RECENT, history, keepSelected = true)
                }
                SessionListGrouping.Status -> {
                    val unread = mutableListOf<DrawerListRow>()
                    val running = mutableListOf<DrawerListRow>()
                    val idle = mutableListOf<DrawerListRow>()
                    for (entry in history) {
                        when (entry.shownIndicator) {
                            Indicator.attention, Indicator.failed, Indicator.unread -> unread += entry
                            Indicator.running -> running += entry
                            Indicator.none -> idle += entry
                        }
                    }
                    fun questions(row: DrawerListRow): Set<String> = panelsByID[row.server.persistenceID]?.questionSessionIDs.orEmpty()
                    unread.sortWith(compareBy<DrawerListRow> { UnreadTier.of(it, questions(it)) }.thenBy(recentSessionsFirst) { it.session })
                    running.sortWith(compareBy<DrawerListRow> { busyStart(it.session) }.thenBy { it.session.id })
                    addSection(DrawerSectionHeaderKind.Unread, SECTION_UNREAD, unread, keepSelected = true)
                    addSection(DrawerSectionHeaderKind.Running, SECTION_RUNNING, running, keepSelected = false)
                    addSection(DrawerSectionHeaderKind.Recent, SECTION_RECENT, idle, keepSelected = true)
                }
                SessionListGrouping.Project -> {
                    val groups = LinkedHashMap<String, MutableList<DrawerListRow>>()
                    val groupMeta = HashMap<String, DrawerListRow>()
                    for (entry in history) {
                        val groupID = entry.groupID ?: continue
                        if (groupID !in groupMeta) groupMeta[groupID] = entry
                        groups.getOrPut(groupID) { mutableListOf() }.add(entry)
                    }
                    val sortedIDs = groups.keys.sortedWith(
                        compareBy<String> { groupMeta.getValue(it).project?.name.orEmpty().lowercase() }
                            .thenBy { groupMeta.getValue(it).serverLabel.orEmpty().lowercase() }
                            .thenBy { it },
                    )
                    if (sortedIDs.isNotEmpty()) {
                        headers[DrawerSectionHeaderKind.Projects] = DrawerSectionHeaderState(
                            sectionID = SECTION_PROJECTS,
                            isFirst = firstSection,
                            isStatic = true,
                            hasOptions = true,
                        )
                        recentItems += DrawerListItem.Header(DrawerSectionHeaderKind.Projects)
                        placedOptions = true
                        firstSection = false
                    }
                    for (i in sortedIDs.indices) {
                        val groupID = sortedIDs[i]
                        val entries = movable(groups.getValue(groupID))
                        val sample = groupMeta.getValue(groupID)
                        val groupProject = sample.project ?: continue
                        val sectionID = projectSectionID(sample.server.persistenceID, groupProject.id)
                        val collapsed = sectionID in options.collapsedSections
                        val folded = fold(entries, collapsed, keepSelected = true)
                        projects[groupID] = DrawerProjectGroup(
                            project = groupProject,
                            server = sample.server,
                            sectionID = sectionID,
                            serverLabel = if (isMultiServer) serverNames[sample.server.persistenceID] else null,
                            isFirst = i == 0,
                            collapsed = collapsed,
                            hiddenCount = folded.hiddenCount,
                            showsCount = options.showsCount,
                            hiddenMark = folded.hiddenMark,
                            hideableIDs = hideable(entries),
                        )
                        recentItems += DrawerListItem.ProjectHeader(groupID)
                        if (folded.visible.isNotEmpty()) {
                            val expanded = groupID in options.expandedProjects
                            val cap = if (!collapsed && !expanded && folded.visible.size > projectGroupSize) {
                                projectGroupSize
                            } else {
                                folded.visible.size
                            }
                            val hasMore = cap < folded.visible.size
                            for (j in 0 until cap) {
                                val entry = folded.visible[j]
                                val design = if (entry.serverLabel != null) projectDesign.copy(twoLine = true) else projectDesign
                                rows[entry.rowKey] = entry.copy(
                                    design = design,
                                    grouped = true,
                                    isFirstInGroup = j == 0,
                                    isLastInGroup = !hasMore && j == cap - 1,
                                )
                                recentItems += DrawerListItem.Session(entry.rowKey)
                            }
                            if (hasMore) {
                                recentItems += DrawerListItem.ShowMore(groupID, folded.visible.size - cap)
                            }
                        }
                    }
                }
                SessionListGrouping.Server -> {
                    val serverPanels = panels.sortedWith { a, b ->
                        val byName = localizedStandardCompare(a.name, b.name)
                        if (byName != 0) byName else a.serverID.compareTo(b.serverID)
                    }
                    if (serverPanels.isNotEmpty()) {
                        headers[DrawerSectionHeaderKind.Servers] = DrawerSectionHeaderState(
                            sectionID = SECTION_SERVERS,
                            isFirst = firstSection,
                            isStatic = true,
                            hasOptions = !searching && !placedOptions,
                        )
                        recentItems += DrawerListItem.Header(DrawerSectionHeaderKind.Servers)
                        placedOptions = true
                        firstSection = false
                    }
                    for (i in serverPanels.indices) {
                        val panel = serverPanels[i]
                        val sectionID = ServerSessionKey.serverSectionID(panel.serverID)
                        val collapsed = sectionID in options.collapsedSections
                        val entries = movable(history.filter { it.server.persistenceID == panel.serverID })
                        val folded = fold(entries, collapsed, keepSelected = true)
                        serverGroups[panel.serverID] = DrawerServerGroup(
                            server = panel.server,
                            serverName = panel.name,
                            sectionID = sectionID,
                            status = panel.connectionStatus,
                            isCurrent = panel.isCurrent,
                            isFirst = i == 0,
                            collapsed = collapsed,
                            hiddenCount = folded.hiddenCount,
                            showsCount = options.showsCount,
                            hiddenMark = folded.hiddenMark,
                            hideableIDs = hideable(entries),
                        )
                        recentItems += DrawerListItem.ServerHeader(panel.serverID)
                        for (entry in folded.visible) {
                            rows[entry.rowKey] = entry.copy(
                                serverLabel = null,
                                design = flatDesign,
                                grouped = false,
                            )
                            recentItems += DrawerListItem.Session(entry.rowKey)
                        }
                    }
                }
            }

            if (pinnedRows.isNotEmpty()) {
                val collapsed = !searching && SECTION_PINNED in options.collapsedSections
                val folded = fold(pinnedRows, collapsed, keepSelected = true)
                headers[DrawerSectionHeaderKind.Pinned] = DrawerSectionHeaderState(
                    sectionID = SECTION_PINNED,
                    isFirst = true,
                    isStatic = searching,
                    collapsed = collapsed,
                    hiddenCount = folded.hiddenCount,
                    showsCount = options.showsCount,
                    hiddenMark = folded.hiddenMark,
                    hasOptions = !searching && !placedOptions,
                )
                placedOptions = true
                pinnedItems += DrawerListItem.Header(DrawerSectionHeaderKind.Pinned)
                for (entry in folded.visible) {
                    rows[entry.rowKey] = entry
                    pinnedItems += DrawerListItem.Session(entry.rowKey)
                }
            }

            if (!placedOptions && (claimed.isNotEmpty() || hiddenSessions.isNotEmpty() || (isMultiServer && !searching))) {
                val kind = when (grouping) {
                    SessionListGrouping.Project -> DrawerSectionHeaderKind.Projects
                    SessionListGrouping.Server -> DrawerSectionHeaderKind.Servers
                    else -> DrawerSectionHeaderKind.Recent
                }
                val sectionID = when (kind) {
                    DrawerSectionHeaderKind.Projects -> SECTION_PROJECTS
                    DrawerSectionHeaderKind.Servers -> SECTION_SERVERS
                    else -> SECTION_RECENT
                }
                headers[kind] = DrawerSectionHeaderState(
                    sectionID = sectionID,
                    isFirst = firstSection,
                    isStatic = true,
                    hasOptions = true,
                    manual = manual,
                )
                recentItems += DrawerListItem.Header(kind)
                firstSection = false
            }

            if (hiddenSessions.isNotEmpty()) {
                val collapsed = SidebarSectionID.isCollapsed(SidebarSectionID.hidden, options.collapsedSections)
                val entries = hiddenSessions.map { entry ->
                    row(entry.panel, entry.session, pinned = false, isHidden = true).copy(
                        draggable = false,
                        isPinned = entry.sectionKey in state.pinnedSessionKeys,
                    )
                }
                val folded = foldRows(entries, collapsed, keepSelected = false).copy(hiddenMark = null)
                headers[DrawerSectionHeaderKind.Hidden] = header(SidebarSectionID.hidden, folded, collapsed)
                recentItems += DrawerListItem.Header(DrawerSectionHeaderKind.Hidden)
                place(folded)
            }

            val archivedEntries = if (searching) {
                panels.flatMap { panel ->
                    panel.archivedSearchResults.mapNotNull { session ->
                        val rowKey = ServerSessionKey.rowKey(currentID, panel.serverID, session.id)
                        if (rowKey in rows) null else DrawerSessionEntry(panel, session, rowKey)
                    }
                }.distinctBy { it.rowKey }.sortedWith(drawerRecentFirst)
            } else {
                emptyList<DrawerSessionEntry>()
            }
            if (archivedEntries.isNotEmpty()) {
                headers[DrawerSectionHeaderKind.Archived] = DrawerSectionHeaderState(SECTION_ARCHIVED, isFirst = firstSection, isStatic = true)
                recentItems += DrawerListItem.Header(DrawerSectionHeaderKind.Archived)
                place(
                    FoldedRows(
                        archivedEntries.map { entry ->
                            val archivedRow = row(entry.panel, entry.session, pinned = false, isHidden = false)
                            archivedRow.copy(
                                indicator = Indicator.none,
                                muted = false,
                                unread = false,
                                design = if (archivedRow.serverLabel != null) flatDesign.copy(twoLine = true) else flatDesign,
                                canHide = false,
                                canUnhide = false,
                                archived = true,
                            )
                        },
                        hiddenCount = 0,
                        hiddenMark = null,
                    ),
                )
            }

            if (pinnedRows.isEmpty() && recentItems.isEmpty() && serverIssues.isEmpty() && rows.isEmpty() &&
                (searching || state.hasConnected) && state.drawerListFooter == null) {
                recentItems += DrawerListItem.Empty
            }

            val footer = state.drawerListFooter
            if (footer != null) recentItems += DrawerListItem.Footer
            return DrawerListModel(
                sections = mapOf(
                    DrawerListSection.top to top,
                    DrawerListSection.pinned to pinnedItems,
                    DrawerListSection.recents to recentItems,
                ),
                rows = rows,
                headers = headers,
                shortcuts = shortcuts,
                serverNote = serverNote,
                search = state.search,
                footer = footer,
                pagesRead = if (footer != null) state.sessionPages.pagesRead else 0,
                serverID = swap?.id ?: state.server.persistenceID,
                reducedMotion = inputs.reducedMotion,
                increasedContrast = inputs.increasedContrast,
                projects = projects,
                userSections = userSections,
                servers = serverGroups,
                serverIssues = serverIssues,
            )
        }
    }
}

private enum class UnreadTier {
    Question, Approval, Unread;

    companion object {
        fun of(row: DrawerListRow, questions: Set<String>): UnreadTier = when {
            row.indicator != Indicator.attention -> Unread
            row.session.id in questions -> Question
            else -> Approval
        }
    }
}

private fun busyStart(session: OpenCodeSession): Long {
    val busy = session.busyMilliseconds ?: return Long.MAX_VALUE
    val idle = session.idleMilliseconds
    return if (idle != null && busy < idle) Long.MAX_VALUE else busy
}

private data class FoldedRows(
    val visible: List<DrawerListRow>,
    val hiddenCount: Int,
    val hiddenMark: DrawerHiddenMark?,
)

private fun foldRows(entries: List<DrawerListRow>, collapsed: Boolean, keepSelected: Boolean): FoldedRows {
    if (!collapsed) return FoldedRows(entries, hiddenCount = 0, hiddenMark = null)
    val visible = mutableListOf<DrawerListRow>()
    var hiddenCount = 0
    var mark: DrawerHiddenMark? = null
    for (entry in entries) {
        if (keepSelected && entry.selected) {
            visible += entry
            continue
        }
        hiddenCount += 1
        when (entry.shownIndicator) {
            Indicator.attention -> mark = DrawerHiddenMark.Attention
            Indicator.failed, Indicator.unread -> if (mark != DrawerHiddenMark.Attention) mark = DrawerHiddenMark.Unread
            Indicator.running -> if (mark == null) mark = DrawerHiddenMark.Working
            Indicator.none -> Unit
        }
    }
    return FoldedRows(visible, hiddenCount, mark)
}

/** One shown server's sessions, status and preferences for the merged list. */
private class DrawerServerPanel(
    val server: OpenCodeServer,
    val name: String,
    val status: StatusSnapshot,
    val projects: List<OpenCodeProject>,
    val connectionStatus: OtherServerConnectionStatus?,
    val hidden: Map<String, SidebarHiddenEntry>,
    val listed: List<OpenCodeSession>,
    val questionSessionIDs: Set<String>,
    val archivedSearchResults: List<OpenCodeSession>,
    val isCurrent: Boolean,
) {
    val serverID: String get() = server.persistenceID

    /** First copy wins, as the drawer's own session list resolves a pinned session. */
    val byID: Map<String, OpenCodeSession> by lazy(LazyThreadSafetyMode.NONE) {
        HashMap<String, OpenCodeSession>(listed.size).also { map ->
            for (session in listed) if (session.id !in map) map[session.id] = session
        }
    }
}

private class DrawerSessionEntry(
    val panel: DrawerServerPanel,
    val session: OpenCodeSession,
    val rowKey: String,
) {
    val sectionKey: String get() = ServerSessionKey.encode(panel.serverID, session.id)
}

private val drawerRecentFirst: Comparator<DrawerSessionEntry> = Comparator { a, b ->
    val byTime = b.session.updatedAt.compareTo(a.session.updatedAt)
    if (byTime != 0) {
        byTime
    } else {
        val byID = a.session.id.compareTo(b.session.id)
        if (byID != 0) byID else a.rowKey.compareTo(b.rowKey)
    }
}

private fun OtherServerConnectionStatus.issueStatus(): OtherServerConnectionStatus? =
    takeIf { this == OtherServerConnectionStatus.Offline || this == OtherServerConnectionStatus.SignInFailed }

private fun claimSectionsAcrossServers(
    sections: List<SidebarSection>,
    entries: List<DrawerSessionEntry>,
    sort: SidebarSort,
): Pair<List<Pair<SidebarSection, List<DrawerSessionEntry>>>, List<DrawerSessionEntry>> {
    if (sections.isEmpty()) return emptyList<Pair<SidebarSection, List<DrawerSessionEntry>>>() to entries
    val position = HashMap<String, Int>(entries.size)
    for ((index, entry) in entries.withIndex()) position.putIfAbsent(entry.sectionKey, index)
    val claimed = HashSet<String>()
    val groups = mutableListOf<Pair<SidebarSection, List<DrawerSessionEntry>>>()
    for (section in sections) {
        val members = section.sessionKeys.mapNotNull { key -> position[key]?.takeIf { claimed.add(key) } }
        if (members.isEmpty()) continue
        val ordered = if (sort == SidebarSort.Manual) members else members.sorted()
        groups += section to ordered.map { entries[it] }
    }
    return groups to entries.filterNot { it.sectionKey in claimed }
}
