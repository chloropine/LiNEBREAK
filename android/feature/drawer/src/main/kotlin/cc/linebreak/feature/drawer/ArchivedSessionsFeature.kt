package cc.linebreak.feature.drawer

import cc.linebreak.core.strings.localizedPlural
import cc.linebreak.core.strings.localized
import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.log.logSummary
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.store.cancellable
import cc.linebreak.core.ui.appFormattingLocale
import cc.linebreak.feature.drawer.icons.resolved
import cc.linebreak.feature.transcript.markdown.LiNEBREAKMarkdownBlock
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

/** Archives, restores, and searches sessions from the regular drawer. */
class ArchivedSessionsFeature : Reducer<ArchivedSessionsFeature.State, ArchivedSessionsFeature.Action> {
    data class Status(
        /**
         * Archives in flight: hidden at once. Once the server confirms, Home stamps the session's
         * `time.archived` and the ID goes, so snapshots decide from then on (a session restored on
         * desktop comes back).
         */
        val archivedIDs: Set<String> = emptySet(),
        val archiveError: DrawerFailure? = null,
        /** The server's archived sessions, newest first (the Archived page). */
        val archived: List<LiNEBREAKSession> = emptyList(),
        /** The Archived page's search, and the server's matches once they land (null while it's empty). */
        val archivedSearch: String = "",
        val archivedMatches: List<LiNEBREAKSession>? = null,
        /** Unarchives in flight: hidden from the Archived section at once. */
        val unarchivingIDs: Set<String> = emptySet(),
    )

    data class State(val server: LiNEBREAKServer, val status: Status = Status())

    sealed interface Action {
        data class ArchiveTapped(val sessionID: String, val title: String) : Action
        data class ArchiveResponse(val sessionID: String, val title: String, val error: LiNEBREAKClientError?) : Action
        data object ArchiveErrorCleared : Action
        data object ArchivedListRequested : Action
        data class ArchivedListResponse(val sessions: List<LiNEBREAKSession>) : Action
        data class ArchivedSearchChanged(val text: String) : Action
        data class ArchivedSearchResponse(val search: String, val sessions: List<LiNEBREAKSession>) : Action
        /** Home lists it (it isn't in the session list) for the tap or delete that follows. */
        data class ArchivedRowTapped(val sessionID: String) : Action
        data class UnarchiveTapped(val sessionID: String, val title: String) : Action
        data class UnarchiveResponse(val sessionID: String, val title: String, val error: LiNEBREAKClientError?) : Action
    }

    sealed interface CancelID {
        data class Archive(val sessionID: String) : CancelID
        data object ArchiveError : CancelID
        data object ArchivedList : CancelID
        data object ArchivedSearch : CancelID
        data class Unarchive(val sessionID: String) : CancelID
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        is Action.ArchiveTapped -> {
            val sessionID = action.sessionID
            if (sessionID in state.status.archivedIDs) {
                Reduced(state)
            } else {
                dependency(HapticsClient).play(Haptic.tap)
                val client = dependency(LiNEBREAKClient)
                val server = state.server
                val title = action.title
                Reduced(
                    state.copy(status = state.status.copy(archivedIDs = state.status.archivedIDs + sessionID, archiveError = null)),
                    Effect.merge(
                        Effect.cancel(CancelID.ArchiveError),
                        Effect.run<Action> { send ->
                            try {
                                client.archiveSession(server, sessionID)
                                send(Action.ArchiveResponse(sessionID, title, null))
                            } catch (error: LiNEBREAKClientError) {
                                send(Action.ArchiveResponse(sessionID, title, error))
                            }
                        }.cancellable(CancelID.Archive(sessionID), cancelInFlight = true),
                    ),
                )
            }
        }

        is Action.ArchiveResponse -> {
            val next = state.copy(status = state.status.copy(archivedIDs = state.status.archivedIDs - action.sessionID))
            val error = action.error
            if (error == null) {
                Reduced(next)
            } else {
                AppLog.network.notice { "Archive failed: ${error.logSummary}" }
                failed(next, DrawerFailure(DrawerFailure.Action.archive, action.title, error.message))
            }
        }

        Action.ArchiveErrorCleared -> Reduced(state.copy(status = state.status.copy(archiveError = null)))

        Action.ArchivedListRequested -> {
            val client = dependency(LiNEBREAKClient)
            val server = state.server
            Reduced(
                state,
                Effect.run<Action> { send ->
                    try {
                        send(Action.ArchivedListResponse(client.archivedSessions(server, "", ARCHIVED_LIMIT)))
                    } catch (error: LiNEBREAKClientError) {
                        AppLog.network.notice { "Archived list failed: ${error.logSummary}" }
                    }
                }.cancellable(CancelID.ArchivedList, cancelInFlight = true),
            )
        }

        is Action.ArchivedListResponse -> Reduced(state.copy(status = state.status.copy(archived = action.sessions)))

        // As desktop's: the server searches every archived session, not just the 50 listed.
        is Action.ArchivedSearchChanged -> {
            val search = action.text.trim()
            val status = state.status.copy(archivedSearch = action.text)
            if (search.isEmpty()) {
                Reduced(state.copy(status = status.copy(archivedMatches = null)), Effect.cancel(CancelID.ArchivedSearch))
            } else {
                val client = dependency(LiNEBREAKClient)
                val clock = dependency(Clock)
                val server = state.server
                Reduced(
                    state.copy(status = status),
                    Effect.run<Action> { send ->
                        clock.sleep(HomeFeature.sessionSearchDebounce)
                        try {
                            send(Action.ArchivedSearchResponse(search, client.archivedSessions(server, search, ARCHIVED_LIMIT)))
                        } catch (error: LiNEBREAKClientError) {
                            AppLog.network.notice { "Archived search failed: ${error.logSummary}" }
                        }
                    }.cancellable(CancelID.ArchivedSearch, cancelInFlight = true),
                )
            }
        }

        is Action.ArchivedSearchResponse ->
            if (action.search != state.status.archivedSearch.trim()) Reduced(state)
            else Reduced(state.copy(status = state.status.copy(archivedMatches = action.sessions)))

        is Action.ArchivedRowTapped -> Reduced(state)

        is Action.UnarchiveTapped -> {
            val sessionID = action.sessionID
            if (sessionID in state.status.unarchivingIDs) {
                Reduced(state)
            } else {
                dependency(HapticsClient).play(Haptic.tap)
                val client = dependency(LiNEBREAKClient)
                val server = state.server
                val title = action.title
                Reduced(
                    state.copy(status = state.status.copy(unarchivingIDs = state.status.unarchivingIDs + sessionID, archiveError = null)),
                    Effect.merge(
                        Effect.cancel(CancelID.ArchiveError),
                        Effect.run<Action> { send ->
                            try {
                                client.unarchiveSession(server, sessionID)
                                send(Action.UnarchiveResponse(sessionID, title, null))
                            } catch (error: LiNEBREAKClientError) {
                                send(Action.UnarchiveResponse(sessionID, title, error))
                            }
                        }.cancellable(CancelID.Unarchive(sessionID), cancelInFlight = true),
                    ),
                )
            }
        }

        is Action.UnarchiveResponse -> {
            val status = state.status.copy(unarchivingIDs = state.status.unarchivingIDs - action.sessionID)
            val error = action.error
            if (error == null) {
                Reduced(
                    state.copy(
                        status = status.copy(
                            archived = status.archived.filter { it.id != action.sessionID },
                            archivedMatches = status.archivedMatches?.filter { it.id != action.sessionID },
                        ),
                    ),
                )
            } else {
                AppLog.network.notice { "Unarchive failed: ${error.logSummary}" }
                failed(state.copy(status = status), DrawerFailure(DrawerFailure.Action.unarchive, action.title, error.message))
            }
        }
    }

    /** Shows [failure] above New Session for a few seconds. */
    private fun failed(state: State, failure: DrawerFailure): Reduced<State, Action> {
        dependency(HapticsClient).play(Haptic.error)
        val clock = dependency(Clock)
        return Reduced(
            state.copy(status = state.status.copy(archiveError = failure.joining(state.status.archiveError))),
            Effect.run<Action> { send ->
                clock.sleep(5.seconds)
                send(Action.ArchiveErrorCleared)
            }.cancellable(CancelID.ArchiveError, cancelInFlight = true),
        )
    }

    companion object {

        /** As many archived sessions as desktop's Archived list shows. */
        const val ARCHIVED_LIMIT = 50
    }
}

/** One row of the archive. */
data class ArchivedSessionsRow(
    val id: String,
    val title: String,
    val project: String?,
    val updatedAt: Instant,
) {
    companion object {
        /** A short age: “now”, “5m”, “3h”, “2d”, then the date. */
        fun age(date: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = appFormattingLocale()): String {
            val seconds = maxOf(Duration.between(date, now).toMillis() / 1_000.0, 0.0)
            return when {
                seconds < 60 -> localized(R.string.drawer_age_now)
                seconds < 3_600 -> {
                    val minutes = (seconds / 60).toInt()
                    localizedPlural(R.plurals.drawer_age_minutes, minutes, minutes)
                }
                seconds < 86_400 -> {
                    val hours = (seconds / 3_600).toInt()
                    localizedPlural(R.plurals.drawer_age_hours, hours, hours)
                }
                seconds < 604_800 -> {
                    val days = (seconds / 86_400).toInt()
                    localizedPlural(R.plurals.drawer_age_days, days, days)
                }
                else -> DateTimeFormatter.ofPattern("MMM d", locale).withZone(zone).format(date)
            }
        }
    }
}

/**
 * The server archived it: mirror `time.archived` until the next snapshot replaces it, read it, so it
 * leaves Catch Up and the unread count, and list it first under Archived.
 */
internal fun HomeFeature.archiveConfirmed(state: HomeFeature.State, sessionID: String): Reduced<HomeFeature.State, HomeFeature.Action> {
    val index = state.sessions.indexOfFirst { it.id == sessionID }
    if (index < 0) return Reduced(state)
    val session = state.sessions[index].copy(archivedMilliseconds = dependency(DateClient).now().toEpochMilli())
    val sessions = state.sessions.toMutableList().also { it[index] = session }
    val status = state.archiveStatus
    val archived = listOf(session) + status.archived.filter { it.id != sessionID }
    val next = state.copy(sessions = sessions, archiveStatus = status.copy(archived = archived))
        .markingReadLocally(session).clearingUnseenBaseline(sessionID)
    return Reduced(next, acknowledgeView(session, next.server))
}

val HomeFeature.State.archivedSessions: ArchivedSessionsFeature.State
    get() = ArchivedSessionsFeature.State(server = server, status = archiveStatus)

/**
 * The Archived page: the server's archived sessions (or its search's matches), minus any being
 * restored or deleted, or already back in the list.
 */
fun HomeFeature.State.archivedSessionRows(): List<ArchivedSessionsRow> {
    val status = archiveStatus
    val listed = HashSet<String>()
    for (session in visibleSessions) {
        listed.add(session.id)
    }
    val rows = mutableListOf<ArchivedSessionsRow>()
    for (session in status.archivedMatches ?: status.archived) {
        if (session.id in status.unarchivingIDs || session.id in listed || session.id in recentlyDeletedIDs) continue
        rows.add(
            ArchivedSessionsRow(
                id = session.id,
                title = session.title,
                project = LiNEBREAKProject.resolved(session, projects).name.ifEmpty { null },
                updatedAt = session.updatedAt,
            ),
        )
    }
    return rows
}

/**
 * An archived session joins the session list (still archived, so no list shows it) for the tap
 * that follows to open it, as a tapped session link does.
 */
internal fun HomeFeature.State.listingArchivedSession(sessionID: String): HomeFeature.State {
    if (sessions.any { it.id == sessionID }) return this
    val status = archiveStatus
    val session = (status.archivedMatches.orEmpty() + status.archived).firstOrNull { it.id == sessionID } ?: return this
    return copy(sessions = listOf(session) + sessions)
}
