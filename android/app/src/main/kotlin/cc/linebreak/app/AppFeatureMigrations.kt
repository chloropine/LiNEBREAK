package cc.linebreak.app

import cc.linebreak.core.sharing.InstallHistory
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.sharing.SharedKey
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.sharing.installHistory
import cc.linebreak.feature.settings.whatsnew.WhatsNewEntry
import cc.linebreak.feature.settings.whatsnew.WhatsNewFeature
import cc.linebreak.feature.settings.whatsnew.all
import cc.linebreak.feature.transcript.SessionSeenWatermarks
import cc.linebreak.feature.transcript.sessionSeenWatermarks
import cc.linebreak.server.LiNEBREAKServer

// Preferences saved by earlier builds, moved once at launch.

/** Runs every launch migration. */
internal fun migrateSettingsIfNeeded(savedServers: List<LiNEBREAKServer>) {
    val store = dependency(SharedStore)
    recordInstallHistory(store, savedServers)
    removeRetiredOrbStyles(store)
}

internal const val RETIRED_ORB_STYLE_KEY = "living-orb-style"

private fun removeRetiredOrbStyles(store: SharedStore) {
    store.remove(SharedKey.appStorage(RETIRED_ORB_STYLE_KEY, ""))
}

/**
 * Records once whether this is a new install. A new one starts with What’s New read; anything an
 * earlier build saved makes it an upgrade.
 */
private fun recordInstallHistory(store: SharedStore, savedServers: List<LiNEBREAKServer>) {
    val history = store.reference(SharedKeys.installHistory)
    if (history.value != InstallHistory.unrecorded) return
    val seenIDs = store.reference(WhatsNewFeature.seenIDsKey)
    val upgrading = savedServers.isNotEmpty() || seenIDs.value.isNotEmpty()
    if (upgrading) {
        history.set(InstallHistory.paired)
        return
    }
    val all = WhatsNewEntry.all
    seenIDs.set(all.map { it.id }.toSet())
    history.set(InstallHistory.fresh)
    AppLog.app.info { "fresh install marked What’s New seen entries=${all.size}" }
}

/** Runs in [AppFeature.State.initial], before Home restores the saved server. */
internal fun migrateBeforeRestore() {
    retireNewMessagesDivider(dependency(SharedStore))
}

/** Clears the stale seen watermarks once, so they fall back to the server's viewed time. */
internal fun retireNewMessagesDivider(store: SharedStore) {
    val key = SharedKey.appStorage("experimental-new-messages-divider", false)
    if (!store.contains(key)) return
    if (!store.reference(key).value) {
        val watermarks = store.reference(SharedKeys.sessionSeenWatermarks)
        AppLog.app.notice("Cleared ${watermarks.value.entries.size} seen watermarks saved with the divider off")
        watermarks.set(SessionSeenWatermarks())
    }
    store.remove(key)
}
