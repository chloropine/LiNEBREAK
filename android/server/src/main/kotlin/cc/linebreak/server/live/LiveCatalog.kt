package cc.linebreak.server.live

import cc.linebreak.core.strings.localized
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.R
import cc.linebreak.server.internal.list
import cc.linebreak.server.internal.obj
import cc.linebreak.server.internal.req
import cc.linebreak.server.internal.percentEncodePath
import cc.linebreak.server.model.LiNEBREAKAccount
import cc.linebreak.server.model.LiNEBREAKAgentMention
import cc.linebreak.server.model.LiNEBREAKAutocompleteAgent
import cc.linebreak.server.model.LiNEBREAKAutocompleteCommand
import cc.linebreak.server.model.LiNEBREAKAutocompleteFile
import cc.linebreak.server.model.LiNEBREAKAutocompleteMentions
import cc.linebreak.server.model.LiNEBREAKAutocompleteSkill
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKMCPServer
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKOAuthAttempt
import cc.linebreak.server.model.LiNEBREAKOAuthStatus
import cc.linebreak.server.model.LiNEBREAKServerCapabilities
import cc.linebreak.server.model.LiNEBREAKSkillMention
import cc.linebreak.server.retry.RequestIdempotency
import cc.linebreak.server.retry.RetryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import java.net.URI
import java.text.Collator
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

// Composer autocomplete.

internal suspend fun requestSkills(server: LiNEBREAKServer, directory: String?): List<LiNEBREAKAutocompleteSkill> =
    request<DataPayload<List<LiNEBREAKAutocompleteSkill>>>("/api/skill", query = locationQuery(directory), timeout = 20.seconds, server = server).data

internal suspend fun requestAgents(server: LiNEBREAKServer, directory: String?): List<LiNEBREAKAutocompleteAgent> =
    request<DataPayload<List<LiNEBREAKAutocompleteAgent>>>("/api/agent", query = locationQuery(directory), timeout = 20.seconds, server = server)
        .data.filter { !it.hidden && it.mode != "primary" }

internal suspend fun requestPrimaryAgents(server: LiNEBREAKServer, directory: String?): List<LiNEBREAKAutocompleteAgent> =
    LiNEBREAKAutocompleteAgent.choosable(
        request<DataPayload<List<LiNEBREAKAutocompleteAgent>>>("/api/agent", query = locationQuery(directory), timeout = 20.seconds, server = server).data,
    )

@Serializable private data class AgentBody(val agent: String)
@Serializable private data class ModelBody(val model: LiNEBREAKModelRef)

internal suspend fun requestSwitchAgent(server: LiNEBREAKServer, sessionID: String, agent: String) {
    perform(
        "/api/session/$sessionID/agent", method = "POST", body = encodedBody(AgentBody(agent)),
        idempotency = RequestIdempotency.Idempotent, server = server,
    )
}

internal suspend fun requestCommands(server: LiNEBREAKServer, directory: String?): List<LiNEBREAKAutocompleteCommand> =
    request<DataPayload<List<LiNEBREAKAutocompleteCommand>>>("/api/command", query = locationQuery(directory), timeout = 20.seconds, server = server).data

internal suspend fun requestFindFiles(server: LiNEBREAKServer, directory: String, query: String, limit: Int): List<LiNEBREAKAutocompleteFile> {
    val items = locationQuery(directory) + listOf("query" to query, "type" to "file", "limit" to limit.toString())
    val response = perform("/api/fs/find", query = items, timeout = 15.seconds, server = server)
    val entries = decoded(response.data) { it.obj().req("data") { d -> d.list(::decodeFindEntry) } }
    val base = directory.removeSuffix("/")
    return entries.map { path ->
        val relative = path.removePrefix("/")
        val absolute = if (path.startsWith("/")) path else "$base/$relative"
        LiNEBREAKAutocompleteFile(relativePath = relative, absolutePath = absolute, directory = directory)
    }
}

@Serializable
private data class CommandBody(
    val name: String,
    val text: String,
    val files: List<PromptBody.File>? = null,
    val agents: List<LiNEBREAKAgentMention>? = null,
    val skills: List<LiNEBREAKSkillMention>? = null,
    val delivery: String? = null,
)

internal suspend fun requestSendCommand(
    server: LiNEBREAKServer,
    sessionID: String,
    name: String,
    text: String,
    mentions: LiNEBREAKAutocompleteMentions,
    delivery: LiNEBREAKDelivery,
) {
    val mentionFiles = mentions.files.map { PromptBody.File(it.uri, it.name, it.description, it.mention) }
    val body = encodedBody(
        CommandBody(
            name = name,
            text = text,
            files = mentionFiles.ifEmpty { null },
            agents = mentions.agents.ifEmpty { null },
            skills = mentions.skills.ifEmpty { null },
            delivery = delivery.rawValue,
        ),
        "command",
    )
    perform(
        "/api/session/$sessionID/command", method = "POST", body = body, timeout = 30.seconds,
        idempotency = RequestIdempotency.Unsafe, retry = RetryPolicy.send, server = server,
    )
}

internal suspend fun requestModelCatalog(server: LiNEBREAKServer, directory: String?): LiNEBREAKModelCatalog {
    // Catalogs are directory-sensitive and large: share decoded results between features.
    val key = "${server.scopeKey}|${directory ?: ""}"
    LiNEBREAKReadCache.shared.modelCatalog(key)?.let { return it }
    // V2 ignores a bare `directory`; one catalog per opened session keeps the location set bounded.
    val query = locationQuery(directory)
    val catalog = coroutineScope {
        // Older V2 servers do not expose the default-model route; keep the catalog usable there.
        val defaultPayload = async {
            try {
                request<DataPayload<ModelInfoPayload?>>("/api/model/default", query = query, timeout = LOCATION_BOOT_TIMEOUT, server = server)
            } catch (_: LiNEBREAKClientError) { null }
        }
        val payload = request<DataPayload<List<ModelInfoPayload>>>("/api/model", query = query, timeout = LOCATION_BOOT_TIMEOUT, server = server)
        val models = payload.data.filter { it.enabled && it.status == "active" }.map { it.model }
        LiNEBREAKModelCatalog(models, defaultPayload.await()?.data?.model)
    }
    LiNEBREAKReadCache.shared.storeModelCatalog(catalog, key)
    return catalog
}

internal suspend fun requestSwitchModel(server: LiNEBREAKServer, sessionID: String, model: LiNEBREAKModelRef) {
    perform(
        "/api/session/$sessionID/model", method = "POST", body = encodedBody(ModelBody(model)),
        idempotency = RequestIdempotency.Idempotent, server = server,
    )
}

// Capabilities.

internal fun pathComponent(value: String): String = percentEncodePath(value, keepSlash = false)

@Serializable private data class MethodBody(val methodID: String)
@Serializable private data class CodeBody(val code: String)

/** Starts the integration's first OAuth method (`GET /api/integration/{id}`, then `POST …/connect/oauth`). */
internal suspend fun requestStartIntegrationOAuth(server: LiNEBREAKServer, integrationID: String): LiNEBREAKOAuthAttempt {
    val id = pathComponent(integrationID)
    val info = request<DataPayload<IntegrationMethodsPayload>>("/api/integration/$id", timeout = 20.seconds, server = server)
    val methodID = info.data.methods.firstOrNull { it.type == "oauth" }?.id
        ?: throw LiNEBREAKClientError(localized(R.string.server_error_integration_no_sign_in))
    val payload = request<DataPayload<OAuthAttemptPayload>>(
        "/api/integration/$id/connect/oauth",
        method = "POST",
        body = encodedBody(MethodBody(methodID)),
        timeout = 30.seconds,
        idempotency = RequestIdempotency.Unsafe,
        server = server,
    )
    val url = runCatching { URI(payload.data.url) }.getOrNull()
    if (url == null || (url.scheme != "https" && url.scheme != "http")) throw LiNEBREAKClientError(localized(R.string.server_error_sign_in_url_invalid))
    return LiNEBREAKOAuthAttempt(
        attemptID = payload.data.attemptID,
        url = url,
        instructions = payload.data.instructions,
        mode = LiNEBREAKOAuthAttempt.Mode.entries.firstOrNull { it.rawValue == payload.data.mode } ?: LiNEBREAKOAuthAttempt.Mode.Auto,
    )
}

internal suspend fun requestIntegrationOAuthStatus(server: LiNEBREAKServer, integrationID: String, attemptID: String): LiNEBREAKOAuthStatus {
    val payload = request<DataPayload<OAuthStatusPayload>>(
        "/api/integration/${pathComponent(integrationID)}/connect/oauth/${pathComponent(attemptID)}",
        timeout = 15.seconds,
        server = server,
    )
    return when (payload.data.status) {
        "complete" -> LiNEBREAKOAuthStatus.Complete
        "expired" -> LiNEBREAKOAuthStatus.Expired
        "failed" -> LiNEBREAKOAuthStatus.Failed(payload.data.message ?: "")
        else -> LiNEBREAKOAuthStatus.Pending
    }
}

internal suspend fun requestCompleteIntegrationOAuth(server: LiNEBREAKServer, integrationID: String, attemptID: String, code: String) {
    perform(
        "/api/integration/${pathComponent(integrationID)}/connect/oauth/${pathComponent(attemptID)}/complete",
        method = "POST",
        body = encodedBody(CodeBody(code)),
        timeout = 30.seconds,
        idempotency = RequestIdempotency.Unsafe,
        server = server,
    )
}

internal suspend fun requestCancelIntegrationOAuth(server: LiNEBREAKServer, integrationID: String, attemptID: String) {
    perform(
        "/api/integration/${pathComponent(integrationID)}/connect/oauth/${pathComponent(attemptID)}",
        method = "DELETE",
        timeout = 15.seconds,
        server = server,
    )
}

internal fun MCPServerPayload.server(): LiNEBREAKMCPServer {
    val error = status.error ?: ""
    val mapped = when (status.status) {
        "connected" -> LiNEBREAKMCPServer.Status.Connected
        "pending" -> LiNEBREAKMCPServer.Status.Pending
        "disabled" -> LiNEBREAKMCPServer.Status.Disabled
        "failed" -> LiNEBREAKMCPServer.Status.Failed(error)
        "needs_auth" -> LiNEBREAKMCPServer.Status.NeedsAuth(error)
        else -> LiNEBREAKMCPServer.Status.Unknown(status.status)
    }
    return LiNEBREAKMCPServer(name, mapped, integrationID)
}

internal fun IntegrationPayload.accounts(): List<LiNEBREAKAccount> = connections.mapNotNull { connection ->
    when (connection.type) {
        "credential" -> {
            val method = connection.method?.let(LiNEBREAKAccount.Method::of) ?: return@mapNotNull null
            LiNEBREAKAccount(id, name, connection.label ?: "", method)
        }
        "env" -> LiNEBREAKAccount(id, name, connection.name ?: "", LiNEBREAKAccount.Method.Environment)
        else -> null
    }
}

/** Finder-like name order (`localizedStandardCompare`). */
internal fun standardCollator(): Collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.SECONDARY }

/** No `location`: the server answers for its own working directory, so this never fans out. */
internal suspend fun requestServerCapabilities(server: LiNEBREAKServer): LiNEBREAKServerCapabilities {
    try {
        return coroutineScope {
            // Failures are values until awaited in order.
            val mcp = async { capturedRequest<LocatedPayload<List<MCPServerPayload>>>("/api/mcp", timeout = 20.seconds, server = server) }
            val skills = async { capturedRequest<LocatedPayload<List<LiNEBREAKAutocompleteSkill>>>("/api/skill", timeout = 20.seconds, server = server) }
            val integrations = async { capturedRequest<LocatedPayload<List<IntegrationPayload>>>("/api/integration", timeout = 20.seconds, server = server) }
            val mcpPayload = mcp.await().getOrThrow()
            val skillPayload = skills.await().getOrThrow()
            val integrationPayload = integrations.await().getOrThrow()
            LiNEBREAKServerCapabilities(
                location = mcpPayload.location?.directory,
                mcpServers = mcpPayload.data.map { it.server() },
                skills = standardCollator().let { collator ->
                    skillPayload.data.sortedWith { a, b -> naturalCompare(a.name, b.name, collator) }
                },
                accounts = integrationPayload.data.flatMap { it.accounts() },
                integrations = integrationPayload.data.associate { it.id to it.name },
            )
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: LiNEBREAKClientError) {
        throw error
    } catch (error: Exception) {
        throw LiNEBREAKClientError(error.message ?: localized(R.string.server_error_load_server_details))
    }
}

/** `POST /api/experimental/mcp/{server}/connect` or `/disconnect`. */
internal suspend fun requestSetMCPConnected(server: LiNEBREAKServer, name: String, connected: Boolean) {
    perform(
        "/api/experimental/mcp/${pathComponent(name)}/${if (connected) "connect" else "disconnect"}",
        method = "POST",
        timeout = 30.seconds,
        idempotency = mcpConnectionIdempotency(connected),
        server = server,
    )
}

/**
 * Connect stops then starts the MCP server, so a repeat restarts it again: retried only when
 * provably unsent. Disconnect sets it Off the same either way.
 */
internal fun mcpConnectionIdempotency(connected: Boolean): RequestIdempotency =
    if (connected) RequestIdempotency.Unsafe else RequestIdempotency.Idempotent
