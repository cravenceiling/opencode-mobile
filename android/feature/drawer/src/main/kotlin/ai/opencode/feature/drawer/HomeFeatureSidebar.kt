package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.feature.drawer.HomeFeature.Action
import ai.opencode.feature.drawer.HomeFeature.State
import ai.opencode.feature.drawer.list.DrawerListModel
import ai.opencode.server.model.OpenCodeSession
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds

sealed interface SidebarAction {
    data class SetSort(val sort: SidebarSort) : SidebarAction
    data class ShowPrompt(val prompt: SidebarPrompt) : SidebarAction
    data object DismissPrompt : SidebarAction
    data class Hide(val target: SidebarHideTarget, val choice: SidebarHideChoice) : SidebarAction
    data class Unhide(val sessionID: String) : SidebarAction
    data class MoveManualSession(val sessionID: String, val delta: Int) : SidebarAction
    data class CreateSection(val name: String, val sessionIDs: List<String>) : SidebarAction
    data class RenameSection(val sectionID: String, val name: String) : SidebarAction
    data class DeleteSection(val sectionID: String) : SidebarAction
    data class AssignToSection(val sessionIDs: List<String>, val sectionID: String?) : SidebarAction
    data object PruneHiddenSessions : SidebarAction
}

private fun State.updatingPreferences(transform: (SidebarPreferences) -> SidebarPreferences): State =
    writingThrough(SidebarSharedKeys.preferences, sidebar.preferences, transform) { copy(sidebar = sidebar.copy(preferences = it)) }

private fun State.updatingSections(transform: (List<SidebarSection>) -> List<SidebarSection>): State =
    writingThrough(SidebarSharedKeys.sections, sidebar.sections, transform) { copy(sidebar = sidebar.copy(sections = it)) }

private fun State.updatingHiddenEntries(transform: (Map<String, SidebarHiddenEntry>) -> Map<String, SidebarHiddenEntry>): State =
    writingThrough(SidebarSharedKeys.hiddenEntries, sidebar.hiddenEntries, transform) { copy(sidebar = sidebar.copy(hiddenEntries = it)) }

private fun State.updatingManualOrder(transform: (Map<String, List<String>>) -> Map<String, List<String>>): State =
    writingThrough(SidebarSharedKeys.manualOrder, sidebar.manualOrder, transform) { copy(sidebar = sidebar.copy(manualOrder = it)) }

private fun State.updatingMultiServerManualOrder(transform: (List<String>) -> List<String>): State =
    writingThrough(SidebarSharedKeys.multiServerManualOrder, sidebar.multiServerManualOrder, transform) {
        copy(sidebar = sidebar.copy(multiServerManualOrder = it))
    }

private fun State.prompting(prompt: SidebarPrompt?): State =
    if (sidebar.prompt == prompt) this else copy(sidebar = sidebar.copy(prompt = prompt))

val State.effectiveHiddenEntries: Map<String, SidebarHiddenEntry>
    get() {
        if (hiddenSessionKeys.isEmpty() && sidebar.hiddenEntries.isEmpty()) return emptyMap()
        val prefix = "${server.persistenceID}|"
        val result = HashMap<String, SidebarHiddenEntry>()
        for (key in hiddenSessionKeys) if (key.startsWith(prefix)) result[key.removePrefix(prefix)] = SidebarHiddenEntry.Forever
        for ((key, entry) in sidebar.hiddenEntries) if (key.startsWith(prefix)) result[key.removePrefix(prefix)] = entry
        return result
    }

/** The `"$serverID|$sessionID"` key a drawer row key names, this server's or another's. */
private fun State.sectionKey(rowKey: String): String {
    val (serverID, sessionID) = ServerSessionKey.parseRowKey(server.persistenceID, rowKey)
    return ServerSessionKey.encode(serverID, sessionID)
}

fun State.sidebarSectionID(sessionID: String): String? {
    val key = sectionKey(sessionID)
    return sidebar.sections.firstOrNull { key in it.sessionKeys }?.id
}

/** The earliest deadline hiding anything on the servers the drawer shows. */
private val State.nextHiddenExpiry: Instant?
    get() {
        if (sidebar.hiddenEntries.isEmpty()) return null
        val prefixes = (otherServers.keys + server.persistenceID).map { "$it|" }
        var earliest: Instant? = null
        for ((key, entry) in sidebar.hiddenEntries) {
            if (entry !is SidebarHiddenEntry.Until) continue
            if (prefixes.none { key.startsWith(it) }) continue
            if (earliest == null || entry.deadline < earliest) earliest = entry.deadline
        }
        return earliest
    }

internal fun State.clearingHiddenSession(sessionID: String): State {
    if (hiddenSessionKeys.isEmpty() && sidebar.hiddenEntries.isEmpty()) return this
    val key = sectionKey(sessionID)
    var s = this
    if (key in hiddenSessionKeys) s = s.updatingHiddenSessionKeys { it - key }
    if (key in sidebar.hiddenEntries) s = s.updatingHiddenEntries { it - key }
    return s
}

internal fun State.purgingSidebarRecords(sessionID: String): State {
    val serverID = server.persistenceID
    val key = sessionKey(sessionID)
    var s = clearingHiddenSession(sessionID)
    if (sidebar.prompt?.sessionIDs?.contains(sessionID) == true) s = s.prompting(null)
    if (sidebar.sections.any { key in it.sessionKeys }) s = s.updatingSections { assigning(it, setOf(key), null) }
    if (sidebar.manualOrder[serverID]?.contains(sessionID) == true) {
        s = s.updatingManualOrder { map ->
            val next = map[serverID].orEmpty() - sessionID
            if (next.isEmpty()) map - serverID else map + (serverID to next)
        }
    }
    return s
}

private fun assigning(sections: List<SidebarSection>, keys: Set<String>, sectionID: String?): List<SidebarSection> =
    sections.map { section ->
        if (section.id == sectionID) section.copy(sessionKeys = (section.sessionKeys + keys).distinct())
        else section.copy(sessionKeys = section.sessionKeys.filterNot { it in keys })
    }

/** Wakes hidden sessions after whatever changed their list, status or deadlines, and keeps one timer on the next deadline. */
internal fun wakingHiddenSessions(parent: Reducer<State, Action>): Reducer<State, Action> = Reducer { before, action ->
    val reduced = parent.reduce(before, action)
    val after = reduced.state
    if (before.sidebar.hiddenEntries.isEmpty() && after.sidebar.hiddenEntries.isEmpty()) return@Reducer reduced
    val rechecks = when (action) {
        Action.Task, Action.SceneBecameActive -> true
        is Action.SessionDrawerArrived -> action.isOpen
        is Action.Sidebar -> action.action == SidebarAction.PruneHiddenSessions
        else -> false
    }
    if (!rechecks &&
        before.sidebar.hiddenEntries === after.sidebar.hiddenEntries &&
        before.sessions === after.sessions &&
        before.attentionSessionIDs === after.attentionSessionIDs &&
        before.activeSessionIDs === after.activeSessionIDs &&
        before.runningJobs === after.runningJobs &&
        before.otherServers === after.otherServers
    ) {
        return@Reducer reduced
    }
    val (s, woken) = after.pruningHiddenSessions()
    val effects = mutableListOf(reduced.effect)
    if (woken.isNotEmpty()) effects += Effect.cancel(woken)
    val deadline = s.nextHiddenExpiry
    if (rechecks || deadline != before.nextHiddenExpiry) effects += scheduleHiddenExpiry(deadline)
    Reduced(s, Effect.merge(effects))
}

/** Unhides what expired or was replied to on every server, cancelling each woken session's view receipt. */
private fun State.pruningHiddenSessions(): Pair<State, List<Any>> {
    if (sidebar.hiddenEntries.isEmpty()) return this to emptyList()
    val now = dependency(DateClient).now()
    val current = SidebarHideRules.expiredOrReplied(
        serverID = server.persistenceID,
        entries = sidebar.hiddenEntries,
        sessions = sessions,
        status = statusSnapshot(),
        selectedSessionID = sessionDetail?.session?.id,
        now = now,
    )
    val others = otherServers.values.map { other ->
        other to SidebarHideRules.expiredOrReplied(
            serverID = other.server.persistenceID,
            entries = sidebar.hiddenEntries,
            sessions = other.snapshot.sessions,
            status = otherServerStatusSnapshot(other, now),
            selectedSessionID = null,
            now = now,
        )
    }
    val unhide = current.unhideKeys + others.flatMap { it.second.unhideKeys }
    if (unhide.isEmpty()) return this to emptyList()
    val gone = unhide.toSet()
    var s = updatingHiddenEntries { it - gone }
    if (gone.any { it in hiddenSessionKeys }) s = s.updatingHiddenSessionKeys { it - gone }
    val woken = mutableListOf<Any>()
    for (id in current.markUnreadIDs) {
        woken += HomeFeature.CancelID.ViewReceipt(id)
        val session = s.sessions.firstOrNull { it.id == id } ?: continue
        s = s.markingUnreadLocally(session)
    }
    for ((other, result) in others) {
        val serverID = other.server.persistenceID
        for (id in result.markUnreadIDs) {
            woken += HomeFeature.CancelID.OtherServerViewReceipt(serverID, id)
            val session = s.otherServers[serverID]?.snapshot?.sessions?.firstOrNull { it.id == id } ?: continue
            s = s.markingOtherServerUnread(serverID, session)
        }
    }
    return s.reconcilingCatchUp() to woken
}

private fun scheduleHiddenExpiry(deadline: Instant?): Effect<Action> {
    if (deadline == null) return Effect.cancel(HomeFeature.CancelID.SidebarHideExpiry)
    val delay = (deadline.toEpochMilli() - dependency(DateClient).now().toEpochMilli()).coerceAtLeast(1L)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        clock.sleep(delay.milliseconds)
        send(Action.Sidebar(SidebarAction.PruneHiddenSessions))
    }.cancellable(HomeFeature.CancelID.SidebarHideExpiry, cancelInFlight = true)
}

internal fun HomeFeature.reduceSidebar(state: State, action: SidebarAction): HomeReduced {
    val haptics = dependency(HapticsClient)
    return when (action) {
        is SidebarAction.SetSort -> {
            if (state.sidebar.preferences.sort == action.sort) return Reduced(state)
            haptics.play(Haptic.selection)
            Reduced(state.updatingPreferences { it.copy(sort = action.sort) })
        }

        is SidebarAction.ShowPrompt -> {
            val prompt = action.prompt
            val adopted = prompt.sessionIDs.fold(state) { s, id -> s.adoptingSearchResult(id) }
            val shown = if (prompt is SidebarPrompt.PickSection && state.sidebar.sections.isEmpty()) {
                SidebarPrompt.CreateSection(prompt.sessionIDs)
            } else {
                prompt
            }
            Reduced(adopted.prompting(shown))
        }

        SidebarAction.DismissPrompt -> Reduced(state.prompting(null))

        is SidebarAction.Hide -> {
            val s = state.prompting(null)
            when (val target = action.target) {
                is SidebarHideTarget.Sessions -> {
                    val adopted = target.sessionIDs.fold(s) { next, id -> next.adoptingSearchResult(id) }
                    applyHide(adopted, target.sessionIDs, action.choice)
                }
                is SidebarHideTarget.Section -> {
                    val grouping = shared(SharedKeys.sessionListGrouping).value
                    val scoped = when (grouping) {
                        SessionListGrouping.Server -> target.sectionID == ServerSessionKey.serverSectionID(target.serverID)
                        SessionListGrouping.Project -> target.sectionID.startsWith(DrawerListModel.projectSectionID(target.serverID, ""))
                        else -> target.serverID == s.server.persistenceID
                    }
                    if (!scoped) return Reduced(s)
                    val allowed = SidebarProjection.hideable(s, target.sectionID, grouping).toSet()
                    val currentID = s.server.persistenceID
                    val wanted = target.sessionIDs.mapNotNull { id ->
                        val rowKey = if (ServerSessionKey.decode(id) != null) id else ServerSessionKey.rowKey(currentID, target.serverID, id)
                        if (rowKey in allowed) {
                            rowKey
                        } else {
                            // A flat section's Hide all lists bare IDs from every server it merges.
                            allowed.firstOrNull { ServerSessionKey.parseRowKey(currentID, it).second == id }
                        }
                    }
                    applyHide(s, wanted, action.choice)
                }
            }
        }

        is SidebarAction.Unhide -> Reduced(state.clearingHiddenSession(action.sessionID))

        is SidebarAction.MoveManualSession -> moveManualSession(state, action.sessionID, action.delta)

        is SidebarAction.CreateSection -> {
            var s = state.prompting(null)
            val name = action.name.trim()
            if (name.isEmpty()) return Reduced(s)
            haptics.play(Haptic.tap)
            for (rowKey in action.sessionIDs) {
                val (srvID, sesID) = ServerSessionKey.parseRowKey(s.server.persistenceID, rowKey)
                if (srvID != s.server.persistenceID) s = s.adoptingOtherServerSearchResult(srvID, sesID)
            }
            val keys = action.sessionIDs.mapTo(LinkedHashSet(), s::sectionKey)
            val created = SidebarSection(dependency(UuidClient).next().toString(), name, keys.toList())
            Reduced(s.updatingSections { assigning(it, keys, null) + created })
        }

        is SidebarAction.RenameSection -> {
            val s = state.prompting(null)
            val name = action.name.trim()
            val section = s.sidebar.sections.firstOrNull { it.id == action.sectionID }
            if (section == null || name.isEmpty() || section.name == name) return Reduced(s)
            haptics.play(Haptic.tap)
            Reduced(s.updatingSections { sections -> sections.map { if (it.id == action.sectionID) it.copy(name = name) else it } })
        }

        is SidebarAction.DeleteSection -> {
            if (state.sidebar.sections.none { it.id == action.sectionID }) return Reduced(state)
            haptics.play(Haptic.tap)
            val collapsed = shared(SharedKeys.sessionListCollapsedSections)
            val foldID = SidebarSectionID.user(action.sectionID)
            if (foldID in collapsed.value) collapsed.update { it - foldID }
            Reduced(state.updatingSections { sections -> sections.filterNot { it.id == action.sectionID } })
        }

        is SidebarAction.AssignToSection -> {
            val s = state.prompting(null)
            if (action.sectionID != null && s.sidebar.sections.none { it.id == action.sectionID }) return Reduced(s)
            if (action.sessionIDs.all { s.sidebarSectionID(it) == action.sectionID }) return Reduced(s)
            haptics.play(Haptic.selection)
            val keys = action.sessionIDs.mapTo(LinkedHashSet(), s::sectionKey)
            Reduced(s.updatingSections { assigning(it, keys, action.sectionID) })
        }

        SidebarAction.PruneHiddenSessions -> Reduced(state)
    }
}

internal fun setManualGrouping(state: State, grouping: SessionListGrouping): HomeReduced {
    if (grouping !in SidebarSort.Manual.groupings || grouping == state.sidebar.preferences.manualGrouping) return Reduced(state)
    dependency(HapticsClient).play(Haptic.selection)
    return Reduced(state.updatingPreferences { it.copy(manualGrouping = grouping) })
}

private fun moveManualSession(state: State, sessionID: String, delta: Int): HomeReduced {
    if (state.search.isNotEmpty() || state.sidebar.preferences.sort != SidebarSort.Manual) return Reduced(state)
    if (state.isMultiServerList()) return moveMultiServerManualSession(state, sessionID, delta)
    val siblings = SidebarProjection.manualSiblings(state, sessionID)
    val sectionID = state.sidebarSectionID(sessionID)
    val serverID = state.server.persistenceID
    val moved = if (sectionID != null) {
        val section = state.sidebar.sections.first { it.id == sectionID }
        val keys = SidebarProjection.moved(section.sessionKeys, siblings.map(state::sessionKey), state.sessionKey(sessionID), delta)
            ?: return Reduced(state)
        state.updatingSections { sections -> sections.map { if (it.id == sectionID) it.copy(sessionKeys = keys) else it } }
    } else {
        val order = SidebarProjection.moved(state.sidebar.manualOrder[serverID].orEmpty(), siblings, sessionID, delta)
            ?: return Reduced(state)
        state.updatingManualOrder { it + (serverID to order) }
    }
    dependency(HapticsClient).play(Haptic.selection)
    return Reduced(moved)
}

/** One shared manual order across every shown server's rows. */
private fun moveMultiServerManualSession(state: State, rowKey: String, delta: Int): HomeReduced {
    val key = state.sectionKey(rowKey)
    val siblings = SidebarProjection.manualSiblings(state, rowKey).map(state::sectionKey)
    val sectionID = state.sidebarSectionID(rowKey)
    val moved = if (sectionID != null) {
        val section = state.sidebar.sections.first { it.id == sectionID }
        val keys = SidebarProjection.moved(section.sessionKeys, siblings, key, delta) ?: return Reduced(state)
        state.updatingSections { sections -> sections.map { if (it.id == sectionID) it.copy(sessionKeys = keys) else it } }
    } else {
        val order = SidebarProjection.moved(state.sidebar.multiServerManualOrder, siblings, key, delta) ?: return Reduced(state)
        state.updatingMultiServerManualOrder { order }
    }
    dependency(HapticsClient).play(Haptic.selection)
    return Reduced(moved)
}

private fun HomeFeature.applyHide(state: State, sessionIDs: List<String>, choice: SidebarHideChoice): HomeReduced {
    if (sessionIDs.isEmpty()) return Reduced(state)
    val now = dependency(DateClient).now()
    val archiving = state.inboxSidebarStatus.archivedIDs
    // Row keys may be bare IDs for this server or full "server|session" keys from another one.
    val targets = sessionIDs.map { ServerSessionKey.parseRowKey(state.server.persistenceID, it) }
    val currentIDs = targets.filter { it.first == state.server.persistenceID }.mapTo(HashSet()) { it.second }
    val currentSessions = state.sessions.filter {
        it.id in currentIDs && it.parentID == null && !it.isArchived && it.id !in archiving
    }
    var working = state
    val otherSessions = LinkedHashMap<String, List<OpenCodeSession>>()
    for ((serverID, wanted) in targets.filter { it.first != state.server.persistenceID }.groupBy({ it.first }, { it.second })) {
        for (sesID in wanted) working = working.adoptingOtherServerSearchResult(serverID, sesID)
        val other = working.otherServers[serverID] ?: continue
        val ids = wanted.toSet()
        val excluded = other.recentlyDeletedIDs + other.archivedIDs
        val eligible = other.snapshot.sessions.filter {
            it.id in ids && it.parentID == null && !it.isArchived && it.id !in excluded
        }
        if (eligible.isNotEmpty()) otherSessions[serverID] = eligible
    }
    if (currentSessions.isEmpty() && otherSessions.isEmpty()) return Reduced(state)
    val deadline = choice.duration?.let { now.plusMillis(it.inWholeMilliseconds) }
    fun entryFor(session: OpenCodeSession) = when {
        deadline != null -> SidebarHiddenEntry.Until(deadline)
        choice == SidebarHideChoice.UntilReply -> SidebarHiddenEntry.UntilReply(SidebarHideRules.activityMilliseconds(session))
        else -> SidebarHiddenEntry.Forever
    }
    val updates = LinkedHashMap<String, SidebarHiddenEntry>()
    for (session in currentSessions) updates[state.sessionKey(session.id)] = entryFor(session)
    for ((serverID, list) in otherSessions) {
        for (session in list) updates[ServerSessionKey.encode(serverID, session.id)] = entryFor(session)
    }
    dependency(HapticsClient).play(Haptic.tap)
    var s = working.updatingHiddenEntries { it + updates }
    if (updates.keys.any { it in s.hiddenSessionKeys }) s = s.updatingHiddenSessionKeys { it - updates.keys }
    if (choice != SidebarHideChoice.UntilReply) return Reduced(s)
    val effects = mutableListOf<Effect<Action>>()
    for ((serverID, list) in otherSessions) {
        val server = s.otherServers[serverID]?.server ?: continue
        for (session in list) {
            s = s.markingOtherServerRead(serverID, session, now)
            effects += acknowledgeOtherServerView(server, session)
        }
    }
    if (currentSessions.isEmpty()) return Reduced(s, Effect.merge(effects))
    val reduced = markReadTogether(s, currentSessions)
    return Reduced(reduced.state, Effect.merge(listOf(reduced.effect) + effects))
}
