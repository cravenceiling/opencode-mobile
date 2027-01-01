package ai.opencode.feature.drawer.automations

import ai.opencode.server.OpenCodeServer
import ai.opencode.server.friendlyName
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationTarget
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession

/**
 * Shared identity and state contracts for the multi-server Automations feature.
 *
 * `OpenCodeServer.persistenceID` contains `|`, whereas automation IDs (`aut_...`) never do, so
 * splitting at the last `|` separates server ID and automation ID unambiguously.
 */
object AutomationKey {
    fun encode(serverID: String, automationID: String): String = "$serverID|$automationID"

    fun decode(key: String): Pair<String, String>? {
        val index = key.lastIndexOf('|')
        if (index <= 0 || index >= key.lastIndex) return null
        return key.substring(0, index) to key.substring(index + 1)
    }
}

enum class ServerAutomationsPhase {
    Loading,
    Loaded,
    Unsupported,
    Disabled,
    Unauthorized,
    Failed,
}

data class ServerAutomationsState(
    val server: OpenCodeServer,
    val phase: ServerAutomationsPhase = ServerAutomationsPhase.Loading,
    val automations: List<OpenCodeAutomation> = emptyList(),
    val projects: List<OpenCodeProject> = emptyList(),
    val sessions: List<OpenCodeSession> = emptyList(),
    val errorMessage: String? = null,
)

/**
 * One automation row resolved with its server, project, session link, and action capabilities.
 */
data class AutomationEntry(
    val key: String,
    val server: OpenCodeServer,
    val serverName: String,
    val automation: OpenCodeAutomation,
    val projectName: String?,
    val recipientSessionID: String?,
    val recipientSessionTitle: String?,
    val displayStatus: AutomationDisplayStatus,
    val isEvent: Boolean,
    val canRunNow: Boolean,
    val canPause: Boolean,
    val canResume: Boolean,
    val canEditSchedule: Boolean,
    val canEditActionBody: Boolean,
) {
    companion object {
        fun from(
            server: OpenCodeServer,
            allServers: List<OpenCodeServer>,
            automation: OpenCodeAutomation,
            projects: List<OpenCodeProject>,
            sessions: List<OpenCodeSession>,
        ): AutomationEntry {
            val isEvent = automation.trigger is AutomationTrigger.Event
            val promptTarget = (automation.action as? AutomationAction.Prompt)?.to
            val recipientID = (promptTarget as? AutomationTarget.Session)?.session ?: automation.sessionID
            val sessionTitle = recipientID?.let { id -> sessions.firstOrNull { it.id == id }?.title }
            val project = projects.firstOrNull { it.id == automation.projectID }
                ?: projects.firstOrNull { it.directory == automation.directory }
            val projectName = project?.name?.ifBlank { null }
                ?: automation.directory.trimEnd('/').substringAfterLast('/').ifBlank { null }
            val status = AutomationsScheduleFormat.displayStatus(automation)
            val isPromptToSession = promptTarget is AutomationTarget.Session
            return AutomationEntry(
                key = AutomationKey.encode(server.persistenceID, automation.id),
                server = server,
                serverName = server.friendlyName(among = allServers),
                automation = automation,
                projectName = projectName,
                recipientSessionID = recipientID,
                recipientSessionTitle = sessionTitle,
                displayStatus = status,
                isEvent = isEvent,
                canRunNow = !isEvent && automation.status == ai.opencode.server.model.AutomationStatus.Active && !automation.running,
                canPause = automation.status == ai.opencode.server.model.AutomationStatus.Active,
                canResume = automation.status == ai.opencode.server.model.AutomationStatus.Paused,
                canEditSchedule = !isEvent,
                canEditActionBody = !isEvent && isPromptToSession,
            )
        }
    }
}

enum class EditorScheduleKind { Once, Interval, Cron }

sealed interface AutomationEditorState {
    val name: String
    val scheduleKind: EditorScheduleKind
    val onceInput: String
    val intervalAmount: String
    val intervalUnit: IntervalUnit
    val cronExpr: String
    val tz: String
    val prompt: String
    val hasExpiry: Boolean
    val expiresInput: String
    val saving: Boolean
    val error: String?

    data class Create(
        val serverID: String,
        val projectDirectory: String,
        val sessionID: String? = null,
        override val name: String = "",
        override val scheduleKind: EditorScheduleKind = EditorScheduleKind.Interval,
        override val onceInput: String = "in 1 hour",
        override val intervalAmount: String = "1",
        override val intervalUnit: IntervalUnit = IntervalUnit.Hour,
        override val cronExpr: String = "0 9 * * *",
        override val tz: String = "",
        override val prompt: String = "",
        override val hasExpiry: Boolean = false,
        override val expiresInput: String = "in 1 day",
        override val saving: Boolean = false,
        override val error: String? = null,
    ) : AutomationEditorState

    data class Edit(
        val key: String,
        val server: OpenCodeServer,
        val original: OpenCodeAutomation,
        override val name: String,
        override val scheduleKind: EditorScheduleKind,
        override val onceInput: String,
        override val intervalAmount: String,
        override val intervalUnit: IntervalUnit,
        override val cronExpr: String,
        override val tz: String,
        override val prompt: String,
        override val hasExpiry: Boolean,
        override val expiresInput: String,
        override val saving: Boolean = false,
        override val error: String? = null,
    ) : AutomationEditorState {
        val isEvent: Boolean get() = original.trigger is AutomationTrigger.Event
        val canEditActionBody: Boolean
            get() = !isEvent && (original.action as? AutomationAction.Prompt)?.to is AutomationTarget.Session
    }
}

/**
 * Contract for AutomationsFeature state, actions, delegates, and cancel IDs.
 */
object AutomationsContract {
    data class State(
        val currentServer: OpenCodeServer,
        val servers: Map<String, ServerAutomationsState> = emptyMap(),
        val hiddenServerIDs: Set<String> = emptySet(),
        val search: String = "",
        val showDone: Boolean = false,
        val selectedKey: String? = null,
        val busyKey: String? = null,
        val actionError: String? = null,
        val pendingDeleteKey: String? = null,
        val editor: AutomationEditorState? = null,
    ) {
        val allServers: List<OpenCodeServer>
            get() = servers.values.map { it.server }

        val isMultiServer: Boolean
            get() = servers.size > 1

        val shownServers: List<ServerAutomationsState>
            get() = if (servers.size <= 1) servers.values.toList() else servers.values.filter { it.server.persistenceID !in hiddenServerIDs }

        val allEntries: List<AutomationEntry>
            get() {
                val all = allServers
                return shownServers
                    .flatMap { srv ->
                        srv.automations.map { auto ->
                            AutomationEntry.from(srv.server, all, auto, srv.projects, srv.sessions)
                        }
                    }
                    .sortedWith { a, b ->
                        val cmp = AutomationsScheduleFormat.compareAutomations(a.automation, b.automation)
                        if (cmp != 0) cmp else a.key.compareTo(b.key)
                    }
            }

        val filteredEntries: List<AutomationEntry>
            get() {
                val q = search.trim()
                if (q.isEmpty()) return allEntries
                return allEntries.filter { entry ->
                    entry.automation.name.contains(q, ignoreCase = true) ||
                        entry.serverName.contains(q, ignoreCase = true) ||
                        (entry.projectName?.contains(q, ignoreCase = true) == true) ||
                        when (val act = entry.automation.action) {
                            is AutomationAction.Prompt -> act.prompt.contains(q, ignoreCase = true)
                            is AutomationAction.Code -> act.code.contains(q, ignoreCase = true)
                            is AutomationAction.Shell -> act.command.contains(q, ignoreCase = true)
                            is AutomationAction.Unknown -> false
                        }
                }
            }

        val selectedEntry: AutomationEntry?
            get() = selectedKey?.let { key -> allEntries.firstOrNull { it.key == key } }

        val pendingDeleteEntry: AutomationEntry?
            get() = pendingDeleteKey?.let { key -> allEntries.firstOrNull { it.key == key } }

        val isLoadingInitial: Boolean
            get() = shownServers.isNotEmpty() &&
                shownServers.all { it.phase == ServerAutomationsPhase.Loading } &&
                allEntries.isEmpty()

        val creatableServers: List<ServerAutomationsState>
            get() = shownServers.filter {
                it.phase == ServerAutomationsPhase.Loaded || it.phase == ServerAutomationsPhase.Loading
            }
    }

    sealed interface DelegateAction {
        data object Close : DelegateAction
        data class OpenSession(val server: OpenCodeServer, val sessionID: String) : DelegateAction
        data class ServerShownChanged(val serverID: String, val on: Boolean) : DelegateAction
    }

    sealed interface Action {
        data object Task : Action
        data object RefreshTapped : Action
        data object CloseTapped : Action
        data class ServerLoaded(
            val serverID: String,
            val result: ai.opencode.server.model.AutomationsListResult,
        ) : Action
        data class SearchChanged(val text: String) : Action
        data object ToggleDoneExpanded : Action
        data class SelectAutomation(val key: String) : Action
        data object ClearSelection : Action
        data class ServerFilterToggled(val serverID: String, val shown: Boolean) : Action
        data class RunNowTapped(val key: String) : Action
        data class PauseTapped(val key: String) : Action
        data class ResumeTapped(val key: String) : Action
        data class MutationResponse(
            val key: String,
            val updated: OpenCodeAutomation?,
            val error: String?,
            val statusCode: Int? = null,
        ) : Action
        data class PollRunningResponse(
            val key: String,
            val updated: OpenCodeAutomation?,
            val statusCode: Int? = null,
        ) : Action
        data class DeleteTapped(val key: String) : Action
        data object DeleteCancelled : Action
        data object DeleteConfirmed : Action
        data class DeleteResponse(val key: String, val error: String?) : Action
        data object ClearActionError : Action
        data object OpenCreate : Action
        data class OpenEdit(val key: String) : Action
        data class UpdateEditor(val editor: AutomationEditorState) : Action
        data object SubmitEditor : Action
        data class EditorSaved(val serverID: String, val automation: OpenCodeAutomation) : Action
        data class EditorFailed(val message: String) : Action
        data object DismissEditor : Action
        data class OpenSessionTapped(val server: OpenCodeServer, val sessionID: String) : Action
        data class Delegate(val action: DelegateAction) : Action
    }

    sealed interface CancelID {
        data class Fetch(val serverID: String) : CancelID
        data class Mutate(val key: String) : CancelID
        data class PollRunning(val key: String) : CancelID
        data object SaveEditor : CancelID
        data object ActionError : CancelID
    }
}