package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.store.cancellable
import cc.linebreak.feature.session.sheet.clientResult
import cc.linebreak.feature.session.sheet.asClientError
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKDirectoryListing
import cc.linebreak.server.model.LiNEBREAKProject

/**
 * Browsing the connected server's folders for a new session, from the Project sheet. Each folder is
 * read only when it's opened, one `GET /api/fs/list` through the server's default location, so
 * browsing never boots another location and never reads ahead.
 */
class FolderBrowserFeature : Reducer<FolderBrowserFeature.State, FolderBrowserFeature.Action> {
    /** A folder pushed in the Project sheet; null is where browsing starts, the server's default folder. */
    data class Route(val path: String?)

    sealed interface Listing {
        data object Loading : Listing
        data class Loaded(val listing: LiNEBREAKDirectoryListing) : Listing
        data class Failed(val message: String, val outsideWorkspace: Boolean = false) : Listing
    }

    data class Creation(
        val route: Route,
        val parentDirectory: String,
        val name: String = "",
        val sending: Boolean = false,
        val error: LiNEBREAKClientError? = null,
    ) {
        val canSubmit: Boolean get() = !sending && validProjectName(name)
    }

    data class State(
        val server: LiNEBREAKServer,
        /** The Project sheet's navigation path. */
        val routes: List<Route> = emptyList(),
        val listings: Map<Route, Listing> = emptyMap(),
        val creation: Creation? = null,
    ) {
        val workspaceRoot: String?
            get() = (listings[Route(null)] as? Listing.Loaded)?.listing?.directory

        fun ancestors(route: Route): List<String> {
            val root = workspaceRoot ?: return emptyList()
            val directory = directory(route) ?: return emptyList()
            return ancestors(directory).filter { isUnderRoot(it, root) }
        }

        /** A route's absolute path, once known. */
        fun directory(route: Route): String? {
            route.path?.let { return it }
            return (listings[route] as? Listing.Loaded)?.listing?.directory
        }

        /** The folder can be chosen once the server has listed it. */
        fun canSelect(route: Route): Boolean = listings[route] is Listing.Loaded
    }

    sealed interface Action {
        /** The Project sheet's navigation path, from its stack. */
        data class RoutesChanged(val routes: List<Route>) : Action
        data class FolderAppeared(val route: Route) : Action
        data class RetryTapped(val route: Route) : Action
        data class Listed(val route: Route, val result: Result<LiNEBREAKDirectoryListing>) : Action
        /** A folder above the current one, from the title menu. */
        data class AncestorTapped(val path: String) : Action
        data object WorkspaceRootTapped : Action
        data class SelectTapped(val route: Route) : Action
        data class NewProjectTapped(val route: Route) : Action
        data class ProjectNameChanged(val name: String) : Action
        data object CreateProjectConfirmed : Action
        data object CreateProjectCancelled : Action
        data class ProjectCreated(val scopeKey: String, val result: Result<LiNEBREAKProject>) : Action
        data class Delegate(val delegate: FolderBrowserFeature.Delegate) : Action
    }

    sealed interface Delegate {
        data class Selected(val directory: String) : Delegate
        data class Created(val scopeKey: String, val project: LiNEBREAKProject) : Delegate
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        is Action.Delegate -> Reduced(state)
        is Action.RoutesChanged -> Reduced(state.copy(routes = action.routes.takeWhile { route ->
            route.path == null || state.workspaceRoot?.let { isUnderRoot(route.path, it) } == true
        }))
        // Coming back to a folder shows what it showed; a failure waits for Try Again.
        is Action.FolderAppeared -> if (state.listings[action.route] != null) Reduced(state) else load(action.route, state)
        is Action.RetryTapped -> load(action.route, state)
        is Action.Listed -> action.result.fold(
            onSuccess = { Reduced(state.copy(listings = state.listings + (action.route to Listing.Loaded(it)))) },
            onFailure = {
                val error = it.asClientError()
                val failure = Listing.Failed(error.message, outsideWorkspace = error.statusCode in setOf(403, 404))
                Reduced(state.copy(listings = state.listings + (action.route to failure)))
            },
        )
        is Action.AncestorTapped -> {
            val index = state.routes.indexOfLast { state.directory(it) == action.path }
            if (state.routes.lastOrNull()?.let { action.path in state.ancestors(it) } != true) {
                Reduced(state)
            } else if (index >= 0) {
                Reduced(state.copy(routes = state.routes.take(index + 1)))
            } else {
                val route = Route(action.path)
                val next = state.copy(routes = listOf(Route(null), route))
                if (next.listings[route] == null) load(route, next) else Reduced(next)
            }
        }
        Action.WorkspaceRootTapped -> {
            val root = Route(null)
            val next = state.copy(routes = listOf(root), listings = state.listings.filterValues { it !is Listing.Failed })
            if (next.canSelect(root)) Reduced(next) else load(root, next)
        }
        is Action.SelectTapped -> {
            val directory = state.directory(action.route)
            if (!state.canSelect(action.route) || directory == null) {
                Reduced(state)
            } else {
                Reduced(state, Effect.send(Action.Delegate(Delegate.Selected(directory))))
            }
        }
        is Action.NewProjectTapped -> {
            val listing = state.listings[action.route] as? Listing.Loaded
            if (state.server.canWrite && state.creation == null && state.routes.lastOrNull() == action.route && listing != null) {
                Reduced(state.copy(creation = Creation(action.route, listing.listing.directory)))
            } else Reduced(state)
        }
        is Action.ProjectNameChanged -> {
            val creation = state.creation
            if (creation == null || creation.sending) Reduced(state)
            else Reduced(state.copy(creation = creation.copy(name = action.name, error = null)))
        }
        Action.CreateProjectCancelled -> Reduced(if (state.creation?.sending == true) state else state.copy(creation = null))
        Action.CreateProjectConfirmed -> create(state)
        is Action.ProjectCreated -> projectCreated(state, action)
    }

    private fun create(state: State): Reduced<State, Action> {
        val creation = state.creation?.takeIf { it.canSubmit && state.server.canWrite } ?: return Reduced(state)
        val server = state.server
        val client = dependency(LiNEBREAKClient)
        return Reduced(
            state.copy(creation = creation.copy(sending = true, error = null)),
            Effect.run { send ->
                val result = clientResult { client.createProject(server, creation.parentDirectory, creation.name.trim()) }
                send(Action.ProjectCreated(server.scopeKey, result))
            },
        )
    }

    private fun projectCreated(state: State, action: Action.ProjectCreated): Reduced<State, Action> {
        val creation = state.creation?.takeIf { it.sending && action.scopeKey == state.server.scopeKey } ?: return Reduced(state)
        return action.result.fold(
            onSuccess = { project ->
                val listing = (state.listings[creation.route] as? Listing.Loaded)?.listing
                val listings = if (listing == null) state.listings else {
                    val refreshed = listing.copy(folders = (listing.folders + project.directory).distinct().sorted())
                    state.listings + (creation.route to Listing.Loaded(refreshed))
                }
                Reduced(state.copy(creation = null, listings = listings), Effect.send(Action.Delegate(Delegate.Created(action.scopeKey, project))))
            },
            onFailure = { Reduced(state.copy(creation = creation.copy(sending = false, error = it.asClientError()))) },
        )
    }

    private fun load(route: Route, state: State): Reduced<State, Action> {
        val client = dependency(LiNEBREAKClient)
        val server = state.server
        return Reduced(
            state.copy(listings = state.listings + (route to Listing.Loading)),
            Effect.run<Action> { send ->
                send(Action.Listed(route, clientResult { client.listDirectory(server, route.path) }))
            }.cancellable(LoadID(route), cancelInFlight = true),
        )
    }

    private data class LoadID(val route: Route)

    companion object {
        fun validProjectName(raw: String): Boolean {
            val name = raw.trim()
            return name.isNotEmpty() && name != "." && name != ".." &&
                '/' !in name && '\\' !in name && raw.none(Char::isISOControl)
        }

        private fun isUnderRoot(path: String, root: String): Boolean {
            val base = root.trimEnd('/')
            val candidate = path.trimEnd('/')
            return candidate.split('/').none { it == "." || it == ".." } &&
                (candidate == base || candidate.startsWith("$base/"))
        }

        /** The folders above [path], nearest last, for the title menu. */
        fun ancestors(path: String): List<String> {
            val result = mutableListOf<String>()
            var current = deletingLastPathComponent(path)
            while (current.isNotEmpty() && current != path && current !in result) {
                result.add(0, current)
                if (current == "/") break
                current = deletingLastPathComponent(current)
            }
            return result
        }

        fun name(path: String): String {
            val name = lastPathComponent(path)
            return name.ifEmpty { path }
        }

        /** `NSString.lastPathComponent`: trailing slashes ignored; "/" stays "/". */
        private fun lastPathComponent(path: String): String {
            if (path.isEmpty()) return ""
            val trimmed = path.trimEnd('/')
            if (trimmed.isEmpty()) return "/"
            return trimmed.substringAfterLast('/')
        }

        /** `NSString.deletingLastPathComponent`: "/a/b" → "/a", "/a" → "/", "a" → "", "/" → "/". */
        private fun deletingLastPathComponent(path: String): String {
            if (path.isEmpty()) return ""
            val trimmed = path.trimEnd('/')
            if (trimmed.isEmpty()) return "/"
            val slash = trimmed.lastIndexOf('/')
            return when {
                slash < 0 -> ""
                slash == 0 -> "/"
                else -> trimmed.substring(0, slash).trimEnd('/').ifEmpty { "/" }
            }
        }
    }
}
