package cc.linebreak.core.diagnostics

import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.dependency
import android.content.pm.ApplicationInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * The lab hooks; Android reads system properties, in debuggable builds only. Release builds
 * always answer null / false, so no lab hook can change a shipped app.
 *
 * Lab options are cached per process.
 */
object LabEnvironment {
    private const val PREFIX = "LINEBREAK_LAB_"
    private val cache = ConcurrentHashMap<String, String>()

    /** The variable's value, or null when unset, empty, or in a release build. */
    fun string(name: String): String? {
        if (!isDebuggable) return null
        val key = propertyKey(name)
        val value = cache.getOrPut(key) { readProperty(key) }
        return value.ifEmpty { null }
    }

    /** Whether the variable is "1". */
    fun flag(name: String): Boolean = string(name) == "1"

    /** `LINEBREAK_LAB_SERVER_URL` → `debug.linebreak.server_url`. */
    fun propertyKey(name: String): String = "debug.linebreak." + name.removePrefix(PREFIX).lowercase()

    private val isDebuggable: Boolean by lazy {
        try {
            (dependency(AppContext).applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        } catch (_: Exception) {
            false
        }
    }

    private fun readProperty(key: String): String = try {
        val process = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor()
        output
    } catch (_: Exception) {
        ""
    }
}
