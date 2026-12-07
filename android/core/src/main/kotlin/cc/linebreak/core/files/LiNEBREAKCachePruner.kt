package cc.linebreak.core.files

import cc.linebreak.core.log.AppLog
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration

/** Startup maintenance for app-owned temporary files. Run on a background dispatcher. */
object LiNEBREAKCachePruner {
    const val PREVIEW_BUDGET = 150L * 1024 * 1024
    private val previewAge = Duration.ofDays(7).toMillis()
    private val stagingAge = Duration.ofHours(24).toMillis()
    private val writeGrace = Duration.ofMinutes(5).toMillis()
    private val previewPaths = listOf(
        "AgentFiles", "AgentImageSizes.json", "AgentImageSizes.json.tmp",
        "media-references", "project-icons", "link-previews", "site-icons",
    )
    private val stagingPaths = listOf("ComposerFiles", "Exports", "diagnostics", "media-share", "movie-share")

    fun prune(cacheDir: File, now: Long = System.currentTimeMillis(), previewBudget: Long = PREVIEW_BUDGET) {
        val previews = mutableListOf<Entry>()
        val directories = mutableListOf<Path>()
        val cache = cacheDir.toPath()
        val drag = cache.resolve("AgentFiles/Drag")
        for (root in previewPaths + stagingPaths) {
            val path = cache.resolve(root)
            attempt {
                if (Files.notExists(path, NOFOLLOW_LINKS)) return@attempt
                Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir != path && now - attrs.lastModifiedTime().toMillis() >= writeGrace) {
                            directories.add(dir)
                        }
                        return CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!attrs.isRegularFile) return CONTINUE
                        val stage = root in stagingPaths || file.startsWith(drag)
                        val entry = Entry(file, attrs)
                        val age = now - entry.modified
                        val activeWrite = isPartial(file) && age < writeGrace
                        val ttl = if (stage) stagingAge else previewAge
                        if (!activeWrite && age > ttl) {
                            if (deleteIfUnchanged(entry)) return CONTINUE
                        }
                        if (!stage) previews.add(entry.copy(protected = activeWrite))
                        return CONTINUE
                    }

                    override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                        if (!Files.notExists(file, NOFOLLOW_LINKS)) log(error)
                        return CONTINUE
                    }
                })
            }
        }

        var bytes = previews.sumOf { it.size }
        for (entry in previews.sortedBy { it.modified }) {
            if (bytes <= previewBudget) break
            if (!entry.protected && deleteIfUnchanged(entry)) bytes -= entry.size
        }
        for (directory in directories.asReversed()) attempt {
            // Directory deletion itself is safe if a writer has added something since traversal.
            if (Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.newDirectoryStream(directory).use { !it.iterator().hasNext() }) {
                try {
                    Files.deleteIfExists(directory)
                } catch (_: DirectoryNotEmptyException) {
                    // A writer won the race.
                }
            }
        }
    }

    private fun isPartial(path: Path): Boolean {
        val name = path.fileName.toString()
        return name.endsWith(".tmp") || name.endsWith(".part") || name.endsWith(".partial") || name.startsWith("agent-file-")
    }

    private data class Entry(val path: Path, val attributes: BasicFileAttributes, val protected: Boolean = false) {
        val size: Long get() = attributes.size()
        val modified: Long get() = attributes.lastModifiedTime().toMillis()
    }

    private fun deleteIfUnchanged(entry: Entry): Boolean = try {
        val current = Files.readAttributes(entry.path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        current.isRegularFile &&
            current.fileKey() == entry.attributes.fileKey() &&
            current.lastModifiedTime() == entry.attributes.lastModifiedTime() &&
            current.size() == entry.size &&
            Files.deleteIfExists(entry.path)
    } catch (_: NoSuchFileException) {
        true
    } catch (error: IOException) {
        log(error)
        false
    } catch (error: SecurityException) {
        log(error)
        false
    }

    private inline fun attempt(block: () -> Unit) {
        try {
            block()
        } catch (_: NoSuchFileException) {
            // A cache writer or another sweep removed the path.
        } catch (error: IOException) {
            log(error)
        } catch (error: SecurityException) {
            log(error)
        }
    }

    private fun log(error: Exception) {
        AppLog.app.notice { "Temporary cache maintenance: ${error.javaClass.simpleName}" }
    }
}

/** Records a successful disk hit without changing the cache payload or its HTTP validators. */
fun File.touchCacheEntry() {
    runCatching { setLastModified(System.currentTimeMillis()) }
}
