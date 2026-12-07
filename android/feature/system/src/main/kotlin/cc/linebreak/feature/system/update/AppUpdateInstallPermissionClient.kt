package cc.linebreak.feature.system.update

import cc.linebreak.core.dependencies.DependencyKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Coordinates prompting the user to grant `REQUEST_INSTALL_PACKAGES` ("Install unknown apps")
 * from the active `MainActivity` while it is resumed.
 */
class AppUpdateInstallPermissionClient {
    private val lock = Any()
    private var requester: (suspend () -> Boolean)? = null

    fun register(requester: suspend () -> Boolean): () -> Unit {
        synchronized(lock) { this.requester = requester }
        return { synchronized(lock) { if (this.requester === requester) this.requester = null } }
    }

    suspend fun request(): Boolean {
        val current = synchronized(lock) { requester } ?: return false
        return withContext(Dispatchers.Main) { current() }
    }

    companion object Key : DependencyKey<AppUpdateInstallPermissionClient> {
        override val liveValue: AppUpdateInstallPermissionClient by lazy { AppUpdateInstallPermissionClient() }
        override val testValue: AppUpdateInstallPermissionClient get() = AppUpdateInstallPermissionClient()
    }
}
