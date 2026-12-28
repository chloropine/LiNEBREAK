package cc.linebreak.feature.transcript.list

import android.graphics.Canvas
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.core.ui.LiNEBREAKAppTheme
import cc.linebreak.feature.transcript.TranscriptAction
import cc.linebreak.feature.transcript.TranscriptConfiguration
import cc.linebreak.feature.transcript.TranscriptEntry
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptHistoryScrollTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun loadingOlderMessagesKeepsTheReadersMessageInPlace() {
        ShadowChoreographer.setPaused(true)
        val frame = Duration.ofMillis(16)
        ShadowChoreographer.setFrameDelay(frame)
        fun messages(range: IntRange) = range.map {
            val item = LiNEBREAKTranscriptItem.UserText(id = "u$it", text = "Message $it")
            TranscriptEntry.UserGroup(item.id, listOf(item), startsTurn = true)
        }
        val config = mutableStateOf(TranscriptConfiguration(entries = messages(21..40), hasEarlierItems = true))
        val jump = mutableIntStateOf(0)
        val actions = mutableListOf<TranscriptAction>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        Settings.Global.putFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val view = ComposeView(activity)
        activity.setContentView(view)
        fun pump() {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(frame)
            // Draw to measure the new LazyColumn rows before reading their positions.
            view.draw(Canvas())
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            view.setContent {
                LiNEBREAKAppTheme {
                    TranscriptList(config.value, send = { actions += it }, jumpRequest = jump.intValue)
                }
            }
            pump()
            val owner = (view.getChildAt(0) as RootForTest).semanticsOwner
            fun nodes() = owner.unmergedRootSemanticsNode.descendants()
            val scroll = nodes().firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
            fun messageTop(number: Int) = nodes().firstOrNull {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Message $number" } == true
            }?.positionInRoot?.y
            val latestTop = checkNotNull(messageTop(40))
            assertTrue(scroll(config.value.entries.size))
            pump()
            assertTrue(TranscriptAction.ShowEarlierTapped in actions)
            val top = checkNotNull(messageTop(21))
            config.value = config.value.copy(isLoadingEarlier = true)
            pump()
            assertEquals(top, messageTop(21))
            config.value = config.value.copy(entries = messages(1..40), isLoadingEarlier = false)
            pump()
            assertTrue(checkNotNull(messageTop(20)) < top)
            assertEquals(top, messageTop(21))
            assertEquals(1, actions.count { it == TranscriptAction.ShowEarlierTapped })

            jump.intValue++
            pump()
            assertEquals(latestTop, messageTop(40))
        } finally {
            activity.finish()
        }
    }

    private fun SemanticsNode.descendants(): Sequence<SemanticsNode> = sequence {
        yield(this@descendants)
        for (child in children) yieldAll(child.descendants())
    }
}
