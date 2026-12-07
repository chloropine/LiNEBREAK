package cc.linebreak.server.live

import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.retry.RequestIdempotency
import kotlinx.serialization.Serializable

@Serializable
private data class CreateProjectBody(val parentDirectory: String, val name: String)

internal suspend fun requestCreateProject(server: LiNEBREAKServer, parentDirectory: String, name: String): LiNEBREAKProject =
    request<DataPayload<ProjectPayload>>(
        "/api/project",
        method = "POST",
        body = encodedBody(CreateProjectBody(parentDirectory, name)),
        idempotency = RequestIdempotency.Unsafe,
        server = server,
    ).data.project()

internal suspend fun requestDeleteProject(
    server: LiNEBREAKServer,
    projectID: String,
    deleteFolder: Boolean,
    deleteSessions: Boolean,
) {
    val safeID = projectID.takeIf { it.isNotEmpty() && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' } }
        ?: throw statusError(404, null)
    perform(
        "/api/project/$safeID",
        query = listOf("deleteFolder" to deleteFolder.toString(), "deleteSessions" to deleteSessions.toString()),
        method = "DELETE",
        idempotency = RequestIdempotency.Unsafe,
        server = server,
    )
}
