package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.log.logSummary
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.feature.drawer.HomeFeature.Action
import ai.opencode.feature.drawer.HomeFeature.CancelID
import ai.opencode.feature.drawer.HomeFeature.State
import ai.opencode.server.ConnectionRoute
import ai.opencode.server.EventStreamOverflow
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeLiveContentEvent
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.OpenCodeAttention
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.SessionActivity
import ai.opencode.server.model.keepingFirstPrompts
import ai.opencode.server.retry.NetworkPathClient
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RetryPolicy
import ai.opencode.server.retry.RetrySchedule
import ai.opencode.server.retry.RetryVerdict
import ai.opencode.server.retry.withRetryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.time.Duration as JavaDuration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/*
 * Live sync for every other saved server shown in the merged session list: its own event stream,
 * REST snapshot, attention and ancestry reads, and the per-server session operations.
 */

private fun HomeFeature.hasOtherServers(state: State): Boolean {
    if (state.otherServers.isNotEmpty()) return true
    val currentID = state.server.persistenceID
    return shared(ServerSharedKeys.savedServers).value.any { it.persistenceID != currentID }
}

private fun otherServerCancelIDs(serverID: String): List<Any> = listOf(
    CancelID.OtherServerEvents(serverID),
    CancelID.OtherServerRefresh(serverID),
    CancelID.OtherServerAttention(serverID),
    CancelID.OtherServerAncestry(serverID),
    CancelID.OtherServerSearch(serverID),
    CancelID.OtherServerArchived(serverID),
    CancelID.OtherServerArchivedSearch(serverID),
    CancelID.OtherServerSnapshotRetry(serverID),
)

internal fun HomeFeature.State.updatingOtherServer(
    serverID: String,
    transform: (OtherServerState) -> OtherServerState,
): HomeFeature.State {
    val entry = otherServers[serverID] ?: return this
    val next = transform(entry)
    if (next == entry) return this
    return copy(otherServers = otherServers + (serverID to next))
}

internal fun HomeFeature.State.isMultiServerList(): Boolean =
    otherServers.isNotEmpty() || shared(ServerSharedKeys.savedServers).value.any { it.persistenceID != server.persistenceID }

internal fun HomeFeature.State.adoptingOtherServerSearchResult(serverID: String, sessionID: String): HomeFeature.State {
    val entry = otherServers[serverID] ?: return this
    val alreadyListed = entry.snapshot.sessions.any { it.id == sessionID }
    val match = if (alreadyListed) null else entry.searchMatches.firstOrNull { it.id == sessionID }
    if (alreadyListed && sessionID in entry.adoptedIDs) return this
    if (!alreadyListed && match == null) return this
    val nextSessions = if (match != null) entry.snapshot.sessions + match else entry.snapshot.sessions
    val updated = entry.copy(
        snapshot = entry.snapshot.copy(sessions = nextSessions),
        adoptedIDs = entry.adoptedIDs + sessionID,
    )
    return copy(otherServers = otherServers + (serverID to updated))
}

internal fun HomeFeature.State.persistingOtherServerSnapshot(serverID: String): HomeFeature.State {
    val entry = otherServers[serverID] ?: return this
    val cached = entry.toCachedHomeSnapshot()
    val snapshots = shared(ServerSharedKeys.cachedHomeSnapshots)
    if (snapshots.value[serverID] == cached) return this
    snapshots.update { it + (serverID to cached) }
    return this
}

internal fun HomeFeature.State.resolveRowKey(rowKey: String): Pair<OpenCodeServer, OpenCodeSession>? {
    val currentID = server.persistenceID
    val (serverID, sessionID) = ServerSessionKey.parseRowKey(currentID, rowKey)
    if (serverID == currentID) {
        val session = sessions.firstOrNull { it.id == sessionID }
            ?: inboxSidebarStatus.archived.firstOrNull { it.id == sessionID }
            ?: inboxSidebarStatus.archivedMatches?.firstOrNull { it.id == sessionID }
        return session?.let { server to it }
    }
    val other = otherServers[serverID] ?: return null
    val session = other.snapshot.sessions.firstOrNull { it.id == sessionID }
        ?: other.searchMatches.firstOrNull { it.id == sessionID }
        ?: other.archived.firstOrNull { it.id == sessionID }
        ?: other.archivedSearchMatches.firstOrNull { it.id == sessionID }
    return session?.let { other.server to it }
}

internal fun HomeFeature.State.otherServerStatusSnapshot(
    other: OtherServerState,
    now: Instant = dependency(HomeSnapshotDate).now(),
): HomeFeature.State.StatusSnapshot {
    val live = other.status == OtherServerConnectionStatus.Connected ||
        other.isEventStreamLive ||
        (other.capturedAt != null && JavaDuration.between(other.capturedAt, now).toMillis() < HomeFeature.lastKnownActivityLifetime.inWholeMilliseconds)
    return HomeFeature.State.StatusSnapshot(
        serverID = other.server.persistenceID,
        visibility = if (live) HomeFeature.State.StatusVisibility.Live else HomeFeature.State.StatusVisibility.Cached,
        busy = SessionActivity.ancestors(other.snapshot.activeSessionIDs, other.activeSessionParents),
        attention = other.attentionSessionIDs,
        mutedKeys = mutedSessionKeys,
        manuallyUnreadKeys = manuallyUnreadSessionKeys,
        readDates = sessionReadDates,
    )
}

internal fun HomeFeature.State.purgingOtherServerSession(serverID: String, sessionID: String): HomeFeature.State {
    val key = ServerSessionKey.encode(serverID, sessionID)
    var s = this
    otherServers[serverID]?.let { entry ->
        val parents = entry.activeSessionParents - sessionID
        val snapshotParents = entry.snapshot.activeSessionParents?.let { if (sessionID in it) it - sessionID else it }
        val next = entry.copy(
            snapshot = entry.snapshot.copy(
                sessions = entry.snapshot.sessions.filterNot { it.id == sessionID },
                activeSessionIDs = entry.snapshot.activeSessionIDs - sessionID,
                activeSessionParents = snapshotParents,
            ),
            searchMatches = entry.searchMatches.filterNot { it.id == sessionID },
            archived = entry.archived.filterNot { it.id == sessionID },
            archivedSearchMatches = entry.archivedSearchMatches.filterNot { it.id == sessionID },
            attentionSessionIDs = entry.attentionSessionIDs - sessionID,
            questionSessionIDs = entry.questionSessionIDs - sessionID,
            activeSessionParents = parents,
            runChangesDuringRefresh = entry.runChangesDuringRefresh - sessionID,
            locallyViewedMilliseconds = entry.locallyViewedMilliseconds - sessionID,
            archivedIDs = entry.archivedIDs - sessionID,
            unarchivingIDs = entry.unarchivingIDs - sessionID,
            adoptedIDs = entry.adoptedIDs - sessionID,
        )
        s = s.copy(otherServers = s.otherServers + (serverID to next))
    }
    s = s.updatingPinnedSessionKeys { keys -> keys.filterNot { it == key } }
        .updatingSessionReadDates { it - key }
        .updatingManuallyUnreadSessionKeys { it - key }
        .updatingMutedSessionKeys { it - key }
        .updatingHiddenSessionKeys { it - key }
    if (s.sessionSeenWatermarks[key] != null) s = s.updatingSessionSeenWatermarks { it.removing(key) }
    if (key in s.sidebar.hiddenEntries) {
        s = s.writingThrough(SidebarSharedKeys.hiddenEntries, s.sidebar.hiddenEntries, { entries -> entries - key }) {
            copy(sidebar = sidebar.copy(hiddenEntries = it))
        }
    }
    if (s.sidebar.sections.any { key in it.sessionKeys }) {
        s = s.writingThrough(
            SidebarSharedKeys.sections,
            s.sidebar.sections,
            { sections -> sections.map { section -> if (key in section.sessionKeys) section.copy(sessionKeys = section.sessionKeys.filterNot { it == key }) else section } },
        ) { copy(sidebar = sidebar.copy(sections = it)) }
    }
    if (s.sidebar.manualOrder[serverID]?.contains(sessionID) == true) {
        s = s.writingThrough(SidebarSharedKeys.manualOrder, s.sidebar.manualOrder, { order ->
            val rest = order[serverID].orEmpty() - sessionID
            if (rest.isEmpty()) order - serverID else order + (serverID to rest)
        }) { copy(sidebar = sidebar.copy(manualOrder = it)) }
    }
    if (key in s.sidebar.multiServerManualOrder) {
        s = s.writingThrough(
            SidebarSharedKeys.multiServerManualOrder,
            s.sidebar.multiServerManualOrder,
            { order -> order.filterNot { it == key } },
        ) { copy(sidebar = sidebar.copy(multiServerManualOrder = it)) }
    }
    return s.persistingOtherServerSnapshot(serverID)
}

internal fun HomeFeature.acknowledgeOtherServerView(server: OpenCodeServer, session: OpenCodeSession): Effect<Action> {
    val idle = session.idleMilliseconds ?: return Effect.none()
    val client = dependency(OpenCodeClient)
    val serverID = server.persistenceID
    return Effect.run<Action> { send ->
        try {
            client.viewSession(server, session.id, idle)
            send(Action.OtherServer(OtherServerAction.ViewAcknowledged(serverID, session.id, idle)))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // Keep the server unread state until an acknowledgment succeeds.
        }
    }.cancellable(CancelID.OtherServerViewReceipt(serverID, session.id), cancelInFlight = true)
}

// region Lifecycle

internal fun HomeFeature.syncOtherServers(state: State, forceRefresh: Boolean = false): HomeReduced {
    if (!hasOtherServers(state)) return Reduced(state)
    val savedServers = shared(ServerSharedKeys.savedServers).value
    val hidden = shared(SharedKeys.sessionListHiddenServerIDs).value
    val cached = shared(ServerSharedKeys.cachedHomeSnapshots).value
    val currentID = state.server.persistenceID
    val wanted = savedServers.filter { it.persistenceID != currentID && it.persistenceID !in hidden }
    val wantedIDs = wanted.mapTo(HashSet()) { it.persistenceID }
    var s = state
    val effects = mutableListOf<Effect<Action>>()
    val dropped = state.otherServers.keys.filter { it !in wantedIDs }
    if (dropped.isNotEmpty()) {
        s = s.copy(otherServers = s.otherServers - dropped.toSet())
        effects += Effect.cancel(dropped.flatMap(::otherServerCancelIDs))
    }
    var entries = s.otherServers
    for (srv in wanted) {
        val id = srv.persistenceID
        val existing = entries[id]
        if (existing == null) {
            entries = entries + (id to OtherServerState.fromCache(srv, cached[id], s.serverReachability[id]))
        } else if (existing.server != srv) {
            entries = entries + (id to existing.copy(server = srv))
        }
    }
    if (entries !== s.otherServers) s = s.copy(otherServers = entries)
    if (!state.connection.isInBackground && state.connection.isStreaming) {
        var updated = s.otherServers
        for (srv in wanted) {
            val id = srv.persistenceID
            var entry = updated[id] ?: continue
            var changed = false
            if (!entry.isStreaming && entry.status != OtherServerConnectionStatus.SignInFailed) {
                entry = entry.copy(isStreaming = true)
                changed = true
                effects += otherServerEventStream(srv)
            }
            if (forceRefresh || (!entry.hasConnected && entry.capturedAt == null)) {
                effects += refreshOtherServerSnapshot(srv)
            }
            if (changed) updated = updated + (id to entry)
        }
        if (updated !== s.otherServers) s = s.copy(otherServers = updated)
    }
    return Reduced(s, Effect.merge(effects))
}

internal fun HomeFeature.stopOtherServersForBackground(state: State): HomeReduced {
    if (!hasOtherServers(state) || state.otherServers.isEmpty()) return Reduced(state)
    val entries = state.otherServers.mapValues { (_, entry) ->
        if (entry.isStreaming || entry.isEventStreamLive) entry.copy(isStreaming = false, isEventStreamLive = false) else entry
    }
    val next = if (entries == state.otherServers) state else state.copy(otherServers = entries)
    return Reduced(next, Effect.cancel(state.otherServers.keys.flatMap(::otherServerCancelIDs)))
}

internal fun HomeFeature.rerouteOtherServers(state: State): HomeReduced {
    if (!hasOtherServers(state)) return Reduced(state)
    if (state.connection.isInBackground) return stopOtherServersForBackground(state)
    if (!state.connection.isStreaming || state.otherServers.isEmpty()) return Reduced(state)
    val link = dependency(ServerLinkClient)
    val effects = mutableListOf<Effect<Action>>()
    var entries = state.otherServers
    for ((id, entry) in state.otherServers) {
        if (entry.status == OtherServerConnectionStatus.SignInFailed) continue
        link.invalidate(entry.server, null)
        entries = entries + (id to entry.copy(isEventStreamLive = false, isStreaming = true))
        effects += otherServerEventStream(entry.server)
        effects += refreshOtherServerSnapshot(entry.server)
    }
    if (effects.isEmpty()) return Reduced(state)
    return Reduced(state.copy(otherServers = entries), Effect.merge(effects))
}

internal fun HomeFeature.searchOtherServers(state: State, query: String): HomeReduced {
    if (!hasOtherServers(state) || state.otherServers.isEmpty()) return Reduced(state)
    val trimmed = query.trim()
    var entries = state.otherServers
    val effects = mutableListOf<Effect<Action>>()
    for ((id, entry) in state.otherServers) {
        if (trimmed.isEmpty()) {
            if (entry.searchQuery.isNotEmpty() || entry.searchMatches.isNotEmpty() || entry.archivedSearchMatches.isNotEmpty()) {
                entries = entries + (id to entry.copy(searchQuery = "", searchMatches = emptyList(), archivedSearchMatches = emptyList()))
                effects += Effect.cancel(CancelID.OtherServerSearch(id))
                effects += Effect.cancel(CancelID.OtherServerArchivedSearch(id))
            }
        } else if (entry.searchQuery != trimmed) {
            entries = entries + (id to entry.copy(searchQuery = trimmed, searchMatches = emptyList(), archivedSearchMatches = emptyList()))
            effects += otherServerSearchEffect(entry.server, trimmed)
        }
    }
    if (entries == state.otherServers && effects.isEmpty()) return Reduced(state)
    return Reduced(state.copy(otherServers = entries), Effect.merge(effects))
}

internal fun HomeFeature.loadOtherServersArchived(state: State): HomeReduced {
    if (!hasOtherServers(state) || state.otherServers.isEmpty()) return Reduced(state)
    val effects = state.otherServers.map { (_, entry) -> otherServerArchivedEffect(entry.server) }
    return Reduced(state, Effect.merge(effects))
}

internal fun HomeFeature.searchOtherServersArchived(state: State, query: String): HomeReduced {
    if (!hasOtherServers(state) || state.otherServers.isEmpty()) return Reduced(state)
    val trimmed = query.trim()
    var entries = state.otherServers
    val effects = mutableListOf<Effect<Action>>()
    for ((id, entry) in state.otherServers) {
        if (trimmed.isEmpty()) {
            if (entry.archivedSearchMatches.isNotEmpty()) {
                entries = entries + (id to entry.copy(archivedSearchMatches = emptyList()))
            }
            effects += Effect.cancel(CancelID.OtherServerArchivedSearch(id))
        } else if (entry.archived.isNotEmpty()) {
            entries = entries + (id to entry.copy(archivedSearchMatches = emptyList()))
            effects += otherServerArchivedSearchEffect(entry.server, trimmed)
        }
    }
    if (entries == state.otherServers && effects.isEmpty()) return Reduced(state)
    return Reduced(state.copy(otherServers = entries), Effect.merge(effects))
}

internal fun HomeFeature.setOtherServerShown(state: State, serverID: String, on: Boolean): HomeReduced {
    val hidden = shared(SharedKeys.sessionListHiddenServerIDs)
    val next = if (on) hidden.value - serverID else hidden.value + serverID
    if (next != hidden.value) {
        hidden.set(next)
        dependency(HapticsClient).play(Haptic.selection)
    }
    return syncOtherServers(state)
}

// endregion

// region Reducer

internal fun HomeFeature.reduceOtherServer(state: State, action: OtherServerAction): HomeReduced = when (action) {
    OtherServerAction.SyncServers -> syncOtherServers(state)

    is OtherServerAction.RetryServer -> {
        val entry = state.otherServers[action.serverID] ?: return Reduced(state)
        val server = entry.server
        dependency(ServerLinkClient).invalidate(server, null)
        val next = entry.copy(
            status = OtherServerConnectionStatus.Connecting,
            isStreaming = true,
            isEventStreamLive = false,
        )
        val s = state.copy(
            otherServers = state.otherServers + (action.serverID to next),
            serverReachability = state.serverReachability - action.serverID,
        )
        Reduced(s, Effect.merge(otherServerEventStream(server), refreshOtherServerSnapshot(server)))
    }

    is OtherServerAction.Connected -> {
        val id = action.server.persistenceID
        val entry = state.otherServers[id] ?: return Reduced(state)
        val server = action.server.copy(name = entry.server.name ?: action.server.name)
        val next = entry.copy(
            server = server,
            status = OtherServerConnectionStatus.Connected,
            isEventStreamLive = true,
            hasConnected = true,
        )
        val s = state.copy(
            otherServers = state.otherServers + (id to next),
            serverReachability = state.serverReachability - id,
        )
        Reduced(s, Effect.merge(refreshOtherServerSnapshot(server), refreshOtherServerAttention(server, next)))
    }

    is OtherServerAction.ConnectionLost -> {
        val entry = state.otherServers[action.serverID] ?: return Reduced(state)
        Reduced(
            state.copy(
                otherServers = state.otherServers + (action.serverID to entry.copy(
                    isEventStreamLive = false,
                    status = OtherServerConnectionStatus.Offline,
                )),
                serverReachability = state.serverReachability + (action.serverID to ServerReachability.unreachable),
            ),
        )
    }

    is OtherServerAction.StreamFailed -> {
        val entry = state.otherServers[action.serverID] ?: return Reduced(state)
        val signInFailed = action.error.statusCode == HomeFeature.credentialsRejectedStatus
        val status = if (signInFailed) OtherServerConnectionStatus.SignInFailed else OtherServerConnectionStatus.Offline
        Reduced(
            state.copy(
                otherServers = state.otherServers + (action.serverID to entry.copy(
                    isEventStreamLive = false,
                    isStreaming = false,
                    status = status,
                )),
                serverReachability = state.serverReachability + (action.serverID to
                    if (signInFailed) ServerReachability.signInFailed else ServerReachability.unreachable),
            ),
        )
    }

    is OtherServerAction.SnapshotFailed -> {
        val entry = state.otherServers[action.serverID] ?: return Reduced(state)
        if (entry.isEventStreamLive) {
            val failures = entry.snapshotFailures + 1
            val delays = HomeFeature.snapshotRetryDelays
            val delay = delays[minOf(failures, delays.size) - 1]
            val clock = dependency(Clock)
            val id = action.serverID
            return Reduced(
                state.copy(otherServers = state.otherServers + (id to entry.copy(snapshotFailures = failures))),
                Effect.run<Action> { send ->
                    clock.sleep(delay.seconds)
                    send(Action.OtherServer(OtherServerAction.SnapshotRetryRequested(id)))
                }.cancellable(CancelID.OtherServerSnapshotRetry(id), cancelInFlight = true),
            )
        }
        val signInFailed = action.statusCode == HomeFeature.credentialsRejectedStatus
        val status = if (signInFailed) OtherServerConnectionStatus.SignInFailed else OtherServerConnectionStatus.Offline
        Reduced(
            state.copy(
                otherServers = state.otherServers + (action.serverID to entry.copy(status = status, snapshotFailures = 0)),
                serverReachability = state.serverReachability + (action.serverID to
                    if (signInFailed) ServerReachability.signInFailed else ServerReachability.unreachable),
            ),
            Effect.cancel(CancelID.OtherServerSnapshotRetry(action.serverID)),
        )
    }

    is OtherServerAction.SnapshotRetryRequested -> {
        val entry = state.otherServers[action.serverID] ?: return Reduced(state)
        if (state.connection.isInBackground || !entry.isEventStreamLive) return Reduced(state)
        Reduced(state, refreshOtherServerSnapshot(entry.server))
    }

    is OtherServerAction.SnapshotLoaded -> snapshotLoaded(state, action)

    is OtherServerAction.AttentionLoaded -> {
        val id = action.serverID
        val entry = state.otherServers[id] ?: return Reduced(state)
        val attention = action.attention
        if (entry.attentionSessionIDs == attention.all && entry.questionSessionIDs == attention.questions) return Reduced(state)
        val next = entry.copy(attentionSessionIDs = attention.all, questionSessionIDs = attention.questions)
        Reduced(state.copy(otherServers = state.otherServers + (id to next)).persistingOtherServerSnapshot(id))
    }

    is OtherServerAction.ActiveAncestryResolved -> {
        val id = action.serverID
        val entry = state.otherServers[id] ?: return Reduced(state)
        var parents = entry.activeSessionParents
        var added = false
        for ((childID, parentID) in action.parents) {
            if (parents[childID] == parentID) continue
            parents = parents + (childID to parentID)
            added = true
        }
        if (!added) return Reduced(state)
        if (parents.size > HomeFeature.parentLinkLimit) {
            parents = SessionActivity.ancestry(entry.snapshot.activeSessionIDs, parents)
        }
        val next = entry.copy(
            activeSessionParents = parents,
            snapshot = entry.snapshot.copy(activeSessionParents = parents.ifEmpty { null }),
        )
        Reduced(state.copy(otherServers = state.otherServers + (id to next)).persistingOtherServerSnapshot(id))
    }

    is OtherServerAction.Event -> reduceOtherServerEvent(state, action.serverID, action.event)

    is OtherServerAction.ViewAcknowledged -> {
        val id = action.serverID
        val entry = state.otherServers[id] ?: return Reduced(state)
        val viewed = maxOf(entry.locallyViewedMilliseconds[action.sessionID] ?: 0, action.idle)
        val next = entry.copy(
            snapshot = entry.snapshot.copy(sessions = entry.snapshot.sessions.map { session ->
                if (session.id != action.sessionID) return@map session
                val latest = maxOf(session.viewedMilliseconds ?: 0, action.idle)
                if (session.viewedMilliseconds == latest) session else session.copy(viewedMilliseconds = latest)
            }),
            locallyViewedMilliseconds = entry.locallyViewedMilliseconds + (action.sessionID to viewed),
        )
        var s = state.copy(otherServers = state.otherServers + (id to next))
        val key = ServerSessionKey.encode(id, action.sessionID)
        if (key in s.manuallyUnreadSessionKeys) s = s.updatingManuallyUnreadSessionKeys { it - key }
        Reduced(s.persistingOtherServerSnapshot(id))
    }

    is OtherServerAction.SearchLoaded -> {
        val id = action.serverID
        val entry = state.otherServers[id] ?: return Reduced(state)
        val results = action.results.filterNot { it.id in entry.recentlyDeletedIDs }
        if (entry.searchMatches == results) return Reduced(state)
        Reduced(state.copy(otherServers = state.otherServers + (id to entry.copy(searchMatches = results))))
    }

    is OtherServerAction.ArchivedLoaded -> {
        val id = action.serverID
        val entry = state.otherServers[id] ?: return Reduced(state)
        val sessions = action.sessions.filterNot { it.id in entry.recentlyDeletedIDs }
        if (entry.archived == sessions) return Reduced(state)
        Reduced(state.copy(otherServers = state.otherServers + (id to entry.copy(archived = sessions))))
    }

    is OtherServerAction.ArchivedSearchLoaded -> {
        val id = action.serverID
        val entry = state.otherServers[id] ?: return Reduced(state)
        val results = action.results.filterNot { it.id in entry.recentlyDeletedIDs }
        if (entry.archivedSearchMatches == results) return Reduced(state)
        Reduced(state.copy(otherServers = state.otherServers + (id to entry.copy(archivedSearchMatches = results))))
    }

    is OtherServerAction.ArchiveTapped -> archiveTapped(state, action)

    is OtherServerAction.ArchiveResponse -> archiveResponse(state, action)

    is OtherServerAction.UnarchiveTapped -> unarchiveTapped(state, action)

    is OtherServerAction.UnarchiveResponse -> unarchiveResponse(state, action)

    is OtherServerAction.DeleteResponse -> deleteResponse(state, action)

    is OtherServerAction.RenameResponse -> renameResponse(state, action)
}

private fun HomeFeature.snapshotLoaded(state: State, action: OtherServerAction.SnapshotLoaded): HomeReduced {
    val server = action.server
    val id = server.persistenceID
    if (id == state.server.persistenceID) return Reduced(state)
    if (shared(ServerSharedKeys.savedServers).value.none { it.persistenceID == id }) return Reduced(state)
    val entry = state.otherServers[id] ?: OtherServerState.fromCache(server, null, state.serverReachability[id])
    val incoming = action.snapshot
    val incomingSessionIDs = incoming.sessions.mapTo(HashSet()) { it.id }
    val recentlyDeleted = entry.recentlyDeletedIDs.filterTo(LinkedHashSet()) { it in incomingSessionIDs }
    val snapshotActive = LinkedHashSet(incoming.activeSessionIDs)
    for ((sessionID, isRunning) in entry.runChangesDuringRefresh) {
        if (isRunning) snapshotActive += sessionID else snapshotActive -= sessionID
    }
    snapshotActive.removeAll(recentlyDeleted)
    val locallyViewed = entry.locallyViewedMilliseconds.toMutableMap()
    val prefix = "$id|"
    val pinnedIDs = state.pinnedSessionKeys.mapNotNullTo(HashSet()) { key ->
        if (key.startsWith(prefix)) key.removePrefix(prefix) else null
    }
    val sectionIDs = HashSet<String>()
    for (section in state.sidebar.sections) {
        for (key in section.sessionKeys) if (key.startsWith(prefix)) sectionIDs += key.removePrefix(prefix)
    }
    val snapshotSessions = incoming.sessions.filter { it.id !in recentlyDeleted }.map { listed ->
        val local = locallyViewed[listed.id] ?: return@map listed
        if ((listed.viewedMilliseconds ?: -1) >= local) {
            locallyViewed -= listed.id
            listed
        } else {
            listed.copy(viewedMilliseconds = local)
        }
    }.keepingFirstPrompts(entry.snapshot.sessions)
    val carried = entry.snapshot.sessions.filter { existing ->
        existing.id !in incomingSessionIDs && existing.id !in recentlyDeleted &&
            (existing.id in pinnedIDs || existing.id in sectionIDs || existing.id in entry.adoptedIDs)
    }
    val sessions = snapshotSessions + carried
    val parents = entry.activeSessionParents + incoming.activeSessionParents.orEmpty()
    val snapshot = incoming.copy(
        sessions = sessions,
        activeSessionIDs = snapshotActive,
        activeSessionParents = parents.ifEmpty { null },
    )
    val now = dependency(HomeSnapshotDate).now()
    val next = entry.copy(
        snapshot = snapshot,
        capturedAt = now,
        activeSessionParents = parents,
        status = OtherServerConnectionStatus.Connected,
        hasConnected = true,
        runChangesDuringRefresh = emptyMap(),
        recentlyDeletedIDs = recentlyDeleted,
        locallyViewedMilliseconds = locallyViewed,
        snapshotFailures = 0,
    )
    var s = state.copy(
        otherServers = state.otherServers + (id to next),
        serverReachability = state.serverReachability - id,
    )
    if (id !in s.initializedInboxServerIDs) {
        s = s.updatingSessionReadDates { dates -> dates + sessions.associate { (prefix + it.id) to it.updatedAt } }
            .updatingInitializedInboxServerIDs { it + id }
    }
    s = s.persistingOtherServerSnapshot(id)
    return Reduced(
        s,
        Effect.merge(
            Effect.cancel(CancelID.OtherServerSnapshotRetry(id)),
            refreshOtherServerAttention(next.server, next),
            resolveOtherServerActiveAncestry(next),
        ),
    )
}

private fun HomeFeature.archiveTapped(state: State, action: OtherServerAction.ArchiveTapped): HomeReduced {
    val id = action.serverID
    val entry = state.otherServers[id] ?: return Reduced(state)
    if (action.sessionID in entry.archivedIDs) return Reduced(state)
    dependency(HapticsClient).play(Haptic.tap)
    val next = entry.copy(archivedIDs = entry.archivedIDs + action.sessionID)
    val s = state.copy(otherServers = state.otherServers + (id to next), deletionError = null)
    val client = dependency(OpenCodeClient)
    val server = entry.server
    val sessionID = action.sessionID
    val title = action.title
    val effect = Effect.run<Action> { send ->
        val error = try {
            client.archiveSession(server, sessionID)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: OpenCodeClientError) {
            failure
        }
        send(Action.OtherServer(OtherServerAction.ArchiveResponse(id, sessionID, title, error)))
    }.cancellable(CancelID.OtherServerArchive(id, sessionID), cancelInFlight = true)
    return Reduced(s, effect)
}

private fun HomeFeature.archiveResponse(state: State, action: OtherServerAction.ArchiveResponse): HomeReduced {
    val id = action.serverID
    val entry = state.otherServers[id] ?: return Reduced(state)
    val base = entry.copy(archivedIDs = entry.archivedIDs - action.sessionID)
    val error = action.error
    if (error == null) {
        val now = dependency(DateClient).now().toEpochMilli()
        val stamped = entry.snapshot.sessions.firstOrNull { it.id == action.sessionID }?.copy(archivedMilliseconds = now)
        val next = base.copy(
            snapshot = if (stamped != null) base.snapshot.copy(sessions = base.snapshot.sessions.map { if (it.id == stamped.id) stamped else it }) else base.snapshot,
            attentionSessionIDs = base.attentionSessionIDs - action.sessionID,
            questionSessionIDs = base.questionSessionIDs - action.sessionID,
            searchMatches = base.searchMatches.filterNot { it.id == action.sessionID },
            archived = if (stamped != null) listOf(stamped) + base.archived.filterNot { it.id == action.sessionID } else base.archived,
        )
        var s = state.copy(otherServers = state.otherServers + (id to next))
        val key = ServerSessionKey.encode(id, action.sessionID)
        if (key in s.manuallyUnreadSessionKeys) s = s.updatingManuallyUnreadSessionKeys { it - key }
        return Reduced(s.persistingOtherServerSnapshot(id))
    }
    AppLog.network.notice { "Other server archive failed: ${error.logSummary}" }
    val restored = state.copy(otherServers = state.otherServers + (id to base))
    return failingOtherServer(restored, DrawerFailure(DrawerFailure.Action.archive, action.title, error.message))
}

private fun HomeFeature.unarchiveTapped(state: State, action: OtherServerAction.UnarchiveTapped): HomeReduced {
    val id = action.serverID
    val entry = state.otherServers[id] ?: return Reduced(state)
    if (action.sessionID in entry.unarchivingIDs) return Reduced(state)
    dependency(HapticsClient).play(Haptic.tap)
    val next = entry.copy(unarchivingIDs = entry.unarchivingIDs + action.sessionID)
    val s = state.copy(otherServers = state.otherServers + (id to next), deletionError = null)
    val client = dependency(OpenCodeClient)
    val server = entry.server
    val sessionID = action.sessionID
    val title = action.title
    val effect = Effect.run<Action> { send ->
        val error = try {
            client.unarchiveSession(server, sessionID)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: OpenCodeClientError) {
            failure
        }
        send(Action.OtherServer(OtherServerAction.UnarchiveResponse(id, sessionID, title, error)))
    }.cancellable(CancelID.OtherServerUnarchive(id, sessionID), cancelInFlight = true)
    return Reduced(s, effect)
}

private fun HomeFeature.unarchiveResponse(state: State, action: OtherServerAction.UnarchiveResponse): HomeReduced {
    val id = action.serverID
    val entry = state.otherServers[id] ?: return Reduced(state)
    val base = entry.copy(unarchivingIDs = entry.unarchivingIDs - action.sessionID)
    val error = action.error
    if (error != null) {
        AppLog.network.notice { "Other server unarchive failed: ${error.logSummary}" }
        val restored = state.copy(otherServers = state.otherServers + (id to base))
        return failingOtherServer(restored, DrawerFailure(DrawerFailure.Action.unarchive, action.title, error.message))
    }
    val next = base.copy(
        archived = base.archived.filterNot { it.id == action.sessionID },
        archivedSearchMatches = base.archivedSearchMatches.filterNot { it.id == action.sessionID },
        snapshot = base.snapshot.copy(sessions = base.snapshot.sessions.map { session ->
            if (session.id == action.sessionID && session.isArchived) session.copy(archivedMilliseconds = null) else session
        }),
    )
    return Reduced(state.copy(otherServers = state.otherServers + (id to next)).persistingOtherServerSnapshot(id))
}

private fun HomeFeature.deleteResponse(state: State, action: OtherServerAction.DeleteResponse): HomeReduced {
    val id = action.serverID
    val entry = state.otherServers[id] ?: return Reduced(state)
    val error = action.error
    if (error == null) return Reduced(state.purgingOtherServerSession(id, action.session.id))
    AppLog.network.notice { "Other server delete failed: ${error.logSummary}" }
    val session = action.session
    val sessions = entry.snapshot.sessions.toMutableList()
    if (sessions.none { it.id == session.id }) {
        sessions.add(minOf(action.backupIndex.coerceAtLeast(0), sessions.size), session)
    }
    val restored = entry.copy(
        snapshot = entry.snapshot.copy(
            sessions = sessions,
            activeSessionIDs = if (action.wasActive) entry.snapshot.activeSessionIDs + session.id else entry.snapshot.activeSessionIDs,
        ),
        attentionSessionIDs = if (action.neededAttention) entry.attentionSessionIDs + session.id else entry.attentionSessionIDs,
        questionSessionIDs = if (action.neededAttention && action.waitedOnQuestion) entry.questionSessionIDs + session.id else entry.questionSessionIDs,
        recentlyDeletedIDs = entry.recentlyDeletedIDs - session.id,
    )
    val s = state.copy(otherServers = state.otherServers + (id to restored)).persistingOtherServerSnapshot(id)
    return failingOtherServer(s, DrawerFailure(DrawerFailure.Action.delete, session.title, error.message))
}

private fun HomeFeature.renameResponse(state: State, action: OtherServerAction.RenameResponse): HomeReduced {
    val id = action.serverID
    val entry = state.otherServers[id] ?: return Reduced(state)
    val error = action.error
    if (error != null) {
        AppLog.network.notice { "Other server rename failed: ${error.logSummary}" }
        val title = entry.snapshot.sessions.firstOrNull { it.id == action.sessionID }?.title
            ?: entry.searchMatches.firstOrNull { it.id == action.sessionID }?.title
            ?: action.title
        return failingOtherServer(state, DrawerFailure(DrawerFailure.Action.rename, title, error.message))
    }
    val title = action.title
    val next = entry.copy(
        snapshot = entry.snapshot.copy(sessions = entry.snapshot.sessions.map { if (it.id == action.sessionID) it.copy(serverTitle = title) else it }),
        searchMatches = entry.searchMatches.map { if (it.id == action.sessionID) it.copy(serverTitle = title) else it },
        archived = entry.archived.map { if (it.id == action.sessionID) it.copy(serverTitle = title) else it },
        archivedSearchMatches = entry.archivedSearchMatches.map { if (it.id == action.sessionID) it.copy(serverTitle = title) else it },
    )
    if (next == entry) return Reduced(state.persistingOtherServerSnapshot(id))
    return Reduced(state.copy(otherServers = state.otherServers + (id to next)).persistingOtherServerSnapshot(id))
}

private fun HomeFeature.failingOtherServer(state: State, failure: DrawerFailure): HomeReduced {
    dependency(HapticsClient).play(Haptic.error)
    val clock = dependency(Clock)
    return Reduced(
        state.copy(deletionError = failure.joining(state.deletionError)),
        Effect.run<Action> { send ->
            clock.sleep(5.seconds)
            send(Action.ClearDeletionError)
        }.cancellable(CancelID.DeletionError, cancelInFlight = true),
    )
}

// endregion

// region Events

private fun HomeFeature.reduceOtherServerEvent(state: State, serverID: String, event: OpenCodeServerEvent): HomeReduced {
    val entry = state.otherServers[serverID] ?: return Reduced(state)
    return when (event) {
        is OpenCodeServerEvent.SessionViewChanged -> {
            var changed = false
            val sessions = entry.snapshot.sessions.map { session ->
                if (session.id != event.sessionID) return@map session
                val latest = maxOf(session.viewedMilliseconds ?: 0, event.idle)
                if (session.viewedMilliseconds == latest) session else {
                    changed = true
                    session.copy(viewedMilliseconds = latest)
                }
            }
            var s = state
            if (changed) {
                s = s.copy(otherServers = s.otherServers + (serverID to entry.copy(snapshot = entry.snapshot.copy(sessions = sessions))))
            }
            val key = ServerSessionKey.encode(serverID, event.sessionID)
            if (key in s.manuallyUnreadSessionKeys) s = s.updatingManuallyUnreadSessionKeys { it - key }
            if (changed) s = s.persistingOtherServerSnapshot(serverID)
            Reduced(s)
        }

        OpenCodeServerEvent.Connected -> {
            val s = state.updatingOtherServer(serverID) { it.copy(runChangesDuringRefresh = emptyMap()) }
            Reduced(
                s,
                Effect.merge(
                    refreshOtherServerSnapshot(entry.server),
                    refreshOtherServerAttention(entry.server, entry.copy(runChangesDuringRefresh = emptyMap())),
                ),
            )
        }

        is OpenCodeServerEvent.ExecutionStarted -> {
            val sessionID = event.sessionID
            var updated = entry
            if (sessionID !in entry.snapshot.activeSessionIDs) {
                updated = updated.copy(snapshot = updated.snapshot.copy(activeSessionIDs = updated.snapshot.activeSessionIDs + sessionID))
            }
            if (updated.runChangesDuringRefresh[sessionID] != true) {
                updated = updated.copy(runChangesDuringRefresh = updated.runChangesDuringRefresh + (sessionID to true))
            }
            var s = state
            if (updated != entry) {
                s = state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID)
            }
            val effect = if (otherSessionIsAttributed(sessionID, updated)) Effect.none() else refreshOtherServerSnapshot(updated.server)
            Reduced(s, effect)
        }

        is OpenCodeServerEvent.ExecutionEnded -> {
            val sessionID = event.sessionID
            var updated = entry
            if (sessionID in entry.snapshot.activeSessionIDs) {
                updated = updated.copy(snapshot = updated.snapshot.copy(activeSessionIDs = entry.snapshot.activeSessionIDs - sessionID))
            }
            if (entry.snapshot.sessions.any { it.id == sessionID && it.busyMilliseconds != null }) {
                updated = updated.copy(
                    snapshot = updated.snapshot.copy(sessions = updated.snapshot.sessions.map {
                        if (it.id == sessionID && it.busyMilliseconds != null) it.copy(busyMilliseconds = null) else it
                    }),
                )
            }
            updated = updated.copy(runChangesDuringRefresh = updated.runChangesDuringRefresh + (sessionID to false))
            var s = state
            if (updated != entry) {
                s = state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID)
            }
            Reduced(s, refreshOtherServerSnapshot(updated.server))
        }

        is OpenCodeServerEvent.SessionCreated -> {
            val parentID = event.parentID
            if (parentID == null) return Reduced(state, refreshOtherServerSnapshot(entry.server))
            if (entry.activeSessionParents[event.sessionID] == parentID) return Reduced(state)
            val parents = entry.activeSessionParents + (event.sessionID to parentID)
            val updated = entry.copy(
                activeSessionParents = parents,
                snapshot = entry.snapshot.copy(activeSessionParents = parents.ifEmpty { null }),
            )
            Reduced(state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID))
        }

        is OpenCodeServerEvent.AttentionChanged -> {
            val asked = event.askedSessionID
            var updated = entry
            if (asked != null && asked !in entry.attentionSessionIDs && entry.snapshot.sessions.any { it.id == asked }) {
                updated = entry.copy(attentionSessionIDs = entry.attentionSessionIDs + asked)
            }
            val s = if (updated == entry) state else state.copy(otherServers = state.otherServers + (serverID to updated))
            Reduced(s, refreshOtherServerAttention(updated.server, updated))
        }

        is OpenCodeServerEvent.SessionRenamed -> {
            val title = event.title
            val updated = entry.copy(
                snapshot = entry.snapshot.copy(sessions = entry.snapshot.sessions.map { if (it.id == event.sessionID) it.copy(serverTitle = title) else it }),
                searchMatches = entry.searchMatches.map { if (it.id == event.sessionID) it.copy(serverTitle = title) else it },
                archived = entry.archived.map { if (it.id == event.sessionID) it.copy(serverTitle = title) else it },
                archivedSearchMatches = entry.archivedSearchMatches.map { if (it.id == event.sessionID) it.copy(serverTitle = title) else it },
            )
            if (updated == entry) return Reduced(state)
            Reduced(state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID))
        }

        is OpenCodeServerEvent.SessionDeleted -> {
            val purged = state.purgingOtherServerSession(serverID, event.sessionID)
                .updatingOtherServer(serverID) { it.copy(recentlyDeletedIDs = it.recentlyDeletedIDs - event.sessionID) }
            Reduced(purged)
        }

        is OpenCodeServerEvent.SessionArchiveChanged -> {
            val sessionID = event.sessionID
            val now = dependency(DateClient).now().toEpochMilli()
            val stamped = entry.snapshot.sessions.firstOrNull { it.id == sessionID }
                ?.copy(archivedMilliseconds = if (event.isArchived) now else null)
            var updated = entry.copy(
                snapshot = if (stamped != null) {
                    entry.snapshot.copy(sessions = entry.snapshot.sessions.map { if (it.id == sessionID) stamped else it })
                } else {
                    entry.snapshot
                },
            )
            updated = if (event.isArchived) {
                updated.copy(
                    attentionSessionIDs = updated.attentionSessionIDs - sessionID,
                    questionSessionIDs = updated.questionSessionIDs - sessionID,
                    searchMatches = updated.searchMatches.filterNot { it.id == sessionID },
                    archived = if (stamped != null) listOf(stamped) + updated.archived.filterNot { it.id == sessionID } else updated.archived,
                )
            } else {
                updated.copy(
                    archived = updated.archived.filterNot { it.id == sessionID },
                    archivedSearchMatches = updated.archivedSearchMatches.filterNot { it.id == sessionID },
                )
            }
            var s = state
            if (updated != entry) {
                s = state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID)
            }
            Reduced(s, refreshOtherServerSnapshot(updated.server))
        }

        is OpenCodeServerEvent.SessionMoved -> {
            val directory = event.directory
            val updated = entry.copy(
                snapshot = entry.snapshot.copy(sessions = entry.snapshot.sessions.map {
                    if (it.id == event.sessionID && it.directory != directory) it.copy(directory = directory) else it
                }),
                searchMatches = entry.searchMatches.map {
                    if (it.id == event.sessionID && it.directory != directory) it.copy(directory = directory) else it
                },
                archived = entry.archived.map {
                    if (it.id == event.sessionID && it.directory != directory) it.copy(directory = directory) else it
                },
                archivedSearchMatches = entry.archivedSearchMatches.map {
                    if (it.id == event.sessionID && it.directory != directory) it.copy(directory = directory) else it
                },
            )
            if (updated == entry) return Reduced(state)
            Reduced(state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID))
        }

        is OpenCodeServerEvent.ProjectUpdated -> {
            val projects = upsertingOtherProject(entry.snapshot.projects, event.project)
            if (projects == entry.snapshot.projects) return Reduced(state)
            val updated = entry.copy(snapshot = entry.snapshot.copy(projects = projects))
            Reduced(state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID))
        }

        is OpenCodeServerEvent.ContentBatch -> {
            if (event.events.none { it is OpenCodeLiveContentEvent.StepStarted }) return Reduced(state)
            if (event.sessionID in entry.snapshot.activeSessionIDs) return Reduced(state)
            val updated = entry.copy(
                snapshot = entry.snapshot.copy(activeSessionIDs = entry.snapshot.activeSessionIDs + event.sessionID),
                runChangesDuringRefresh = entry.runChangesDuringRefresh + (event.sessionID to true),
            )
            Reduced(state.copy(otherServers = state.otherServers + (serverID to updated)).persistingOtherServerSnapshot(serverID))
        }

        else -> Reduced(state)
    }
}

private fun upsertingOtherProject(projects: List<OpenCodeProject>, project: OpenCodeProject): List<OpenCodeProject> {
    val index = projects.indexOfFirst { it.id == project.id }
    if (index < 0) return listOf(project) + projects
    if (projects[index] == project) return projects
    return projects.toMutableList().also { it[index] = project }
}

private fun otherSessionIsAttributed(sessionID: String, entry: OtherServerState): Boolean {
    var current = sessionID
    val seen = hashSetOf(current)
    while (true) {
        val parent = entry.activeSessionParents[current] ?: break
        if (!seen.add(parent)) break
        current = parent
    }
    return entry.snapshot.sessions.any { it.id == current }
}

// endregion

// region Effects

private fun HomeFeature.refreshOtherServerSnapshot(server: OpenCodeServer): Effect<Action> {
    val serverID = server.persistenceID
    val client = dependency(OpenCodeClient)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        clock.sleep(250.milliseconds)
        val snapshot = try {
            client.homeSnapshot(server)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            if (!currentCoroutineContext().isActive) return@run
            send(Action.OtherServer(OtherServerAction.SnapshotFailed(serverID, (error as? OpenCodeClientError)?.statusCode)))
            return@run
        }
        if (!currentCoroutineContext().isActive) return@run
        send(Action.OtherServer(OtherServerAction.SnapshotLoaded(server, snapshot)))
    }.cancellable(CancelID.OtherServerRefresh(serverID), cancelInFlight = true)
}

private fun HomeFeature.refreshOtherServerAttention(server: OpenCodeServer, entry: OtherServerState): Effect<Action> {
    if (entry.snapshot.sessions.isEmpty()) return Effect.none()
    val directories = otherServerAttentionDirectories(entry)
    if (directories.isEmpty()) return Effect.none()
    val serverID = server.persistenceID
    val roots = entry.snapshot.sessions
    val client = dependency(OpenCodeClient)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        clock.sleep(150.milliseconds)
        val refreshed: Action? = try {
            val breakdown = client.homeAttentionBreakdown
            if (breakdown != null) {
                Action.OtherServer(OtherServerAction.AttentionLoaded(serverID, breakdown(server, roots, directories)))
            } else {
                Action.OtherServer(OtherServerAction.AttentionLoaded(serverID, OpenCodeAttention(approvals = client.homeAttention(server, roots, directories))))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        if (refreshed != null && currentCoroutineContext().isActive) send(refreshed)
    }.cancellable(CancelID.OtherServerAttention(serverID), cancelInFlight = true)
}

private fun otherServerAttentionDirectories(entry: OtherServerState): List<String> {
    val busy = SessionActivity.ancestors(entry.snapshot.activeSessionIDs, entry.activeSessionParents)
    val hot = entry.snapshot.sessions
        .filter { it.id in busy || it.id in entry.attentionSessionIDs }
        .sortedByDescending { it.updatedAt }
    val seen = HashSet<String>()
    return hot.mapNotNull { if (seen.add(it.directory)) it.directory else null }.take(attentionDirectoryLimit)
}

private fun HomeFeature.resolveOtherServerActiveAncestry(entry: OtherServerState): Effect<Action> {
    val active = entry.snapshot.activeSessionIDs
    if (active.isEmpty()) return Effect.none()
    val parents = entry.activeSessionParents
    val listed = entry.snapshot.sessions.mapTo(HashSet()) { it.id }
    val unattributed = active.filterTo(LinkedHashSet()) { id ->
        var current = id
        val seen = hashSetOf(current)
        while (true) {
            val parent = parents[current] ?: break
            if (!seen.add(parent)) break
            current = parent
        }
        current !in listed
    }
    if (unattributed.isEmpty()) return Effect.none()
    val server = entry.server
    val serverID = server.persistenceID
    val roots = entry.snapshot.sessions.map { it.id }
    val client = dependency(OpenCodeClient)
    return Effect.run<Action> { send ->
        val resolved = try {
            withRetryPolicy(RetryPolicy.once) { client.activeSessionParents(server, unattributed, roots) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return@run
        }
        if (!currentCoroutineContext().isActive || resolved.isEmpty()) return@run
        send(Action.OtherServer(OtherServerAction.ActiveAncestryResolved(serverID, resolved)))
    }.cancellable(CancelID.OtherServerAncestry(serverID), cancelInFlight = true)
}

private fun HomeFeature.otherServerSearchEffect(server: OpenCodeServer, query: String): Effect<Action> {
    val serverID = server.persistenceID
    val client = dependency(OpenCodeClient)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        clock.sleep(HomeFeature.sessionSearchDebounce)
        val results = try {
            client.searchSessions(server, query, HomeFeature.sessionPageSize)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return@run
        }
        if (!currentCoroutineContext().isActive) return@run
        send(Action.OtherServer(OtherServerAction.SearchLoaded(serverID, query, results)))
    }.cancellable(CancelID.OtherServerSearch(serverID), cancelInFlight = true)
}

private fun HomeFeature.otherServerArchivedEffect(server: OpenCodeServer): Effect<Action> {
    val serverID = server.persistenceID
    val client = dependency(OpenCodeClient)
    return Effect.run<Action> { send ->
        val sessions = try {
            client.archivedSessions(server, "", InboxSidebarFeature.ARCHIVED_LIMIT)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: OpenCodeClientError) {
            AppLog.network.notice { "Other server archived list failed: ${error.logSummary}" }
            return@run
        }
        if (!currentCoroutineContext().isActive) return@run
        send(Action.OtherServer(OtherServerAction.ArchivedLoaded(serverID, sessions)))
    }.cancellable(CancelID.OtherServerArchived(serverID), cancelInFlight = true)
}

private fun HomeFeature.otherServerArchivedSearchEffect(server: OpenCodeServer, query: String): Effect<Action> {
    val serverID = server.persistenceID
    val client = dependency(OpenCodeClient)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        clock.sleep(HomeFeature.sessionSearchDebounce)
        val sessions = try {
            client.archivedSessions(server, query, InboxSidebarFeature.ARCHIVED_LIMIT)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: OpenCodeClientError) {
            AppLog.network.notice { "Other server archived search failed: ${error.logSummary}" }
            return@run
        }
        if (!currentCoroutineContext().isActive) return@run
        send(Action.OtherServer(OtherServerAction.ArchivedSearchLoaded(serverID, query, sessions)))
    }.cancellable(CancelID.OtherServerArchivedSearch(serverID), cancelInFlight = true)
}

private fun HomeFeature.otherServerEventStream(server: OpenCodeServer): Effect<Action> {
    val serverID = server.persistenceID
    val events = dependency(OpenCodeClient).events
    val networkPath = dependency(NetworkPathClient)
    val link = dependency(ServerLinkClient)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        val schedule = RetrySchedule(RetryPolicy.stream, clock, networkPath.retryEnvironment)
        val overflowSchedule = RetrySchedule(RetryPolicy.streamOverflow, clock, networkPath.retryEnvironment)
        var races = server.candidateURLs.size > 1
        var target = link.resolve(server)
        var overflowReconnectedAt: Duration? = null
        val operationID = UUID.randomUUID().toString().uppercase()
        val log = AppLog.stream
        while (currentCoroutineContext().isActive) {
            if (races) target = link.resolve(server)
            var connected = false
            var overflowed = false
            var raceFailed = false
            if (races) {
                try {
                    target = link.probe(server)
                } catch (error: OpenCodeClientError) {
                    if (!currentCoroutineContext().isActive) return@run
                    if (error.statusCode == HomeFeature.credentialsRejectedStatus) {
                        log.error("Other server stopped: the server rejected the credentials")
                        send(Action.OtherServer(OtherServerAction.StreamFailed(serverID, error)))
                        return@run
                    }
                    log.notice { "No address answered: ${error.logSummary}" }
                    raceFailed = true
                }
            }
            if (!raceFailed) {
                val opened = clock.now()
                val candidate = target
                try {
                    NetworkRetry.streamOperationID.withValue(operationID) {
                        events(candidate).collect { event ->
                            if (event == OpenCodeServerEvent.Connected) {
                                connected = true
                                schedule.reset()
                                link.adopt(candidate)
                                log.info { "Other server stream connected over ${ConnectionRoute.of(candidate.url).rawValue}" }
                                send(Action.OtherServer(OtherServerAction.Connected(candidate)))
                            } else {
                                send(Action.OtherServer(OtherServerAction.Event(serverID, event)))
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    if (!currentCoroutineContext().isActive) return@run
                    overflowed = error is EventStreamOverflow
                    val lasted = (clock.now() - opened).logSummary
                    val outcome = if (connected) "dropped after $lasted" else "failed"
                    if (error is OpenCodeClientError) {
                        val reason = error.statusCode?.let { "HTTP $it" } ?: error.transport?.rawValue ?: "stream ended"
                        log.notice { "Other server stream $outcome: $reason" }
                    } else {
                        log.notice { "Other server stream $outcome: ${otherServerLogDescription(error)}" }
                    }
                    if (error is OpenCodeClientError && error.statusCode == HomeFeature.credentialsRejectedStatus) {
                        log.error("Other server stopped: the server rejected the credentials")
                        send(Action.OtherServer(OtherServerAction.StreamFailed(serverID, error)))
                        return@run
                    }
                }
            }
            if (!currentCoroutineContext().isActive) return@run
            val sinceOverflowReconnect = overflowReconnectedAt?.let { clock.now() - it } ?: Duration.ZERO
            if (connected && (!overflowed || sinceOverflowReconnect >= HomeConnectionFeature.overflowQuietStretch)) overflowSchedule.reset()
            if (!overflowed && !raceFailed) link.invalidate(server, target.url)
            send(Action.OtherServer(OtherServerAction.ConnectionLost(serverID)))
            if (overflowed) {
                races = false
                val pause = overflowSchedule.next(RetryVerdict.Transient(retryAfter = null)) ?: return@run
                log.notice { "Other server reconnecting after overflow: ${pause.kind.logSummary}" }
                if (!pause.run()) return@run
                overflowReconnectedAt = clock.now()
                continue
            }
            races = server.candidateURLs.size > 1
            val pause = schedule.next(RetryVerdict.Transient(retryAfter = null)) ?: return@run
            log.notice { "Other server reconnecting: ${pause.kind.logSummary}" }
            val cued = AtomicBoolean(false)
            val resumed = pause.run(wake = {
                networkPath.nextReconnectCue(serverID)
                if (currentCoroutineContext().isActive) cued.set(true)
            })
            if (!resumed) return@run
            if (cued.get() || pause.kind.waitsForNetwork) schedule.reset()
        }
    }.cancellable(CancelID.OtherServerEvents(serverID), cancelInFlight = true)
}

private fun otherServerLogDescription(error: Throwable): String {
    var description = error::class.java.simpleName
    error.cause?.let { description += " (${it::class.java.simpleName})" }
    return description
}

// endregion
