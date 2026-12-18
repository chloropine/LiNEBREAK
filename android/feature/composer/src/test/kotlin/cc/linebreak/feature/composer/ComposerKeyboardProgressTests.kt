package cc.linebreak.feature.composer

import cc.linebreak.core.ui.LiNEBREAKAppTheme
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Point
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.Magnifier
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * Android-only: after an app-controlled IME animation, Compose can keep `imeAnimationSource` at the
 * keys' old height while the keys and the target are down; that must not read as an animation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerKeyboardProgressTests {
    private fun keyboard(source: Int, target: Int, ime: Int, excluded: Boolean = false) = ComposerKeyboardProgress(
        density = mutableStateOf(Density(1f)),
        isActive = mutableStateOf(true),
        excluded = mutableStateOf(excluded),
        ime = WindowInsets(bottom = ime),
        source = WindowInsets(bottom = source),
        target = WindowInsets(bottom = target),
        navigation = WindowInsets(bottom = 0),
    )

    @Test fun keysRestingOnTheirTargetAreNotAnimatingWhateverTheSourceSays() {
        val gaveBack = keyboard(source = 900, target = 0, ime = 0)
        assertFalse(gaveBack.isAnimating)
        assertEquals(0f, gaveBack.progress)
        assertFalse(keyboard(source = 0, target = 900, ime = 900).isAnimating)
    }

    @Test fun keysOnTheirWayAreAnimating() {
        assertTrue(keyboard(source = 0, target = 900, ime = 0).isAnimating)
        assertTrue(keyboard(source = 0, target = 900, ime = 300).isAnimating)
        assertTrue(keyboard(source = 900, target = 0, ime = 600).isAnimating)
        assertFalse(keyboard(source = 0, target = 900, ime = 300, excluded = true).isAnimating)
    }

    /**
     * A tap on them reaches the field laid out under them in another branch (the composer's input
     * slot), and they still draw.
     */
    @Test fun shutControlsLetTheFieldUnderThemTakeTheTap() {
        for (passes in listOf(true, false)) {
            var fieldTaps = 0
            var chipTaps = 0
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
            val view = ComposeView(activity)
            activity.setContentView(view)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    Box(Modifier.size(200.dp, 50.dp)) {
                        // The field, then the controls' row over it, as the composer's layout has them.
                        Box(Modifier.offset(x = 50.dp).size(150.dp, 50.dp).clickable { fieldTaps++ })
                        Row(Modifier.fillMaxWidth()) {
                            Spacer(Modifier.size(50.dp))
                            Box(if (passes) Modifier.passesTouchesThrough() else Modifier) {
                                Box(Modifier.size(80.dp, 50.dp).background(Color.Red).clickable { chipTaps++ })
                            }
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            tap(view, x = 90f, y = 25f)
            assertEquals("passes=$passes: the field's taps", if (passes) 1 else 0, fieldTaps)
            assertEquals("passes=$passes: the controls' taps", if (passes) 0 else 1, chipTaps)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            assertEquals("passes=$passes: the controls draw in place", android.graphics.Color.RED, bitmap.getPixel(90, 25))
        }
    }

    // Robolectric has no surface for the magnifier's PixelCopy during handle drags.
    @Implements(Magnifier::class)
    class NoMagnifier {
        @Implementation
        fun show(x: Float, y: Float, centerX: Float, centerY: Float) = Unit
    }

    @Test
    // Keep the popup's manually driven frame clock isolated from the API 35 keyboard tests.
    @Config(sdk = [34], shadows = [NoMagnifier::class])
    fun caretHandleHidesAfterTwoIdleSecondsAndReturnsOnTap() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            LiNEBREAKAppTheme {
                ComposerTextInput(
                    text = "Move the caret here", onTextChange = {}, isFocused = true,
                    onFocusedChange = {}, expanded = true, onImagePaste = {},
                )
            }
        }
        val main = shadowOf(Looper.getMainLooper())
        fun advance(millis: Long) {
            val until = SystemClock.uptimeMillis() + millis
            while (SystemClock.uptimeMillis() < until) {
                Snapshot.sendApplyNotifications()
                main.idleFor(Duration.ofMillis(minOf(16L, until - SystemClock.uptimeMillis())))
            }
        }
        advance(100)
        controller.windowFocusChanged(true)
        advance(100)
        val originalWindows = WindowInspector.getGlobalWindowViews().toSet()
        fun popups() = WindowInspector.getGlobalWindowViews() - originalWindows

        tap(view, 30f, 15f)
        advance(1_500)
        assertEquals(1, popups().size)
        tap(view, 30f, 15f)
        advance(1_900)
        assertEquals(1, popups().size)
        advance(200)
        assertTrue(popups().isEmpty())
        tap(view, 30f, 15f)
        advance(100)
        val handle = popups().single()
        val down = SystemClock.uptimeMillis()
        touch(handle, down, MotionEvent.ACTION_DOWN, 20f, 20f)
        advance(2_100)
        assertTrue("Holding the handle", handle.isAttachedToWindow)
        touch(handle, down, MotionEvent.ACTION_MOVE, 60f, 20f)
        advance(2_100)
        assertTrue("Pausing during a drag", handle.isAttachedToWindow)
        touch(handle, down, MotionEvent.ACTION_UP, 60f, 20f)
        advance(1_900)
        assertTrue("Just released", handle.isAttachedToWindow)
        advance(200)
        assertFalse(handle.isAttachedToWindow)
        view.disposeComposition()
    }

    @Test fun twoFieldsSurviveTheWindowGainingControlOfTheKeys() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        var shows = 0
        val keys = object : SoftwareKeyboardController {
            override fun show() { shows++ }
            override fun hide() {}
        }
        view.setContent {
            LiNEBREAKAppTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keys) {
                    Column {
                        ComposerTextInput(text = "", onTextChange = {}, isFocused = true, onFocusedChange = {}, expanded = false, onImagePaste = {})
                        ComposerTextInput(text = "", onTextChange = {}, isFocused = false, onFocusedChange = {}, expanded = false, onImagePaste = {})
                    }
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val controller = view.windowInsetsController!!
        val listeners = controller.javaClass.getDeclaredField("mControllableInsetsChangedListeners")
        listeners.isAccessible = true
        assertEquals(2, (listeners.get(controller) as List<*>).size)

        val ime = android.view.WindowInsets.Type.ime()
        val imeId = Class.forName("android.view.InsetsSource").getDeclaredField("ID_IME").getInt(null)
        val stateField = controller.javaClass.getDeclaredField("mState")
        stateField.isAccessible = true
        val state = stateField.get(controller)
        state.javaClass.getMethod("getOrCreateSource", Int::class.java, Int::class.java).invoke(state, imeId, ime)
        val controlClass = Class.forName("android.view.InsetsSourceControl")
        val control = controlClass
            .getConstructor(Int::class.java, Int::class.java, SurfaceControl::class.java, Boolean::class.java, Point::class.java, Insets::class.java)
            .newInstance(imeId, ime, null, false, Point(), Insets.NONE)
        val controls = java.lang.reflect.Array.newInstance(controlClass, 1)
        java.lang.reflect.Array.set(controls, 0, control)
        val noControls = java.lang.reflect.Array.newInstance(controlClass, 0)
        val onControlsChanged = controller.javaClass.getMethod("onControlsChanged", controls.javaClass)
        val showsAfterFocus = shows
        onControlsChanged.invoke(controller, controls)
        assertEquals(showsAfterFocus + 1, shows)
        onControlsChanged.invoke(controller, noControls)
        onControlsChanged.invoke(controller, controls)
        assertEquals(showsAfterFocus + 1, shows)

        view.disposeComposition()
        assertEquals(0, (listeners.get(controller) as List<*>).size)
    }

    private fun tap(view: ComposeView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            touch(view, down, action, x, y)
        }
    }

    private fun touch(view: View, down: Long, action: Int, x: Float, y: Float) {
        val finger = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val point = MotionEvent.PointerCoords().also {
            it.x = x
            it.y = y
        }
        val event = MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, 1, arrayOf(finger), arrayOf(point),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        view.dispatchTouchEvent(event)
        event.recycle()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
