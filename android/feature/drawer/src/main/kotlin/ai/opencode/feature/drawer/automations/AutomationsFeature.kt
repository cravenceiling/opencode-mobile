package ai.opencode.feature.drawer.automations

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.Send
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.feature.drawer.OtherServerState
import ai.opencode.feature.drawer.R
import ai.opencode.feature.drawer.automations.AutomationsContract.Action
import ai.opencode.feature.drawer.automations.AutomationsContract.CancelID
import ai.opencode.feature.drawer.automations.AutomationsContract.DelegateAction
import ai.opencode.feature.drawer.automations.AutomationsContract.State
import ai.opencode.server.CachedHomeSnapshot
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerID
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationActionInput
import ai.opencode.server.model.AutomationExpiryUpdate
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.AutomationsListResult
import ai.opencode.server.model.CreateAutomationRequest
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.UpdateAutomationRequest
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

typealias AutomationsStore = StoreOf<AutomationsContract.State, AutomationsContract.Action>

/** The automations of every saved server in one list; each action goes to the server that owns the automation. */
class AutomationsFeature : Reducer<AutomationsContract.State, AutomationsContract.Action> {
    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task, Action.RefreshTapped -> fetch(state, state.shownServers.map { it.server.persistenceID })

        is Action.ServerLoaded -> serverLoaded(state, action.serverID, action.result)

        Action.CloseTapped -> Reduced(state, Effect.send(Action.Delegate(DelegateAction.Close)))

        is Action.OpenSessionTapped ->
            Reduced(state, Effect.send(Action.Delegate(DelegateAction.OpenSession(action.server, action.sessionID))))

        is Action.SearchChanged -> Reduced(state.copy(search = action.text))

        Action.ToggleDoneExpanded -> Reduced(state.copy(showDone = !state.showDone))

        is Action.SelectAutomation -> Reduced(state.copy(selectedKey = action.key))

        Action.ClearSelection -> Reduced(state.copy(selectedKey = null))

        is Action.ServerFilterToggled -> toggleServer(state, action.serverID, action.shown)

        is Action.RunNowTapped ->
            mutate(state, action.key, "run", { it.canRunNow }) { client, server, id -> client.runAutomation(server, id) }

        is Action.PauseTapped ->
            mutate(state, action.key, "pause", { it.canPause }) { client, server, id -> client.pauseAutomation(server, id) }

        is Action.ResumeTapped ->
            mutate(state, action.key, "resume", { it.canResume }) { client, server, id -> client.resumeAutomation(server, id) }

        is Action.MutationResponse -> {
            val settled = state.settling(action.key)
            val updated = action.updated
            val serverID = AutomationKey.decode(action.key)?.first
            when {
                action.error != null -> {
                    val failed = actionFailed(settled, action.error)
                    if (action.statusCode == 404 && serverID != null) {
                        val refetched = fetch(failed.state, listOf(serverID))
                        Reduced(refetched.state, Effect.merge(failed.effect, refetched.effect))
                    } else {
                        failed
                    }
                }
                updated != null && serverID != null -> {
                    val next = settled.upserting(serverID, updated)
                    val poll = if (updated.running) pollRunningEffect(next, serverID, updated.id) else Effect.cancel(CancelID.PollRunning(action.key))
                    Reduced(next, Effect.merge(Effect.cancel(CancelID.Fetch(serverID)), poll))
                }
                else -> Reduced(settled)
            }
        }

        is Action.PollRunningResponse -> {
            val ids = AutomationKey.decode(action.key) ?: return Reduced(state)
            val (serverID, automationID) = ids
            val updated = action.updated
            when {
                updated != null -> {
                    val next = state.upserting(serverID, updated)
                    val poll = if (updated.running) pollRunningEffect(next, serverID, automationID) else Effect.none()
                    Reduced(next, poll)
                }
                action.statusCode == 404 -> {
                    val next = state.updatingServer(serverID) { srv -> srv.copy(automations = srv.automations.filterNot { it.id == automationID }) }
                        .let { if (it.selectedKey == action.key) it.copy(selectedKey = null) else it }
                    Reduced(next)
                }
                else -> Reduced(state)
            }
        }

        is Action.DeleteTapped ->
            if (state.entry(action.key) == null) Reduced(state) else Reduced(state.copy(pendingDeleteKey = action.key))

        Action.DeleteCancelled -> Reduced(state.copy(pendingDeleteKey = null))

        Action.DeleteConfirmed -> confirmDelete(state)

        is Action.DeleteResponse -> {
            val settled = state.settling(action.key)
            val ids = AutomationKey.decode(action.key)
            when {
                action.error != null -> actionFailed(settled, action.error)
                ids == null -> Reduced(settled)
                else -> Reduced(
                    settled.updatingServer(ids.first) { srv -> srv.copy(automations = srv.automations.filterNot { it.id == ids.second }) }
                        .let { if (it.selectedKey == action.key) it.copy(selectedKey = null) else it },
                    Effect.merge(Effect.cancel(CancelID.Fetch(ids.first)), Effect.cancel(CancelID.PollRunning(action.key))),
                )
            }
        }

        Action.ClearActionError -> Reduced(state.copy(actionError = null), Effect.cancel(CancelID.ActionError))

        Action.OpenCreate -> openCreate(state)

        is Action.OpenEdit -> {
            val entry = state.entry(action.key)
            if (entry == null) Reduced(state) else Reduced(state.copy(editor = editEditor(entry.key, entry.server, entry.automation)))
        }

        is Action.UpdateEditor -> {
            val editor = state.editor
            if (editor == null) Reduced(state)
            else Reduced(state.copy(editor = action.editor.withStatus(saving = editor.saving, error = null)))
        }

        Action.DismissEditor -> Reduced(state.copy(editor = null), Effect.cancel(CancelID.SaveEditor))

        Action.SubmitEditor -> submitEditor(state)

        is Action.EditorSaved -> {
            dependency(HapticsClient).play(Haptic.success)
            val key = AutomationKey.encode(action.serverID, action.automation.id)
            val next = state.upserting(action.serverID, action.automation)
                .copy(editor = null, selectedKey = key)
            val poll = if (action.automation.running) pollRunningEffect(next, action.serverID, action.automation.id) else Effect.none()
            Reduced(next, Effect.merge(Effect.cancel(CancelID.Fetch(action.serverID)), poll))
        }

        is Action.EditorFailed -> editorFailed(state, action.message)

        is Action.Delegate -> Reduced(state)
    }

    // region Servers

    private fun fetch(state: State, serverIDs: List<String>): Reduced<State, Action> {
        val client = dependency(OpenCodeClient)
        var next = state
        val effects = serverIDs.mapNotNull { id ->
            val server = state.servers[id]?.server ?: return@mapNotNull null
            next = next.updatingServer(id) { it.copy(phase = ServerAutomationsPhase.Loading, errorMessage = null) }
            Effect.run<Action> { send ->
                send(Action.ServerLoaded(id, client.listAutomations(server, null, null)))
            }.cancellable(CancelID.Fetch(id), cancelInFlight = true)
        }
        return Reduced(next, Effect.merge(effects))
    }

    private fun serverLoaded(state: State, serverID: String, result: AutomationsListResult): Reduced<State, Action> {
        val next = state.updatingServer(serverID) { srv ->
            when (result) {
                is AutomationsListResult.Loaded ->
                    srv.copy(phase = ServerAutomationsPhase.Loaded, automations = result.automations, errorMessage = null)
                AutomationsListResult.Unsupported ->
                    srv.copy(phase = ServerAutomationsPhase.Unsupported, automations = emptyList(), errorMessage = null)
                AutomationsListResult.Disabled ->
                    srv.copy(phase = ServerAutomationsPhase.Disabled, automations = emptyList(), errorMessage = null)
                AutomationsListResult.Unauthorized ->
                    srv.copy(phase = ServerAutomationsPhase.Unauthorized, automations = emptyList(), errorMessage = null)
                is AutomationsListResult.Failed -> {
                    AppLog.network.notice { "Automations list failed: ${result.statusCode?.let { "HTTP $it" } ?: "no status"}" }
                    srv.copy(phase = ServerAutomationsPhase.Failed, errorMessage = result.message)
                }
            }
        }
        val polls = if (result is AutomationsListResult.Loaded) {
            result.automations.filter { it.running }.map { pollRunningEffect(next, serverID, it.id) }
        } else {
            emptyList()
        }
        return Reduced(next, Effect.merge(polls))
    }

    private fun pollRunningEffect(state: State, serverID: String, automationID: String): Effect<Action> {
        val server = state.servers[serverID]?.server ?: return Effect.none()
        val key = AutomationKey.encode(serverID, automationID)
        val client = dependency(OpenCodeClient)
        val clock = dependency(Clock)
        return Effect.run<Action> { send ->
            clock.sleep(runningPollInterval)
            try {
                send(Action.PollRunningResponse(key, client.getAutomation(server, automationID), null))
            } catch (error: OpenCodeClientError) {
                send(Action.PollRunningResponse(key, null, error.statusCode))
            }
        }.cancellable(CancelID.PollRunning(key), cancelInFlight = true)
    }

    private fun toggleServer(state: State, serverID: String, shown: Boolean): Reduced<State, Action> {
        val srv = state.servers[serverID] ?: return Reduced(state)
        if (shown == (serverID !in state.hiddenServerIDs)) return Reduced(state)
        if (!shown && state.shownServers.size <= 1) return Reduced(state)
        val changed = Effect.send<Action>(Action.Delegate(DelegateAction.ServerShownChanged(serverID, shown)))
        if (!shown) {
            val selectionHidden = state.selectedKey?.let(AutomationKey::decode)?.first == serverID
            return Reduced(
                state.copy(
                    hiddenServerIDs = state.hiddenServerIDs + serverID,
                    selectedKey = if (selectionHidden) null else state.selectedKey,
                ),
                Effect.merge(changed, Effect.cancel(CancelID.Fetch(serverID))),
            )
        }
        val next = state.copy(hiddenServerIDs = state.hiddenServerIDs - serverID)
        if (srv.phase == ServerAutomationsPhase.Loaded) return Reduced(next, changed)
        val fetched = fetch(next, listOf(serverID))
        return Reduced(fetched.state, Effect.merge(changed, fetched.effect))
    }

    // endregion

    // region Row actions

    private fun mutate(
        state: State,
        key: String,
        label: String,
        allowed: (AutomationEntry) -> Boolean,
        request: suspend (OpenCodeClient, OpenCodeServer, String) -> OpenCodeAutomation,
    ): Reduced<State, Action> {
        val entry = state.entry(key) ?: return Reduced(state)
        if (state.busyKey != null || !allowed(entry)) return Reduced(state)
        return start(state, key) { client, send ->
            try {
                send(Action.MutationResponse(key, request(client, entry.server, entry.automation.id), null))
            } catch (error: OpenCodeClientError) {
                AppLog.network.notice { "Automation $label failed: ${error.logSummary}" }
                send(Action.MutationResponse(key, null, error.message, error.statusCode))
            }
        }
    }

    private fun confirmDelete(state: State): Reduced<State, Action> {
        val closed = state.copy(pendingDeleteKey = null)
        val entry = state.pendingDeleteEntry ?: return Reduced(closed)
        if (state.busyKey != null) return Reduced(closed)
        return start(closed, entry.key) { client, send ->
            try {
                client.deleteAutomation(entry.server, entry.automation.id)
                send(Action.DeleteResponse(entry.key, null))
            } catch (error: OpenCodeClientError) {
                if (error.statusCode == 404) {
                    send(Action.DeleteResponse(entry.key, null))
                } else {
                    AppLog.network.notice { "Automation delete failed: ${error.logSummary}" }
                    send(Action.DeleteResponse(entry.key, error.message))
                }
            }
        }
    }

    private fun start(
        state: State,
        key: String,
        operation: suspend (OpenCodeClient, Send<Action>) -> Unit,
    ): Reduced<State, Action> {
        dependency(HapticsClient).play(Haptic.tap)
        val client = dependency(OpenCodeClient)
        return Reduced(
            state.copy(busyKey = key, actionError = null),
            Effect.merge(
                Effect.cancel(CancelID.ActionError),
                Effect.run<Action> { send -> operation(client, send) }.cancellable(CancelID.Mutate(key), cancelInFlight = true),
            ),
        )
    }

    private fun actionFailed(state: State, message: String): Reduced<State, Action> {
        dependency(HapticsClient).play(Haptic.error)
        val clock = dependency(Clock)
        return Reduced(
            state.copy(actionError = message),
            Effect.run<Action> { send ->
                clock.sleep(actionErrorDuration)
                send(Action.ClearActionError)
            }.cancellable(CancelID.ActionError, cancelInFlight = true),
        )
    }

    // endregion

    // region Editor

    private fun openCreate(state: State): Reduced<State, Action> {
        val creatable = state.creatableServers
        val target = creatable.firstOrNull { it.server.persistenceID == state.currentServer.persistenceID }
            ?: creatable.firstOrNull()
            ?: state.shownServers.firstOrNull()
            ?: return Reduced(state)
        return Reduced(
            state.copy(
                editor = AutomationEditorState.Create(
                    serverID = target.server.persistenceID,
                    projectDirectory = target.projects.firstOrNull()?.directory.orEmpty(),
                ),
            ),
        )
    }

    private fun submitEditor(state: State): Reduced<State, Action> {
        val editor = state.editor ?: return Reduced(state)
        if (editor.saving) return Reduced(state)
        if (editor.name.isBlank()) return editorFailed(state, localized(R.string.drawer_automations_error_name_required))
        return when (editor) {
            is AutomationEditorState.Create -> submitCreate(state, editor)
            is AutomationEditorState.Edit -> submitEdit(state, editor)
        }
    }

    private fun submitCreate(state: State, editor: AutomationEditorState.Create): Reduced<State, Action> {
        val server = state.servers[editor.serverID]?.server ?: return Reduced(state)
        val name = editor.name.trim()
        val prompt = editor.prompt.trim()
        if (prompt.isEmpty()) return editorFailed(state, localized(R.string.drawer_automations_error_prompt_required))
        scheduleError(editor, isCode = false)?.let { return editorFailed(state, it) }
        val expires = if (editor.hasExpiry) editor.expiresInput.trim() else null
        if (expires?.isEmpty() == true) return editorFailed(state, localized(R.string.drawer_automations_error_expiry_required))
        val trigger = editor.trigger()
        val noDirectory = localized(R.string.drawer_automations_error_no_directory)
        return save(state, editor, "create") { client, send ->
            val request = CreateAutomationRequest(
                sessionID = editor.sessionID,
                name = name,
                trigger = trigger,
                action = AutomationActionInput.Prompt(prompt = prompt),
                expires = expires,
            )
            if (editor.sessionID != null) {
                send(Action.EditorSaved(editor.serverID, client.createAutomation(server, request)))
                return@save
            }
            val directory = editor.projectDirectory.trim().ifEmpty { client.defaultDirectory(server)?.trim().orEmpty() }
            if (directory.isEmpty()) {
                send(Action.EditorFailed(noDirectory))
                return@save
            }
            val created = client.createSession(server, directory, ServerID.newSessionID())
            try {
                client.renameSession(server, created.id, name)
            } catch (error: OpenCodeClientError) {
                AppLog.network.notice { "Automation session rename failed: ${error.logSummary}" }
            }
            val automation = try {
                client.createAutomation(server, request.copy(sessionID = created.id))
            } catch (error: OpenCodeClientError) {
                // Only clean up the new session when the server definitely rejected creation.
                if (error.statusCode != null) {
                    try {
                        client.deleteSession(server, created.id)
                    } catch (cleanup: OpenCodeClientError) {
                        AppLog.network.notice { "Automation session cleanup failed: ${cleanup.logSummary}" }
                    }
                }
                throw error
            }
            send(Action.EditorSaved(editor.serverID, automation))
        }
    }

    private fun submitEdit(state: State, editor: AutomationEditorState.Edit): Reduced<State, Action> {
        val original = editor.original
        val initial = editEditor(editor.key, editor.server, original)
        val name = editor.name.trim()

        val scheduleChanged = !editor.isEvent && editor.scheduleFields() != initial.scheduleFields()
        if (scheduleChanged) {
            scheduleError(editor, isCode = original.action is AutomationAction.Code)?.let { return editorFailed(state, it) }
        }

        val target = (original.action as? AutomationAction.Prompt)?.to
        val prompt = editor.prompt.trim()
        val promptChanged = editor.canEditActionBody && prompt != initial.prompt.trim()
        if (promptChanged && prompt.isEmpty()) {
            return editorFailed(state, localized(R.string.drawer_automations_error_prompt_required))
        }

        val expiresInput = editor.expiresInput.trim()
        val expires = when {
            !editor.hasExpiry -> if (initial.hasExpiry) AutomationExpiryUpdate.Clear else null
            expiresInput.isEmpty() -> return editorFailed(state, localized(R.string.drawer_automations_error_expiry_required))
            initial.hasExpiry && expiresInput == initial.expiresInput -> null
            else -> AutomationExpiryUpdate.At(expiresInput)
        }

        val request = UpdateAutomationRequest(
            name = name.takeIf { it != original.name },
            trigger = if (scheduleChanged) editor.trigger() else null,
            action = if (promptChanged) AutomationActionInput.Prompt(prompt = prompt, to = target) else null,
            expires = expires,
        )
        if (request == UpdateAutomationRequest()) return Reduced(state.copy(editor = null))
        return save(state, editor, "update") { client, send ->
            val updated = client.updateAutomation(editor.server, original.id, request)
            send(Action.EditorSaved(editor.server.persistenceID, updated))
        }
    }

    private fun save(
        state: State,
        editor: AutomationEditorState,
        label: String,
        operation: suspend (OpenCodeClient, Send<Action>) -> Unit,
    ): Reduced<State, Action> {
        val client = dependency(OpenCodeClient)
        return Reduced(
            state.copy(editor = editor.withStatus(saving = true, error = null)),
            Effect.run<Action> { send ->
                try {
                    operation(client, send)
                } catch (error: OpenCodeClientError) {
                    AppLog.network.notice { "Automation $label failed: ${error.logSummary}" }
                    send(Action.EditorFailed(error.message))
                }
            }.cancellable(CancelID.SaveEditor, cancelInFlight = true),
        )
    }

    private fun editorFailed(state: State, message: String): Reduced<State, Action> {
        val editor = state.editor ?: return Reduced(state)
        dependency(HapticsClient).play(Haptic.error)
        return Reduced(state.copy(editor = editor.withStatus(saving = false, error = message)))
    }

    private fun scheduleError(editor: AutomationEditorState, isCode: Boolean): String? = when (editor.scheduleKind) {
        EditorScheduleKind.Once ->
            if (editor.onceInput.isBlank()) localized(R.string.drawer_automations_error_time_required) else null
        EditorScheduleKind.Interval ->
            AutomationsScheduleFormat.validateInterval(editor.intervalAmount.trim().toIntOrNull() ?: 0, editor.intervalUnit, isCode)
        EditorScheduleKind.Cron ->
            if (AutomationsScheduleFormat.validateCron(editor.cronExpr)) null
            else localized(R.string.drawer_automations_error_invalid_cron)
    }

    // endregion

    companion object {
        private val actionErrorDuration = 5.seconds
private val runningPollInterval = 2.seconds

        fun initialState(
            currentServer: OpenCodeServer,
            currentProjects: List<OpenCodeProject>,
            currentSessions: List<OpenCodeSession>,
            otherServers: Map<String, OtherServerState>,
            savedServers: List<OpenCodeServer>,
            hiddenServerIDs: Set<String>,
            cachedSnapshots: Map<String, CachedHomeSnapshot>,
        ): AutomationsContract.State {
            val servers = linkedMapOf(
                currentServer.persistenceID to ServerAutomationsState(
                    server = currentServer,
                    projects = currentProjects,
                    sessions = currentSessions,
                ),
            )
            for (saved in savedServers) {
                val id = saved.persistenceID
                if (id in servers) continue
                val live = otherServers[id]
                val snapshot = live?.snapshot ?: cachedSnapshots[id]?.snapshot
                servers[id] = ServerAutomationsState(
                    // The live entry holds the address that last answered.
                    server = live?.server ?: saved,
                    projects = snapshot?.projects.orEmpty(),
                    sessions = snapshot?.sessions.orEmpty(),
                )
            }
            return State(currentServer = currentServer, servers = servers, hiddenServerIDs = hiddenServerIDs)
        }
    }
}

private fun State.entry(key: String): AutomationEntry? = allEntries.firstOrNull { it.key == key }

private fun State.settling(key: String): State = if (busyKey == key) copy(busyKey = null) else this

private fun State.updatingServer(serverID: String, transform: (ServerAutomationsState) -> ServerAutomationsState): State {
    val srv = servers[serverID] ?: return this
    return copy(servers = servers + (serverID to transform(srv)))
}

private fun State.upserting(serverID: String, automation: OpenCodeAutomation): State = updatingServer(serverID) { srv ->
    val known = srv.automations.any { it.id == automation.id }
    srv.copy(
        automations = if (known) srv.automations.map { if (it.id == automation.id) automation else it } else srv.automations + automation,
    )
}

private fun AutomationEditorState.withStatus(saving: Boolean, error: String?): AutomationEditorState = when (this) {
    is AutomationEditorState.Create -> copy(saving = saving, error = error)
    is AutomationEditorState.Edit -> copy(saving = saving, error = error)
}

/** The fields the chosen schedule kind reads; equal when the schedule is. */
private fun AutomationEditorState.scheduleFields(): List<Any> = when (scheduleKind) {
    EditorScheduleKind.Once -> listOf(scheduleKind, onceInput.trim(), tz.trim())
    EditorScheduleKind.Interval -> listOf(scheduleKind, intervalAmount.trim(), intervalUnit, tz.trim())
    EditorScheduleKind.Cron -> listOf(scheduleKind, cronExpr.trim(), tz.trim())
}

/** Call only once the schedule validates. */
private fun AutomationEditorState.trigger(): AutomationTrigger {
    val zone = tz.trim().ifEmpty { null }
    return when (scheduleKind) {
        EditorScheduleKind.Once -> AutomationTrigger.At(onceInput.trim(), zone)
        EditorScheduleKind.Interval -> AutomationTrigger.Every(intervalUnit.text(intervalAmount.trim().toInt()), zone)
        EditorScheduleKind.Cron -> AutomationTrigger.Cron(cronExpr.trim(), zone)
    }
}

private val intervalPattern = Regex("""^(\d+)\s*(second|minute|hour|day)s?$""", RegexOption.IGNORE_CASE)

private fun editEditor(key: String, server: OpenCodeServer, automation: OpenCodeAutomation): AutomationEditorState.Edit {
    val defaults = AutomationEditorState.Create(serverID = server.persistenceID, projectDirectory = "")
    val trigger = automation.trigger
    val every = (trigger as? AutomationTrigger.Every)?.let { intervalPattern.find(it.every.trim()) }
    val triggerZone = when (trigger) {
        is AutomationTrigger.At -> trigger.tz
        is AutomationTrigger.Every -> trigger.tz
        is AutomationTrigger.Cron -> trigger.tz
        is AutomationTrigger.Event, is AutomationTrigger.Unknown -> null
    }
    return AutomationEditorState.Edit(
        key = key,
        server = server,
        original = automation,
        name = automation.name,
        scheduleKind = when (trigger) {
            is AutomationTrigger.At -> EditorScheduleKind.Once
            is AutomationTrigger.Cron -> EditorScheduleKind.Cron
            is AutomationTrigger.Every, is AutomationTrigger.Event, is AutomationTrigger.Unknown -> EditorScheduleKind.Interval
        },
        onceInput = (trigger as? AutomationTrigger.At)?.at ?: defaults.onceInput,
        // A duration the amount and unit can't show starts blank, and is kept unless the schedule is edited.
        intervalAmount = if (trigger is AutomationTrigger.Every) every?.groupValues?.get(1).orEmpty() else defaults.intervalAmount,
        intervalUnit = every?.groupValues?.get(2)?.let { unit -> IntervalUnit.entries.first { it.singular.equals(unit, ignoreCase = true) } }
            ?: defaults.intervalUnit,
        cronExpr = (trigger as? AutomationTrigger.Cron)?.cron ?: defaults.cronExpr,
        tz = triggerZone ?: automation.tz,
        prompt = (automation.action as? AutomationAction.Prompt)?.prompt.orEmpty(),
        hasExpiry = automation.expires != null,
        expiresInput = automation.expires?.let { Instant.ofEpochMilli(it).toString() } ?: defaults.expiresInput,
    )
}
