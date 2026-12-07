package cc.linebreak.core.experiments

import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.dependencies.withDependencies
import cc.linebreak.core.sharing.SharedKey
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.InMemorySharedBytes
import cc.linebreak.core.sharing.LiveSharedBytes
import cc.linebreak.core.sharing.SharedStorageKind
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.testing.TestIsolationRule
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The live storage behind shared values, under Robolectric for its Android context. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveSharedStorageTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun anInMemoryValueIsNeverEncoded() {
        var encodes = 0
        val strings = serializer<List<String>>()
        val counting = object : KSerializer<List<String>> by strings {
            override fun serialize(encoder: Encoder, value: List<String>) {
                encodes += 1
                strings.serialize(encoder, value)
            }
        }
        val key = SharedKey("in-memory-strings", emptyList(), counting, SharedStorageKind.InMemory)
        val store = withDependencies({ this[AppContext] = RuntimeEnvironment.getApplication() }) {
            SharedStore(LiveSharedBytes.create())
        }
        val value = store.reference(key)
        value.set(listOf("a"))
        value.update { it + "b" }
        store.flush()
        assertEquals(0, encodes)
        assertEquals(listOf("a", "b"), store.reference(key).value)
    }
}
