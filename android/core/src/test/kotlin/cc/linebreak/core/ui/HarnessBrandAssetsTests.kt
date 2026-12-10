package cc.linebreak.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HarnessBrandAssetsTests {
    @Test
    fun builtInHarnessesResolveToBundledSvgAssets() {
        for (id in listOf("antigravity", "claude", "codex", "deepseek", "muse", "opencode")) {
            val asset = BrandAssets.harnessAsset(id)
            assertEquals("harness-$id", asset)
            assertTrue(BrandAssets.exists(asset!!))
            assertEquals("file:///android_asset/harness-icons/$id.svg", BrandAssets.path(asset))
            assertTrue("Missing asset file for $id", File("src/main/assets/harness-icons/$id.svg").isFile)
        }
    }

    @Test
    fun aliasCaseAndFallbackHandling() {
        assertEquals("harness-antigravity", BrandAssets.harnessAsset("agy"))
        assertEquals("harness-deepseek", BrandAssets.harnessAsset("dsh"))
        assertEquals("harness-deepseek", BrandAssets.harnessAsset("deepseek-harness"))
        assertEquals("harness-muse", BrandAssets.harnessAsset("muse-code"))
        assertEquals("harness-claude", BrandAssets.harnessAsset("CLAUDE"))
        assertEquals("harness-codex", BrandAssets.harnessAsset("custom", icon = "codex"))
        assertEquals("harness-opencode", BrandAssets.harnessAsset("opencode", icon = "https://example.com/icon.svg"))
        assertNull(BrandAssets.harnessAsset("unknown"))
        assertNull(BrandAssets.harnessAsset(null, null))
        assertNull(BrandAssets.path("harness-unknown"))
    }
}
