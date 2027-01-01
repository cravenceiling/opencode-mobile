package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeFeature.Action
import ai.opencode.feature.drawer.HomeFeature.State.Indicator
import ai.opencode.feature.drawer.HomeFeatureTestSupport.LockIsolated
import ai.opencode.feature.drawer.HomeFeatureTestSupport.append
import ai.opencode.feature.drawer.HomeFeatureTestSupport.date
import ai.opencode.feature.drawer.HomeFeatureTestSupport.homeTest
import ai.opencode.feature.drawer.HomeFeatureTestSupport.increment
import ai.opencode.feature.drawer.HomeFeatureTestSupport.settle
import ai.opencode.feature.drawer.HomeFeatureTestSupport.snapshot
import ai.opencode.feature.drawer.icons.resolved
import ai.opencode.feature.drawer.list.DrawerListInputs
import ai.opencode.feature.drawer.list.DrawerListItem
import ai.opencode.feature.drawer.list.DrawerListModel
import ai.opencode.feature.drawer.list.DrawerListSection
import ai.opencode.feature.drawer.list.DrawerSessionListOptions
import ai.opencode.feature.drawer.style.DrawerSectionHeaderKind
import ai.opencode.server.CachedHomeSnapshot
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.OpenCodeAttention
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Several saved servers in one merged drawer list: sorting, grouping, filtering, live sync and row actions. */
class MultiServerSessionsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a", name = "Laptop")
    private val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b", name = "Studio")
    private val box = OpenCodeServer(url = "http://10.0.0.5:4096", username = "opencode", password = "c", name = "Box")

    private val laptopID get() = laptop.persistenceID
    private val studioID get() = studio.persistenceID
    private val boxID get() = box.persistenceID

    private val appProject = OpenCodeProject(id = "prj_app", name = "app", directory = "/app")
    private val now: Instant = Instant.ofEpochSecond(100)

    private fun session(
        id: String,
        title: String = id,
        updatedAt: Instant = date(10),
        projectID: String = "prj_app",
        directory: String = "/app",
        idle: Long? = null,
        viewed: Long? = null,
    ) = OpenCodeSession(
        id = id,
        serverTitle = title,
        projectID = projectID,
        directory = directory,
        updatedAt = updatedAt,
        idleMilliseconds = idle,
        viewedMilliseconds = viewed,
    )

    private fun readSession(
        id: String,
        title: String = id,
        updatedAt: Instant = date(10),
        projectID: String = "prj_app",
        directory: String = "/app",
    ) = session(id, title, updatedAt, projectID, directory, idle = 2_000, viewed = 2_000)

    private fun otherServer(
        server: OpenCodeServer,
        sessions: List<OpenCodeSession>,
        projects: List<OpenCodeProject> = emptyList(),
        active: Set<String> = emptySet(),
        attention: Set<String> = emptySet(),
        status: OtherServerConnectionStatus = OtherServerConnectionStatus.Connected,
        capturedAt: Instant? = now,
        isStreaming: Boolean = false,
        isEventStreamLive: Boolean = false,
        hasConnected: Boolean = true,
    ) = OtherServerState(
        server = server,
        snapshot = snapshot(sessions, active = active, projects = projects),
        capturedAt = capturedAt,
        attentionSessionIDs = attention,
        status = status,
        isStreaming = isStreaming,
        isEventStreamLive = isEventStreamLive,
        hasConnected = hasConnected,
    )

    private fun key(server: OpenCodeServer, sessionID: String): String = ServerSessionKey.encode(server.persistenceID, sessionID)
    private fun studioKey(sessionID: String): String = key(studio, sessionID)
    private fun boxKey(sessionID: String): String = key(box, sessionID)
    private fun groupKey(server: OpenCodeServer, projectID: String): String =
        ServerSessionKey.projectGroupKey(true, server.persistenceID, projectID)

    private fun build(
        state: HomeFeature.State,
        grouping: SessionListGrouping = SessionListGrouping.None,
        savedServers: List<OpenCodeServer> = listOf(laptop, studio),
        hiddenServerIDs: Set<String> = emptySet(),
        collapsedSections: Set<String> = emptySet(),
    ): DrawerListModel {
        val at = now
        return DrawerListModel.build(
            state = state,
            inputs = DrawerListInputs(
                selectedSessionID = null,
                reducedMotion = false,
                increasedContrast = false,
                sessionList = DrawerSessionListOptions(
                    grouping = grouping,
                    savedServers = savedServers,
                    hiddenServerIDs = hiddenServerIDs,
                    collapsedSections = collapsedSections,
                ),
            ),
            liftedID = null,
            now = at,
            timestamp = { _, _ -> "" },
            project = { listed, projects -> OpenCodeProject.resolved(listed, projects) },
        )
    }

    private fun itemKeys(model: DrawerListModel): List<String> =
        listOf(DrawerListSection.pinned, DrawerListSection.recents).flatMap { model.sections[it].orEmpty() }.map { it.key }

    private fun sessionKeys(model: DrawerListModel): List<String> =
        DrawerListModel.order.flatMap { model.sections[it].orEmpty() }.filterIsInstance<DrawerListItem.Session>().map { it.id }

    // MARK: Merging and grouping

    @Test
    fun mergedRowsSortByLastActivityAndShowEachServersName() = homeTest { h ->
        val lOld = readSession("l_old", "Laptop old", date(10))
        val lNew = readSession("l_new", "Laptop new", date(30))
        val sMid = readSession("s_mid", "Studio mid", date(20))
        val sNew = readSession("s_new", "Studio new", date(40))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(lOld, lNew))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(sMid, sNew))))

        val model = build(state)
        val expected = listOf(studioKey("s_new"), "l_new", studioKey("s_mid"), "l_old")
        assertEquals(expected, sessionKeys(model))
        assertEquals(listOf("Studio", "Laptop", "Studio", "Laptop"), expected.map { model.rows.getValue(it).serverLabel })
        assertEquals(listOf(studio, laptop, studio, laptop), expected.map { model.rows.getValue(it).server })
        assertTrue(model.serverIssues.isEmpty())
    }

    @Test
    fun statusGroupingMergesServersIntoTheSameSections() = homeTest { h ->
        val lRun = readSession("l_run", "Laptop run", date(10))
        val lUnread = session("l_unread", "Laptop unread", date(20), idle = 2_000, viewed = 1_000)
        val lIdle = readSession("l_idle", "Laptop idle", date(30))
        val sAttention = readSession("s_attn", "Studio attention", date(15))
        val sRun = readSession("s_run", "Studio run", date(25))
        val sUnread = session("s_unread", "Studio unread", date(35), idle = 2_000, viewed = 1_000)
        val sIdle = readSession("s_idle", "Studio idle", date(40))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(lRun, lUnread, lIdle), active = setOf("l_run"))) }
            .copy(
                otherServers = mapOf(
                    studioID to otherServer(
                        studio,
                        listOf(sAttention, sRun, sUnread, sIdle),
                        active = setOf("s_run"),
                        attention = setOf("s_attn"),
                    ),
                ),
            )

        val model = build(state, grouping = SessionListGrouping.Status)
        val expected = listOf(
            "header-Unread",
            "session-${studioKey("s_attn")}",
            "session-${studioKey("s_unread")}",
            "session-l_unread",
            "header-Running",
            "session-l_run",
            "session-${studioKey("s_run")}",
            "header-Recent",
            "session-${studioKey("s_idle")}",
            "session-l_idle",
        )
        assertEquals(expected, itemKeys(model))
        assertEquals(Indicator.attention, model.rows.getValue(studioKey("s_attn")).indicator)
        assertEquals(Indicator.unread, model.rows.getValue(studioKey("s_unread")).indicator)
        assertEquals(Indicator.unread, model.rows.getValue("l_unread").indicator)
        assertEquals(Indicator.running, model.rows.getValue("l_run").indicator)
        assertEquals(Indicator.running, model.rows.getValue(studioKey("s_run")).indicator)
        assertEquals(Indicator.none, model.rows.getValue(studioKey("s_idle")).indicator)
        assertEquals(Indicator.none, model.rows.getValue("l_idle").indicator)
        assertEquals("Studio", model.rows.getValue(studioKey("s_attn")).serverLabel)
        assertEquals("Laptop", model.rows.getValue("l_unread").serverLabel)
    }

    @Test
    fun projectGroupingKeepsEachServersProjectsApart() = homeTest { h ->
        val work = OpenCodeProject(id = "prj_work", name = "Work", directory = "/work")
        val notes = OpenCodeProject(id = "prj_notes", name = "Notes", directory = "/notes")
        val lWork = readSession("l_work", "Laptop work", date(30), projectID = "prj_work", directory = "/work")
        val lWorkOld = readSession("l_work_old", "Laptop older work", date(10), projectID = "prj_work", directory = "/work")
        val sNote = readSession("s_note", "Studio note", date(40), projectID = "prj_notes", directory = "/notes")
        val sNoteOld = readSession("s_note_old", "Studio older note", date(20), projectID = "prj_notes", directory = "/notes")
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(lWork, lWorkOld), projects = listOf(work))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(sNote, sNoteOld), projects = listOf(notes))))

        val model = build(state, grouping = SessionListGrouping.Project)
        val studioGroup = groupKey(studio, "prj_notes")
        val laptopGroup = groupKey(laptop, "prj_work")
        assertEquals(
            listOf(
                "header-Projects",
                "project-$studioGroup",
                "session-${studioKey("s_note")}",
                "session-${studioKey("s_note_old")}",
                "project-$laptopGroup",
                "session-l_work",
                "session-l_work_old",
            ),
            itemKeys(model),
        )
        assertEquals(setOf(studioGroup, laptopGroup), model.projects.keys)
        val studioNoteGroup = model.projects.getValue(studioGroup)
        assertEquals(notes, studioNoteGroup.project)
        assertEquals(studio, studioNoteGroup.server)
        assertEquals("Studio", studioNoteGroup.serverLabel)
        assertEquals(DrawerListModel.projectSectionID(studioID, "prj_notes"), studioNoteGroup.sectionID)
        assertTrue(studioNoteGroup.isFirst)
        val laptopWorkGroup = model.projects.getValue(laptopGroup)
        assertEquals(work, laptopWorkGroup.project)
        assertEquals(laptop, laptopWorkGroup.server)
        assertEquals("Laptop", laptopWorkGroup.serverLabel)
        assertEquals(DrawerListModel.projectSectionID(laptopID, "prj_work"), laptopWorkGroup.sectionID)
        assertFalse(laptopWorkGroup.isFirst)
        assertEquals("Studio", model.rows.getValue(studioKey("s_note")).serverLabel)
        assertEquals("Laptop", model.rows.getValue("l_work").serverLabel)
        assertTrue(model.rows.getValue(studioKey("s_note")).grouped)
    }

    @Test
    fun serverGroupingPlacesEachServersRowsUnderItsHeader() = homeTest { h ->
        val lOld = readSession("l_old", "Laptop old", date(10))
        val lNew = readSession("l_new", "Laptop new", date(30))
        val sMid = readSession("s_mid", "Studio mid", date(20))
        val sNew = readSession("s_new", "Studio new", date(40))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(lOld, lNew))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(sMid, sNew))))

        val model = build(state, grouping = SessionListGrouping.Server)
        assertEquals(
            listOf(
                "header-Servers",
                "server-header-$laptopID",
                "session-l_new",
                "session-l_old",
                "server-header-$studioID",
                "session-${studioKey("s_new")}",
                "session-${studioKey("s_mid")}",
            ),
            itemKeys(model),
        )
        assertEquals(setOf(laptopID, studioID), model.servers.keys)
        val laptopGroup = model.servers.getValue(laptopID)
        assertEquals("Laptop", laptopGroup.serverName)
        assertEquals(laptop, laptopGroup.server)
        assertTrue(laptopGroup.isCurrent)
        assertTrue(laptopGroup.isFirst)
        assertNull(laptopGroup.status)
        val studioGroup = model.servers.getValue(studioID)
        assertEquals("Studio", studioGroup.serverName)
        assertEquals(studio, studioGroup.server)
        assertFalse(studioGroup.isCurrent)
        assertFalse(studioGroup.isFirst)
        assertEquals(ServerSessionKey.serverSectionID(studioID), studioGroup.sectionID)
        assertTrue(model.rows.values.all { it.serverLabel == null })
    }

    // MARK: Identical IDs and project names

    @Test
    fun duplicateSessionIDsAndProjectNamesStaySeparateAcrossServers() = homeTest { h ->
        val studioApp = appProject.copy()
        val laptopDup = readSession("ses_dup", "Laptop dup", date(30))
        val laptopOnly = readSession("ses_laptop", "Laptop only", date(10))
        val studioDup = readSession("ses_dup", "Studio dup", date(20))
        val studioOnly = readSession("ses_studio", "Studio only", date(40))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(laptopDup, laptopOnly), projects = listOf(appProject))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(studioDup, studioOnly), projects = listOf(studioApp))))

        val flat = build(state)
        assertEquals(
            listOf(studioKey("ses_studio"), "ses_dup", studioKey("ses_dup"), "ses_laptop"),
            sessionKeys(flat),
        )
        assertEquals(4, flat.rows.size)
        assertEquals("Laptop dup", flat.rows.getValue("ses_dup").session.title)
        assertEquals("Studio dup", flat.rows.getValue(studioKey("ses_dup")).session.title)
        assertEquals("ses_dup", flat.rows.getValue("ses_dup").rowKey)
        assertEquals(studioKey("ses_dup"), flat.rows.getValue(studioKey("ses_dup")).rowKey)
        assertEquals(laptop, flat.rows.getValue("ses_dup").server)
        assertEquals(studio, flat.rows.getValue(studioKey("ses_dup")).server)
        assertEquals(2, flat.rows.values.count { it.session.id == "ses_dup" })

        val grouped = build(state, grouping = SessionListGrouping.Project)
        val laptopGroup = groupKey(laptop, "prj_app")
        val studioGroup = groupKey(studio, "prj_app")
        assertEquals(setOf(laptopGroup, studioGroup), grouped.projects.keys)
        assertEquals(2, grouped.projects.size)
        assertEquals(
            listOf(
                "header-Projects",
                "project-$laptopGroup",
                "session-ses_dup",
                "session-ses_laptop",
                "project-$studioGroup",
                "session-${studioKey("ses_studio")}",
                "session-${studioKey("ses_dup")}",
            ),
            itemKeys(grouped),
        )
        val laptopProject = grouped.projects.getValue(laptopGroup)
        assertEquals(appProject, laptopProject.project)
        assertEquals("prj_app", laptopProject.project.id)
        assertEquals("Laptop", laptopProject.serverLabel)
        assertEquals(laptop, laptopProject.server)
        assertEquals(DrawerListModel.projectSectionID(laptopID, "prj_app"), laptopProject.sectionID)
        val studioProject = grouped.projects.getValue(studioGroup)
        assertEquals("app", studioProject.project.name)
        assertEquals("prj_app", studioProject.project.id)
        assertEquals("Studio", studioProject.serverLabel)
        assertEquals(studio, studioProject.server)
        assertEquals(DrawerListModel.projectSectionID(studioID, "prj_app"), studioProject.sectionID)
        assertTrue(laptopProject.sectionID != studioProject.sectionID)
        assertEquals("Laptop", grouped.rows.getValue("ses_dup").serverLabel)
        assertEquals("Studio", grouped.rows.getValue(studioKey("ses_dup")).serverLabel)
    }

    // MARK: Filter persistence

    @Test
    fun hidingAServerPersistsAndRemovesItsRowsUntilShownAgain() = homeTest { h ->
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio, box))
        val l1 = readSession("l1", "Laptop one", date(10))
        val s1 = readSession("s1", "Studio one", date(20))
        val b1 = readSession("b1", "Box one", date(30))
        h.setShared(
            ServerSharedKeys.cachedHomeSnapshots,
            mapOf(
                studioID to CachedHomeSnapshot(serverID = studioID, snapshot = snapshot(listOf(s1))),
                boxID to CachedHomeSnapshot(serverID = boxID, snapshot = snapshot(listOf(b1))),
            ),
        )
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(l1))) }.copy(
            otherServers = mapOf(
                studioID to otherServer(studio, listOf(s1)),
                boxID to otherServer(box, listOf(b1)),
            ),
        )
        val store = h.store(state) { this[Clock] = TestClock() }
        store.exhaustive = false

        store.send(Action.SessionListServerShownChanged(studioID, false))
        assertEquals(setOf(studioID), h.shared(SharedKeys.sessionListHiddenServerIDs))
        assertEquals(setOf(boxID), store.state.otherServers.keys)
        val hidden = build(store.state, savedServers = listOf(laptop, studio, box), hiddenServerIDs = h.shared(SharedKeys.sessionListHiddenServerIDs))
        assertEquals(listOf(boxKey("b1"), "l1"), sessionKeys(hidden))
        assertFalse(studioKey("s1") in hidden.rows)
        assertTrue(hidden.serverIssues.isEmpty())

        store.send(Action.SessionListServerShownChanged(studioID, true))
        assertTrue(h.shared(SharedKeys.sessionListHiddenServerIDs).isEmpty())
        assertEquals(setOf(studioID, boxID), store.state.otherServers.keys)
        val restored = build(store.state, savedServers = listOf(laptop, studio, box), hiddenServerIDs = h.shared(SharedKeys.sessionListHiddenServerIDs))
        assertEquals(listOf(boxKey("b1"), studioKey("s1"), "l1"), sessionKeys(restored))
        assertEquals("Studio", restored.rows.getValue(studioKey("s1")).serverLabel)
    }

    // MARK: Offline and rejected servers

    @Test
    fun anOfflineOtherServerKeepsItsCachedSessionsAndLeavesTheOthersAlone() {
        val failures: List<OtherServerAction> = listOf(
            OtherServerAction.SnapshotFailed(studioID, null),
            OtherServerAction.ConnectionLost(studioID),
        )
        for (failure in failures) {
            homeTest { h ->
                h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio, box))
                val l1 = readSession("l1", "Laptop one", date(10))
                val s1 = readSession("s1", "Studio one", date(20))
                val b1 = readSession("b1", "Box one", date(30))
                val state = h.state { HomeFeature.State(laptop, snapshot(listOf(l1))) }.copy(
                    otherServers = mapOf(
                        studioID to otherServer(studio, listOf(s1)),
                        boxID to otherServer(box, listOf(b1)),
                    ),
                )
                val store = h.store(state) { this[Clock] = TestClock() }
                store.exhaustive = false

                store.send(Action.OtherServer(failure))
                val failed = store.state.otherServers.getValue(studioID)
                assertEquals(OtherServerConnectionStatus.Offline, failed.status)
                assertEquals(listOf(s1), failed.snapshot.sessions)
                assertEquals(ServerReachability.unreachable, store.state.serverReachability[studioID])
                assertEquals(listOf(l1), store.state.sessions)
                val online = store.state.otherServers.getValue(boxID)
                assertEquals(OtherServerConnectionStatus.Connected, online.status)
                assertEquals(listOf(b1), online.snapshot.sessions)

                val model = build(store.state, savedServers = listOf(laptop, studio, box))
                assertEquals(setOf("l1", studioKey("s1"), boxKey("b1")), model.rows.keys)
                assertEquals(OtherServerConnectionStatus.Offline, model.rows.getValue(studioKey("s1")).serverStatus)
                assertNull(model.rows.getValue(boxKey("b1")).serverStatus)
                assertNull(model.rows.getValue("l1").serverStatus)
                assertEquals(setOf(studioID), model.serverIssues.keys)
                assertEquals(
                    DrawerServerIssue(studio, "Studio", OtherServerConnectionStatus.Offline),
                    model.serverIssues.getValue(studioID),
                )
                val top = model.sections[DrawerListSection.top].orEmpty()
                assertTrue(top.contains(DrawerListItem.ServerIssue(studioID)))
                assertFalse(top.contains(DrawerListItem.ServerIssue(boxID)))
                h.skipInFlightEffects()
            }
        }
    }

    @Test
    fun aRejectedOtherServerStopsItsStreamAndKeepsItsCachedSessions() {
        val failures = listOf(
            Triple(
                OpenCodeClientError("Unauthorized", statusCode = 401),
                OtherServerConnectionStatus.SignInFailed,
                ServerReachability.signInFailed,
            ),
            Triple(
                OpenCodeClientError("Offline"),
                OtherServerConnectionStatus.Offline,
                ServerReachability.unreachable,
            ),
        )
        for ((error, status, reachability) in failures) {
            homeTest { h ->
                h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
                val l1 = readSession("l1", "Laptop one", date(10))
                val s1 = readSession("s1", "Studio one", date(20))
                val state = h.state { HomeFeature.State(laptop, snapshot(listOf(l1))) }.copy(
                    otherServers = mapOf(
                        studioID to otherServer(studio, listOf(s1), isStreaming = true, isEventStreamLive = true),
                    ),
                )
                val store = h.store(state) { this[Clock] = TestClock() }
                store.exhaustive = false

                store.send(Action.OtherServer(OtherServerAction.StreamFailed(studioID, error)))
                val entry = store.state.otherServers.getValue(studioID)
                assertEquals(status, entry.status)
                assertFalse(entry.isStreaming)
                assertFalse(entry.isEventStreamLive)
                assertEquals(listOf(s1), entry.snapshot.sessions)
                assertEquals(reachability, store.state.serverReachability[studioID])
                assertEquals(listOf(l1), store.state.sessions)

                val model = build(store.state)
                assertEquals(DrawerServerIssue(studio, "Studio", status), model.serverIssues.getValue(studioID))
                assertTrue(model.sections[DrawerListSection.top].orEmpty().contains(DrawerListItem.ServerIssue(studioID)))
                assertEquals(status, model.rows.getValue(studioKey("s1")).serverStatus)
                assertTrue(model.rows.containsKey("l1"))
                h.skipInFlightEffects()
            }
        }
    }

    // MARK: Live updates on another server

    @Test
    fun liveUpdatesOnAnotherServerUpdateItWithoutSwitching() = homeTest { h ->
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val l1 = readSession("l1", "Laptop one", date(30))
        val s1 = session("s1", "Studio one", date(10), idle = 2_000, viewed = 1_000)
        val s2 = session("s2", "Studio two", date(20))
        val studioSnapshot = snapshot(listOf(s1, s2), active = setOf("s2"))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(l1))) }.copy(
            otherServers = mapOf(
                studioID to otherServer(
                    studio,
                    emptyList(),
                    status = OtherServerConnectionStatus.Connecting,
                    capturedAt = null,
                    isStreaming = true,
                    hasConnected = false,
                ),
            ),
        )
        val clock = TestClock()
        val snapshotServers = LockIsolated<List<OpenCodeServer>>(emptyList())
        val client = HomeFeatureTestSupport.client {
            copy(
                homeSnapshot = { server ->
                    snapshotServers.append(server)
                    studioSnapshot
                },
                homeAttention = { _, _, _ -> emptySet() },
            )
        }
        val store = h.store(state) {
            this[Clock] = clock
            this[OpenCodeClient] = client
        }
        store.exhaustive = false

        store.send(Action.OtherServer(OtherServerAction.Connected(studio)))
        val connected = store.state.otherServers.getValue(studioID)
        assertEquals(OtherServerConnectionStatus.Connected, connected.status)
        assertTrue(connected.isEventStreamLive)
        assertTrue(connected.hasConnected)
        assertEquals(laptop, store.state.server)

        clock.advance(250.milliseconds)
        store.receive(Action.OtherServer(OtherServerAction.SnapshotLoaded(studio, studioSnapshot)))
        assertEquals(listOf(studio), snapshotServers.value)
        val loaded = store.state.otherServers.getValue(studioID)
        assertEquals(studioSnapshot, loaded.snapshot)
        assertEquals(OtherServerConnectionStatus.Connected, loaded.status)
        assertEquals(laptop, store.state.server)

        store.send(Action.OtherServer(OtherServerAction.Event(studioID, OpenCodeServerEvent.ExecutionStarted("s1"))))
        assertEquals(setOf("s2", "s1"), store.state.otherServers.getValue(studioID).snapshot.activeSessionIDs)
        assertEquals(Indicator.running, build(store.state).rows.getValue(studioKey("s1")).indicator)

        store.send(Action.OtherServer(OtherServerAction.Event(studioID, OpenCodeServerEvent.ExecutionEnded("s1"))))
        assertEquals(setOf("s2"), store.state.otherServers.getValue(studioID).snapshot.activeSessionIDs)
        val ended = build(store.state).rows.getValue(studioKey("s1"))
        assertTrue(ended.unread)
        assertEquals(Indicator.unread, ended.indicator)

        store.send(
            Action.OtherServer(
                OtherServerAction.AttentionLoaded(studioID, OpenCodeAttention(approvals = setOf("s2"))),
            ),
        )
        assertEquals(setOf("s2"), store.state.otherServers.getValue(studioID).attentionSessionIDs)
        assertEquals(Indicator.attention, build(store.state).rows.getValue(studioKey("s2")).indicator)

        store.send(Action.OtherServer(OtherServerAction.Event(studioID, OpenCodeServerEvent.SessionViewChanged("s1", 2_000))))
        val viewed = store.state.otherServers.getValue(studioID)
        assertEquals(2_000L, viewed.snapshot.sessions.first { it.id == "s1" }.viewedMilliseconds)
        val model = build(store.state)
        val s1Row = model.rows.getValue(studioKey("s1"))
        assertFalse(s1Row.unread)
        assertEquals(Indicator.none, s1Row.indicator)
        assertEquals("Studio", s1Row.serverLabel)
        assertTrue(model.rows.containsKey("l1"))
        assertEquals("Laptop", model.rows.getValue("l1").serverLabel)
        assertEquals(laptop, store.state.server)
        h.skipInFlightEffects()
    }

    @Test
    fun anIdleCountAboveTheViewedWatermarkOnAnotherServerShowsUnread() = homeTest { h ->
        val s1 = session("s1", "Studio one", date(10), idle = 2_000, viewed = 1_000)
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("l1", "Laptop one", date(20))))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1))))
        val store = h.store(state)
        store.exhaustive = false

        val row = build(store.state).rows.getValue(studioKey("s1"))
        assertTrue(row.unread)
        assertEquals(Indicator.unread, row.indicator)
        val statusModel = build(store.state, grouping = SessionListGrouping.Status)
        assertTrue(itemKeys(statusModel).contains("session-${studioKey("s1")}"))
        assertEquals(Indicator.unread, statusModel.rows.getValue(studioKey("s1")).indicator)

        store.send(Action.OtherServer(OtherServerAction.Event(studioID, OpenCodeServerEvent.SessionViewChanged("s1", 2_000))))
        assertEquals(2_000L, store.state.otherServers.getValue(studioID).snapshot.sessions.single().viewedMilliseconds)
        val read = build(store.state).rows.getValue(studioKey("s1"))
        assertFalse(read.unread)
        assertEquals(Indicator.none, read.indicator)
    }

    @Test
    fun backgroundStopsOtherServersStreamsAndBecomingActiveRestartsThem() = homeTest { h ->
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val l1 = readSession("l1", "Laptop one", date(20))
        val s1 = readSession("s1", "Studio one", date(10))
        val base = h.state { HomeFeature.State(laptop, snapshot(listOf(l1))) }
        val state = base.copy(
            connection = base.connection.copy(isStreaming = true, isEventStreamLive = true),
            otherServers = mapOf(
                studioID to otherServer(studio, listOf(s1), isStreaming = true, isEventStreamLive = true),
            ),
        )
        val subscriptions = LockIsolated(0)
        val client = HomeFeatureTestSupport.client {
            copy(
                homeSnapshot = { snapshot(emptyList()) },
                homeAttention = { _, _, _ -> emptySet() },
                events = {
                    subscriptions.increment()
                    flow { awaitCancellation() }
                },
            )
        }
        val store = h.store(state) {
            this[Clock] = TestClock()
            this[OpenCodeClient] = client
        }
        store.exhaustive = false

        store.send(Action.SceneEnteredBackground)
        store.skipReceivedActions()
        assertTrue(store.state.connection.isInBackground)
        val stopped = store.state.otherServers.getValue(studioID)
        assertFalse(stopped.isStreaming)
        assertFalse(stopped.isEventStreamLive)
        assertEquals(0, subscriptions.value)

        store.send(Action.SceneBecameActive)
        store.skipReceivedActions()
        assertFalse(store.state.connection.isInBackground)
        assertTrue(store.state.otherServers.getValue(studioID).isStreaming)
        assertTrue(subscriptions.value >= 1)
        assertEquals(laptop, store.state.server)
        h.skipInFlightEffects()
    }

    // MARK: Row actions on another server

    @Test
    fun pinningAndDraggingAcrossServersUsesEachServersKeys() = homeTest { h ->
        val l1 = readSession("l1", "Laptop one", date(10))
        val l2 = readSession("l2", "Laptop two", date(20))
        val s1 = readSession("s1", "Studio one", date(30))
        val s2 = readSession("s2", "Studio two", date(40))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(l1, l2))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1, s2))))
        val store = h.store(state)
        store.exhaustive = false

        store.send(Action.TogglePin("s1", serverID = studioID))
        assertEquals(listOf(studioKey("s1")), store.state.pinnedSessionKeys)
        store.send(Action.TogglePin("s1", serverID = studioID))
        assertTrue(store.state.pinnedSessionKeys.isEmpty())

        store.send(Action.TogglePin("l1"))
        store.send(Action.TogglePin("s1", serverID = studioID))
        assertEquals(listOf(key(laptop, "l1"), studioKey("s1")), store.state.pinnedSessionKeys)

        store.send(Action.DrawerRowDropped(sessionID = studioKey("s2"), pinnedIndex = 0))
        assertEquals(
            listOf(studioKey("s2"), key(laptop, "l1"), studioKey("s1")),
            store.state.pinnedSessionKeys,
        )
        store.send(Action.DrawerRowDropped(sessionID = studioKey("s2"), pinnedIndex = 2))
        assertEquals(
            listOf(key(laptop, "l1"), studioKey("s1"), studioKey("s2")),
            store.state.pinnedSessionKeys,
        )
        store.send(Action.DrawerRowDropped(sessionID = studioKey("s2"), pinnedIndex = null))
        assertEquals(listOf(key(laptop, "l1"), studioKey("s1")), store.state.pinnedSessionKeys)

        store.send(Action.TogglePin("s2", serverID = studioID))
        assertEquals(listOf(key(laptop, "l1"), studioKey("s1"), studioKey("s2")), store.state.pinnedSessionKeys)
        store.send(Action.MovePinDown("l1"))
        assertEquals(listOf(studioKey("s1"), key(laptop, "l1"), studioKey("s2")), store.state.pinnedSessionKeys)
        store.send(Action.MovePinUp("s2", serverID = studioID))
        assertEquals(listOf(studioKey("s1"), studioKey("s2"), key(laptop, "l1")), store.state.pinnedSessionKeys)
        store.send(Action.MovePinDown("l1"))
        assertEquals(listOf(studioKey("s1"), studioKey("s2"), key(laptop, "l1")), store.state.pinnedSessionKeys)

        val model = build(store.state)
        assertEquals(
            listOf(
                "header-Pinned",
                "session-${studioKey("s1")}",
                "session-${studioKey("s2")}",
                "session-l1",
            ),
            model.sections[DrawerListSection.pinned].orEmpty().map { it.key },
        )
        assertTrue(model.rows.getValue(studioKey("s1")).isPinnedSection)
        assertEquals("Studio", model.rows.getValue(studioKey("s1")).serverLabel)
    }

    @Test
    fun markingReadAndUnreadOnAnotherServerAcknowledgesItsView() = homeTest { h ->
        val s1 = session("s1", "Studio one", date(10), idle = 2_000, viewed = 1_000)
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("l1", "Laptop one", date(20))))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1))))
        val views = LockIsolated<List<Triple<OpenCodeServer, String, Long>>>(emptyList())
        val client = HomeFeatureTestSupport.client {
            copy(viewSession = { server, sessionID, idle -> views.append(Triple(server, sessionID, idle)) })
        }
        val store = h.store(state) { this[OpenCodeClient] = client }
        store.exhaustive = false

        assertTrue(build(store.state).rows.getValue(studioKey("s1")).unread)
        store.send(Action.MarkRead("s1", serverID = studioID))
        store.receive(Action.OtherServer(OtherServerAction.ViewAcknowledged(studioID, "s1", 2_000)))
        assertEquals(listOf(Triple(studio, "s1", 2_000L)), views.value)
        val read = build(store.state).rows.getValue(studioKey("s1"))
        assertFalse(read.unread)
        assertEquals(Indicator.none, read.indicator)

        store.send(Action.MarkUnread("s1", serverID = studioID))
        assertTrue(studioKey("s1") in store.state.manuallyUnreadSessionKeys)
        assertEquals(date(10).minusSeconds(1), store.state.sessionReadDates[studioKey("s1")])
        val unread = build(store.state).rows.getValue(studioKey("s1"))
        assertTrue(unread.unread)
        assertEquals(Indicator.unread, unread.indicator)
        assertEquals(1, views.value.size)
    }

    @Test
    fun renamingOnAnotherServerSendsItThere() = homeTest { h ->
        val s1 = readSession("s1", "Old title", date(10))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("l1", "Laptop one", date(20))))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1))))
        val renames = LockIsolated<List<Triple<OpenCodeServer, String, String>>>(emptyList())
        val client = HomeFeatureTestSupport.client {
            copy(renameSession = { server, sessionID, title -> renames.append(Triple(server, sessionID, title)) })
        }
        val store = h.store(state) { this[OpenCodeClient] = client }
        store.exhaustive = false

        store.send(Action.RenameSessionTapped("s1", serverID = studioID))
        assertEquals(s1, store.state.pendingRename)
        assertEquals(studio, store.state.pendingRenameServer)
        assertEquals("Old title", store.state.renameDraft)
        store.send(Action.RenameDraftChanged("  New title "))
        assertEquals("  New title ", store.state.renameDraft)
        store.send(Action.RenameSessionSubmitted)
        assertNull(store.state.pendingRename)
        assertNull(store.state.pendingRenameServer)
        store.receive(Action.OtherServer(OtherServerAction.RenameResponse(studioID, "s1", "New title", null)))
        assertEquals(listOf(Triple(studio, "s1", "New title")), renames.value)
        assertEquals("New title", store.state.otherServers.getValue(studioID).snapshot.sessions.single().title)
        assertEquals("New title", build(store.state).rows.getValue(studioKey("s1")).session.title)
    }

    @Test
    fun deletingOnAnotherServerSendsItThere() = homeTest { h ->
        val s1 = readSession("s1", "Studio one", date(10))
        val s2 = readSession("s2", "Studio two", date(20))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("l1", "Laptop one", date(30))))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1, s2))))
        val deletes = LockIsolated<List<Pair<OpenCodeServer, String>>>(emptyList())
        val client = HomeFeatureTestSupport.client {
            copy(deleteSession = { server, sessionID -> deletes.append(server to sessionID) })
        }
        val store = h.store(state) { this[OpenCodeClient] = client }
        store.exhaustive = false

        store.send(Action.DeleteSessionTapped("s1", serverID = studioID))
        assertEquals(s1, store.state.pendingDeletion)
        assertEquals(studio, store.state.pendingDeletionServer)
        store.send(Action.DeleteSessionConfirmed)
        assertNull(store.state.pendingDeletion)
        assertNull(store.state.pendingDeletionServer)
        store.receive(Action.OtherServer(OtherServerAction.DeleteResponse(studioID, s1, 0, false, false, false, null)))
        assertEquals(listOf(studio to "s1"), deletes.value)
        assertEquals(listOf(s2), store.state.otherServers.getValue(studioID).snapshot.sessions)
        val model = build(store.state)
        assertFalse(model.rows.containsKey(studioKey("s1")))
        assertTrue(model.rows.containsKey(studioKey("s2")))
        assertTrue(model.rows.containsKey("l1"))
    }

    @Test
    fun archivingAndUnarchivingOnAnotherServerUsesItsCredentials() = homeTest { h ->
        val s1 = readSession("s1", "Studio one", date(10))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("l1", "Laptop one", date(20))))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1))))
        val archives = LockIsolated<List<Pair<OpenCodeServer, String>>>(emptyList())
        val unarchives = LockIsolated<List<Pair<OpenCodeServer, String>>>(emptyList())
        val client = HomeFeatureTestSupport.client {
            copy(
                archiveSession = { server, sessionID -> archives.append(server to sessionID) },
                unarchiveSession = { server, sessionID -> unarchives.append(server to sessionID) },
            )
        }
        val store = h.store(state) { this[OpenCodeClient] = client }
        store.exhaustive = false

        store.send(Action.OtherServer(OtherServerAction.ArchiveTapped(studioID, "s1", "Studio one")))
        store.receive(Action.OtherServer(OtherServerAction.ArchiveResponse(studioID, "s1", "Studio one", null)))
        assertEquals(listOf(studio to "s1"), archives.value)
        val archived = store.state.otherServers.getValue(studioID)
        assertEquals(listOf("s1"), archived.archived.map { it.id })
        assertTrue(archived.archivedIDs.isEmpty())
        assertEquals(0L, archived.snapshot.sessions.single().archivedMilliseconds)
        assertFalse(build(store.state).rows.containsKey(studioKey("s1")))

        store.send(Action.OtherServer(OtherServerAction.UnarchiveTapped(studioID, "s1", "Studio one")))
        store.receive(Action.OtherServer(OtherServerAction.UnarchiveResponse(studioID, "s1", "Studio one", null)))
        assertEquals(listOf(studio to "s1"), unarchives.value)
        val unarchived = store.state.otherServers.getValue(studioID)
        assertTrue(unarchived.archived.isEmpty())
        assertTrue(unarchived.unarchivingIDs.isEmpty())
        assertNull(unarchived.snapshot.sessions.single().archivedMilliseconds)
        assertTrue(build(store.state).rows.containsKey(studioKey("s1")))
    }

    @Test
    fun sidebarHideUnhideAndSectionsWorkOnAnotherServersRowKeys() = homeTest { h ->
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val l1 = readSession("l1", "Laptop one", date(5))
        val s1 = session("s1", "Studio one", date(10))
        val s2 = session("s2", "Studio two", date(20))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(l1))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(s1, s2))))
        val store = h.store(state) {
            this[Clock] = TestClock()
            this[UuidClient] = UuidClient.incrementing()
        }
        store.exhaustive = false

        store.send(Action.Sidebar(SidebarAction.Hide(SidebarHideTarget.Sessions(listOf(studioKey("s1"))), SidebarHideChoice.UntilReply)))
        assertEquals(SidebarHiddenEntry.UntilReply(10_000), store.state.sidebar.hiddenEntries[studioKey("s1")])
        assertEquals(date(10), store.state.sessionReadDates[studioKey("s1")])
        val collapsed = build(store.state)
        assertFalse(collapsed.rows.containsKey(studioKey("s1")))
        assertTrue(collapsed.headers.containsKey(DrawerSectionHeaderKind.Hidden))
        assertTrue(collapsed.rows.containsKey(studioKey("s2")))
        assertTrue(collapsed.rows.containsKey("l1"))
        val unfolded = build(store.state, collapsedSections = setOf(SidebarSectionID.hidden))
        val hiddenRow = unfolded.rows.getValue(studioKey("s1"))
        assertTrue(hiddenRow.hidden)
        assertTrue(hiddenRow.hiddenUntilReply)
        assertTrue(hiddenRow.canUnhide)
        assertFalse(hiddenRow.canHide)
        assertEquals("Studio", hiddenRow.serverLabel)

        store.send(Action.Sidebar(SidebarAction.Hide(SidebarHideTarget.Sessions(listOf(studioKey("s2"))), SidebarHideChoice.Forever)))
        assertEquals(SidebarHiddenEntry.Forever, store.state.sidebar.hiddenEntries[studioKey("s2")])
        val forever = build(store.state, collapsedSections = setOf(SidebarSectionID.hidden))
        val foreverRow = forever.rows.getValue(studioKey("s2"))
        assertTrue(foreverRow.hidden)
        assertFalse(foreverRow.hiddenUntilReply)
        assertTrue(foreverRow.canUnhide)

        store.send(Action.Sidebar(SidebarAction.Unhide(studioKey("s1"))))
        assertFalse(studioKey("s1") in store.state.sidebar.hiddenEntries)
        store.send(Action.Sidebar(SidebarAction.Unhide(studioKey("s2"))))
        assertFalse(studioKey("s2") in store.state.sidebar.hiddenEntries)
        val shown = build(store.state)
        assertTrue(shown.rows.containsKey(studioKey("s1")))
        assertFalse(shown.rows.getValue(studioKey("s1")).hidden)
        assertTrue(shown.rows.containsKey(studioKey("s2")))

        store.send(Action.Sidebar(SidebarAction.CreateSection("Focus", listOf(studioKey("s1")))))
        val section = store.state.sidebar.sections.single()
        assertEquals("Focus", section.name)
        assertEquals(listOf(studioKey("s1")), section.sessionKeys)
        assertEquals(UUID(0L, 0L).toString(), section.id)
        assertEquals(listOf(section), h.shared(SidebarSharedKeys.sections))

        store.send(Action.Sidebar(SidebarAction.AssignToSection(listOf(studioKey("s2")), section.id)))
        assertEquals(listOf(studioKey("s1"), studioKey("s2")), store.state.sidebar.sections.single().sessionKeys)
        val focused = build(store.state)
        assertEquals("Focus", focused.userSections.getValue(section.id).name)
        assertEquals(
            listOf(
                "header-section-${section.id}",
                "session-${studioKey("s2")}",
                "session-${studioKey("s1")}",
                "header-Recent",
                "session-l1",
            ),
            itemKeys(focused),
        )

        store.send(Action.Sidebar(SidebarAction.AssignToSection(listOf(studioKey("s1")), null)))
        assertEquals(listOf(studioKey("s2")), store.state.sidebar.sections.single().sessionKeys)
        val reassigned = build(store.state)
        assertEquals(
            listOf(
                "header-section-${section.id}",
                "session-${studioKey("s2")}",
                "header-Recent",
                "session-${studioKey("s1")}",
                "session-l1",
            ),
            itemKeys(reassigned),
        )
    }

    // MARK: Single server

    @Test
    fun aSingleSavedServerKeepsBareKeysNoLabelsAndNoServerGrouping() = homeTest { h ->
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop))
        val s1 = readSession("s1", "One", date(10))
        val s2 = session("s2", "Two", date(20), idle = 2_000, viewed = 1_000)
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(s1, s2))) }

        val model = build(state, grouping = SessionListGrouping.Server, savedServers = listOf(laptop))
        assertEquals(listOf("header-Recent", "session-s2", "session-s1"), itemKeys(model))
        assertEquals(setOf("s1", "s2"), model.rows.keys)
        assertTrue(model.rows.values.all { it.rowKey == it.session.id && it.serverLabel == null })
        assertTrue(model.serverIssues.isEmpty())
        assertTrue(model.servers.isEmpty())
        assertFalse(model.headers.containsKey(DrawerSectionHeaderKind.Servers))
        assertEquals(Indicator.unread, model.rows.getValue("s2").indicator)
        assertEquals(Indicator.none, model.rows.getValue("s1").indicator)
    }

    @Test
    fun taskWithASingleServerStartsNoOtherServerWork() = homeTest { h ->
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("s1", "One", date(10))))) }
        val streamed = LockIsolated<List<OpenCodeServer>>(emptyList())
        val snapshots = LockIsolated(0)
        val client = HomeFeatureTestSupport.client {
            copy(
                homeAttention = { _, _, _ -> emptySet() },
                homeSnapshot = {
                    snapshots.increment()
                    snapshot(emptyList())
                },
                events = { server ->
                    streamed.append(server)
                    flow { awaitCancellation() }
                },
            )
        }
        val store = h.store(state) {
            this[Clock] = TestClock()
            this[OpenCodeClient] = client
        }
        store.exhaustive = false

        store.send(Action.Task)
        settle()
        assertTrue(store.state.otherServers.isEmpty())
        assertEquals(listOf(laptop), streamed.value)
        assertEquals(0, snapshots.value)
        assertTrue(build(store.state, savedServers = listOf(laptop)).serverIssues.isEmpty())
        h.skipInFlightEffects()
    }

    // MARK: Reviewer regression coverage

    @Test
    fun archivedListAndSearchQueryOtherServers() = homeTest { h ->
        val archivedOnStudio = readSession("s_arch", "Archived Studio Note", date(5)).copy(archivedMilliseconds = 1_000L)
        val clock = TestClock()
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val archivedCalls = mutableListOf<Pair<OpenCodeServer, String>>()
        val store = h.store(
            h.state { HomeFeature.State(laptop, snapshot(listOf(readSession("l1", "Laptop")))) }
                .copy(otherServers = mapOf(studioID to otherServer(studio, emptyList()))),
        ) {
            this[Clock] = clock
            this[OpenCodeClient] = HomeFeatureTestSupport.client {
                copy(
                    archivedSessions = { asked, query, _ ->
                        archivedCalls += asked to query
                        if (asked.persistenceID == studioID) listOf(archivedOnStudio) else emptyList()
                    },
                    searchSessions = { _, _, _ -> emptyList() },
                )
            }
        }
        store.exhaustive = false

        store.send(Action.InboxSidebar(InboxSidebarFeature.Action.ArchivedListRequested))
        settle()
        store.skipReceivedActions()
        assertTrue(archivedCalls.any { it.first.persistenceID == studioID && it.second == "" })
        assertEquals(listOf("s_arch"), store.state.otherServers.getValue(studioID).archived.map { it.id })

        store.send(Action.SearchChanged("Archived"))
        clock.advance(HomeFeature.sessionSearchDebounce)
        settle()
        store.skipReceivedActions()
        assertTrue(archivedCalls.any { it.first.persistenceID == studioID && it.second == "Archived" })
        val model = build(store.state)
        assertTrue(studioKey("s_arch") in model.rows)
        h.skipInFlightEffects()
    }

    @Test
    fun pinnedOtherServerSessionSurvivesRefreshOutsideTopPage() = homeTest { h ->
        val oldPinned = readSession("s_old_pin", "Old Pinned", date(1))
        val fresh = readSession("s_new", "Newest", date(100))
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        h.setShared(SharedKeys.pinnedSessionKeys, listOf(studioKey("s_old_pin")))
        val store = h.store(
            h.state { HomeFeature.State(laptop, snapshot(emptyList())) }
                .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(oldPinned)))),
        )
        store.exhaustive = false

        store.send(Action.OtherServer(OtherServerAction.SnapshotLoaded(studio, snapshot(listOf(fresh)))))
        val ids = store.state.otherServers.getValue(studioID).snapshot.sessions.map { it.id }
        assertTrue("s_new" in ids)
        assertTrue("s_old_pin" in ids)
        h.skipInFlightEffects()
    }

    @Test
    fun actionsOnSearchOnlyOtherServerSessionAdoptIt() = homeTest { h ->
        val searchOnly = session("s_found", "Found Only In Search", date(20), idle = 2_000, viewed = 1_000)
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val viewed = mutableListOf<Pair<OpenCodeServer, String>>()
        val store = h.store(
            h.state { HomeFeature.State(laptop, snapshot(emptyList())) }
                .copy(
                    otherServers = mapOf(
                        studioID to otherServer(studio, emptyList()).copy(searchMatches = listOf(searchOnly)),
                    ),
                ),
        ) {
            this[OpenCodeClient] = HomeFeatureTestSupport.client {
                copy(viewSession = { srv, id, _ -> viewed += srv to id })
            }
        }
        store.exhaustive = false

        store.send(Action.MarkRead(searchOnly.id, serverID = studioID))
        settle()
        store.skipReceivedActions()
        assertTrue(store.state.otherServers.getValue(studioID).snapshot.sessions.any { it.id == "s_found" })
        assertTrue("s_found" in store.state.otherServers.getValue(studioID).adoptedIDs)
        assertEquals(listOf(studio to "s_found"), viewed)
        h.skipInFlightEffects()
    }

    @Test
    fun lateSnapshotAfterDeleteDoesNotResurrectOtherServerSession() = homeTest { h ->
        val doomed = readSession("s_del", "Doomed", date(10))
        val keeper = readSession("s_keep", "Keeper", date(20))
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val store = h.store(
            h.state { HomeFeature.State(laptop, snapshot(emptyList())) }
                .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(doomed, keeper)))),
        ) {
            this[OpenCodeClient] = HomeFeatureTestSupport.client {
                copy(deleteSession = { _, _ -> })
            }
        }
        store.exhaustive = false

        store.send(Action.DeleteSessionTapped(doomed.id, serverID = studioID))
        store.send(Action.DeleteSessionConfirmed)
        settle()
        assertTrue(doomed.id in store.state.otherServers.getValue(studioID).recentlyDeletedIDs)

        // Late snapshot that still includes the deleted session must not resurrect it.
        store.send(Action.OtherServer(OtherServerAction.SnapshotLoaded(studio, snapshot(listOf(doomed, keeper)))))
        assertEquals(listOf("s_keep"), store.state.otherServers.getValue(studioID).snapshot.sessions.map { it.id })
        // Subsequent snapshot without the deleted session clears recentlyDeletedIDs.
        store.send(Action.OtherServer(OtherServerAction.SnapshotLoaded(studio, snapshot(listOf(keeper)))))
        assertTrue(store.state.otherServers.getValue(studioID).recentlyDeletedIDs.isEmpty())
        h.skipInFlightEffects()
    }

    @Test
    fun failedSnapshotWhileOtherStreamIsLiveSchedulesRetry() = homeTest { h ->
        val clock = TestClock()
        var reads = 0
        val recovered = readSession("s_rec", "Recovered", date(30))
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        val store = h.store(
            h.state { HomeFeature.State(laptop, snapshot(emptyList())) }
                .copy(otherServers = mapOf(studioID to otherServer(studio, emptyList(), isEventStreamLive = true))),
        ) {
            this[Clock] = clock
            this[OpenCodeClient] = HomeFeatureTestSupport.client {
                copy(
                    homeSnapshot = {
                        reads += 1
                        snapshot(listOf(recovered))
                    },
                    homeAttention = { _, _, _ -> emptySet() },
                )
            }
        }
        store.exhaustive = false

        store.send(Action.OtherServer(OtherServerAction.SnapshotFailed(studioID, statusCode = 500)))
        assertEquals(1, store.state.otherServers.getValue(studioID).snapshotFailures)
        settle()
        clock.advance(HomeFeature.snapshotRetryDelays.first().seconds)
        settle()
        store.skipReceivedActions()
        settle()
        clock.advance(300.milliseconds)
        settle()
        store.skipReceivedActions()
        assertEquals(1, reads)
        assertEquals(listOf("s_rec"), store.state.otherServers.getValue(studioID).snapshot.sessions.map { it.id })
        assertEquals(0, store.state.otherServers.getValue(studioID).snapshotFailures)
        h.skipInFlightEffects()
    }

    @Test
    fun manualMoveStillWorksWhenOtherServersAreHiddenAndEmptyMultiServerShowsOptionsHeader() = homeTest { h ->
        val a = readSession("a", "A", date(30))
        val b = readSession("b", "B", date(20))
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        h.setShared(SharedKeys.sessionListHiddenServerIDs, setOf(studioID))
        h.setShared(SidebarSharedKeys.preferences, SidebarPreferences(sort = SidebarSort.Manual))
        h.setShared(SidebarSharedKeys.multiServerManualOrder, listOf(key(laptop, "a"), key(laptop, "b")))
        val store = h.store(h.state { HomeFeature.State(laptop, snapshot(listOf(a, b))) })
        store.exhaustive = false

        store.send(Action.Sidebar(SidebarAction.MoveManualSession("b", -1)))
        assertEquals(listOf(key(laptop, "b"), key(laptop, "a")), store.state.sidebar.multiServerManualOrder)

        val emptyState = h.state { HomeFeature.State(laptop, snapshot(emptyList())) }
        val emptyModel = build(emptyState, hiddenServerIDs = setOf(studioID))
        assertTrue(emptyModel.headers.values.any { it.hasOptions })
        h.skipInFlightEffects()
    }

    @Test
    fun hidingCurrentServerExcludesItFromVisiblePinnedKeysAndMergedRecents() = homeTest { h ->
        val lPin = readSession("l_pin", "Laptop Pin", date(20))
        val sPin = readSession("s_pin", "Studio Pin", date(10))
        h.setShared(ServerSharedKeys.savedServers, listOf(laptop, studio))
        h.setShared(SharedKeys.sessionListHiddenServerIDs, setOf(laptopID))
        h.setShared(SharedKeys.pinnedSessionKeys, listOf(key(laptop, "l_pin"), studioKey("s_pin")))
        val state = h.state { HomeFeature.State(laptop, snapshot(listOf(lPin))) }
            .copy(otherServers = mapOf(studioID to otherServer(studio, listOf(sPin))))

        assertEquals(listOf(studioKey("s_pin")), h.state { visiblePinnedKeys(state) })
        h.skipInFlightEffects()
    }
}
