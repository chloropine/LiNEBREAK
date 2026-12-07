package cc.linebreak.server

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HarnessInfo(
    val id: String,
    val name: String,
    val icon: String?,
    val status: HarnessStatus,
    val capabilities: List<String>,
)

@Serializable
enum class HarnessStatus {
    @SerialName("ready") Ready,
    @SerialName("auth_required") AuthRequired,
    @SerialName("unavailable") Unavailable,
}

/** Restore a saved preference when possible, then use the gateway's advertised order. */
fun LiNEBREAKServer.preferredHarness(registry: List<HarnessInfo>): LiNEBREAKServer {
    val selected = registry.firstOrNull { it.id == harnessID }
        ?: registry.firstOrNull { it.status == HarnessStatus.Ready }
        ?: registry.firstOrNull()
    return withHarness(selected).copy(needsHarnessSelection = selected == null)
}

/** Resolve an explicit selection by stable ID before any session read. */
fun LiNEBREAKServer.resolveHarness(registry: List<HarnessInfo>): LiNEBREAKServer {
    if (harnessID == null) return preferredHarness(registry)
    val selected = registry.firstOrNull { it.id == harnessID }
        ?: throw LiNEBREAKClientError(cc.linebreak.core.strings.localized(R.string.server_harness_missing, harnessID), 404)
    val issue = when (selected.status) {
        HarnessStatus.Ready -> null
        HarnessStatus.AuthRequired -> GatewayErrorTag.HarnessAuthRequired
        HarnessStatus.Unavailable -> GatewayErrorTag.HarnessUnavailable
    }
    if (issue != null) throw LiNEBREAKClientError(cc.linebreak.core.strings.localized(issue.messageResource), issue.status, tag = issue)
    return withHarness(selected)
}
