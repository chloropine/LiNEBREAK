package cc.linebreak.feature.drawer

import cc.linebreak.core.diagnostics.ProblemReportBuilder
import cc.linebreak.core.diagnostics.ProblemReportContext
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.session.isDraft

/** Where the app is, for a report. Tagged with the session ID and server persistence ID: never server addresses or message text. */
internal val State.problemReportContext: ProblemReportContext
    get() {
        val detail = topDetail
        val session = detail?.session
        val screen = when {
            catchUp != null -> "Catch Up"
            detail != null -> if (detail.isDraft) "New session" else if (subagentStack.isNotEmpty() || session?.parentID != null) "Subagent session" else "Session"
            else -> "Home"
        }
        val connection = when (connectionStatus) {
            HomeConnectionFeature.State.ConnectionStatus.connected -> "Connected"
            HomeConnectionFeature.State.ConnectionStatus.reconnecting -> "Reconnecting"
            HomeConnectionFeature.State.ConnectionStatus.disconnected -> connectionErrorMessage?.let { "Offline: $it" } ?: "Offline"
        }
        return ProblemReportContext(
            sessionID = session?.id,
            serverID = ProblemReportBuilder.serverKey(server.persistenceID),
            screen = screen,
            project = session?.let { s -> projects.firstOrNull { it.id == s.projectID }?.name },
            connection = connection,
        )
    }
