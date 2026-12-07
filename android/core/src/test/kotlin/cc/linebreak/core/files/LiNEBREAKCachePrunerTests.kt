package cc.linebreak.core.files

import java.io.File
import java.nio.file.Files
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiNEBREAKCachePrunerTests {
    @get:Rule val folder = TemporaryFolder()
    private val now = System.currentTimeMillis()

    @Test
    fun startupExpiresPreviewAndStagingFilesAndRemovesEmptyFolders() {
        val cache = folder.newFolder("cache")
        val oldPreview = entry(cache, "AgentFiles/expired/file", Duration.ofDays(8))
        val freshPreview = entry(cache, "media-references/current.blob", Duration.ofDays(6))
        val oldExport = entry(cache, "Exports/expired/file", Duration.ofHours(25))
        val freshExport = entry(cache, "Exports/current/file", Duration.ofHours(23))
        val drafts = entry(folder.newFolder("files"), "support/composer-state.json", Duration.ofDays(8))
        val home = entry(cache, "home-snapshots.json", Duration.ofDays(8))
        oldPreview.parentFile!!.setLastModified(oldPreview.lastModified())
        oldExport.parentFile!!.setLastModified(oldExport.lastModified())

        LiNEBREAKCachePruner.prune(cache, now)

        assertFalse(oldPreview.exists())
        assertFalse(oldPreview.parentFile!!.exists())
        assertTrue(freshPreview.exists())
        assertFalse(oldExport.exists())
        assertFalse(oldExport.parentFile!!.exists())
        assertTrue(freshExport.exists())
        assertTrue(drafts.exists())
        assertTrue(home.exists())
    }

    @Test
    fun startupUsesOneLruBudgetAcrossDirectoriesAndRetainsTouchedFiles() {
        val cache = folder.newFolder("cache")
        val touched = entry(cache, "AgentFiles/viewed.png", Duration.ofDays(6))
        val oldest = entry(cache, "media-references/old.blob", Duration.ofDays(4))
        val next = entry(cache, "link-previews/next.json", Duration.ofDays(3))
        val recent = entry(cache, "site-icons/recent.json", Duration.ofDays(1))
        touched.touchCacheEntry()

        LiNEBREAKCachePruner.prune(cache, now, previewBudget = 2L)

        assertTrue(touched.exists())
        assertFalse(oldest.exists())
        assertFalse(next.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun startupSkipsRecentPartialWritesEvenUnderSizePressure() {
        val cache = folder.newFolder("cache")
        val active = entry(cache, "AgentFiles/working.tmp", Duration.ofMinutes(4))
        val otherActive = entry(cache, "media-references/working.part", Duration.ofMinutes(1))
        val completed = entry(cache, "AgentFiles/finished", Duration.ofMinutes(2))
        val abandoned = entry(cache, "media-references/abandoned.partial", Duration.ofMinutes(6))

        LiNEBREAKCachePruner.prune(cache, now, previewBudget = 0L)

        assertTrue(active.exists())
        assertTrue(otherActive.exists())
        assertFalse(completed.exists())
        assertFalse(abandoned.exists())
    }

    @Test
    fun startupDoesNotFollowLinksOutOfACacheRoot() {
        val cache = folder.newFolder("cache")
        val outside = entry(folder.newFolder("persistent"), "data", Duration.ofDays(30))
        Files.createSymbolicLink(File(cache, "AgentFiles").toPath(), outside.parentFile!!.toPath())

        LiNEBREAKCachePruner.prune(cache, now, previewBudget = 0L)

        assertTrue(outside.exists())
    }

    private fun entry(root: File, path: String, age: Duration): File = File(root, path).apply {
        parentFile!!.mkdirs()
        writeBytes(byteArrayOf(1))
        check(setLastModified(now - age.toMillis()))
    }
}
