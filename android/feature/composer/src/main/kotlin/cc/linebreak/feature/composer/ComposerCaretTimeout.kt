@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package cc.linebreak.feature.composer

import android.view.inspector.WindowInspector
import androidx.compose.foundation.text.Handle
import androidx.compose.foundation.text.input.internal.TextFieldDecoratorModifierNode
import androidx.compose.foundation.text.selection.SelectionHandleInfoKey
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.Owner
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.requireView
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.PopupLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val CARET_IDLE_MILLIS = 2_000L

// BasicTextField has no public handle timeout. Keep access to Compose's selection state and
// popup here so we can dismiss only the cursor handle, preserving focus and the edit toolbar.
internal data object ComposerCaretTimeout : ModifierNodeElement<CaretTimeoutNode>() {
    override fun create() = CaretTimeoutNode()
    override fun update(node: CaretTimeoutNode) = Unit
}

internal class CaretTimeoutNode : Modifier.Node(), PointerInputModifierNode {
    private var touchingField by mutableStateOf(false)

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass == PointerEventPass.Initial) touchingField = pointerEvent.changes.any { it.pressed }
    }

    override fun onCancelPointerInput() {
        touchingField = false
    }

    override fun onAttach() {
        coroutineScope.launch(Dispatchers.Main.immediate) {
            val field = generateSequence<Modifier.Node>(this@CaretTimeoutNode) { it.child }
                .filterIsInstance<TextFieldDecoratorModifierNode>().firstOrNull() ?: return@launch
            val selection = field.textFieldSelectionState
            snapshotFlow {
                selection.showCursorHandle && !touchingField && selection.draggingHandle == null
            }.collectLatest { idle ->
                if (!idle) return@collectLatest
                // Allow the field to recompose, then the popup to attach its pointer input.
                awaitFrame()
                awaitFrame()
                val handle = cursorHandleInput()
                if (handle == null) delay(CARET_IDLE_MILLIS) else handle.awaitIdle()
                selection.showCursorHandle = false
            }
        }
    }

    // The popup receives the down event before Compose recognizes a drag. A finger resting
    // on the handle must also keep it visible, even if it hasn't moved a single character.
    private fun cursorHandleInput(): PointerInputScope? {
        val view = requireView()
        for (window in WindowInspector.getGlobalWindowViews()) {
            if (window !is PopupLayout || window.composeView !== view) continue
            val owner = window.getChildAt(0) as? Owner ?: continue
            val cursor = owner.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                .firstOrNull { it.config.getOrNull(SelectionHandleInfoKey)?.handle == Handle.Cursor } ?: continue
            return generateSequence(cursor.outerSemanticsNode) { it.parent }
                .filterIsInstance<PointerInputScope>().firstOrNull()
        }
        return null
    }

    private suspend fun PointerInputScope.awaitIdle() {
        while (true) {
            awaitPointerEventScope {
                while (currentEvent.changes.any { it.pressed }) awaitPointerEvent(PointerEventPass.Initial)
            }
            withTimeoutOrNull(CARET_IDLE_MILLIS) {
                awaitPointerEventScope { awaitPointerEvent(PointerEventPass.Initial) }
            } ?: return
        }
    }
}
