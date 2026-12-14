package cc.linebreak.server.live

import cc.linebreak.core.strings.localized
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKPairingLink
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.R
import cc.linebreak.server.ServerLinkStore
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateResult
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateStatus
import cc.linebreak.server.model.LiNEBREAKGatewayConfig
import cc.linebreak.server.model.LiNEBREAKGatewayControl
import cc.linebreak.server.model.LiNEBREAKServerInfo
import cc.linebreak.server.model.LiNEBREAKServiceAction
import cc.linebreak.server.model.LiNEBREAKServiceResult
import cc.linebreak.server.retry.RequestIdempotency
import cc.linebreak.server.retry.RetryPolicy
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

/**
 * Whether this address answers as this server. Probes race every address and the first verified
 * one wins; retrying a dead address would hold that choice up, so a probe is sent once. A
 * redirect (a captive portal), a page that isn't the V2 info, or a 401 (another server, or a
 * password that no longer works) doesn't count. With a password, the answer itself proves the
 * server holds it; without one, an address on someone else's network could be any
 * server, so its own address list must include one of ours.
 */
internal suspend fun requestHealth(server: LiNEBREAKServer) {
    val info = request<ServerInfoPayload>(
        "/api/info", timeout = ServerLinkStore.probeTimeout, retry = RetryPolicy.once,
        followsRedirects = false, isConnectionProbe = true, server = server,
    )
    if (!info.identifies(server)) throw LiNEBREAKClientError("A different LiNEBREAK server answered at this address.")
}

internal suspend fun requestServerInfo(server: LiNEBREAKServer): LiNEBREAKServerInfo {
    val info = request<ServerInfoPayload>(
        "/api/info", timeout = ServerLinkStore.probeTimeout, retry = RetryPolicy.once,
        followsRedirects = false, isConnectionProbe = true, server = server,
    )
    if (!info.identifies(server)) throw LiNEBREAKClientError("A different LiNEBREAK server answered at this address.")
    return LiNEBREAKServerInfo(version = info.version, pid = info.pid.toLong())
}

@Serializable
private data class ApplyGatewayUpdateBody(
    val allowActiveSessions: Boolean,
)

internal suspend fun requestGatewayUpdateStatus(
    server: LiNEBREAKServer,
    refresh: Boolean,
): LiNEBREAKGatewayUpdateStatus = request(
    "/api/update",
    query = if (refresh) listOf("refresh" to "true") else emptyList(),
    timeout = 15.seconds,
    retry = RetryPolicy.once,
    server = server,
)

internal suspend fun requestApplyGatewayUpdate(
    server: LiNEBREAKServer,
    allowActiveSessions: Boolean,
): LiNEBREAKGatewayUpdateResult = request(
    "/api/update",
    method = "POST",
    body = encodedBody(ApplyGatewayUpdateBody(allowActiveSessions), "gateway update"),
    timeout = 90.seconds,
    idempotency = RequestIdempotency.Unsafe,
    retry = RetryPolicy.once,
    server = server,
)

internal suspend fun requestGatewayControl(server: LiNEBREAKServer): LiNEBREAKGatewayControl =
    request("/api/control", retry = RetryPolicy.once, followsRedirects = false, server = server)

internal suspend fun requestGatewayConfig(server: LiNEBREAKServer): LiNEBREAKGatewayConfig =
    request("/api/control/config", retry = RetryPolicy.once, followsRedirects = false, server = server)

@Serializable
private data class EditGatewayConfigBody(val text: String, val revision: String)

internal suspend fun requestSaveGatewayConfig(
    server: LiNEBREAKServer,
    text: String,
    revision: String,
): LiNEBREAKGatewayConfig = request(
    "/api/control/config",
    method = "PUT",
    body = encodedBody(EditGatewayConfigBody(text, revision), "gateway config"),
    idempotency = RequestIdempotency.Unsafe,
    retry = RetryPolicy.once,
    followsRedirects = false,
    server = server,
)

@Serializable
private data class ControlGatewayServiceBody(val action: LiNEBREAKServiceAction)

internal suspend fun requestControlGatewayService(
    server: LiNEBREAKServer,
    action: LiNEBREAKServiceAction,
): LiNEBREAKServiceResult = request(
    "/api/control",
    method = "POST",
    body = encodedBody(ControlGatewayServiceBody(action), "gateway service control"),
    idempotency = RequestIdempotency.Unsafe,
    retry = RetryPolicy.once,
    followsRedirects = false,
    server = server,
)

internal suspend fun requestRedeemPairing(link: LiNEBREAKPairingLink): LiNEBREAKServer {
    // Which address the phone can reach depends on its network, so every listed one is
    // tried at once. The code is single-use: at most one redemption succeeds.
    val candidates = link.redeemOrigins
    val outcome: Result<LiNEBREAKServer> = coroutineScope {
        val results = Channel<Result<LiNEBREAKServer>>(Channel.UNLIMITED)
        for (origin in candidates) {
            launch {
                // The connect route is unauthenticated; the single-use code is the credential.
                val anonymous = LiNEBREAKServer(url = origin, username = "", password = "")
                val result = try {
                    // The server spends the code as the request arrives, so giving up early leaves
                    // only a used code. A GET, but it spends the code: never sent twice, never redirected.
                    val response = perform(
                        "/auth/connect/${link.code}", timeout = 15.seconds, idempotency = RequestIdempotency.Unsafe,
                        retry = RetryPolicy.once, followsRedirects = false, isConnectionProbe = true, server = anonymous,
                    )
                    val session = decoded(response.data, decode = PairingSessionPayload::decode)
                    Result.success(LiNEBREAKServer(url = origin, username = session.username, password = session.token, paired = true, name = link.name ?: session.deviceName))
                } catch (error: LiNEBREAKClientError) {
                    Result.failure(error)
                }
                results.send(result)
            }
        }
        val failures = mutableListOf<LiNEBREAKClientError>()
        repeat(candidates.size) {
            val result = results.receive()
            if (result.isSuccess) {
                coroutineContext.cancelChildren()
                return@coroutineScope result
            }
            failures += result.exceptionOrNull() as LiNEBREAKClientError
        }
        Result.failure(pairingFailure(failures))
    }
    val server = outcome.getOrElse { throw it }
    // Other reachable addresses (LAN, tailnet) let the phone reconnect when it changes
    // networks. The server's own list is optional: an older server without it still pairs.
    val reported = try { request<InfoPayload>("/api/info", server = server).urls ?: emptyList() } catch (_: LiNEBREAKClientError) { emptyList() }
    // The code's own addresses are preferred: one `linebreak pair --url` named is used whenever
    // it answers, even when the tunnel the server also reports answers sooner.
    val preferred = usableAddresses(candidates)
    val alternates = usableAddresses(candidates + reported).filter { it != server.url }
    return server.copy(alternateURLs = alternates, preferredURLs = preferred)
}

/** Addresses without a trailing slash, loopback or anything that isn't an HTTP(S) address, deduplicated. */
private fun usableAddresses(addresses: List<String>): List<String> {
    val seen = hashSetOf<String>()
    val usable = mutableListOf<String>()
    for (address in addresses) {
        val trimmed = address.trim('/')
        if (LiNEBREAKServer.isLoopback(trimmed)) continue
        if (LiNEBREAKServer(url = trimmed, username = "", password = "").endpoint("/") == null) continue
        if (seen.add(trimmed)) usable += trimmed
    }
    return usable
}

/** The most telling reason no address redeemed the code: a server that answered beats one that couldn't be reached. */
private fun pairingFailure(failures: List<LiNEBREAKClientError>): LiNEBREAKClientError {
    val details = failures.flatMap { it.connectionFailures }
    failures.firstOrNull { it.message == localized(R.string.server_error_pairing_username) }?.let { return it }
    if (failures.any { it.statusCode == 401 }) {
        return LiNEBREAKClientError(
            localized(R.string.server_error_pairing_expired),
            statusCode = 401, connectionFailures = details,
        )
    }
    if (failures.any { it.statusCode == 404 }) {
        return LiNEBREAKClientError(
            localized(R.string.server_error_pairing_unsupported),
            statusCode = 404, connectionFailures = details,
        )
    }
    val failure = failures.lastOrNull() ?: LiNEBREAKClientError(LiNEBREAKClientError.UNREACHABLE_MESSAGE)
    return failure.copy(connectionFailures = details)
}

@Serializable
private data class PushRegisterBody(
    val callbackURL: String,
    val expiresAt: Long,
    val publicKey: String,
    val platform: String,
    val name: String,
    val settings: Settings,
) {
    @Serializable
    data class Settings(val default: String)
}

@Serializable
private data class PushRegisterReply(val data: Data) {
    @Serializable
    data class Data(val publicKey: String)
}

internal suspend fun requestRegisterPushDevice(
    server: LiNEBREAKServer,
    deviceID: String,
    callbackURL: String,
    expiresAt: Long,
    publicKey: String,
    name: String,
    level: String,
): String {
    val reply = request<PushRegisterReply>(
        "/api/experimental/push/device/$deviceID",
        method = "PUT",
        body = encodedBody(PushRegisterBody(callbackURL, expiresAt, publicKey, "android", name, PushRegisterBody.Settings(level))),
        timeout = 3.seconds,
        retry = RetryPolicy.once,
        followsRedirects = false,
        server = server,
    )
    return reply.data.publicKey
}

internal suspend fun requestRemovePushDevice(server: LiNEBREAKServer, deviceID: String) {
    perform(
        "/api/experimental/push/device/$deviceID",
        method = "DELETE",
        timeout = 3.seconds,
        retry = RetryPolicy.once,
        followsRedirects = false,
        server = server,
    )
}

internal suspend fun requestOffersPush(server: LiNEBREAKServer): Boolean = try {
    perform("/api/experimental/push", timeout = 3.seconds, retry = RetryPolicy.once, followsRedirects = false, server = server)
    true
} catch (error: LiNEBREAKClientError) {
    if (error.statusCode != 404) throw error
    false
}

@Serializable
private data class PushBell(val level: String)

@Serializable
private data class PushInfoReply(val data: Data) {
    @Serializable
    data class Data(val devices: List<Device>)

    @Serializable
    data class Device(val id: String, val sessions: Map<String, PushBell>)
}

internal suspend fun requestMutedPushSessions(server: LiNEBREAKServer, deviceID: String): Set<String>? {
    val reply = request<PushInfoReply>("/api/experimental/push", timeout = 3.seconds, retry = RetryPolicy.once, followsRedirects = false, server = server)
    val device = reply.data.devices.firstOrNull { it.id == deviceID } ?: return null
    return device.sessions.filterValues { it.level == "none" }.keys
}

internal suspend fun requestSetPushSessionMuted(server: LiNEBREAKServer, deviceID: String, sessionID: String, muted: Boolean) {
    perform(
        "/api/experimental/push/device/$deviceID/session/$sessionID",
        method = if (muted) "PUT" else "DELETE",
        body = if (muted) encodedBody(PushBell("none")) else null,
        timeout = 3.seconds,
        retry = RetryPolicy.once,
        followsRedirects = false,
        server = server,
    )
}
