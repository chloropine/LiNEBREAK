package cc.linebreak.server.model

import kotlinx.serialization.Serializable

/** Gateway update status returned by `GET /api/update`. */
@Serializable
data class LiNEBREAKGatewayUpdateStatus(
    val current: String,
    val latest: String,
    val updateAvailable: Boolean,
    val canSelfUpdate: Boolean = false,
    val restartMode: String = "unsupported",
    val inProgress: Boolean = false,
    val activeSessions: Int = 0,
    val notes: String? = null,
)

/** Gateway update result returned by `POST /api/update`. */
@Serializable
data class LiNEBREAKGatewayUpdateResult(
    val updated: Boolean,
    val from: String,
    val to: String,
    val restarting: Boolean,
    val restartMode: String = "unsupported",
    val pid: Long = 0L,
)

/** Identity returned by `GET /api/info`, used to confirm a gateway restarted onto the new version. */
@Serializable
data class LiNEBREAKServerInfo(
    val version: String,
    val pid: Long,
)
