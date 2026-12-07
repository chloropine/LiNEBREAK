package cc.linebreak.feature.system.update

import android.content.Context
import androidx.core.content.FileProvider
import cc.linebreak.feature.system.R
import java.io.File

/**
 * Exposes downloaded APK files in `cacheDir/updates/` to the Android package installer without
 * broadening any other cache directory.
 */
class AppUpdateFileProvider : FileProvider(R.xml.app_update_paths) {
    companion object {
        const val AUTHORITY_SUFFIX = ".appupdates"
        const val UPDATES_DIRECTORY = "updates"

        fun authority(context: Context): String = context.packageName + AUTHORITY_SUFFIX

        fun updatesDir(context: Context): File = File(context.cacheDir, UPDATES_DIRECTORY)
    }
}
