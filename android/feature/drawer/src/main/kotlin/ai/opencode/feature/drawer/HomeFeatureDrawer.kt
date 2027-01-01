package ai.opencode.feature.drawer

import ai.opencode.core.log.CallTrigger
import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.diagnostics.LabMarks
import ai.opencode.core.diagnostics.PerfTimeline
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.feature.composer.ComposerPersistence
import ai.opencode.feature.composer.PromptOutbox
import ai.opencode.feature.composer.UndeliveredPrompts
import ai.opencode.feature.composer.unsentDrafts
import ai.opencode.feature.composer.DraftState
import ai.opencode.feature.composer.SharedComposerDraft
import ai.opencode.feature.composer.SharedDraftTarget
import ai.opencode.feature.drawer.HomeFeature.Action
import ai.opencode.feature.drawer.HomeFeature.State
import ai.opencode.feature.session.*
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.system.SystemAction
import ai.opencode.feature.system.notifications.SessionNotificationsClient
import ai.opencode.feature.system.share.ShareInboxClient
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptItem
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/*
 * The drawer's own actions — opening sessions and drafts, pins, mutes, read state, deletion, and
 * the transcript reads around a tap.
 */


internal fun HomeFeature.reduceDrawer(state: State, action: Action): HomeReduced {
    val haptics = dependency(HapticsClient)
    when (action) {
        Action.SettingsTapped -> return Reduced(state.showingSettings())

        Action.DrawerCallTapped -> {
            if (!state.drawerShowsCallButton) return Reduced(state)
            if (state.connectionStatus == HomeConnectionFeature.State.ConnectionStatus.disconnected) return Reduced(state)
            // The screen on top's own call button: dictation yields first, and a pushed subagent
            // asks the root, which owns the call. No haptic here: the call's start plays it. The
            // drawer stays open under the orb.
            val detail = state.sessionDetail
            if (detail != null && (detail.session != null || detail.draftProject != null)) {
                var s = state
                if (detail.voice?.phase?.isTerminal == true) s = s.updatingDetail { it.copy(voice = null) }
                CallTrigger.Drawer.log()
                val top = s.subagentStack.lastOrNull()
                if (top != null) return Reduced(s, Effect.send(Action.SubagentStack(top.navigationID, SessionFeature.Action.VoiceTapped)))
                return Reduced(s, Effect.send(Action.detail(SessionFeature.Action.VoiceTapped)))
            }
            // Nothing behind it to call: Start Voice Call's Last Viewed path.
            return openSystemDestination(state, SystemAction.Destination.LastViewed, startsCall = true, trigger = CallTrigger.Drawer)
        }

        Action.ManageServersTapped ->
            return Reduced(if (state.settings != null) state else state.presentingSettings(SettingsFeature.State.focusingServers(state.server)))

        is Action.SessionDrawerArrived -> {
            var s = state.copy(isDrawerOpen = action.isOpen)
            // Server Flow: a switch-back note is seen once, with the drawer.
            if (!action.isOpen) return Reduced(s.copy(serverSwitchNote = null))
            // The reader is about to choose a session: read the likeliest ones again now, so the
            // one they open already has what's new (ahead of any read still waiting out its delay).
            val likely = s.sessionsByPriority().take(HomeFeature.prefetchCount).map { it.id }
            val effects = likely.map { id ->
                val reduced = refreshCachedTranscript(s, id, freshFor = freshFor(5), force = true)
                s = reduced.state
                reduced.effect
            }
            return Reduced(s, Effect.merge(effects))
        }

        // The tap usually follows within a few hundred milliseconds.
        is Action.DrawerRowPressed -> return refreshCachedTranscript(state, action.sessionID, freshFor = freshFor(2), force = true)

        is Action.CachedTranscriptRefreshed -> {
            var s = state.copy(fetchingTranscripts = state.fetchingTranscripts - action.sessionID)
            if (action.sessionID !in s.refreshingTranscripts) return Reduced(s)
            s = s.copy(refreshingTranscripts = s.refreshingTranscripts - action.sessionID)
            // The opened session owns its entry.
            val items = action.items ?: return Reduced(s)
            if (!canCacheBackgroundTranscript(s, action.sessionID)) return Reduced(s)
            s = s.copy(transcriptReadAt = s.transcriptReadAt + (action.sessionID to dependency(DateClient).now()))
            s = s.notingUnopenedCopy(action.sessionID)
            val refreshed = if (action.sessionID in s.activeSessionIDs) {
                SessionFeature.preservingInProgressText(items, s.transcriptCache[action.sessionID].orEmpty())
            } else items
            s = s.publishingTranscript(action.sessionID, refreshed).persistingTranscriptCache(action.sessionID)
            return Reduced(s)
        }

        is Action.ViewAcknowledged -> return Reduced(state.notingViewAcknowledged(action.sessionID, action.idle))

        is Action.TranscriptPrefetched -> {
            // Fill an empty slot only; an opened session owns its entry.
            if (!canCacheBackgroundTranscript(state, action.sessionID) || action.sessionID in state.transcriptCache) return Reduced(state)
            return Reduced(state.publishingTranscript(action.sessionID, action.items).persistingTranscriptCache(action.sessionID))
        }

        is Action.SelectedTranscriptResponse -> {
            val fetch = state.selectedTranscriptFetch
            if (fetch == null || fetch.sessionID != action.sessionID || fetch.transition != state.detailGeneration ||
                state.sessionDetail?.session?.id != action.sessionID
            ) {
                return Reduced(state)
            }
            var s = state.copy(selectedTranscriptFetch = null)
            action.result.getOrNull()?.let { items ->
                s = s.publishingTranscript(action.sessionID, items).persistingTranscriptCache(action.sessionID)
            }
            return Reduced(s, Effect.send(Action.detail(SessionFeature.Action.TranscriptResponse(action.sessionID, action.result, action.pageCursor))))
        }

        is Action.SessionNavigationReady -> {
            if (state.selectedTranscriptFetch?.sessionID != action.sessionID) return Reduced(state)
            val session = state.sessions.firstOrNull { it.id == action.sessionID } ?: return Reduced(state)
            val reason = state.nextMoveReason
            var s = state.openingDetail(session, externalTranscript = true)
            s = s.copy(selectedTranscriptFetch = s.selectedTranscriptFetch?.copy(transition = s.detailGeneration))
            s = s.pushingPendingSubagent(reason)
            LabMarks.mark("session_navigation_started", sessionID = action.sessionID)
            return Reduced(s)
        }

        Action.NewSessionTapped -> {
            // A draft is local; the server is only needed on first send. Only a confirmed outage blocks it.
            if (state.connectionStatus == HomeConnectionFeature.State.ConnectionStatus.disconnected) return Reduced(state)
            return Reduced(state.leavingCatchUp().openingDraft(directory = null, reason = "you tapped New Session"))
        }

        is Action.NewSessionInProjectTapped -> {
            if (state.connectionStatus == HomeConnectionFeature.State.ConnectionStatus.disconnected) return Reduced(state)
            return Reduced(state.leavingCatchUp().openingDraft(directory = action.directory, reason = "you tapped a project's New Session"))
        }

        is Action.SessionListGroupingChanged -> {
            if (state.sidebar.preferences.sort == SidebarSort.Manual) return setManualGrouping(state, action.grouping)
            val key = shared(SharedKeys.sessionListGrouping)
            if (key.value != action.grouping) {
                key.set(action.grouping)
                haptics.play(Haptic.selection)
            }
            return Reduced(state)
        }

        is Action.SessionListShowsTimeChanged -> {
            shared(SharedKeys.sessionListShowsTime).set(action.on)
            return Reduced(state)
        }

        is Action.SessionListShowsProjectChanged -> {
            shared(SharedKeys.sessionListShowsProject).set(action.on)
            return Reduced(state)
        }

        is Action.SessionListShowsCountChanged -> {
            shared(SharedKeys.sessionListShowsCount).set(action.on)
            return Reduced(state)
        }

        is Action.SessionListSectionToggled -> {
            haptics.play(Haptic.selection)
            shared(SharedKeys.sessionListCollapsedSections).update { collapsed ->
                if (action.sectionID in collapsed) collapsed - action.sectionID else collapsed + action.sectionID
            }
            return Reduced(state)
        }

        Action.PairedComputerOpened -> {
            // A computer just paired opens the drawer on its sessions, newest first, for the person
            // to pick one. With none, or something already on screen, nothing moves.
            val roots = state.sessions.count { it.parentID == null }
            if (roots <= 0 || state.sessionDetail?.isDraft == false || state.catchUp != null) {
                AppLog.app.info { "paired computer keeps draft sessions=$roots" }
                return Reduced(state)
            }
            AppLog.app.info { "paired computer opens drawer sessions=$roots" }
            return Reduced(state.copy(drawerOpenRequest = state.detailGeneration))
        }

        Action.FirstComputerPaired -> {
            // The install's first computer opens a new session in its latest project, with starter
            // prompts, ready to send. A brand-new computer with no project but the home folder and no
            // sessions opens one in the home folder with general starters. Otherwise, or with
            // something already on screen, it lands as any new computer does.
            if (state.sessionDetail?.isDraft == false || state.catchUp != null) {
                AppLog.app.info { "first computer keeps active screen projects=${state.projects.size}" }
                return reduceDrawer(state, Action.PairedComputerOpened)
            }
            val project = state.firstSessionProject
            if (project != null) {
                AppLog.app.info { "first computer opens a ready session projects=${state.projects.size}" }
                val (s, draft) = state.makeDraft(directory = project.directory, reason = "you paired your first computer")
                return Reduced(s.copy(sessionDetail = draft.copy(starterPrompts = SessionFeature.State.firstSessionStarters)))
            }
            val home = state.projectsByRecency.firstOrNull()
            if (home == null || state.sessions.any { it.parentID == null }) {
                AppLog.app.info { "first computer has no project to open projects=${state.projects.size}" }
                return reduceDrawer(state, Action.PairedComputerOpened)
            }
            AppLog.app.info { "first computer opens a ready home session projects=${state.projects.size}" }
            val (s, draft) = state.makeDraft(directory = home.directory, reason = "you paired your first computer")
            return Reduced(s.copy(sessionDetail = draft.copy(starterPrompts = SessionFeature.State.firstHomeSessionStarters)))
        }

        Action.DrawerOpenRequestHandled -> return Reduced(state.copy(drawerOpenRequest = null))

        is Action.SessionTapped -> {
            val unsent = state.unsentDraft(action.sessionID) ?: return sessionTapped(state, action.sessionID)
            return Reduced(state.leavingCatchUp().openingUnsentDraft(unsent))
        }

        Action.UnsentDraftsChanged -> {
            val drafts = dependency(ComposerPersistence).unsentDrafts(state.server.persistenceID)
            return Reduced(if (drafts == state.unsentDrafts) state else state.copy(unsentDrafts = drafts))
        }

        is Action.TogglePin -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            val key = ServerSessionKey.encode(targetServerID, sessionID)
            val next = if (targetServerID != state.server.persistenceID) {
                val adopted = state.adoptingOtherServerSearchResult(targetServerID, sessionID)
                val other = adopted.otherServers[targetServerID] ?: return Reduced(state)
                if (other.snapshot.sessions.none { it.id == sessionID }) return Reduced(state)
                adopted
            } else {
                if (state.sessions.none { it.id == sessionID }) return Reduced(state)
                state
            }
            haptics.play(Haptic.selection)
            return Reduced(
                if (key in next.pinnedSessionKeys) next.updatingPinnedSessionKeys { keys -> keys.filterNot { it == key } }
                else next.updatingPinnedSessionKeys { it + key },
            )
        }

        is Action.ToggleMute -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            val key = ServerSessionKey.encode(targetServerID, sessionID)
            val sessionNotifications = dependency(SessionNotificationsClient)
            if (targetServerID != state.server.persistenceID) {
                val adopted = state.adoptingOtherServerSearchResult(targetServerID, sessionID)
                val other = adopted.otherServers[targetServerID] ?: return Reduced(state)
                if (other.snapshot.sessions.none { it.id == sessionID }) return Reduced(state)
                haptics.play(Haptic.selection)
                val s = if (key in adopted.mutedSessionKeys) adopted.updatingMutedSessionKeys { it - key }
                else adopted.updatingMutedSessionKeys { it + key }
                return Reduced(s, Effect.run { sessionNotifications.syncMuted(other.server) })
            }
            if (state.sessions.none { it.id == sessionID }) return Reduced(state)
            haptics.play(Haptic.selection)
            val s = if (key in state.mutedSessionKeys) state.updatingMutedSessionKeys { it - key }
            else state.updatingMutedSessionKeys { it + key }
            val server = state.server
            // A muted card leaves the stack unless it is the one on screen.
            return Reduced(s.reconcilingCatchUp(), Effect.run { sessionNotifications.syncMuted(server) })
        }

        is Action.ToggleHidden -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            val key = ServerSessionKey.encode(targetServerID, sessionID)
            if (targetServerID != state.server.persistenceID) {
                val other = state.otherServers[targetServerID] ?: return Reduced(state)
                val listed = other.snapshot.sessions.any { it.id == sessionID } || other.searchMatches.any { it.id == sessionID }
                if (!listed) return Reduced(state)
            } else if (state.sessions.none { it.id == sessionID }) {
                return Reduced(state)
            }
            haptics.play(Haptic.selection)
            val hidden = key in state.hiddenSessionKeys || key in state.sidebar.hiddenEntries
            return Reduced(
                if (hidden) state.clearingHiddenSession(ServerSessionKey.encode(targetServerID, sessionID))
                else state.updatingHiddenSessionKeys { it + key },
            )
        }

        is Action.ToggleOpenAtLaunch -> {
            if (state.sessions.none { it.id == action.sessionID }) return Reduced(state)
            haptics.play(Haptic.selection)
            return Reduced(state.togglingOpenAtLaunch(action.sessionID))
        }

        is Action.MovePinUp -> {
            val key = ServerSessionKey.encode(action.serverID ?: state.server.persistenceID, action.sessionID)
            val keys = visiblePinnedKeys(state)
            val index = keys.indexOf(key)
            if (index <= 0) return Reduced(state)
            return movePin(state, key, before = keys[index - 1])
        }

        is Action.MovePinDown -> {
            val key = ServerSessionKey.encode(action.serverID ?: state.server.persistenceID, action.sessionID)
            val keys = visiblePinnedKeys(state)
            val index = keys.indexOf(key)
            if (index < 0 || index + 1 >= keys.size) return Reduced(state)
            return movePin(state, key, before = keys.getOrNull(index + 2))
        }

        is Action.DrawerPinZoneCrossed -> {
            haptics.play(Haptic.threshold)
            return Reduced(state)
        }

        Action.DrawerPinSlotChanged -> {
            haptics.play(Haptic.selection)
            return Reduced(state)
        }

        is Action.DrawerRowDropReleased -> {
            if (willChangePins(state, action.sessionID, action.pinnedIndex)) haptics.play(Haptic.snap)
            return Reduced(state)
        }

        is Action.DrawerRowDropped -> return Reduced(dropPin(state, action.sessionID, action.pinnedIndex))

        is Action.DeleteSessionTapped -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            if (targetServerID != state.server.persistenceID) {
                val other = state.otherServers[targetServerID] ?: return Reduced(state)
                val session = other.snapshot.sessions.firstOrNull { it.id == sessionID }
                    ?: other.searchMatches.firstOrNull { it.id == sessionID }
                    ?: other.archived.firstOrNull { it.id == sessionID }
                    ?: other.archivedSearchMatches.firstOrNull { it.id == sessionID }
                    ?: return Reduced(state)
                return Reduced(state.copy(pendingDeletion = session, pendingDeletionServer = other.server, deletionError = null))
            }
            val session = state.unsentDraft(sessionID)?.placeholderSession ?: state.sessions.firstOrNull { it.id == sessionID }
            return Reduced(state.copy(pendingDeletion = session, pendingDeletionServer = null, deletionError = null))
        }

        Action.DeleteSessionCancelled -> return Reduced(state.copy(pendingDeletion = null, pendingDeletionServer = null))

        Action.DeleteSessionConfirmed -> {
            val session = state.pendingDeletion ?: return Reduced(state)
            val pendingServer = state.pendingDeletionServer
            if (pendingServer != null && pendingServer.persistenceID != state.server.persistenceID) {
                return deleteOtherServerSession(state, pendingServer, session)
            }
            val unsent = state.unsentDraft(session.id)
            if (unsent != null) {
                // Only this phone has it: its messages leave the outbox and the list.
                haptics.play(Haptic.confirm)
                dependency(UndeliveredPrompts).resolve(unsent.messageIDs)
                val outbox = dependency(PromptOutbox)
                for (id in unsent.messageIDs) outbox.withdraw(id)
                val persistence = dependency(ComposerPersistence)
                persistence.settlePrompts(unsent.messageIDs)
                var s = state.copy(
                    pendingDeletion = null,
                    pendingDeletionServer = null,
                    unsentDrafts = persistence.unsentDrafts(state.server.persistenceID),
                )
                val open = s.sessionDetail
                if (open != null && open.session == null && open.outboxDraftID == unsent.draftID) s = s.openingDraft(reason = "you deleted it")
                return Reduced(s)
            }
            val hidden = hideSession(state, session) ?: return Reduced(state.copy(pendingDeletion = null, pendingDeletionServer = null))
            var (s, backup) = hidden
            s = s.copy(pendingDeletion = null, pendingDeletionServer = null, deletionError = null)
            haptics.play(Haptic.confirm)
            val server = s.server
            val client = dependency(OpenCodeClient)
            val deletion = Effect.run<Action> { send ->
                val error = try {
                    client.deleteSession(server, session.id)
                    null
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: OpenCodeClientError) {
                    failure
                }
                send(Action.DeleteSessionResponse(session.id, backup, error))
            }.cancellable(HomeFeature.CancelID.DeleteSession(session.id), cancelInFlight = true)
            val cancelSelected = if (s.selectedTranscriptFetch?.sessionID == session.id) {
                s = s.copy(selectedTranscriptFetch = null)
                true
            } else {
                backup.replacementDraftID != null
            }
            return Reduced(
                s,
                Effect.merge(
                    Effect.cancel(HomeFeature.CancelID.Prefetch),
                    if (cancelSelected) Effect.cancel(HomeFeature.CancelID.SelectedTranscript) else Effect.none(),
                    deletion,
                ),
            )
        }

        is Action.DeleteSessionResponse -> {
            val error = action.error
            if (error == null) {
                val s = state.purgingSession(action.sessionID)
                dependency(ShareInboxClient).removeSuggestions(s.server.persistenceID, listOf(action.sessionID))
                return Reduced(s)
            }
            var s = state.copy(recentlyDeletedIDs = state.recentlyDeletedIDs - action.sessionID)
            s = restoreSession(s, action.backup)
            val failure = DrawerFailure(DrawerFailure.Action.delete, action.backup.session.title, error.message)
            s = s.copy(deletionError = failure.joining(state.deletionError))
            haptics.play(Haptic.error)
            val clock = dependency(Clock)
            return Reduced(
                s,
                Effect.run<Action> { send ->
                    clock.sleep(5.seconds)
                    send(Action.ClearDeletionError)
                }.cancellable(HomeFeature.CancelID.DeletionError, cancelInFlight = true),
            )
        }

        Action.ClearDeletionError -> return Reduced(state.copy(deletionError = null))

        is Action.RenameSessionTapped -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            if (targetServerID != state.server.persistenceID) {
                val other = state.otherServers[targetServerID] ?: return Reduced(state)
                val session = other.snapshot.sessions.firstOrNull { it.id == sessionID }
                    ?: other.searchMatches.firstOrNull { it.id == sessionID }
                    ?: other.archived.firstOrNull { it.id == sessionID }
                    ?: other.archivedSearchMatches.firstOrNull { it.id == sessionID }
                    ?: return Reduced(state)
                return Reduced(
                    state.copy(
                        pendingRename = session,
                        pendingRenameServer = other.server,
                        renameDraft = session.title,
                        deletionError = null,
                    ),
                )
            }
            val session = state.sessions.firstOrNull { it.id == sessionID } ?: return Reduced(state)
            return Reduced(state.copy(pendingRename = session, pendingRenameServer = null, renameDraft = session.title, deletionError = null))
        }

        is Action.RenameDraftChanged -> return Reduced(state.copy(renameDraft = action.draft))

        Action.RenameSessionCancelled -> return Reduced(state.copy(pendingRename = null, pendingRenameServer = null))

        Action.RenameSessionSubmitted -> {
            val session = state.pendingRename ?: return Reduced(state)
            val targetServer = state.pendingRenameServer?.takeIf { it.persistenceID != state.server.persistenceID }
            val s = state.copy(pendingRename = null, pendingRenameServer = null)
            val title = state.renameDraft.trim()
            if (title.isEmpty() || title == session.title.trim()) return Reduced(s)
            haptics.play(Haptic.tap)
            val client = dependency(OpenCodeClient)
            if (targetServer != null) {
                return Reduced(
                    s,
                    Effect.run<Action> { send ->
                        val error = try {
                            client.renameSession(targetServer, session.id, title)
                            null
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: OpenCodeClientError) {
                            failure
                        }
                        send(Action.OtherServer(OtherServerAction.RenameResponse(targetServer.persistenceID, session.id, title, error)))
                    }.cancellable(HomeFeature.CancelID.OtherServerRename(targetServer.persistenceID, session.id), cancelInFlight = true),
                )
            }
            val server = s.server
            return Reduced(
                s,
                Effect.run<Action> { send ->
                    val error = try {
                        client.renameSession(server, session.id, title)
                        null
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: OpenCodeClientError) {
                        failure
                    }
                    send(Action.RenameSessionResponse(session.id, title, error))
                }.cancellable(HomeFeature.CancelID.RenameSession(session.id), cancelInFlight = true),
            )
        }

        is Action.RenameSessionResponse -> {
            val error = action.error ?: return sessionRenamed(state, action.sessionID, action.title)
            val title = state.sessions.firstOrNull { it.id == action.sessionID }?.title ?: action.title
            val failure = DrawerFailure(DrawerFailure.Action.rename, title, error.message)
            haptics.play(Haptic.error)
            val clock = dependency(Clock)
            return Reduced(
                state.copy(deletionError = failure.joining(state.deletionError)),
                Effect.run<Action> { send ->
                    clock.sleep(5.seconds)
                    send(Action.ClearDeletionError)
                }.cancellable(HomeFeature.CancelID.DeletionError, cancelInFlight = true),
            )
        }

        is Action.MarkRead -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            if (targetServerID != state.server.persistenceID) {
                val adopted = state.adoptingOtherServerSearchResult(targetServerID, sessionID)
                val other = adopted.otherServers[targetServerID] ?: return Reduced(state)
                val session = other.snapshot.sessions.firstOrNull { it.id == sessionID } ?: return Reduced(state)
                haptics.play(Haptic.selection)
                val now = dependency(DateClient).now()
                return Reduced(
                    adopted.markingOtherServerRead(targetServerID, session, now),
                    acknowledgeOtherServerView(other.server, session),
                )
            }
            val session = state.sessions.firstOrNull { it.id == sessionID } ?: return Reduced(state)
            haptics.play(Haptic.selection)
            return Reduced(state.markingReadLocally(session).clearingUnseenBaseline(session.id), acknowledgeView(session, state.server))
        }

        is Action.MarkUnread -> {
            val (targetServerID, sessionID) = state.targetSession(action.sessionID, action.serverID)
            if (targetServerID != state.server.persistenceID) {
                val adopted = state.adoptingOtherServerSearchResult(targetServerID, sessionID)
                val other = adopted.otherServers[targetServerID] ?: return Reduced(state)
                val session = other.snapshot.sessions.firstOrNull { it.id == sessionID } ?: return Reduced(state)
                haptics.play(Haptic.selection)
                return Reduced(
                    adopted.markingOtherServerUnread(targetServerID, session),
                    Effect.cancel(HomeFeature.CancelID.OtherServerViewReceipt(targetServerID, session.id)),
                )
            }
            val session = state.sessions.firstOrNull { it.id == sessionID } ?: return Reduced(state)
            haptics.play(Haptic.selection)
            // A receipt still in flight would otherwise mark it read again.
            return Reduced(state.markingUnreadLocally(session), Effect.cancel(HomeFeature.CancelID.ViewReceipt(sessionID)))
        }

        is Action.PlaygroundSetSessionDetail -> return Reduced(state.copy(sessionDetail = action.detail))

        is Action.PlaygroundReplaceState -> return Reduced(action.state)

        else -> return Reduced(state)
    }
}

private fun HomeFeature.sessionTapped(state: State, sessionID: String): HomeReduced {
    // Navigation and cached transcripts do not require a live event stream.
    val session = state.sessions.firstOrNull { it.id == sessionID } ?: return Reduced(state)
    val moveReason = state.nextMoveReason
    // A session opened on the way back (a notification, a link) is what the return shows.
    var s = state.clearingHiddenSession(sessionID).forgettingAppLeft()
    if (s.pendingSubagentPush?.parentID != sessionID) s = s.copy(pendingSubagentPush = null)
    // A subagent (a link, a notification, the voice agent) lands pushed over its parent when the
    // parent is at hand; otherwise on its own. Already pushed: go back to it.
    val pushedIndex = s.subagentStack.indexOfFirst { it.session?.id == sessionID }
    if (session.parentID != null && s.catchUp == null && pushedIndex >= 0) {
        s = s.copy(nextMoveReason = null).poppingSubagents(toDepth = pushedIndex + 1, reason = moveReason)
        return Reduced(s, acknowledgeView(session, s.server))
    }
    val parentID = session.parentID
    if (parentID != null && s.topDetail?.session?.id != sessionID) {
        val parentIndex = s.subagentStack.indexOfFirst { it.session?.id == parentID }
        if (parentIndex >= 0 && s.catchUp == null) {
            s = s.copy(nextMoveReason = null).poppingSubagents(toDepth = parentIndex + 1, reason = moveReason)
                .pushingSubagent(session, reason = moveReason)
            return cancelBackgroundTranscriptReads(s, setOf(sessionID))
        }
        if (s.sessionDetail?.session?.id == parentID && s.catchUp == null) {
            s = s.copy(nextMoveReason = null).poppingSubagents(toDepth = 0, reason = moveReason)
                .pushingSubagent(session, reason = moveReason)
            return cancelBackgroundTranscriptReads(s, setOf(sessionID))
        }
        if (s.sessions.any { it.id == parentID }) {
            s = s.copy(pendingSubagentPush = session)
            // An authorized voice open navigates in this turn, never through a queued action.
            if (s.voiceNavigationToolID != null) return sessionTapped(s, parentID)
            return Reduced(s, Effect.send(Action.SessionTapped(parentID)))
        }
    }
    // Opening a session leaves the stack for the session it names.
    s = s.leavingCatchUp()
    // Sessions you open are the Share Sheet's suggestions.
    if (session.parentID == null) dependency(ShareInboxClient).donateSuggestion(s.server.persistenceID, sessionID, session.title)
    // Re-opening the session already on screen (a repeated row tap) must not rebuild it and lose the composer draft.
    if (s.sessionDetail?.session?.id == sessionID) {
        val viewed = openViewedSession(s, session, cachedItems = null, opensDetail = false)
        s = viewed.state.copy(nextMoveReason = null).promotingCatchUpDetail()
        // The drawer's row for the session on screen goes back to it, from under any page or subagent.
        if (s.sessionDetail?.browser?.isOpen == true) s = s.updatingDetail { it.copy(browser = it.browser.close()) }
        s = s.poppingSubagents(toDepth = 0, reason = moveReason).pushingPendingSubagent(moveReason)
        val pushedID = s.subagentStack.lastOrNull()?.session?.id ?: return Reduced(s, viewed.effect)
        val cancelled = cancelBackgroundTranscriptReads(s, setOf(sessionID, pushedID))
        return Reduced(cancelled.state, Effect.merge(cancelled.effect, viewed.effect))
    }
    LabMarks.mark("session_tap", sessionID = sessionID)
    PerfTimeline.switchStarted(sessionID)
    // The opened session reads itself; background reads step aside so it gets the connection.
    val cachedItems = s.cachedTranscriptItems(session)
    if (cachedItems == null) {
        val viewed = openViewedSession(s, session, cachedItems = null, opensDetail = false)
        s = viewed.state.copy(selectedTranscriptFetch = HomeFeature.SelectedTranscriptFetch(sessionID, viewed.state.detailGeneration))
        // An authorized voice open commits in the guarded Home action. Only the transcript load is
        // asynchronous; no delayed navigation action can arrive after the shared operation times
        // out or is refused.
        val voiceNavigation = s.voiceNavigationToolID != null
        if (voiceNavigation) {
            val reason = s.nextMoveReason
            s = s.openingDetail(session, externalTranscript = true)
            s = s.copy(selectedTranscriptFetch = s.selectedTranscriptFetch?.copy(transition = s.detailGeneration))
            s = s.pushingPendingSubagent(reason)
        }
        val cancelled = cancelBackgroundTranscriptReads(s, setOf(sessionID))
        val server = s.server
        val client = dependency(OpenCodeClient)
        val load = Effect.run<Action> { send ->
            LabMarks.mark("selected_transcript_effect_started", sessionID = sessionID)
            coroutineScope {
                val loaded = async { selectedTranscript(client, server, sessionID) }
                if (!voiceNavigation) send(Action.SessionNavigationReady(sessionID))
                val (result, pageCursor) = loaded.await()
                send(Action.SelectedTranscriptResponse(sessionID, result, pageCursor))
            }
        }.cancellable(HomeFeature.CancelID.SelectedTranscript, cancelInFlight = true)
        return Reduced(cancelled.state, Effect.merge(cancelled.effect, viewed.effect, load))
    }
    val viewed = openViewedSession(s, session, cachedItems = cachedItems)
    LabMarks.mark("session_navigation_started", sessionID = sessionID)
    return Reduced(viewed.state, Effect.merge(viewed.effect, Effect.cancel(HomeFeature.CancelID.SelectedTranscript)))
}

/**
 * Catch Up's card becomes the open session as it is: it reads on view again, keeping any subagent
 * the reader opened. What was typed on the card joins what waited for the session (a share, or its
 * persisted draft), and the family members' card drafts join theirs.
 */
internal fun State.promotingCatchUpDetail(): State {
    var detail = sessionDetail ?: return this
    val wasCatchUpCard = !detail.readsOnView
    detail = detail.copy(readsOnView = true)
    if (!wasCatchUpCard) return copy(sessionDetail = detail)
    val cardComposer = detail.sessionComposer
    val persistence = dependency(ComposerPersistence)
    val serverID = server.persistenceID
    var s = this
    for ((memberID, draft) in detail.catchUpFamilyDrafts) {
        if (draft.isEmpty || memberID == detail.session?.id) continue
        val waiting = s.sharedDrafts.removeValue(SharedDraftTarget(memberID))
        val persisted = if (waiting == null) persistence.loadDraft(serverID, memberID) else null
        val merged = when {
            waiting != null -> SessionFeature.State.draft(s.server, null, s.projects).absorb(waiting).absorb(SharedComposerDraft(draft))
            persisted != null -> SessionFeature.State.draft(s.server, null, s.projects).applyPersistedDraft(persisted).absorb(SharedComposerDraft(draft))
            else -> null
        }
        persistence.scheduleDraft(serverID, memberID, null, merged?.sessionComposer ?: draft)
    }
    detail = detail.copy(catchUpFamilyDrafts = emptyMap())
    val waiting = s.sharedDrafts.removeValue(SharedDraftTarget(detail.session?.id))
    val persisted = if (waiting == null) persistence.loadDraft(serverID, detail.session?.id) else null
    if (waiting != null) {
        detail = detail.setSessionComposer(DraftState()).absorb(waiting)
        if (!cardComposer.isEmpty) detail = detail.absorb(SharedComposerDraft(cardComposer))
    } else if (persisted != null) {
        detail = detail.setSessionComposer(DraftState()).applyPersistedDraft(persisted)
        if (!cardComposer.isEmpty) detail = detail.absorb(SharedComposerDraft(cardComposer))
    }
    s = s.copy(sessionDetail = detail)
    s.syncAbsorbedDraft(detail)
    return s
}

/**
 * Marks [session] as the last-viewed, locally read session and, when [opensDetail] is true and it
 * isn't already on screen, opens its detail, pushes any pending subagent, and cancels background
 * transcript reads, then acknowledges the view.
 */
internal fun HomeFeature.openViewedSession(
    state: State,
    session: OpenCodeSession,
    cachedItems: List<OpenCodeTranscriptItem>?,
    opensDetail: Boolean = true,
    reason: String = "you opened it",
): HomeReduced {
    var s = state.updatingLastViewedSessionIDs { it + (state.server.persistenceID to session.id) }
        .markingReadLocally(session)
    val openedNewDetail = opensDetail && s.sessionDetail?.session?.id != session.id
    var cancel: Effect<Action> = Effect.none()
    if (openedNewDetail) {
        val moveReason = s.nextMoveReason
        s = s.openingDetail(session, cachedItems = cachedItems, reason = reason).pushingPendingSubagent(moveReason)
        val cancelled = cancelBackgroundTranscriptReads(s, setOf(session.id))
        s = cancelled.state
        cancel = cancelled.effect
    }
    return Reduced(s, Effect.merge(cancel, acknowledgeView(session, s.server)))
}

internal fun hideSession(state: State, session: OpenCodeSession): Pair<State, HomeFeature.DeletionBackup>? {
    val sessionIndex = state.sessions.indexOfFirst { it.id == session.id }
    if (sessionIndex < 0) return null
    val wasOpen = state.sessionDetail?.familyRootID == session.id
    val openItems = if (wasOpen) state.sessionDetail?.cacheableItems.orEmpty() else emptyList()
    var backup = HomeFeature.DeletionBackup(
        session = session,
        sessionIndex = sessionIndex,
        wasActive = session.id in state.activeSessionIDs,
        neededAttention = session.id in state.attentionSessionIDs,
        waitedOnQuestion = session.id in state.questionSessionIDs,
        runChangeDuringRefresh = state.runChangesDuringRefresh[session.id],
        openItems = openItems,
    )
    var s = state.copy(
        recentlyDeletedIDs = state.recentlyDeletedIDs + session.id,
        sessions = state.sessions.filterIndexed { index, _ -> index != sessionIndex },
        activeSessionIDs = state.activeSessionIDs - session.id,
        attentionSessionIDs = state.attentionSessionIDs - session.id,
        questionSessionIDs = state.questionSessionIDs - session.id,
        runChangesDuringRefresh = state.runChangesDuringRefresh - session.id,
    )
    if (wasOpen) {
        s = s.openingDraft(reason = "you deleted the session")
        backup = backup.copy(replacementDraftID = s.sessionDetail?.navigationID)
    }
    return s to backup
}

internal fun restoreSession(state: State, backup: HomeFeature.DeletionBackup): State {
    if (state.sessions.any { it.id == backup.session.id }) return state
    val sessions = state.sessions.toMutableList()
    sessions.add(minOf(backup.sessionIndex, sessions.size), backup.session)
    var s = state.copy(sessions = sessions)
    if (backup.wasActive) s = s.copy(activeSessionIDs = s.activeSessionIDs + backup.session.id)
    if (backup.neededAttention && backup.session.id !in s.attentionSessionIDs) {
        s = s.copy(attentionSessionIDs = s.attentionSessionIDs + backup.session.id)
        if (backup.waitedOnQuestion) s = s.copy(questionSessionIDs = s.questionSessionIDs + backup.session.id)
    }
    backup.runChangeDuringRefresh?.let { s = s.copy(runChangesDuringRefresh = s.runChangesDuringRefresh + (backup.session.id to it)) }
    // Reopen only if the reader is still looking at the untouched draft the deletion left behind.
    val detail = s.sessionDetail
    if (backup.replacementDraftID != null && detail != null && detail.navigationID == backup.replacementDraftID &&
        detail.isDraft && !detail.hasPromptContent
    ) {
        s = s.openingDetail(backup.session, cachedItems = backup.openItems, reason = "you undid a delete")
    }
    return s
}

private fun canCacheBackgroundTranscript(state: State, sessionID: String): Boolean =
    state.topDetail?.session?.id != sessionID &&
        state.sessionDetail?.session?.id != sessionID &&
        state.selectedTranscriptFetch?.sessionID != sessionID &&
        state.sessions.any { it.id == sessionID } &&
        sessionID !in state.recentlyDeletedIDs

/** The server and bare session ID an action names, whether by row key or by an explicit server. */
private fun State.targetSession(sessionID: String, serverID: String?): Pair<String, String> =
    when {
        serverID != null -> serverID to sessionID
        else -> ServerSessionKey.decode(sessionID) ?: (server.persistenceID to sessionID)
    }

private fun insertingPinKey(
    state: State,
    key: String,
    before: String?,
    visible: List<String> = visiblePinnedKeys(state),
): State = state.updatingPinnedSessionKeys { current ->
    val keys = current.filterNot { it == key }.toMutableList()
    val targetIndex = before?.let(keys::indexOf) ?: -1
    if (targetIndex >= 0) {
        keys.add(targetIndex, key)
    } else {
        // After the last pin the list shows, so pins from hidden or unlisted servers keep theirs.
        val last = visible.lastOrNull { it != key }?.let(keys::indexOf) ?: -1
        keys.add(if (last >= 0) last + 1 else keys.size, key)
    }
    keys
}

internal fun movePin(state: State, key: String, before: String?): HomeReduced {
    if (key !in state.pinnedSessionKeys) return Reduced(state)
    if (before == key) return Reduced(state)
    val s = insertingPinKey(state, key, before)
    dependency(HapticsClient).play(Haptic.selection)
    return Reduced(s)
}

internal fun willChangePins(state: State, rowKey: String, pinnedIndex: Int?): Boolean {
    val (server, session) = state.resolveRowKey(rowKey) ?: return false
    val key = ServerSessionKey.encode(server.persistenceID, session.id)
    val wasPinned = key in state.pinnedSessionKeys
    if (pinnedIndex == null) return wasPinned
    if (!wasPinned) return true
    val pinned = visiblePinnedKeys(state)
    val others = pinned.filter { it != key }
    val clamped = minOf(maxOf(pinnedIndex, 0), others.size)
    return pinned.indexOf(key) != clamped
}

internal fun dropPin(state: State, rowKey: String, pinnedIndex: Int?): State {
    if (!willChangePins(state, rowKey, pinnedIndex)) return state
    val (server, session) = state.resolveRowKey(rowKey) ?: return state
    val key = ServerSessionKey.encode(server.persistenceID, session.id)
    if (pinnedIndex == null) return state.updatingPinnedSessionKeys { keys -> keys.filterNot { it == key } }
    val visible = visiblePinnedKeys(state)
    val others = visible.filter { it != key }
    val clamped = minOf(maxOf(pinnedIndex, 0), others.size)
    val targetKey = others.getOrNull(clamped)
    return insertingPinKey(state, key, targetKey, visible)
}

/** Marks one of another server's sessions read on this phone and in its cached snapshot. */
internal fun State.markingOtherServerRead(serverID: String, session: OpenCodeSession, now: Instant): State {
    val key = ServerSessionKey.encode(serverID, session.id)
    var s = updatingSessionReadDates { it + (key to maxOf(session.updatedAt, now)) }
    if (key in s.manuallyUnreadSessionKeys) s = s.updatingManuallyUnreadSessionKeys { it - key }
    s = s.updatingOtherServer(serverID) { other ->
        val idle = session.idleMilliseconds ?: return@updatingOtherServer other
        val viewed = maxOf(other.locallyViewedMilliseconds[session.id] ?: 0, idle)
        val latest = maxOf(session.viewedMilliseconds ?: 0, idle)
        other.copy(
            snapshot = other.snapshot.copy(
                sessions = other.snapshot.sessions.map { listed ->
                    if (listed.id == session.id) listed.copy(viewedMilliseconds = latest) else listed
                },
            ),
            locallyViewedMilliseconds = other.locallyViewedMilliseconds + (session.id to viewed),
        )
    }
    return s.persistingOtherServerSnapshot(serverID)
}

/** Marks one of another server's sessions unread on this phone. */
internal fun State.markingOtherServerUnread(serverID: String, session: OpenCodeSession): State {
    val key = ServerSessionKey.encode(serverID, session.id)
    var s = updatingSessionReadDates { it + (key to session.updatedAt.minusSeconds(1)) }
    if (session.idleMilliseconds != null) s = s.updatingManuallyUnreadSessionKeys { it + key }
    return s.updatingOtherServer(serverID) { other ->
        if (session.id !in other.locallyViewedMilliseconds) other
        else other.copy(locallyViewedMilliseconds = other.locallyViewedMilliseconds - session.id)
    }
}

/** Takes another server's session off its list at once, and deletes it there. */
private fun HomeFeature.deleteOtherServerSession(state: State, targetServer: OpenCodeServer, session: OpenCodeSession): HomeReduced {
    val serverID = targetServer.persistenceID
    val other = state.otherServers[serverID] ?: return Reduced(state.copy(pendingDeletion = null, pendingDeletionServer = null))
    val backupIndex = other.snapshot.sessions.indexOfFirst { it.id == session.id }.coerceAtLeast(0)
    val wasActive = session.id in other.snapshot.activeSessionIDs
    val neededAttention = session.id in other.attentionSessionIDs
    val waitedOnQuestion = session.id in other.questionSessionIDs
    val haptics = dependency(HapticsClient)
    val s = state.copy(pendingDeletion = null, pendingDeletionServer = null, deletionError = null)
        .updatingOtherServer(serverID) { entry ->
            entry.copy(
                snapshot = entry.snapshot.copy(
                    sessions = entry.snapshot.sessions.filterNot { it.id == session.id },
                    activeSessionIDs = entry.snapshot.activeSessionIDs - session.id,
                ),
                attentionSessionIDs = entry.attentionSessionIDs - session.id,
                questionSessionIDs = entry.questionSessionIDs - session.id,
                runChangesDuringRefresh = entry.runChangesDuringRefresh - session.id,
                searchMatches = entry.searchMatches.filterNot { it.id == session.id },
                archived = entry.archived.filterNot { it.id == session.id },
                archivedSearchMatches = entry.archivedSearchMatches.filterNot { it.id == session.id },
                recentlyDeletedIDs = entry.recentlyDeletedIDs + session.id,
            )
        }
    haptics.play(Haptic.confirm)
    val client = dependency(OpenCodeClient)
    val deletion = Effect.run<Action> { send ->
        val error = try {
            client.deleteSession(targetServer, session.id)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: OpenCodeClientError) {
            failure
        }
        send(
            Action.OtherServer(
                OtherServerAction.DeleteResponse(
                    serverID = serverID,
                    session = session,
                    backupIndex = backupIndex,
                    wasActive = wasActive,
                    neededAttention = neededAttention,
                    waitedOnQuestion = waitedOnQuestion,
                    error = error,
                ),
            ),
        )
    }.cancellable(HomeFeature.CancelID.OtherServerDelete(serverID, session.id), cancelInFlight = true)
    return Reduced(s, deletion)
}

/**
 * The drawer offers a call: with Voice set up, and with something to call: the session or project
 * draft behind the drawer, or the session Start Voice Call's Last Viewed path would open. A draft
 * with no project and no session to fall back on offers none, rather than opening a project picker
 * behind the drawer.
 */
val HomeFeature.State.drawerOffersCall: Boolean
    get() {
        val detail = sessionDetail ?: return lastViewedOrNewestSession != null
        if (!detail.isVoiceAvailable) return false
        return detail.session != null || detail.draftProject != null || lastViewedOrNewestSession != null
    }

/** The drawer's call button: offered, and never while a call is live (the orb is the call then). */
val HomeFeature.State.drawerShowsCallButton: Boolean
    get() = drawerOffersCall && (sessionDetail?.voice?.phase?.isTerminal ?: true)

/** The session Start Voice Call's Last Viewed path opens: the last one viewed on this server, else the newest unarchived root session. */
val HomeFeature.State.lastViewedOrNewestSession: OpenCodeSession?
    get() = lastViewedSessionIDs[server.persistenceID]?.let { id -> sessions.firstOrNull { it.id == id } }
        ?: sessions.filter { it.parentID == null && !it.isArchived }.maxByOrNull { it.updatedAt }
