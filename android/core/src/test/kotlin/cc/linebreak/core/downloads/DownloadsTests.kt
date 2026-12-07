package cc.linebreak.core.downloads

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.withDependenciesSuspending
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.testing.TestIsolationRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadsTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun chosenFolderPersistsAndARevokedGrantFallsBackToDownloads() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val provider = FilesProvider(context, "linebreak.test.documents")
        val media = FilesProvider(context, "media")
        ShadowContentResolver.registerProviderInternal("linebreak.test.documents", provider)
        ShadowContentResolver.registerProviderInternal("media", media)
        val tree = DocumentsContract.buildTreeDocumentUri("linebreak.test.documents", "chosen")
        val preferences = SharedStore.inMemory()
        withDependenciesSuspending({
            this[AppContext] = context
            this[SharedStore] = preferences
        }) {
            val downloads = Downloads.liveValue
            assertEquals(DownloadLocation.Default, downloads.location())
            assertEquals(DownloadLocation.Folder("My files"), downloads.select(tree))
            assertEquals(tree.toString(), shared(SharedKeys.downloadTreeUri).value)
            assertEquals(DownloadLocation.Folder("My files"), Downloads.liveValue.location())

            downloads.save("notes.txt", "text/plain") { it.write("First copy".encodeToByteArray()) }
            val saved = downloads.save("notes.txt", "text/plain") { it.write("Second copy".encodeToByteArray()) }
            assertEquals("My files", saved.folder)
            assertEquals("notes (1).txt", saved.name)
            assertEquals("notes (1).txt", saved.uri.lastPathSegment)
            assertEquals("First copy", provider.files.getValue("notes.txt").readText())
            assertEquals("Second copy", provider.files.getValue("notes (1).txt").readText())

            val failed = runCatching {
                downloads.save("partial.txt", "text/plain") {
                    it.write("Partial bytes".encodeToByteArray())
                    throw java.io.IOException("Source disconnected")
                }
            }
            assertEquals("Source disconnected", failed.exceptionOrNull()?.message)
            assertNull(provider.files["partial.txt"])
            assertNull(media.files["partial.txt"])

            context.contentResolver.releasePersistableUriPermission(
                tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            assertEquals(DownloadLocation.Unavailable, downloads.location())
            val fallback = downloads.save("fallback.txt", "text/plain") { it.write("Third copy".encodeToByteArray()) }
            assertEquals(Environment.DIRECTORY_DOWNLOADS, fallback.folder)
            assertEquals("fallback.txt", fallback.name)
            assertEquals("media", fallback.uri.authority)
            assertEquals("Third copy", media.files.getValue("fallback.txt").readText())
            assertEquals(DownloadLocation.Default, downloads.reset())
            assertNull(shared(SharedKeys.downloadTreeUri).value)
            val default = downloads.save("default.txt", "text/plain") { it.write("Fourth copy".encodeToByteArray()) }
            assertEquals("media", default.uri.authority)
        }
    }

    private class FilesProvider(private val app: Context, private val authority: String) : ContentProvider() {
        val files = linkedMapOf<String, File>()
        init {
            attachInfo(app, ProviderInfo().apply { authority = this@FilesProvider.authority; exported = true })
        }

        override fun onCreate(): Boolean = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
            val columns = projection?.toList().orEmpty().toTypedArray()
            val cursor = MatrixCursor(columns)
            if (uri.pathSegments.last() == "children") {
                for (id in files.keys) cursor.addRow(columns.map { field -> if (field == DocumentsContract.Document.COLUMN_DOCUMENT_ID) id else null })
            } else {
                val id = DocumentsContract.getDocumentId(uri)
                cursor.addRow(columns.map { field ->
                    when (field) {
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> if (id == "chosen") "My files" else id
                        DocumentsContract.Document.COLUMN_MIME_TYPE -> if (id == "chosen") DocumentsContract.Document.MIME_TYPE_DIR else "text/plain"
                        DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                        else -> null
                    }
                })
            }
            return cursor
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method == "android:deleteDocument") {
                @Suppress("DEPRECATION")
                val uri = checkNotNull(extras?.getParcelable<Uri>("uri"))
                files.remove(uri.lastPathSegment)?.delete()
                return Bundle()
            }
            if (method != "android:createDocument") return super.call(method, arg, extras)
            val name = checkNotNull(extras?.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME))
            create(name)
            return Bundle().apply {
                putParcelable("uri", DocumentsContract.buildDocumentUri(authority, name))
            }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val name = checkNotNull(values?.getAsString(MediaStore.Downloads.DISPLAY_NAME))
            create(name)
            return Uri.withAppendedPath(uri, name)
        }

        private fun create(name: String) {
            check(name !in files)
            files[name] = File.createTempFile("download", ".tmp", app.cacheDir)
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(files.getValue(checkNotNull(uri.lastPathSegment)), ParcelFileDescriptor.MODE_WRITE_ONLY)

        override fun getType(uri: Uri): String = "text/plain"
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 1
    }
}
