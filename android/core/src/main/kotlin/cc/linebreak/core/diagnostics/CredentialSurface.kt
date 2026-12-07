package cc.linebreak.core.diagnostics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.concurrent.atomic.AtomicInteger

/**
 * What's on screen that screenshots must skip. `sheets` skip every screenshot; `screens` skip only
 * problem reports.
 */
object CredentialSurface {
    enum class Kind { sheets, screens }

    private val sheets = AtomicInteger(0)
    private val screens = AtomicInteger(0)

    /** What problem reports skip on: every marked surface. */
    val visible: Int get() = sheets.get() + screens.get()

    fun appeared(kind: Kind = Kind.screens) {
        counter(kind).incrementAndGet()
    }

    fun disappeared(kind: Kind = Kind.screens) {
        counter(kind).updateAndGet { maxOf(0, it - 1) }
    }

    private fun counter(kind: Kind) = when (kind) {
        Kind.sheets -> sheets
        Kind.screens -> screens
    }
}

/** Keeps the screen composing this out of problem report screenshots while it's composed. */
@Composable
fun HidesFromProblemReports() = CredentialMark(CredentialSurface.Kind.screens)

/** Keeps this credential view out of every screenshot, including diagnostic reports. */
@Composable
fun HidesFromScreenshots() = CredentialMark(CredentialSurface.Kind.sheets)

/** Keeps every screenshot out while [shown] (an alert with no lifecycle of its own). */
@Composable
fun HidesFromScreenshots(shown: Boolean) {
    if (shown) HidesFromScreenshots()
}

@Composable
private fun CredentialMark(kind: CredentialSurface.Kind) {
    DisposableEffect(kind) {
        CredentialSurface.appeared(kind)
        onDispose { CredentialSurface.disappeared(kind) }
    }
}
