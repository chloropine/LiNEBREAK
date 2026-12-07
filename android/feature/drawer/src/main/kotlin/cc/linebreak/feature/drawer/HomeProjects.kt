package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.server.GatewayErrorTag
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession

data class ProjectDeletion(
    val project: LiNEBREAKProject,
    val scopeKey: String,
    val deleteFolder: Boolean = false,
    val deleteSessions: Boolean = false,
    val sending: Boolean = false,
    val error: String? = null,
)

sealed interface ProjectAction {
    data class Created(val scopeKey: String, val project: LiNEBREAKProject) : ProjectAction
    data class DeleteRequested(val scopeKey: String, val project: LiNEBREAKProject) : ProjectAction
    data class FolderToggled(val checked: Boolean) : ProjectAction
    data class SessionsToggled(val checked: Boolean) : ProjectAction
    data object Cancelled : ProjectAction
    data object Confirmed : ProjectAction
    data class Deleted(val deletion: ProjectDeletion, val error: LiNEBREAKClientError?) : ProjectAction
}

internal fun HomeFeature.reduceProjects(state: State, action: ProjectAction): HomeReduced = when (action) {
    is ProjectAction.Created -> if (state.server.scopeKey != action.scopeKey) Reduced(state)
        else refreshSnapshot(state.upsertingProject(action.project))
    is ProjectAction.DeleteRequested -> requestProjectDeletion(state, action.scopeKey, action.project)
    is ProjectAction.FolderToggled -> state.editProjectDeletion { deletion ->
        if (deletion.project.deletableFolder) deletion.copy(deleteFolder = action.checked) else deletion
    }
    is ProjectAction.SessionsToggled -> state.editProjectDeletion { it.copy(deleteSessions = action.checked) }
    ProjectAction.Cancelled -> if (state.projectDeletion?.sending == true) Reduced(state) else
        Reduced(state.copy(projectDeletion = null))
    ProjectAction.Confirmed -> confirmProjectDeletion(state)
    is ProjectAction.Deleted -> {
        val deletion = state.projectDeletion
        if (deletion != action.deletion || deletion.scopeKey != state.server.scopeKey) Reduced(state)
        else if (action.error == null) {
            projectDeleted(state.copy(projectDeletion = null), deletion.project.id, deletion.deleteSessions)
        } else {
            val folderRejected = action.error.tag == GatewayErrorTag.ProtectedProjectDirectory ||
                action.error.tag == GatewayErrorTag.ProjectDirectoryForbidden
            Reduced(state.copy(projectDeletion = deletion.copy(
                project = if (folderRejected) deletion.project.copy(deletableFolder = false) else deletion.project,
                deleteFolder = deletion.deleteFolder && !folderRejected,
                sending = false,
                error = action.error.message,
            )))
        }
    }
}

private fun State.editProjectDeletion(update: (ProjectDeletion) -> ProjectDeletion): HomeReduced {
    val deletion = projectDeletion?.takeIf { it.scopeKey == server.scopeKey && !it.sending } ?: return Reduced(this)
    return Reduced(copy(projectDeletion = update(deletion)))
}

private fun requestProjectDeletion(state: State, scopeKey: String, selection: LiNEBREAKProject): HomeReduced {
    if (scopeKey != state.server.scopeKey || !state.server.canWrite || state.projectDeletion?.scopeKey == scopeKey) return Reduced(state)
    val project = state.projects.firstOrNull { it.id == selection.id && it.directory == selection.directory } ?: return Reduced(state)
    return Reduced(state.copy(projectDeletion = ProjectDeletion(project, scopeKey)))
}

private fun confirmProjectDeletion(state: State): HomeReduced {
    val deletion = state.projectDeletion?.takeIf {
        it.scopeKey == state.server.scopeKey && state.server.canWrite && !it.sending &&
            (!it.deleteFolder || it.project.deletableFolder)
    } ?: return Reduced(state)
    val server = state.server
    val client = dependency(LiNEBREAKClient)
    val sending = deletion.copy(sending = true, error = null)
    return Reduced(state.copy(projectDeletion = sending), Effect.run { send ->
        val error = try {
            client.deleteProject(server, deletion.project.id, deletion.deleteFolder, deletion.deleteSessions)
            null
        } catch (error: LiNEBREAKClientError) {
            error
        }
        send(Action.Projects(ProjectAction.Deleted(sending, error)))
    })
}

internal fun State.upsertingProject(project: LiNEBREAKProject): State {
    fun List<LiNEBREAKProject>.updated() = if (any { it.id == project.id }) {
        map { if (it.id == project.id) project else it }
    } else listOf(project) + this
    return copy(projects = projects.updated())
        .updatingDetail { detail ->
            detail.copy(projects = detail.projects.updated(), draftProject = if (detail.draftProject?.id == project.id) project else detail.draftProject)
        }
        .updatingSubagents { it.copy(projects = it.projects.updated()) }
}

internal fun HomeFeature.projectDeleted(state: State, projectID: String, deleteSessions: Boolean = false): HomeReduced {
    val ownScope = state.server.scopeKey
    val detail = state.sessionDetail
    val removed = if (!deleteSessions) emptySet() else buildSet {
        fun include(session: LiNEBREAKSession) { if (session.projectID == projectID) add(session.id) }
        state.sessions.forEach(::include)
        state.sessionPages.search?.results?.forEach(::include)
        state.archiveStatus.archived.forEach(::include)
        state.archiveStatus.archivedMatches?.forEach(::include)
        state.sessionSnapshots.values.forEach { include(it.session); it.family.forEach(::include) }
        detail?.session?.let(::include)
        detail?.familySessions?.forEach(::include)
        state.subagentStack.forEach { it.session?.let(::include) }
    }
    val removedProject = state.projects.firstOrNull { it.id == projectID }
    var next = state.copy(
        projects = state.projects.filterNot { it.id == projectID },
        projectDeletion = state.projectDeletion?.takeUnless { !it.sending && it.scopeKey == ownScope && it.project.id == projectID },
        harnessIndex = state.harnessIndex.removingProject(ownScope, projectID).removingSessions(ownScope, removed),
        recentlyDeletedIDs = state.recentlyDeletedIDs + removed,
    )
    if (detail?.session?.id in removed || detail?.familyRootID in removed) {
        next = next.leavingCatchUp().openingDraft()
    } else {
        val pushed = next.subagentStack.indexOfFirst { it.session?.id in removed }
        if (pushed >= 0) next = next.poppingSubagents(toDepth = pushed)
    }
    next = next.updatingDetail { screen ->
        val pick = screen.draftProject
        val lostPick = pick != null && (pick.id == projectID || pick.directory == removedProject?.directory)
        val projects = screen.projects.filterNot { it.id == projectID }
        if (projects == screen.projects && !lostPick) screen else screen.copy(
            projects = projects,
            projectListRevision = screen.projectListRevision + 1,
            draftProject = if (lostPick) next.projectsByRecency.firstOrNull() else pick,
            folderBrowser = screen.folderBrowser?.let { browser ->
                browser.copy(listings = browser.listings.filterKeys { it in browser.routes })
            },
        )
    }.updatingSubagents { it.copy(projects = it.projects.filterNot { p -> p.id == projectID }) }
    for (sessionID in removed) next = next.purgingSession(sessionID)
    val cancelSelection = next.selectedTranscriptFetch?.sessionID in removed
    if (cancelSelection) next = next.copy(selectedTranscriptFetch = null)
    if (next == state) return Reduced(state)
    val refresh = refreshSnapshot(next.reconcilingCatchUp(), preservingSessionsInProject = projectID.takeUnless { deleteSessions })
    return Reduced(refresh.state, Effect.merge(
        refresh.effect,
        if (cancelSelection) Effect.cancel(HomeFeature.CancelID.SelectedTranscript) else Effect.none(),
    ))
}

internal fun HarnessIndex.removingProject(scopeKey: String, projectID: String): HarnessIndex {
    val target = targets[scopeKey]
    val pruned = target?.removingProjects(setOf(projectID))
    // A REST read started before the deletion event may still contain the project.
    val pending = if (scopeKey in reading) {
        projectsDeletedDuringRead + (scopeKey to (projectsDeletedDuringRead[scopeKey].orEmpty() + projectID))
    } else projectsDeletedDuringRead
    return copy(
        targets = if (pruned != null && pruned != target) targets + (scopeKey to pruned) else targets,
        projectsDeletedDuringRead = pending,
    )
}

internal fun HarnessSnapshot.removingProjects(projectIDs: Set<String>): HarnessSnapshot {
    val projects = home.projects.filterNot { it.id in projectIDs }
    return if (projects == home.projects) this else copy(home = home.copy(projects = projects))
}

internal fun HarnessIndex.removingSessions(scopeKey: String, sessionIDs: Set<String>): HarnessIndex {
    if (sessionIDs.isEmpty()) return this
    val target = targets[scopeKey]
    val pruned = target?.removingSessions(sessionIDs)
    val pending = if (scopeKey in reading) {
        sessionsDeletedDuringRead + (scopeKey to (sessionsDeletedDuringRead[scopeKey].orEmpty() + sessionIDs))
    } else sessionsDeletedDuringRead
    return copy(
        targets = if (pruned != null && pruned != target) targets + (scopeKey to pruned) else targets,
        sessionsDeletedDuringRead = pending,
    )
}

internal fun HarnessSnapshot.removingSessions(sessionIDs: Set<String>): HarnessSnapshot {
    if (sessionIDs.isEmpty()) return this
    return copy(
        home = home.copy(
            sessions = home.sessions.filterNot { it.id in sessionIDs },
            activeSessionIDs = home.activeSessionIDs - sessionIDs,
            activeSessionParents = home.activeSessionParents?.filter { (id, parent) -> id !in sessionIDs && parent !in sessionIDs },
        ),
        attention = attention - sessionIDs,
    )
}
