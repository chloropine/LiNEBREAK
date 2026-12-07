package cc.linebreak.feature.system.widgets

import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.system.ControlDirectoryStore
import cc.linebreak.feature.system.intents.LiNEBREAKControlKind
import cc.linebreak.feature.system.intents.SessionControlValue
import cc.linebreak.feature.system.SessionDirectory
import cc.linebreak.feature.system.intents.SystemActionActivity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat

/**
 * Quick Settings controls open the last viewed session through [SystemActionActivity].
 */
object LiNEBREAKControls {
    fun reloadSessionControls(context: Context) {
        for (tile in listOf(OpenSessionTileService::class.java)) {
            runCatching { TileService.requestListeningState(context, ComponentName(context, tile)) }
        }
    }

    /** The controls' copy of the directory. */
    fun directory(context: Context): SessionDirectory =
        ControlDirectoryStore.file(context.filesDir).load() ?: SessionDirectory.loadOrEmpty(SessionDirectory.file(context.filesDir)).forControls

    /** A control's tap: its kind and choice only, so the tap never reads the directory. */
    fun intent(context: Context, kind: String, target: String?): Intent =
        Intent(context, SystemActionActivity::class.java)
            .setAction(SystemActionActivity.ACTION_SYSTEM)
            .putExtra(SystemActionActivity.EXTRA_CONTROL_KIND, kind)
            .putExtra(SystemActionActivity.EXTRA_CONTROL_TARGET, target)
            .setData(Uri.parse("linebreak-control://$kind/${target ?: ""}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

// MARK: Quick Settings tiles

/** Shared tile behaviour: label from the controls' copy, tap through [SystemActionActivity]. */
abstract class LiNEBREAKTileService : TileService() {
    protected abstract val kind: String
    protected abstract val symbol: SFSymbol
    protected abstract fun label(value: SessionControlValue): String
    protected abstract fun subtitle(value: SessionControlValue): String?

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val value = SessionControlValue.of(null, LiNEBREAKControls.directory(this))
        tile.label = label(value)
        tile.subtitle = subtitle(value)
        tile.icon = Icon.createWithResource(this, symbol.drawable)
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = LiNEBREAKControls.intent(this, kind, null)
        // A PendingIntent on Android 14+, the Intent itself on 13 (its only form there).
        val pending = PendingIntentActivityWrapper(this, kind.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT, false)
        TileServiceCompat.startActivityAndCollapse(this, pending)
    }
}

/** “Opens a session you choose.” A tile names Last Viewed Session. */
class OpenSessionTileService : LiNEBREAKTileService() {
    override val kind = LiNEBREAKControlKind.OPEN_SESSION
    override val symbol = SFSymbol.BubbleLeft
    override fun label(value: SessionControlValue) = value.title
    override fun subtitle(value: SessionControlValue): String? = LiNEBREAKControls.directory(this).current?.lastViewed?.title
}
