package cc.linebreak.core.downloads

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.DependencyKey
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.files.AttachmentFileType
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

sealed interface DownloadLocation {
    data object Default : DownloadLocation
    data class Folder(val name: String) : DownloadLocation
    data object Unavailable : DownloadLocation
}

data class SavedDownload(val uri: Uri, val folder: String, val name: String, val mime: String)

/** The folder preference and the writer for explicitly saved copies. */
class Downloads(
    val location: suspend () -> DownloadLocation = { DownloadLocation.Default },
    val select: suspend (Uri) -> DownloadLocation = { DownloadLocation.Unavailable },
    val reset: suspend () -> DownloadLocation = { DownloadLocation.Default },
    val save: suspend (name: String, mime: String, write: suspend (OutputStream) -> Unit) -> SavedDownload =
        { name, mime, _ -> SavedDownload(Uri.EMPTY, Environment.DIRECTORY_DOWNLOADS, name, mime) },
) {
    companion object Key : DependencyKey<Downloads> {
        override val liveValue = Downloads(
            location = { onDisk { folderInfo() } },
            select = { uri -> onDisk { selectFolder(uri) } },
            reset = { onDisk { resetFolder() } },
            save = { name, mime, write -> onDisk { saveCopy(name, mime, write) } },
        )
        override val testValue = Downloads()

        private val writes = Mutex()

        private suspend fun <T> onDisk(work: suspend DownloadStorage.() -> T): T {
            val context = dependency(AppContext)
            return withContext(Dispatchers.IO) { writes.withLock { DownloadStorage(context).work() } }
        }
    }
}

private class DownloadStorage(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val preference get() = shared(SharedKeys.downloadTreeUri)
    private val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    fun folderInfo(): DownloadLocation {
        val uri = preference.value?.let(Uri::parse) ?: return DownloadLocation.Default
        return try {
            folder(uri)?.let { tree -> DownloadLocation.Folder(tree.name ?: DocumentsContract.getTreeDocumentId(uri)) }
                ?: DownloadLocation.Unavailable
        } catch (_: RuntimeException) {
            DownloadLocation.Unavailable
        }
    }

    private fun folder(uri: Uri): DocumentFile? {
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) return null
        if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission && it.isWritePermission }) return null
        return DocumentFile.fromTreeUri(context, uri)?.takeIf { it.isDirectory && it.canWrite() }
    }

    fun selectFolder(uri: Uri): DownloadLocation {
        val previous = preference.value?.let(Uri::parse)
        try {
            require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
            resolver.takePersistableUriPermission(uri, access)
            val tree = folder(uri) ?: throw IOException("The selected folder is inaccessible")
            val label = tree.name ?: DocumentsContract.getTreeDocumentId(uri)
            preference.set(uri.toString())
            if (previous != null && previous != uri) release(previous)
            return DownloadLocation.Folder(label)
        } catch (error: Exception) {
            if (uri != previous) release(uri)
            throw error
        }
    }

    fun resetFolder(): DownloadLocation {
        val previous = preference.value?.let(Uri::parse)
        preference.set(null)
        if (previous != null) release(previous)
        return DownloadLocation.Default
    }

    private fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, access)
        } catch (_: IllegalArgumentException) {
            // The provider or URI is gone.
        } catch (_: SecurityException) {
            // The grant has already been revoked.
        }
    }

    suspend fun saveCopy(name: String, mime: String, write: suspend (OutputStream) -> Unit): SavedDownload {
        val safeName = AttachmentFileType.sanitizedName(name)
        openCustomCopy(safeName, mime)?.let { (saved, stream) ->
            try {
                stream.use { write(it) }
                coroutineContext.ensureActive()
            } catch (error: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, saved.uri) }
                throw error
            }
            return saved.copy(name = displayName(saved.uri) ?: saved.name)
        }

        val uri = resolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            },
        ) ?: throw IOException("Could not create download")
        try {
            openOutput(uri).use { write(it) }
            coroutineContext.ensureActive()
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        return SavedDownload(uri, Environment.DIRECTORY_DOWNLOADS, displayName(uri) ?: safeName, mime)
    }

    private fun openCustomCopy(name: String, mime: String): Pair<SavedDownload, OutputStream>? {
        val tree = preference.value?.let(Uri::parse) ?: return null
        var child: DocumentFile? = null
        return try {
            val directory = folder(tree) ?: return null
            val names = directory.listFiles().mapNotNull { it.name }.toHashSet()
            val label = directory.name ?: DocumentsContract.getTreeDocumentId(tree)
            val uniqueName = uniqueDownloadName(name, names)
            child = directory.createFile(mime, uniqueName) ?: return null
            SavedDownload(child.uri, label, uniqueName, mime) to openOutput(child.uri)
        } catch (_: Exception) {
            child?.let { runCatching { it.delete() } }
            null
        }
    }

    private fun openOutput(uri: Uri): OutputStream =
        resolver.openOutputStream(uri, "w") ?: throw IOException("Could not open download")

    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}

/** Match the platform's numbered copies and keep the extension attached. */
internal fun uniqueDownloadName(name: String, existing: Set<String>): String {
    if (name !in existing) return name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    val stem = name.substring(0, dot)
    val extension = name.substring(dot)
    return generateSequence(1) { it + 1 }.map { "$stem ($it)$extension" }.first { it !in existing }
}
