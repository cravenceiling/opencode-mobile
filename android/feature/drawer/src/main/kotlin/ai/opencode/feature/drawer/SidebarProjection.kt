package ai.opencode.feature.drawer

import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.feature.drawer.HomeFeature.State.Indicator
import ai.opencode.feature.drawer.HomeFeature.State.StatusSnapshot
import ai.opencode.feature.drawer.HomeFeature.State.StatusVisibility
import ai.opencode.feature.drawer.icons.OpenCodeProjectLookup
import ai.opencode.feature.drawer.list.DrawerListModel
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import java.time.Instant

object SidebarHideRules {
    data class WakeResult(val unhideKeys: List<String>, val markUnreadIDs: List<String>)

    fun activityMilliseconds(session: OpenCodeSession): Long =
        session.idleMilliseconds ?: session.updatedAt.toEpochMilli()

    /** Only a finished run moves `time.idle`; `time.updated` also moves on metadata edits. */
    private fun hasReplied(session: OpenCodeSession, since: Long): Boolean {
        val idle = session.idleMilliseconds ?: return false
        return idle > since
    }

    fun expiredOrReplied(
        serverID: String,
        entries: Map<String, SidebarHiddenEntry>,
        sessions: List<OpenCodeSession>,
        status: StatusSnapshot,
        selectedSessionID: String?,
        now: Instant,
    ): WakeResult {
        val prefix = "$serverID|"
        val byID by lazy { sessions.associateBy { it.id } }
        val unhide = mutableListOf<String>()
        val markUnread = mutableListOf<String>()
        for ((key, entry) in entries) {
            if (!key.startsWith(prefix)) continue
            val id = key.removePrefix(prefix)
            when (entry) {
                is SidebarHiddenEntry.Until -> if (!entry.deadline.isAfter(now)) unhide += key
                is SidebarHiddenEntry.UntilReply -> {
                    val session = byID[id] ?: continue
                    val hasNewRequest = id in status.attention && session.updatedAt.toEpochMilli() > entry.hiddenAtMilliseconds
                    val hasNewReply = hasReplied(session, entry.hiddenAtMilliseconds) && id !in status.busy
                    if (hasNewRequest || hasNewReply) {
                        unhide += key
                        if (id != selectedSessionID) markUnread += id
                    }
                }
                SidebarHiddenEntry.Forever -> Unit
            }
        }
        return WakeResult(unhide.sorted(), markUnread.sorted())
    }

    fun canHideInBulk(indicator: Indicator, grouping: SessionListGrouping): Boolean =
        indicator == Indicator.none || (indicator.isUnreadLike && grouping != SessionListGrouping.Status)
}

/** One drawer row, keyed the way the merged list, pins and sections name it. */
internal data class MergedDrawerRow(
    /** Key in the drawer list: bare session ID for this server, `"$serverID|$sessionID"` otherwise. */
    val rowKey: String,
    /** Full `"$serverID|$sessionID"` key that pins, sections and hiding are stored under. */
    val key: String,
    val serverID: String,
    val session: OpenCodeSession,
)

/** Other saved servers whose rows the drawer list shows: those not hidden in List options. */
internal fun HomeFeature.State.shownOtherServers(): List<OtherServerState> {
    if (otherServers.isEmpty()) return emptyList()
    val hidden = shared(SharedKeys.sessionListHiddenServerIDs).value
    return if (hidden.isEmpty()) otherServers.values.toList()
    else otherServers.values.filter { it.server.persistenceID !in hidden }
}

/** One server's hidden sessions, by session ID. */
internal fun HomeFeature.State.hiddenSessionIDsFor(serverID: String): Set<String> {
    if (hiddenSessionKeys.isEmpty() && sidebar.hiddenEntries.isEmpty()) return emptySet()
    val prefix = "$serverID|"
    val ids = HashSet<String>()
    for (key in hiddenSessionKeys) {
        if (key.startsWith(prefix)) ids += key.removePrefix(prefix)
    }
    for (key in sidebar.hiddenEntries.keys) {
        if (key.startsWith(prefix)) ids += key.removePrefix(prefix)
    }
    return ids
}

/**
 * An other server's sessions the drawer lists: root sessions that aren't archived, deleted or
 * archiving, mirroring the current server's visible list (its search results when searching).
 */
internal fun otherServerSessions(
    state: HomeFeature.State,
    other: OtherServerState,
    includingHidden: Boolean = false,
): List<OpenCodeSession> {
    val excluded = other.recentlyDeletedIDs + other.archivedIDs
    val root = other.snapshot.sessions.filter {
        it.parentID == null && !it.isArchived && it.id !in excluded
    }
    if (state.search.isEmpty()) {
        if (includingHidden) return root
        val hidden = state.hiddenSessionIDsFor(other.server.persistenceID)
        return if (hidden.isEmpty()) root else root.filter { it.id !in hidden }
    }
    val query = state.search
    val local = root.filter { it.title.contains(query, ignoreCase = true) }
    val known = other.snapshot.sessions.mapTo(HashSet()) { it.id }
    val currentQuery = other.searchQuery == query.trim()
    val extra = other.searchMatches.filter { result ->
        if (result.id in known || result.parentID != null || result.isArchived || result.id in excluded) {
            false
        } else {
            currentQuery || result.title.contains(query, ignoreCase = true)
        }
    }
    return (local + extra).distinctBy { it.id }
}

/** An other server's pinned sessions, in pin order, among the sessions the drawer lists. */
internal fun otherServerPinnedSessions(
    state: HomeFeature.State,
    other: OtherServerState,
    includingHidden: Boolean = false,
): List<OpenCodeSession> {
    if (state.pinnedSessionKeys.isEmpty()) return emptyList()
    val serverID = other.server.persistenceID
    val listed = otherServerSessions(state, other, includingHidden).associateBy { it.id }
    if (listed.isEmpty()) return emptyList()
    val seen = HashSet<String>()
    val result = mutableListOf<OpenCodeSession>()
    for (key in state.pinnedSessionKeys) {
        val (pinnedServerID, pinnedSessionID) = ServerSessionKey.decode(key) ?: continue
        if (pinnedServerID != serverID) continue
        val session = listed[pinnedSessionID] ?: continue
        if (!seen.add(pinnedSessionID)) continue
        result += session
    }
    return result
}

/** The pinned keys the drawer shows, in pin order, across this server and the other shown ones. */
internal fun visiblePinnedKeys(state: HomeFeature.State): List<String> {
    if (state.pinnedSessionKeys.isEmpty()) return emptyList()
    val hiddenServers = shared(SharedKeys.sessionListHiddenServerIDs).value
    val visible = HashSet<String>()
    if (state.server.persistenceID !in hiddenServers) {
        for (session in state.pinnedSessions) visible += state.sessionKey(session.id)
    }
    for (other in state.shownOtherServers()) {
        val serverID = other.server.persistenceID
        for (session in otherServerPinnedSessions(state, other)) {
            visible += ServerSessionKey.encode(serverID, session.id)
        }
    }
    return state.pinnedSessionKeys.filter { it in visible }.distinct()
}

/** Every server's Recents before custom sections claim them, this server's first. */
internal fun mergedRecentRows(state: HomeFeature.State, includingHidden: Boolean = false): List<MergedDrawerRow> {
    val currentID = state.server.persistenceID
    val rows = mutableListOf<MergedDrawerRow>()
    for (session in state.drawerSessions(includingHidden = includingHidden).recents) {
        rows += MergedDrawerRow(
            rowKey = session.id,
            key = state.sessionKey(session.id),
            serverID = currentID,
            session = session,
        )
    }
    for (other in state.shownOtherServers()) {
        val serverID = other.server.persistenceID
        val pinned = otherServerPinnedSessions(state, other, includingHidden).mapTo(HashSet()) { it.id }
        for (session in otherServerSessions(state, other, includingHidden)) {
            if (session.id in pinned) continue
            rows += MergedDrawerRow(
                rowKey = ServerSessionKey.rowKey(currentID, serverID, session.id),
                key = ServerSessionKey.encode(serverID, session.id),
                serverID = serverID,
                session = session,
            )
        }
    }
    return rows
}

object SidebarProjection {
    fun isHidden(id: String, hidden: Map<String, SidebarHiddenEntry>, status: StatusSnapshot, sort: SidebarSort): Boolean =
        sort == SidebarSort.Recent && id in hidden && (status.visibility == StatusVisibility.Hidden || id !in status.attention)

    fun manualComparator(order: List<String>): Comparator<OpenCodeSession> {
        val rank = HashMap<String, Int>(order.size)
        for ((index, id) in order.withIndex()) rank.putIfAbsent(id, index)
        return compareBy<OpenCodeSession> { rank[it.id] ?: Int.MAX_VALUE }.then(recentSessionsFirst)
    }

    /** Each section's members among one server's [sessions], which arrive newest first; a session shows in the first section claiming it. */
    fun <T> claimSections(
        sections: List<SidebarSection>,
        serverID: String,
        sessions: List<T>,
        sort: SidebarSort,
        id: (T) -> String,
    ): Pair<List<Pair<SidebarSection, List<T>>>, List<T>> =
        claimSections(sections, sessions, sort) { "$serverID|${id(it)}" }

    /**
     * Each section's members among sessions from every shown server, matched by [keyOf]'s full
     * `"$serverID|$sessionID"` key; a session shows in the first section claiming it.
     */
    fun <T> claimSections(
        sections: List<SidebarSection>,
        sessions: List<T>,
        sort: SidebarSort,
        keyOf: (T) -> String,
    ): Pair<List<Pair<SidebarSection, List<T>>>, List<T>> {
        if (sections.isEmpty()) return emptyList<Pair<SidebarSection, List<T>>>() to sessions
        val position = HashMap<String, Int>(sessions.size)
        for ((index, session) in sessions.withIndex()) position.putIfAbsent(keyOf(session), index)
        val claimed = HashSet<String>()
        val groups = mutableListOf<Pair<SidebarSection, List<T>>>()
        for (section in sections) {
            val members = section.sessionKeys.mapNotNull { key -> position[key]?.takeIf { claimed.add(key) } }
            if (members.isEmpty()) continue
            val ordered = if (sort == SidebarSort.Manual) members else members.sorted()
            groups += section to ordered.map { sessions[it] }
        }
        return groups to sessions.filterNot { keyOf(it) in claimed }
    }

    /** Moves [id] [delta] places among [siblings]; every other saved rank keeps its slot. */
    fun moved(order: List<String>, siblings: List<String>, id: String, delta: Int): List<String>? {
        val from = siblings.indexOf(id)
        if (from < 0 || delta == 0) return null
        val to = (from + delta).coerceIn(0, siblings.lastIndex)
        if (to == from) return null
        val reordered = siblings.toMutableList().apply { add(to, removeAt(from)) }.iterator()
        val moving = siblings.toHashSet()
        val ranked = (order + siblings).distinct()
        return ranked.map { if (it in moving) reordered.next() else it }
    }

    /** The drawer rows [id] sits among in Manual order: row keys, as the list projects them. */
    fun manualSiblings(state: HomeFeature.State, id: String): List<String> {
        if (state.otherServers.isNotEmpty()) return multiServerManualSiblings(state, id)
        val serverID = state.server.persistenceID
        val sidebar = state.sidebar
        val recents = state.drawerSessions(includingHidden = true).recents
        val (groups, rest) = claimSections(sidebar.sections, serverID, recents, SidebarSort.Manual) { it.id }
        groups.firstOrNull { (_, members) -> members.any { it.id == id } }?.let { (_, members) -> return members.map { it.id } }
        val sorted = rest.sortedWith(manualComparator(sidebar.manualOrder[serverID].orEmpty()))
        val session = sorted.firstOrNull { it.id == id } ?: return emptyList()
        if (sidebar.preferences.grouping(SessionListGrouping.None) != SessionListGrouping.Project) return sorted.map { it.id }
        val projects = OpenCodeProjectLookup(state.projects)
        val groupID = projects.resolved(session).id
        return sorted.filter { projects.resolved(it).id == groupID }.map { it.id }
    }

    private fun multiServerManualSiblings(state: HomeFeature.State, rowKey: String): List<String> {
        val sidebar = state.sidebar
        val currentID = state.server.persistenceID
        val (serverID, sessionID) = ServerSessionKey.parseRowKey(currentID, rowKey)
        val key = ServerSessionKey.encode(serverID, sessionID)
        val rows = mergedRecentRows(state, includingHidden = true)
        val (groups, rest) = claimSections(sidebar.sections, rows, SidebarSort.Manual) { it.key }
        groups.firstOrNull { (_, members) -> members.any { it.key == key } }
            ?.let { (_, members) -> return members.map { it.rowKey } }
        val rankOf = manualRowRank(state)
        val sorted = rest.sortedWith(
            Comparator { a, b ->
                val byRank = rankOf(a).compareTo(rankOf(b))
                if (byRank != 0) byRank else recentSessionsFirst.compare(a.session, b.session).takeIf { it != 0 } ?: a.rowKey.compareTo(b.rowKey)
            },
        )
        val target = sorted.firstOrNull { it.key == key } ?: return emptyList()
        return when (sidebar.preferences.grouping(SessionListGrouping.None)) {
            SessionListGrouping.Project ->
                sorted.filter { state.projectGroupKeyOf(it) == state.projectGroupKeyOf(target) }.map { it.rowKey }
            SessionListGrouping.Server ->
                sorted.filter { it.serverID == target.serverID }.map { it.rowKey }
            else -> sorted.map { it.rowKey }
        }
    }

    /** Ranks the merged manual order holds first, then each server's own saved order. */
    private fun manualRowRank(state: HomeFeature.State): (MergedDrawerRow) -> Int {
        val ranked = HashMap<String, Int>()
        for ((index, key) in state.sidebar.multiServerManualOrder.withIndex()) ranked.putIfAbsent(key, index)
        val fallbacks = HashMap<String, Map<String, Int>>()
        return { row ->
            ranked[row.key] ?: fallbacks.getOrPut(row.serverID) {
                val order = HashMap<String, Int>()
                for ((position, id) in state.sidebar.manualOrder[row.serverID].orEmpty().withIndex()) order.putIfAbsent(id, position)
                order
            }[row.session.id] ?: Int.MAX_VALUE
        }
    }

    /** What Hide all on [sectionID] may hide now, as drawer row keys. */
    fun hideable(state: HomeFeature.State, sectionID: String, grouping: SessionListGrouping): List<String> {
        if (state.search.isNotEmpty() || state.sidebar.preferences.sort != SidebarSort.Recent) return emptyList()
        val rows = mergedRecentRows(state)
        val (_, rest) = claimSections(state.sidebar.sections, rows, SidebarSort.Recent) { it.key }
        val members = when (grouping) {
            SessionListGrouping.None, SessionListGrouping.Status ->
                if (sectionID == DrawerListModel.SECTION_RECENT) rest else emptyList()
            SessionListGrouping.Project -> rest.filter { state.projectSectionIDOf(it) == sectionID }
            SessionListGrouping.Server -> rest.filter { ServerSessionKey.serverSectionID(it.serverID) == sectionID }
        }
        val currentStatus = state.statusSnapshot()
        return members.filter { row ->
            val status = if (row.serverID == state.server.persistenceID) {
                currentStatus
            } else {
                state.otherServers[row.serverID]?.let { state.otherServerStatusSnapshot(it) } ?: return@filter false
            }
            row.session.id !in status.busy && row.session.id !in status.attention &&
                SidebarHideRules.canHideInBulk(status.indicator(row.session), grouping)
        }.map { it.rowKey }
    }

    private fun HomeFeature.State.projectsFor(serverID: String): List<OpenCodeProject> =
        if (serverID == server.persistenceID) projects else otherServers[serverID]?.snapshot?.projects.orEmpty()

    private fun HomeFeature.State.projectSectionIDOf(row: MergedDrawerRow): String =
        DrawerListModel.projectSectionID(row.serverID, OpenCodeProjectLookup(projectsFor(row.serverID)).resolved(row.session).id)

    private fun HomeFeature.State.projectGroupKeyOf(row: MergedDrawerRow): String {
        val projectID = OpenCodeProjectLookup(projectsFor(row.serverID)).resolved(row.session).id
        return ServerSessionKey.projectGroupKey(otherServers.isNotEmpty(), row.serverID, projectID)
    }
}
