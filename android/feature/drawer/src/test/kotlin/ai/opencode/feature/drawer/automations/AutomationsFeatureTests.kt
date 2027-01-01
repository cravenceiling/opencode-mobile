package ai.opencode.feature.drawer.automations

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeFeatureTestSupport
import ai.opencode.feature.drawer.OtherServerState
import ai.opencode.feature.drawer.automations.AutomationsContract.Action
import ai.opencode.feature.drawer.automations.AutomationsContract.DelegateAction
import ai.opencode.feature.drawer.automations.AutomationsContract.State
import ai.opencode.server.CachedHomeSnapshot
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AutomationAction
import ai.opencode.server.model.AutomationActionInput
import ai.opencode.server.model.AutomationExpiryUpdate
import ai.opencode.server.model.AutomationStatus
import ai.opencode.server.model.AutomationTarget
import ai.opencode.server.model.AutomationTrigger
import ai.opencode.server.model.AutomationsListResult
import ai.opencode.server.model.CreateAutomationRequest
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.UpdateAutomationRequest
import java.util.Collections
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Automations of several saved servers in one list: merging, filtering, and each action reaching only its own server. */
class AutomationsFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a", name = "Laptop")
    private val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b", name = "Studio")
    private val laptopID get() = laptop.persistenceID
    private val studioID get() = studio.persistenceID

    private val calls: MutableList<Pair<String, OpenCodeServer>> = Collections.synchronizedList(mutableListOf())
    private val creates: MutableList<CreateAutomationRequest> = Collections.synchronizedList(mutableListOf())
    private val updates: MutableList<Pair<String, UpdateAutomationRequest>> = Collections.synchronizedList(mutableListOf())
    private val haptics: MutableList<Haptic> = Collections.synchronizedList(mutableListOf())
    private val clock = TestClock()

    private fun automation(
        id: String,
        name: String = id,
        trigger: AutomationTrigger = AutomationTrigger.Every("1 hour"),
        action: AutomationAction = AutomationAction.Prompt("Check", AutomationTarget.Session("ses_1")),
        status: AutomationStatus = AutomationStatus.Active,
        nextDueAt: Long? = null,
        expires: Long? = null,
        running: Boolean = false,
    ) = OpenCodeAutomation(
        id = id,
        name = name,
        projectID = "prj_app",
        sessionID = "ses_1",
        directory = "/app",
        trigger = trigger,
        tz = "UTC",
        action = action,
        expires = expires,
        status = status,
        nextDueAt = nextDueAt,
        running = running,
        createdAt = 1,
        updatedAt = 1,
    )

    private val eventTrigger = AutomationTrigger.Event(server = "chat", event = "message")

    private fun loaded(
        server: OpenCodeServer,
        vararg automations: OpenCodeAutomation,
        phase: ServerAutomationsPhase = ServerAutomationsPhase.Loaded,
        projects: List<OpenCodeProject> = emptyList(),
    ) = server.persistenceID to ServerAutomationsState(server, phase, automations.toList(), projects)

    private fun state(vararg servers: Pair<String, ServerAutomationsState>) = State(currentServer = laptop, servers = mapOf(*servers))

    private fun key(server: OpenCodeServer, id: String) = AutomationKey.encode(server.persistenceID, id)

    private fun log(name: String, server: OpenCodeServer) {
        calls += name to server
    }

    /** A client that answers every call and records which server it was sent to. */
    private fun recordingClient(): OpenCodeClient = HomeFeatureTestSupport.client {
        copy(
            listAutomations = { server, _, _ -> log("list", server); AutomationsListResult.Loaded(emptyList()) },
            runAutomation = { server, id -> log("run", server); automation(id, name = "ran") },
            pauseAutomation = { server, id -> log("pause", server); automation(id, status = AutomationStatus.Paused) },
            resumeAutomation = { server, id -> log("resume", server); automation(id) },
            deleteAutomation = { server, _ -> log("delete", server) },
            defaultDirectory = { server -> log("defaultDirectory", server); "/home" },
            createSession = { server, directory, id ->
                log("createSession", server)
                HomeFeatureTestSupport.session(checkNotNull(id), directory = directory)
            },
            renameSession = { server, _, _ -> log("renameSession", server) },
            deleteSession = { server, _ -> log("deleteSession", server) },
            createAutomation = { server, request ->
                log("create", server)
                creates += request
                automation("aut_new", name = request.name, trigger = request.trigger)
            },
            updateAutomation = { server, id, request ->
                log("update", server)
                updates += id to request
                automation(id, name = request.name ?: id)
            },
        )
    }

    private fun CoroutineScope.store(
        state: State,
        client: OpenCodeClient = recordingClient(),
    ): TestStore<State, Action> = TestStore(state, AutomationsFeature(), this) {
        this[OpenCodeClient] = client
        this[Clock] = this@AutomationsFeatureTests.clock
        this[HapticsClient] = HapticsClient(play = { haptics += it })
    }

    private fun State.automations(server: OpenCodeServer) = servers.getValue(server.persistenceID).automations
    private fun State.phase(server: OpenCodeServer) = servers.getValue(server.persistenceID).phase
    private val State.edit get() = editor as AutomationEditorState.Edit
    private val State.create get() = editor as AutomationEditorState.Create

    // MARK: Loading and merging

    @Test
    fun initialStateCoversEverySavedServerOnceWithItsOwnProjects() {
        val box = OpenCodeServer(url = "http://10.0.0.5:4096", username = "opencode", password = "c", name = "Box")
        val app = OpenCodeProject(id = "prj_app", name = "app", directory = "/app")
        val site = OpenCodeProject(id = "prj_site", name = "site", directory = "/site")
        val notes = OpenCodeProject(id = "prj_notes", name = "notes", directory = "/notes")
        val session = HomeFeatureTestSupport.session("ses_1")
        val stale = HomeFeatureTestSupport.snapshot(emptyList(), projects = listOf(app))

        val state = AutomationsFeature.initialState(
            currentServer = laptop,
            currentProjects = listOf(app),
            currentSessions = listOf(session),
            otherServers = mapOf(
                studioID to OtherServerState(studio, HomeFeatureTestSupport.snapshot(emptyList(), projects = listOf(site))),
            ),
            savedServers = listOf(studio, laptop, box),
            hiddenServerIDs = setOf(box.persistenceID),
            cachedSnapshots = mapOf(
                studioID to CachedHomeSnapshot(studioID, stale),
                box.persistenceID to CachedHomeSnapshot(
                    box.persistenceID,
                    HomeFeatureTestSupport.snapshot(emptyList(), projects = listOf(notes)),
                ),
            ),
        )

        assertEquals(listOf(laptop, studio, box), state.allServers)
        assertEquals(listOf(listOf(app), listOf(site), listOf(notes)), state.servers.values.map { it.projects })
        assertEquals(listOf(session), state.servers.getValue(laptopID).sessions)
        assertEquals(listOf(laptop, studio), state.shownServers.map { it.server })
        assertTrue(state.isLoadingInitial)
    }

    @Test
    fun taskMergesEveryServersAutomationsActiveThenPausedThenDone() = runTest {
        val lists = mapOf(
            laptopID to listOf(
                automation("l_done", status = AutomationStatus.Done),
                automation("l_late", nextDueAt = 300),
                automation("l_soon", nextDueAt = 100),
            ),
            studioID to listOf(
                automation("s_paused", status = AutomationStatus.Paused),
                automation("s_mid", nextDueAt = 200),
            ),
        )
        val client = recordingClient().copy(
            listAutomations = { server, directory, sessionID ->
                log("list", server)
                assertNull(directory)
                assertNull(sessionID)
                AutomationsListResult.Loaded(lists.getValue(server.persistenceID))
            },
        )
        val store = store(
            state(
                loaded(laptop, phase = ServerAutomationsPhase.Loading),
                loaded(studio, phase = ServerAutomationsPhase.Loading),
            ),
            client,
        )

        store.send(Action.Task)
        for (server in listOf(laptop, studio)) {
            val id = server.persistenceID
            store.receive(Action.ServerLoaded(id, AutomationsListResult.Loaded(lists.getValue(id)))) {
                it.copy(servers = it.servers + loaded(server, *lists.getValue(id).toTypedArray()))
            }
        }
        store.finish()

        assertEquals(listOf("l_soon", "s_mid", "l_late", "s_paused", "l_done"), store.state.allEntries.map { it.automation.id })
        assertEquals(listOf("Laptop", "Studio", "Laptop", "Studio", "Laptop"), store.state.allEntries.map { it.serverName })
        assertEquals(listOf("list" to laptop, "list" to studio), calls.toList())
    }

    @Test
    fun refreshKeepsTheListWhileItLoadsAndSkipsHiddenServers() = runTest {
        val existing = automation("aut_1")
        val store = store(
            state(loaded(laptop, existing), loaded(studio)).copy(hiddenServerIDs = setOf(studioID)),
        )

        store.send(Action.RefreshTapped) {
            it.copy(servers = it.servers + loaded(laptop, existing, phase = ServerAutomationsPhase.Loading))
        }
        assertEquals(listOf(existing), store.state.automations(laptop))
        store.receive(Action.ServerLoaded(laptopID, AutomationsListResult.Loaded(emptyList()))) {
            it.copy(servers = it.servers + loaded(laptop))
        }
        store.finish()
        assertEquals(listOf("list" to laptop), calls.toList())
    }

    @Test
    fun aServerThatCantListLeavesTheOnlineOneAlone() {
        val cases = listOf(
            AutomationsListResult.Unsupported to ServerAutomationsPhase.Unsupported,
            AutomationsListResult.Disabled to ServerAutomationsPhase.Disabled,
            AutomationsListResult.Unauthorized to ServerAutomationsPhase.Unauthorized,
            AutomationsListResult.Failed("Offline") to ServerAutomationsPhase.Failed,
        )
        for ((result, phase) in cases) {
            runTest {
                val online = automation("l_1")
                val client = recordingClient().copy(
                    listAutomations = { server, _, _ ->
                        if (server == laptop) AutomationsListResult.Loaded(listOf(online)) else result
                    },
                )
                val store = store(
                    state(
                        loaded(laptop, phase = ServerAutomationsPhase.Loading),
                        loaded(studio, automation("s_1"), phase = ServerAutomationsPhase.Loading),
                    ),
                    client,
                )
                store.exhaustive = false

                store.send(Action.Task)
                store.receive(Action.ServerLoaded(studioID, result))
                store.finish()

                assertEquals(ServerAutomationsPhase.Loaded, store.state.phase(laptop))
                assertEquals(listOf(online), store.state.automations(laptop))
                assertEquals(phase, store.state.phase(studio))
                val offline = phase == ServerAutomationsPhase.Failed
                assertEquals(if (offline) listOf("s_1") else emptyList<String>(), store.state.automations(studio).map { it.id })
                assertEquals(if (offline) "Offline" else null, store.state.servers.getValue(studioID).errorMessage)
                assertEquals(listOf(laptop), store.state.creatableServers.map { it.server })
            }
        }
    }

    // MARK: Identical IDs

    @Test
    fun theSameAutomationIDOnTwoServersActsOnlyOnTheTappedServer() = runTest {
        val shared = automation("aut_same")
        val store = store(state(loaded(laptop, shared), loaded(studio, shared)))
        assertEquals(setOf(key(laptop, "aut_same"), key(studio, "aut_same")), store.state.allEntries.map { it.key }.toSet())
        assertNotEquals(key(laptop, "aut_same"), key(studio, "aut_same"))
        store.exhaustive = false
        val studioKey = key(studio, "aut_same")

        store.send(Action.RunNowTapped(studioKey))
        store.receive(Action.MutationResponse(studioKey, automation("aut_same", name = "ran"), null))
        assertEquals("ran", store.state.automations(studio).single().name)

        store.send(Action.PauseTapped(studioKey))
        store.receive(Action.MutationResponse(studioKey, automation("aut_same", status = AutomationStatus.Paused), null))
        store.send(Action.ResumeTapped(studioKey))
        store.receive(Action.MutationResponse(studioKey, shared, null))

        store.send(Action.DeleteTapped(studioKey))
        store.send(Action.DeleteConfirmed)
        store.receive(Action.DeleteResponse(studioKey, null))
        store.finish()

        assertEquals(listOf("run", "pause", "resume", "delete"), calls.map { it.first })
        assertTrue(calls.all { it.second == studio && it.second.password == "b" })
        assertEquals(listOf(shared), store.state.automations(laptop))
        assertTrue(store.state.automations(studio).isEmpty())
    }

    // MARK: Server filter

    @Test
    fun hidingAServerStopsItsReadAndShowingItReadsAgain() = runTest {
        val client = recordingClient().copy(
            listAutomations = { server, _, _ ->
                log("list", server)
                if (calls.count { it == "list" to studio } == 1) awaitCancellation()
                AutomationsListResult.Loaded(emptyList())
            },
        )
        val store = store(
            state(loaded(laptop, automation("l_1")), loaded(studio, automation("s_1"))).copy(
                selectedKey = key(studio, "s_1"),
                hiddenServerIDs = setOf(laptopID),
            ),
            client,
        )

        store.send(Action.RefreshTapped) {
            it.copy(servers = it.servers + loaded(studio, automation("s_1"), phase = ServerAutomationsPhase.Loading))
        }
        store.send(Action.ServerFilterToggled(laptopID, true)) { it.copy(hiddenServerIDs = emptySet()) }
        store.receive(Action.Delegate(DelegateAction.ServerShownChanged(laptopID, true)))

        store.send(Action.ServerFilterToggled(studioID, false)) {
            it.copy(hiddenServerIDs = setOf(studioID), selectedKey = null)
        }
        store.receive(Action.Delegate(DelegateAction.ServerShownChanged(studioID, false)))
        assertEquals(listOf("l_1"), store.state.allEntries.map { it.automation.id })

        store.send(Action.ServerFilterToggled(laptopID, false))

        store.send(Action.ServerFilterToggled(studioID, true)) { it.copy(hiddenServerIDs = emptySet()) }
        store.receive(Action.Delegate(DelegateAction.ServerShownChanged(studioID, true)))
        store.receive(Action.ServerLoaded(studioID, AutomationsListResult.Loaded(emptyList()))) {
            it.copy(servers = it.servers + loaded(studio))
        }
        store.finish()
        assertEquals(listOf("list" to studio, "list" to studio), calls.toList())
    }

    // MARK: Row actions

    @Test
    fun aFailedActionShowsItsErrorForFiveSeconds() = runTest {
        val target = key(studio, "aut_1")
        val client = recordingClient().copy(pauseAutomation = { _, _ -> throw OpenCodeClientError("Couldn’t pause") })
        val store = store(state(loaded(laptop), loaded(studio, automation("aut_1"))), client)

        store.send(Action.PauseTapped(target)) { it.copy(busyKey = target) }
        store.receive(Action.MutationResponse(target, null, "Couldn’t pause")) {
            it.copy(busyKey = null, actionError = "Couldn’t pause")
        }
        assertEquals(listOf(Haptic.tap, Haptic.error), haptics.toList())
        clock.advance(4.seconds)
        assertEquals("Couldn’t pause", store.state.actionError)
        clock.advance(1.seconds)
        store.receive(Action.ClearActionError) { it.copy(actionError = null) }
        store.finish()
    }

    @Test
    fun deleteAsksFirstAndClosesTheDeletedDetail() = runTest {
        val target = key(laptop, "aut_1")
        val store = store(state(loaded(laptop, automation("aut_1"), automation("aut_2"))).copy(selectedKey = target))

        store.send(Action.DeleteTapped(target)) { it.copy(pendingDeleteKey = target) }
        store.send(Action.DeleteCancelled) { it.copy(pendingDeleteKey = null) }
        assertTrue(calls.isEmpty())

        store.send(Action.DeleteTapped(target)) { it.copy(pendingDeleteKey = target) }
        store.send(Action.DeleteConfirmed) { it.copy(pendingDeleteKey = null, busyKey = target) }
        store.receive(Action.DeleteResponse(target, null)) {
            it.copy(busyKey = null, selectedKey = null, servers = it.servers + loaded(laptop, automation("aut_2")))
        }
        store.finish()
        assertEquals(listOf("delete" to laptop), calls.toList())
    }

    @Test
    fun aFailedDeleteKeepsTheAutomation() = runTest {
        val target = key(laptop, "aut_1")
        val client = recordingClient().copy(deleteAutomation = { _, _ -> throw OpenCodeClientError("Couldn’t delete") })
        val store = store(state(loaded(laptop, automation("aut_1"))), client)
        store.exhaustive = false

        store.send(Action.DeleteTapped(target))
        store.send(Action.DeleteConfirmed)
        store.receive(Action.DeleteResponse(target, "Couldn’t delete"))
        assertEquals(listOf("aut_1"), store.state.automations(laptop).map { it.id })
        assertEquals("Couldn’t delete", store.state.actionError)
        assertNull(store.state.busyKey)
        store.send(Action.ClearActionError)
        store.finish()
        assertNull(store.state.actionError)
    }

    // MARK: Create

    private suspend fun TestStore<State, Action>.fillCreate(change: (AutomationEditorState.Create) -> AutomationEditorState.Create = { it }) {
        send(Action.OpenCreate)
        send(Action.UpdateEditor(change(state.create.copy(name = " Morning ", prompt = " Check the build "))))
    }

    @Test
    fun createMakesANamedSessionOnTheChosenServerFirst() = runTest {
        val sessions = mutableListOf<Pair<String, String>>()
        val renames = mutableListOf<Pair<String, String>>()
        val base = recordingClient()
        val client = base.copy(
            createSession = { server, directory, id ->
                sessions += checkNotNull(id) to directory
                base.createSession(server, directory, id)
            },
            renameSession = { server, id, title ->
                renames += id to title
                base.renameSession(server, id, title)
            },
        )
        val store = store(state(loaded(laptop), loaded(studio)), client)
        store.exhaustive = false

        store.fillCreate { it.copy(serverID = studioID, projectDirectory = "/site", hasExpiry = true, expiresInput = " in 2 days ") }
        store.send(Action.SubmitEditor)
        store.receive({ it is Action.EditorSaved }, "EditorSaved")
        store.finish()

        assertEquals(listOf("createSession", "renameSession", "create"), calls.map { it.first })
        assertTrue(calls.all { it.second == studio })
        val (sessionID, directory) = sessions.single()
        assertTrue(sessionID.startsWith("ses_"))
        assertEquals("/site", directory)
        assertEquals(listOf(sessionID to "Morning"), renames)
        assertEquals(
            listOf(
                CreateAutomationRequest(
                    sessionID = sessionID,
                    name = "Morning",
                    trigger = AutomationTrigger.Every("1 hour"),
                    action = AutomationActionInput.Prompt("Check the build"),
                    expires = "in 2 days",
                ),
            ),
            creates.toList(),
        )
        assertNull(store.state.editor)
        assertEquals(key(studio, "aut_new"), store.state.selectedKey)
        assertEquals(listOf("aut_new"), store.state.automations(studio).map { it.id })
        assertTrue(store.state.automations(laptop).isEmpty())
        assertEquals(listOf(Haptic.success), haptics.toList())
    }

    @Test
    fun createInAnExistingSessionMakesNoNewOne() = runTest {
        val store = store(state(loaded(laptop)))
        store.exhaustive = false
        store.fillCreate { it.copy(sessionID = "ses_open", scheduleKind = EditorScheduleKind.Once, onceInput = "in 1 hour", tz = "UTC") }
        store.send(Action.SubmitEditor)
        store.receive({ it is Action.EditorSaved }, "EditorSaved")
        store.finish()
        assertEquals(listOf("create" to laptop), calls.toList())
        assertEquals("ses_open", creates.single().sessionID)
        assertEquals(AutomationTrigger.At("in 1 hour", "UTC"), creates.single().trigger)
    }

    @Test
    fun aFailedRenameStillCreatesAndABlankProjectUsesTheServersFolder() = runTest {
        var directory: String? = null
        val base = recordingClient()
        val client = base.copy(
            createSession = { server, folder, id ->
                directory = folder
                base.createSession(server, folder, id)
            },
            renameSession = { _, _, _ -> throw OpenCodeClientError("No rename") },
        )
        val store = store(state(loaded(laptop)), client)
        store.exhaustive = false
        store.fillCreate()
        assertEquals("", store.state.create.projectDirectory)
        store.send(Action.SubmitEditor)
        store.receive({ it is Action.EditorSaved }, "EditorSaved")
        store.finish()
        assertEquals("/home", directory)
        assertEquals(listOf("defaultDirectory", "createSession", "create"), calls.map { it.first })
    }

    @Test
    fun aFailedCreateRemovesItsSessionAndKeepsTheEditor() = runTest {
        val removed = mutableListOf<String>()
        var made: String? = null
        val base = recordingClient()
        val client = base.copy(
            createSession = { server, directory, id ->
                made = id
                base.createSession(server, directory, id)
            },
            deleteSession = { server, id ->
                assertEquals(laptop, server)
                removed += id
            },
            createAutomation = { _, _ -> throw OpenCodeClientError("Bad schedule", statusCode = 400) },
        )
        val store = store(state(loaded(laptop)), client)
        store.exhaustive = false
        store.fillCreate()
        store.send(Action.SubmitEditor)
        assertTrue(store.state.create.saving)
        store.receive(Action.EditorFailed("Bad schedule"))
        store.finish()
        assertEquals(listOf(made), removed)
        assertFalse(store.state.create.saving)
        assertEquals("Bad schedule", store.state.create.error)
        assertEquals(listOf(Haptic.error), haptics.toList())
    }

    @Test
    fun createWithNoFolderAnywhereAsksForOne() = runTest {
        val store = store(state(loaded(laptop)), recordingClient().copy(defaultDirectory = { null }))
        store.exhaustive = false
        store.fillCreate()
        store.send(Action.SubmitEditor)
        store.receive(Action.EditorFailed("Choose a project folder"))
        store.finish()
        assertEquals("Choose a project folder", store.state.create.error)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun createValidatesBeforeSendingAnything() = runTest {
        val cases: List<Pair<String, (AutomationEditorState.Create) -> AutomationEditorState.Create>> = listOf(
            "Enter a name" to { it.copy(name = " ") },
            "Enter a prompt" to { it.copy(prompt = " ") },
            "Enter a run time" to { it.copy(scheduleKind = EditorScheduleKind.Once, onceInput = " ") },
            "The shortest interval is 1 minute" to { it.copy(intervalAmount = "30", intervalUnit = IntervalUnit.Second) },
            "Enter an interval greater than zero" to { it.copy(intervalAmount = "") },
            "Enter a valid 5-field cron expression" to { it.copy(scheduleKind = EditorScheduleKind.Cron, cronExpr = "0 9") },
            "Enter an expiry time" to { it.copy(hasExpiry = true, expiresInput = " ") },
        )
        val store = store(state(loaded(laptop)))
        store.exhaustive = false
        for ((message, change) in cases) {
            store.fillCreate(change)
            assertNull(store.state.create.error)
            store.send(Action.SubmitEditor)
            assertEquals(message, store.state.create.error)
            assertFalse(store.state.create.saving)
        }
        store.finish()
        assertTrue(calls.isEmpty())
    }

    @Test
    fun createStartsOnTheCurrentServerUnlessItCantCreate() = runTest {
        val app = OpenCodeProject(id = "prj_app", name = "app", directory = "/app")
        val site = OpenCodeProject(id = "prj_site", name = "site", directory = "/site")
        val cases = listOf(
            ServerAutomationsPhase.Loaded to (laptopID to "/app"),
            ServerAutomationsPhase.Unsupported to (studioID to "/site"),
        )
        for ((phase, expected) in cases) {
            val store = store(
                state(loaded(studio, projects = listOf(site)), loaded(laptop, phase = phase, projects = listOf(app))),
            )
            store.send(Action.OpenCreate) {
                it.copy(editor = AutomationEditorState.Create(serverID = expected.first, projectDirectory = expected.second))
            }
            store.finish()
        }
    }

    @Test
    fun dismissingTheEditorCancelsItsSave() = runTest {
        val client = recordingClient().copy(createAutomation = { _, _ -> awaitCancellation() })
        val store = store(state(loaded(laptop)), client)
        store.exhaustive = false
        store.fillCreate { it.copy(sessionID = "ses_open") }
        store.send(Action.SubmitEditor)
        store.exhaustive = true
        store.send(Action.DismissEditor) { it.copy(editor = null) }
        store.finish()
    }

    // MARK: Edit

    @Test
    fun editFillsInTheScheduleTheAutomationHas() = runTest {
        val cases: List<Pair<AutomationTrigger, (AutomationEditorState.Edit) -> List<Any>>> = listOf(
            AutomationTrigger.At("2026-10-27T09:00", "Europe/Madrid") to { listOf(it.scheduleKind, it.onceInput, it.tz) },
            AutomationTrigger.Every("15 minutes") to { listOf(it.scheduleKind, it.intervalAmount, it.intervalUnit, it.tz) },
            AutomationTrigger.Cron("0 9 * * 1-5") to { listOf(it.scheduleKind, it.cronExpr, it.tz) },
            eventTrigger to { listOf(it.isEvent) },
        )
        val expected: List<List<Any>> = listOf(
            listOf(EditorScheduleKind.Once, "2026-10-27T09:00", "Europe/Madrid"),
            listOf(EditorScheduleKind.Interval, "15", IntervalUnit.Minute, "UTC"),
            listOf(EditorScheduleKind.Cron, "0 9 * * 1-5", "UTC"),
            listOf(true),
        )
        val actual = cases.map { (trigger, read) ->
            val store = store(state(loaded(laptop, automation("aut_1", trigger = trigger, expires = 0))))
            store.exhaustive = false
            store.send(Action.OpenEdit(key(laptop, "aut_1")))
            assertEquals("Check", store.state.edit.prompt)
            assertTrue(store.state.edit.hasExpiry)
            assertEquals("1970-01-01T00:00:00Z", store.state.edit.expiresInput)
            read(store.state.edit)
        }
        assertEquals(expected, actual)
    }

    @Test
    fun editSendsOnlyWhatChangedToTheAutomationsServer() = runTest {
        val cases: List<Pair<(AutomationEditorState.Edit) -> AutomationEditorState.Edit, UpdateAutomationRequest>> = listOf(
            Pair({ it.copy(name = " Renamed ") }, UpdateAutomationRequest(name = "Renamed")),
            Pair(
                { it.copy(intervalAmount = "2") },
                UpdateAutomationRequest(trigger = AutomationTrigger.Every("2 hours", "UTC")),
            ),
            Pair(
                { it.copy(scheduleKind = EditorScheduleKind.Cron, cronExpr = "0 9 * * *") },
                UpdateAutomationRequest(trigger = AutomationTrigger.Cron("0 9 * * *", "UTC")),
            ),
            Pair(
                { it.copy(prompt = "New prompt") },
                UpdateAutomationRequest(action = AutomationActionInput.Prompt("New prompt", AutomationTarget.Session("ses_1"))),
            ),
            Pair({ it.copy(hasExpiry = false) }, UpdateAutomationRequest(expires = AutomationExpiryUpdate.Clear)),
            Pair({ it.copy(expiresInput = "in 8 hours") }, UpdateAutomationRequest(expires = AutomationExpiryUpdate.At("in 8 hours"))),
        )
        for ((change, request) in cases) {
            updates.clear()
            calls.clear()
            val same = automation("aut_same", expires = 1_000)
            val store = store(state(loaded(laptop, same), loaded(studio, same)))
            store.exhaustive = false
            store.send(Action.OpenEdit(key(studio, "aut_same")))
            store.send(Action.UpdateEditor(change(store.state.edit)))
            store.send(Action.SubmitEditor)
            store.receive({ it is Action.EditorSaved }, "EditorSaved")
            store.finish()
            assertEquals(listOf("aut_same" to request), updates.toList())
            assertEquals(listOf("update" to studio), calls.toList())
            assertEquals(listOf(same), store.state.automations(laptop))
            assertNull(store.state.editor)
            assertEquals(key(studio, "aut_same"), store.state.selectedKey)
        }
    }

    @Test
    fun anUnchangedEditClosesWithoutARequest() = runTest {
        // Neither schedule can be shown in the editor, so neither may be rewritten.
        val triggers = listOf(AutomationTrigger.Every("1 hour 30 minutes"), AutomationTrigger.Unknown("sunrise"))
        for (trigger in triggers) {
            val store = store(state(loaded(laptop, automation("aut_1", trigger = trigger, expires = 1_000))))
            store.exhaustive = false
            store.send(Action.OpenEdit(key(laptop, "aut_1")))
            store.exhaustive = true
            store.send(Action.SubmitEditor) { it.copy(editor = null) }
            store.finish()
        }
        assertTrue(calls.isEmpty())
    }

    // MARK: Events

    @Test
    fun eventAutomationsCantRunOrChangeTriggerButPauseResumeAndDelete() = runTest {
        val target = key(laptop, "aut_event")
        val event = automation("aut_event", trigger = eventTrigger)
        val paused = event.copy(status = AutomationStatus.Paused)
        val client = recordingClient().copy(
            pauseAutomation = { server, _ -> log("pause", server); paused },
            resumeAutomation = { server, _ -> log("resume", server); event },
            updateAutomation = { server, id, request ->
                log("update", server)
                updates += id to request
                event.copy(name = request.name.orEmpty())
            },
        )
        val store = store(state(loaded(laptop, event)), client)

        store.send(Action.RunNowTapped(target))
        assertTrue(calls.isEmpty())
        assertTrue(haptics.isEmpty())

        store.exhaustive = false
        store.send(Action.PauseTapped(target))
        store.receive(Action.MutationResponse(target, paused, null))
        store.send(Action.ResumeTapped(target))
        store.receive(Action.MutationResponse(target, event, null))

        store.send(Action.OpenEdit(target))
        store.send(Action.UpdateEditor(store.state.edit.copy(name = "Renamed", intervalAmount = "5", tz = "Europe/Madrid")))
        store.send(Action.SubmitEditor)
        store.receive({ it is Action.EditorSaved }, "EditorSaved")
        assertEquals(listOf("aut_event" to UpdateAutomationRequest(name = "Renamed")), updates.toList())

        store.send(Action.DeleteTapped(target))
        store.send(Action.DeleteConfirmed)
        store.receive(Action.DeleteResponse(target, null))
        store.finish()
        assertEquals(listOf("pause", "resume", "update", "delete"), calls.map { it.first })
        assertTrue(store.state.automations(laptop).isEmpty())
        assertNull(store.state.selectedKey)
    }

    // MARK: Navigation

    @Test
    fun openingASessionAndClosingTellTheParent() = runTest {
        val store = store(state(loaded(laptop), loaded(studio)))
        store.send(Action.OpenSessionTapped(studio, "ses_1"))
        store.receive(Action.Delegate(DelegateAction.OpenSession(studio, "ses_1")))
        store.send(Action.CloseTapped)
        store.receive(Action.Delegate(DelegateAction.Close))
        store.finish()
    }

    @Test
    fun searchSelectionAndDoneAreLocal() = runTest {
        val store = store(state(loaded(laptop, automation("aut_1", name = "Nightly"), automation("aut_2", name = "Weekly"))))
        store.send(Action.SearchChanged("night")) { it.copy(search = "night") }
        assertEquals(listOf("aut_1"), store.state.filteredEntries.map { it.automation.id })
        store.send(Action.ToggleDoneExpanded) { it.copy(showDone = true) }
        store.send(Action.SelectAutomation(key(laptop, "aut_1"))) { it.copy(selectedKey = key(laptop, "aut_1")) }
        assertEquals("aut_1", store.state.selectedEntry?.automation?.id)
        store.send(Action.ClearSelection) { it.copy(selectedKey = null) }
        store.finish()
        assertTrue(calls.isEmpty())
    }

    @Test
    fun eventAutomationCannotEditPromptOrSchedule() = runTest {
        val eventAuto = automation(
            id = "aut_ev",
            name = "Deploy watch",
            trigger = AutomationTrigger.Event(server = "ci", event = "deploy.done"),
            action = AutomationAction.Prompt("Notify me", AutomationTarget.Session("ses_1")),
        )
        val current = state(loaded(laptop, eventAuto))
        val entry = current.allEntries.single()
        assertFalse(entry.canEditSchedule)
        assertFalse(entry.canEditActionBody)
        assertFalse(entry.canRunNow)
    }

    @Test
    fun singleHiddenServerStillShowsAndAllowsCreate() = runTest {
        val auto = automation("aut_only", "Solo")
        val current = state(loaded(laptop, auto)).copy(hiddenServerIDs = setOf(laptopID))
        assertEquals(1, current.shownServers.size)
        assertEquals(listOf("aut_only"), current.allEntries.map { it.automation.id })
        assertEquals(1, current.creatableServers.size)
    }

    @Test
    fun runningShellAutomationPollsUntilSettled() = runTest {
        val idleShell = automation(
            id = "aut_sh",
            name = "Check disk",
            action = AutomationAction.Shell("df -h"),
        )
        val runningShell = idleShell.copy(running = true)
        val settledShell = idleShell.copy(running = false, runCount = 1, lastOutput = "ok")
        val store = store(
            state(loaded(laptop, idleShell)),
            OpenCodeClient.testValue.copy(
                runAutomation = { _, _ -> runningShell },
                getAutomation = { _, _ -> settledShell },
            ),
        )
        store.exhaustive = false

        val k = key(laptop, "aut_sh")
        store.send(Action.RunNowTapped(k))
        store.receive(Action.MutationResponse(k, runningShell, null))
        assertTrue(store.state.allEntries.single().automation.running)

        HomeFeatureTestSupport.settle()
        clock.advance(2.seconds)
        store.receive(Action.PollRunningResponse(k, settledShell, null))
        assertFalse(store.state.allEntries.single().automation.running)
        assertEquals("ok", store.state.allEntries.single().automation.lastOutput)
        store.finish()
    }

    @Test
    fun deleteTreats404AsAlreadyRemoved() = runTest {
        val auto = automation("aut_gone", "Gone")
        val store = store(
            state(loaded(laptop, auto)),
            OpenCodeClient.testValue.copy(
                deleteAutomation = { _, _ -> throw OpenCodeClientError("Not found", statusCode = 404) },
            ),
        )
        store.exhaustive = false
        val k = key(laptop, "aut_gone")
        store.send(Action.DeleteTapped(k))
        store.send(Action.DeleteConfirmed)
        store.receive(Action.DeleteResponse(k, null))
        assertTrue(store.state.allEntries.isEmpty())
        store.finish()
    }
}
