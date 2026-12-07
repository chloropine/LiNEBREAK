package cc.linebreak.feature.session

import cc.linebreak.server.model.ModelSearch
import cc.linebreak.feature.composer.modelpicker.filtered
import cc.linebreak.feature.session.SessionFeature.State
import cc.linebreak.server.model.ModelVisibility
import cc.linebreak.server.model.LiNEBREAKModel
import cc.linebreak.server.model.LiNEBREAKProject

// The model and project pickers' lists. `recentProjectLimit` stays in `State`'s companion
// (`SessionFeature.kt`).

val State.filteredModels: List<LiNEBREAKModel> get() = ModelSearch.rank(pickerModels, modelFilter, favoriteModelIDs.value)

/** This server's model visibility while Hide Unused Models is on; null lists the whole catalog. */
val State.modelVisibility: ModelVisibility?
    get() {
        if (!hideUnusedModels.value) return null
        return modelVisibilityByServer.value[server.scopeKey] ?: ModelVisibility()
    }

/** The models the pickers list: the visible ones and the current model, or all of them after Show All. */
val State.pickerModels: List<LiNEBREAKModel>
    get() {
        val visibility = modelVisibility
        if (visibility == null || showsAllModels) return models
        return visibility.visible(models, currentModelInfo?.id)
    }

/** How many models Show All adds; zero hides the button. */
val State.hiddenModelCount: Int
    get() {
        val visibility = modelVisibility ?: return 0
        return models.size - visibility.visible(models, currentModelInfo?.id).size
    }

val State.isFilteringModels: Boolean get() = modelFilter.trim().isNotEmpty()

val State.favoriteModels: List<LiNEBREAKModel> get() = filteredModels.filter { it.id in favoriteModelIDs.value }

val State.unfavoriteModels: List<LiNEBREAKModel> get() = filteredModels.filter { it.id !in favoriteModelIDs.value }

val State.filteredProjects: List<LiNEBREAKProject> get() = uniqueProjects.filtered(projectFilter) { listOf(it.name, it.directory) }

/** Each folder once, most recent first: the server can list one folder under more than one project. */
private val State.uniqueProjects: List<LiNEBREAKProject>
    get() {
        val directories = HashSet<String>()
        return projects.filter { directories.add(it.directory) }
    }

/** The projects a draft lists above its composer: the five most recent, with the chosen one first when it isn't among them. */
val State.recentProjects: List<LiNEBREAKProject>
    get() {
        val recent = uniqueProjects.take(State.recentProjectLimit)
        val chosen = draftProject ?: return recent
        if (recent.any { it.id == chosen.id || it.directory == chosen.directory }) return recent
        return listOf(chosen) + recent.take(State.recentProjectLimit - 1)
    }

/** A draft's project can change until its first send leaves. */
val State.canChooseProject: Boolean get() = session == null && outboxDraftID == null && items.isEmpty()
