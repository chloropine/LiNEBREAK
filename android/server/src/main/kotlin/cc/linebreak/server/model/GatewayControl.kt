package cc.linebreak.server.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class LiNEBREAKGatewayControl(val managedService: Boolean)

@Serializable
data class LiNEBREAKGatewayConfig(
    val path: String,
    val text: String,
    val revision: String,
    val restartRequired: Boolean,
)

@Serializable
enum class LiNEBREAKServiceAction {
    @SerialName("reload") Reload,
    @SerialName("restart") Restart,
    @SerialName("stop") Stop,
}

@Serializable
data class LiNEBREAKServiceResult(val pid: Long)
