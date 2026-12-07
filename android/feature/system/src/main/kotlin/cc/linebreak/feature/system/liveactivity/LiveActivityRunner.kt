package cc.linebreak.feature.system.liveactivity

import cc.linebreak.core.dependencies.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal object LiveActivity {
    /** A Live Update's state. */
    enum class State(val rawValue: String) {
        Pending("pending"), Active("active"), Stale("stale"), Ended("ended"), Dismissed("dismissed");

        /** False once it ended or the user dismissed it. */
        val isShowing: Boolean get() = this == Pending || this == Active || this == Stale
    }

    val staleInterval: Duration = 15.minutes
    val heartbeatInterval: Duration = 5.minutes

    fun describe(error: Throwable): String =
        (error as? LiveUpdateSystem.RequestError)?.reason ?: error::class.java.simpleName

    fun staleDate(): Instant = Instant.now().plusMillis(staleInterval.inWholeMilliseconds)
}

/**
 * Serializes Live Update requests and runs the 5-minute stale-date heartbeat while one is showing.
 */
class LiveActivityRunner(private val clock: Clock, private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private var heartbeat: Job? = null

    val isHeartbeating: Boolean get() = heartbeat != null

    suspend fun enqueue(step: suspend () -> Unit) = withContext(Dispatchers.Main.immediate) {
        mutex.withLock { step() }
    }

    fun startHeartbeat(refresh: suspend () -> Unit) {
        if (heartbeat != null) return
        heartbeat = scope.launch {
            while (isActive) {
                clock.sleep(LiveActivity.heartbeatInterval)
                if (!isActive) return@launch
                enqueue(refresh)
            }
        }
    }

    fun stopHeartbeat() {
        heartbeat?.cancel()
        heartbeat = null
    }
}
