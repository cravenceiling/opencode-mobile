package ai.opencode.feature.drawer

import ai.opencode.feature.drawer.list.DrawerHiddenMark
import ai.opencode.server.CachedHomeSnapshot
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeAttention
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeSession
import java.time.Instant

/**
 * Shared identity helpers and state contracts for multi-server session merging.
 *
 * `OpenCodeServer.persistenceID` itself contains `|` (e.g. `username|url` or
 * `username|url1|url2`), whereas a session ID never contains `|`. Splitting at the
 * last `|` reverses `"$serverID|$sessionID"` unambiguously.
 */
object ServerSessionKey {
    fun encode(serverID: String, sessionID: String): String = "$serverID|$sessionID"

    fun decode(key: String): Pair<String, String>? {
        val index = key.lastIndexOf('|')
        if (index <= 0 || index >= key.lastIndex) return null
        return key.substring(0, index) to key.substring(index + 1)
    }

    /**
     * Row key used in `DrawerListItem.Session`, `DrawerListModel.rows`, `DrawerSelection`, and
     * `DrawerPinDrag`. Keeps bare `sessionID` for the current server so single-server behavior
     * and upstream tests stay unchanged, and uses `"$serverID|$sessionID"` for other servers.
     */
    fun rowKey(currentServerID: String, serverID: String, sessionID: String): String =
        if (serverID == currentServerID) sessionID else encode(serverID, sessionID)

    fun parseRowKey(currentServerID: String, rowKey: String): Pair<String, String> =
        decode(rowKey) ?: (currentServerID to rowKey)

    /**
     * Project group key for `DrawerListModel.projects`. Keeps bare `projectID` when only one
     * server is saved, and prefixes with `serverID` when multiple servers are saved so same-named
     * projects on different servers never merge.
     */
    fun projectGroupKey(isMultiServer: Boolean, serverID: String, projectID: String): String =
        if (isMultiServer) "$serverID|$projectID" else projectID

    fun serverSectionID(serverID: String): String = "srv:$serverID"
}

enum class OtherServerConnectionStatus {
    Connecting,
    Connected,
    Offline,
    SignInFailed,
}

/**
 * Live + cached state for one non-current saved server shown in the merged session list.
 */
data class OtherServerState(
    val server: OpenCodeServer,
    val snapshot: OpenCodeHomeSnapshot = OpenCodeHomeSnapshot(emptyList(), emptyList(), emptySet()),
    val capturedAt: Instant? = null,
    val attentionSessionIDs: Set<String> = emptySet(),
    val questionSessionIDs: Set<String> = emptySet(),
    val activeSessionParents: Map<String, String> = emptyMap(),
    val status: OtherServerConnectionStatus = OtherServerConnectionStatus.Connecting,
    val isStreaming: Boolean = false,
    val isEventStreamLive: Boolean = false,
    val hasConnected: Boolean = false,
    val runChangesDuringRefresh: Map<String, Boolean> = emptyMap(),
    val recentlyDeletedIDs: Set<String> = emptySet(),
    val archivedIDs: Set<String> = emptySet(),
    val archived: List<OpenCodeSession> = emptyList(),
    val archivedSearchMatches: List<OpenCodeSession> = emptyList(),
    val searchMatches: List<OpenCodeSession> = emptyList(),
    val searchQuery: String = "",
    val locallyViewedMilliseconds: Map<String, Long> = emptyMap(),
    val unarchivingIDs: Set<String> = emptySet(),
    val adoptedIDs: Set<String> = emptySet(),
    val snapshotFailures: Int = 0,
) {
    fun toCachedHomeSnapshot(): CachedHomeSnapshot = CachedHomeSnapshot(
        serverID = server.persistenceID,
        snapshot = snapshot.copy(activeSessionParents = activeSessionParents.ifEmpty { null }),
        capturedAt = capturedAt,
        attentionSessionIDs = attentionSessionIDs.ifEmpty { null },
        questionSessionIDs = if (questionSessionIDs.isEmpty()) null else (questionSessionIDs intersect attentionSessionIDs).ifEmpty { null },
    )

    companion object {
        fun fromCache(
            server: OpenCodeServer,
            cached: CachedHomeSnapshot?,
            reachability: ServerReachability? = null,
        ): OtherServerState {
            val initialStatus = when (reachability) {
                ServerReachability.signInFailed -> OtherServerConnectionStatus.SignInFailed
                ServerReachability.unreachable -> OtherServerConnectionStatus.Offline
                null -> OtherServerConnectionStatus.Connecting
            }
            val attention = cached?.attentionSessionIDs.orEmpty()
            val questions = cached?.questionSessionIDs.orEmpty() intersect attention
            return OtherServerState(
                server = server,
                snapshot = cached?.snapshot ?: OpenCodeHomeSnapshot(emptyList(), emptyList(), emptySet()),
                capturedAt = cached?.capturedAt,
                attentionSessionIDs = attention,
                questionSessionIDs = questions,
                activeSessionParents = cached?.snapshot?.activeSessionParents.orEmpty(),
                status = initialStatus,
            )
        }
    }
}

sealed interface OtherServerAction {
    data object SyncServers : OtherServerAction
    data class RetryServer(val serverID: String) : OtherServerAction
    data class Connected(val server: OpenCodeServer) : OtherServerAction
    data class ConnectionLost(val serverID: String) : OtherServerAction
    data class StreamFailed(val serverID: String, val error: OpenCodeClientError) : OtherServerAction
    data class SnapshotLoaded(val server: OpenCodeServer, val snapshot: OpenCodeHomeSnapshot) : OtherServerAction
    data class SnapshotFailed(val serverID: String, val statusCode: Int?) : OtherServerAction
    data class SnapshotRetryRequested(val serverID: String) : OtherServerAction
    data class AttentionLoaded(val serverID: String, val attention: OpenCodeAttention) : OtherServerAction
    data class ActiveAncestryResolved(val serverID: String, val parents: Map<String, String>) : OtherServerAction
    data class Event(val serverID: String, val event: OpenCodeServerEvent) : OtherServerAction
    data class ViewAcknowledged(val serverID: String, val sessionID: String, val idle: Long) : OtherServerAction
    data class SearchLoaded(val serverID: String, val query: String, val results: List<OpenCodeSession>) : OtherServerAction
    data class ArchivedLoaded(val serverID: String, val sessions: List<OpenCodeSession>) : OtherServerAction
    data class ArchivedSearchLoaded(val serverID: String, val query: String, val results: List<OpenCodeSession>) : OtherServerAction
    data class ArchiveTapped(val serverID: String, val sessionID: String, val title: String) : OtherServerAction
    data class ArchiveResponse(val serverID: String, val sessionID: String, val title: String, val error: OpenCodeClientError?) : OtherServerAction
    data class UnarchiveTapped(val serverID: String, val sessionID: String, val title: String) : OtherServerAction
    data class UnarchiveResponse(val serverID: String, val sessionID: String, val title: String, val error: OpenCodeClientError?) : OtherServerAction
    data class DeleteResponse(
        val serverID: String,
        val session: OpenCodeSession,
        val backupIndex: Int,
        val wasActive: Boolean,
        val neededAttention: Boolean,
        val waitedOnQuestion: Boolean,
        val error: OpenCodeClientError?,
    ) : OtherServerAction
    data class RenameResponse(val serverID: String, val sessionID: String, val title: String, val error: OpenCodeClientError?) : OtherServerAction
}

/** Cached fallback snapshot of another saved server passed from view layer before live state settles. */
data class DrawerOtherServer(
    val server: OpenCodeServer,
    val snapshot: OpenCodeHomeSnapshot,
    val capturedAt: Instant? = null,
    val attentionSessionIDs: Set<String> = emptySet(),
    val questionSessionIDs: Set<String> = emptySet(),
    val status: OtherServerConnectionStatus = OtherServerConnectionStatus.Connecting,
)

/** A server section header when grouped by Server. */
data class DrawerServerGroup(
    val server: OpenCodeServer,
    val serverName: String,
    val sectionID: String,
    val status: OtherServerConnectionStatus? = null,
    val isCurrent: Boolean = false,
    val isFirst: Boolean = false,
    val collapsed: Boolean = false,
    val hiddenCount: Int = 0,
    val showsCount: Boolean = true,
    val hiddenMark: DrawerHiddenMark? = null,
    val hideableIDs: List<String> = emptyList(),
)

/** Non-blocking status row for an offline or sign-in-failed shown server. */
data class DrawerServerIssue(
    val server: OpenCodeServer,
    val serverName: String,
    val status: OtherServerConnectionStatus,
)