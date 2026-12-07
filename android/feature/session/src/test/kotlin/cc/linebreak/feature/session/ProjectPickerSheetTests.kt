package cc.linebreak.feature.session

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.ComposeMaterial3Flags
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.core.ui.LiNEBREAKAppTheme
import cc.linebreak.feature.composer.LiNEBREAKSheetHost
import cc.linebreak.server.model.LiNEBREAKProject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * Opening [ProjectPickerSheet] while the IME is visible and immediately dismissing the IME used to
 * remove the legacy `PartiallyExpanded` anchor mid-open and throw
 * `AnchoredDraggableUninitializedException` under Material3 1.5.0 (`b/477038695`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w384dp-h832dp-440dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProjectPickerSheetTests {
    @get:Rule val isolation = TestIsolationRule()

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun openingWithImeUpAndCollapsingImeSurvivesStrictOffsetCheck() {
        val previousStrictCheck = ComposeMaterial3Flags.isAnchoredDraggableComponentsStrictOffsetCheckEnabled
        ComposeMaterial3Flags.isAnchoredDraggableComponentsStrictOffsetCheckEnabled = true

        val projects = listOf(
            LiNEBREAKProject(id = "p1", name = "LiNEBREAK", directory = "/home/alex/projects/LiNEBREAK"),
            LiNEBREAKProject(id = "p2", name = "spice", directory = "/home/alex/projects/spice"),
        )
        var showPicker by mutableStateOf(false)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        activity.setContentView(view)

        try {
            view.setContent {
                LiNEBREAKAppTheme {
                    LiNEBREAKSheetHost {
                        if (showPicker) {
                            ProjectPickerSheet(
                                projects = projects,
                                draftProject = projects.first(),
                                projectFilter = "",
                                onProjectFilterChange = {},
                                onProjectPicked = {},
                                onCancel = { showPicker = false },
                                folderBrowser = null,
                            )
                        }
                    }
                }
            }
            pump()

            // Raise the IME before opening the short picker (mirrors tapping the folded project
            // row while the composer's keyboard is open).
            dispatchIme(activity.window.decorView, heightPx = 900)
            pump()

            showPicker = true
            Snapshot.sendApplyNotifications()
            // Step across frames while the sheet opens, then collapse IME mid-animation.
            repeat(3) { stepAndDraw(view, stepMs = 16) }
            dispatchIme(activity.window.decorView, heightPx = 0)
            pump(view)

            // Also survive raising and hiding the IME again while the picker stays open.
            dispatchIme(activity.window.decorView, heightPx = 900)
            pump(view)
            dispatchIme(activity.window.decorView, heightPx = 0)
            pump(view)

            val laidOutTexts = collectLaidOutTexts(view)
            assertTrue("Expected laid-out ComposeView, got ${view.width}x${view.height}", view.width > 0 && view.height > 0)
            assertTrue("Expected laid-out project rows after IME transitions, saw: $laidOutTexts", "LiNEBREAK" in laidOutTexts && "spice" in laidOutTexts)
        } finally {
            ComposeMaterial3Flags.isAnchoredDraggableComponentsStrictOffsetCheckEnabled = previousStrictCheck
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun dispatchIme(root: View, heightPx: Int) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, heightPx))
            .setVisible(WindowInsetsCompat.Type.ime(), heightPx > 0)
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, insets)
    }

    private fun pump(view: ComposeView? = null) {
        repeat(35) { stepAndDraw(view, stepMs = 16) }
    }

    private fun stepAndDraw(view: ComposeView?, stepMs: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
        if (view != null && view.width > 0 && view.height > 0) {
            if (view.isLayoutRequested) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY),
                )
                view.layout(view.left, view.top, view.right, view.bottom)
            }
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            bitmap.recycle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun collectLaidOutTexts(view: ComposeView): Set<String> {
        val root = findRoot(view) ?: return emptySet()
        val found = linkedSetOf<String>()
        fun walk(node: SemanticsNode) {
            if (node.boundsInRoot.height > 0f) {
                node.config.getOrNull(SemanticsProperties.Text)?.forEach { found += it.text }
            }
            node.children.forEach(::walk)
        }
        walk(root.semanticsOwner.unmergedRootSemanticsNode)
        return found
    }

    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findRoot(view.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }
}
