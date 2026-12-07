package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.cancellable
import cc.linebreak.core.store.map
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.drawer.icons.LiNEBREAKProjectLookup
import cc.linebreak.server.*
import cc.linebreak.server.model.LiNEBREAKFormRequest
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.ProjectMark

/** Registry and REST projections for Catch Up. Only the selected target owns a visible Home. */
data class HarnessIndex(
    val registries: Map<String, List<HarnessInfo>> = emptyMap(),
    val offline: Set<String> = emptySet(),
    val targets: Map<String, HarnessSnapshot> = emptyMap(),
    val reading: Set<String> = emptySet(),
    val dirty: Map<String, Set<String>> = emptyMap(),
    val projectsDeletedDuringRead: Map<String, Set<String>> = emptyMap(),
    val sessionsDeletedDuringRead: Map<String, Set<String>> = emptyMap(),
    val showsCatchUp: Boolean = false,
)

fun HarnessIndex.withoutGateway(id: String): HarnessIndex {
    val prefix = "$id|harness:"
    return copy(
        registries = registries - id, offline = offline - id,
        targets = targets.filterValues { it.server.persistenceID != id },
        reading = reading.filterNot { it.startsWith(prefix) }.toSet(),
        dirty = dirty.filterKeys { !it.startsWith(prefix) },
        projectsDeletedDuringRead = projectsDeletedDuringRead.filterKeys { !it.startsWith(prefix) },
        sessionsDeletedDuringRead = sessionsDeletedDuringRead.filterKeys { !it.startsWith(prefix) },
    )
}

data class HarnessSnapshot(
    val server: LiNEBREAKServer,
    val home: LiNEBREAKHomeSnapshot,
    val attention: Set<String>,
    val globalForms: Map<String, List<LiNEBREAKFormRequest>>,
)

data class CatchUpTarget(
    val server: LiNEBREAKServer,
    val session: LiNEBREAKSession,
    val projectName: String,
    val indicator: State.Indicator,
)

private fun LiNEBREAKProjectLookup.catchUpTarget(
    server: LiNEBREAKServer,
    session: LiNEBREAKSession,
    status: State.StatusSnapshot,
): CatchUpTarget {
    val project = resolved(session)
    return CatchUpTarget(server, session, ProjectMark.displayName(project.name, project.repository, project.directory), status.indicator(session))
}

internal val State.catchUpTargets: List<CatchUpTarget>
    get() {
        val status = statusSnapshot()
        val lookup = LiNEBREAKProjectLookup(projects)
        return catchUpSessions.map { lookup.catchUpTarget(server, it, status) } + otherCatchUp
    }

val State.otherCatchUp: List<CatchUpTarget>
    get() = harnessIndex.targets.values.flatMap { target ->
        if (target.server.scopeKey == server.scopeKey || target.server.persistenceID in harnessIndex.offline) return@flatMap emptyList()
        val status = statusSnapshot().copy(serverID = target.server.scopeKey, showsActivity = true,
            busy = cc.linebreak.server.model.SessionActivity.ancestors(target.home.activeSessionIDs, target.home.activeSessionParents.orEmpty()), attention = target.attention)
        val lookup = LiNEBREAKProjectLookup(target.home.projects)
        target.home.sessions.filter(status::needsCatchUp).map { lookup.catchUpTarget(target.server, it, status) }
    }.sortedByDescending { it.session.updatedAt }

sealed interface HarnessAction {
    data object Refresh : HarnessAction
    data class Registry(val server: LiNEBREAKServer, val entries: List<HarnessInfo>?) : HarnessAction
    data class Stream(val server: LiNEBREAKServer, val event: HomeConnectionFeature.Action) : HarnessAction
    data class Loaded(val target: LiNEBREAKServer, val snapshot: HarnessSnapshot?) : HarnessAction
    data class Dismiss(val target: CatchUpTarget? = null) : HarnessAction
}

private data class RegistryRead(val machine: String)
private data class RemoteStream(val machine: String)
private data class SnapshotRead(val key: String)

internal fun State.gateways() = (listOf(server) + shared(ServerSharedKeys.savedServers).value).distinctBy { it.persistenceID }

internal fun registryRead(gateway: LiNEBREAKServer): Effect<Action> {
    val client = dependency(LiNEBREAKClient)
    if (!client.hasHarnessRegistry) return Effect.none()
    return Effect.run<Action> { send ->
        val entries = try { client.harnesses(gateway) } catch (_: LiNEBREAKClientError) { null }
        send(Action.Harness(HarnessAction.Registry(gateway, entries)))
    }.cancellable(RegistryRead(gateway.persistenceID), cancelInFlight = true)
}

internal fun State.observeGateways(start: Boolean): Effect<Action> {
    if (!dependency(LiNEBREAKClient).hasHarnessRegistry) return Effect.none()
    val connections = HomeConnectionFeature()
    return Effect.merge(gateways().flatMap { machine ->
        val stream = RemoteStream(machine.persistenceID)
        buildList {
            if (start) add(registryRead(machine))
            if (machine.persistenceID != server.persistenceID) {
                add(if (start) connections.eventStream(machine.withHarness(null), stream)
                    .map { Action.Harness(HarnessAction.Stream(machine, it)) } else Effect.cancel(stream))
            }
        }
    })
}

internal fun readHarness(state: State, target: LiNEBREAKServer, directories: Set<String> = emptySet()): HomeReduced {
    val index = state.harnessIndex
    val key = target.scopeKey
    if (key in index.reading) return Reduced(state.copy(harnessIndex = index.copy(dirty =
        index.dirty + (key to (index.dirty[key].orEmpty() + directories)))))
    val client = dependency(LiNEBREAKClient)
    val existing = index.targets[key]?.globalForms.orEmpty()
    val read = Effect.run<Action> { send ->
        val result = try {
            val snapshot = client.homeSnapshot(target)
            val roots = snapshot.sessions.map { it.id }
            val parents = if (snapshot.activeSessionIDs.any { it !in roots } && snapshot.activeSessionParents == null)
                client.activeSessionParents(target, snapshot.activeSessionIDs, roots) else snapshot.activeSessionParents
            val home = snapshot.copy(activeSessionParents = parents)
            val locations = home.sessions.map { it.directory }.distinct()
            val attention = client.homeAttention(target, home.sessions, locations)
            val forms = existing.toMutableMap()
            for (directory in directories) {
                forms[directory] = client.familyPendingRequests(target, emptyList(), directory).forms.filter { it.sessionID == "global" }
            }
            HarnessSnapshot(target, home, attention, forms)
        } catch (_: LiNEBREAKClientError) { null }
        send(Action.Harness(HarnessAction.Loaded(target, result)))
    }.cancellable(SnapshotRead(key), cancelInFlight = true)
    return Reduced(state.copy(harnessIndex = index.copy(reading = index.reading + key)), read)
}

internal fun harnessEvent(state: State, gateway: LiNEBREAKServer, event: LiNEBREAKServerEvent): HomeReduced {
    if (event == LiNEBREAKServerEvent.Connected) return Reduced(state, registryRead(gateway))
    val info = state.harnessIndex.registries[gateway.persistenceID]?.find { it.id == event.harnessID }
        ?: return Reduced(state, registryRead(gateway))
    if (info.status != HarnessStatus.Ready) return Reduced(state)
    val target = gateway.withHarness(info)
    val index = state.harnessIndex
    return when (event) {
        is LiNEBREAKServerEvent.ProjectDeleted -> Reduced(state.copy(harnessIndex = index.removingProject(target.scopeKey, event.projectID)))
        is LiNEBREAKServerEvent.SessionDeleted -> Reduced(state.copy(harnessIndex = index.removingSessions(target.scopeKey, setOf(event.sessionID))))
        else -> {
            val location = (event as? LiNEBREAKServerEvent.AttentionChanged)?.directory
            readHarness(state, target, setOfNotNull(location))
        }
    }
}

internal fun reduceHarness(state: State, action: HarnessAction): HomeReduced {
    val index = state.harnessIndex
    val machine = when (action) {
        is HarnessAction.Stream -> action.server
        is HarnessAction.Registry -> action.server
        is HarnessAction.Loaded -> action.target
        else -> null
    }
    if (machine != null && machine.persistenceID != state.server.persistenceID &&
        shared(ServerSharedKeys.savedServers).value.none { it.persistenceID == machine.persistenceID }) {
        return Reduced(state.copy(harnessIndex = index.withoutGateway(machine.persistenceID)), Effect.cancel(RemoteStream(machine.persistenceID)))
    }
    return when (action) {
        HarnessAction.Refresh -> Reduced(state, Effect.merge(state.gateways().map(::registryRead)))
        is HarnessAction.Stream -> when (val event = action.event) {
            is HomeConnectionFeature.Action.ServerConnected -> Reduced(state, registryRead(event.server))
            is HomeConnectionFeature.Action.ServerEvent -> harnessEvent(state, action.server, event.event)
            is HomeConnectionFeature.Action.EventStreamFailed, HomeConnectionFeature.Action.ConnectionLost ->
                Reduced(state.copy(harnessIndex = index.copy(offline = index.offline + action.server.persistenceID)))
            else -> Reduced(state)
        }
        is HarnessAction.Registry -> {
            val machineID = action.server.persistenceID
            val entries = action.entries ?: return Reduced(state.copy(harnessIndex = index.copy(offline = index.offline + machineID)))
            val ready = entries.filter { it.status == HarnessStatus.Ready }
            var next = state.copy(harnessIndex = index.copy(registries = index.registries + (machineID to entries),
                offline = index.offline - machineID, targets = index.targets.filterValues { target ->
                    target.server.persistenceID != machineID || ready.any { it.id == target.server.harnessID }
                }))
            val effects = mutableListOf<Effect<Action>>()
            for (info in ready) {
                val target = action.server.withHarness(info)
                val read = readHarness(next, target)
                next = read.state
                effects += read.effect
            }
            val selectedID = state.server.harnessID
            if (machineID == state.server.persistenceID && selectedID != null) {
                val info = entries.find { it.id == selectedID } ?: HarnessInfo(selectedID,
                    state.server.harness?.name ?: selectedID, null, HarnessStatus.Unavailable, emptyList())
                val target = state.server.withHarness(info)
                if (state.server != target) next = next.withServer(target)
                    .updatingDetail { it.copy(server = target) }.updatingSubagents { it.copy(server = target) }
            }
            return Reduced(next, Effect.merge(effects))
        }
        is HarnessAction.Loaded -> {
            val key = action.target.scopeKey
            val ready = index.registries[action.target.persistenceID].orEmpty().any { it.id == action.target.harnessID && it.status == HarnessStatus.Ready }
            val snapshot = action.snapshot?.removingProjects(index.projectsDeletedDuringRead[key].orEmpty())
                ?.removingSessions(index.sessionsDeletedDuringRead[key].orEmpty())
            val next = state.copy(
                attentionSessionIDs = if (ready && snapshot != null && state.server.scopeKey == key && key !in index.dirty)
                    snapshot.attention else state.attentionSessionIDs,
                harnessIndex = index.copy(reading = index.reading - key, dirty = index.dirty - key,
                projectsDeletedDuringRead = index.projectsDeletedDuringRead - key,
                sessionsDeletedDuringRead = index.sessionsDeletedDuringRead - key,
                targets = if (ready && snapshot != null) index.targets + (key to snapshot) else index.targets))
            if (ready && key in index.dirty) readHarness(next, action.target, index.dirty.getValue(key))
            else Reduced(next)
        }
        is HarnessAction.Dismiss -> {
            val next = state.copy(harnessIndex = index.copy(showsCatchUp = false))
            val target = action.target ?: return Reduced(next)
            if (target.server.scopeKey == state.server.scopeKey) Reduced(next, Effect.send(Action.SessionTapped(target.session.id)))
            else Reduced(next, Effect.send(Action.Delegate(HomeFeature.DelegateAction.SessionOnServerTapped(target.server, target.session.id))))
        }
    }
}

