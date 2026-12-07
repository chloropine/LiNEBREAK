package cc.linebreak.feature.system.liveactivity

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import java.util.UUID

/**
 * Carries Live Update button taps from the notification's broadcast (in the app's process) to
 * whichever part of the app is listening.
 */
class LiveActivityCommands<Command : Any>(private val endActivities: suspend () -> Unit = {}) {
    private val lock = Any()
    private val listeners = HashMap<UUID, (Command) -> Unit>()

    /** False when nothing is listening. */
    fun send(command: Command): Boolean {
        val current = synchronized(lock) { listeners.values.toList() }
        for (listener in current) listener(command)
        return current.isNotEmpty()
    }

    /**
     * A button tap: it reaches the listener, or, with nothing to reach (the app was relaunched
     * or left Home), the Live Update it came from is ended.
     */
    suspend fun perform(command: Command) {
        if (send(command)) return
        endActivities()
    }

    /** Each caller gets its own stream; every live stream receives every command. */
    fun stream(): Flow<Command> = callbackFlow {
        val id = UUID.randomUUID()
        synchronized(lock) { listeners[id] = { trySend(it) } }
        awaitClose { synchronized(lock) { listeners.remove(id) } }
    }.buffer(8, BufferOverflow.DROP_OLDEST)

    companion object {
        val dictation = LiveActivityCommands<DictationCommand>(endActivities = { LiveDictationActivity.endAllFromCommand() })
    }
}
