package cc.linebreak.core.sharing

import cc.linebreak.core.R
import cc.linebreak.core.strings.localized
import androidx.annotation.StringRes
import java.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Keys whose values are server types live with those types. */
object SharedKeys {
    /**
     * When the app last went to the background, cleared once it's back. A long enough gap opens a
     * new session (`HomeFeature.newSessionAfterAway`), even when the system ended the app meanwhile.
     */
    val appLeftAt = SharedKey<Instant?>(
        id = "app-left-at",
        default = null,
        serializer = InstantSerializer.nullable,
        storage = SharedStorageKind.AppStorage,
    )

    /** Whether an iPad-wide window shows the sessions sidebar (large-screen Android: list-detail pane). On by default. */
    val sidebarShown = SharedKey.appStorage("sidebar-shown", true)

    /**
     * Whether the Return key sends the message (`true`) or inserts a new line (`false`, default).
     * On a hardware keyboard, Ctrl/Cmd-Enter always sends and Shift-Enter always inserts a new line.
     */
    val returnKeySends = SharedKey.appStorage("return-key-sends", false)

    /** Settings › Sessions › Show Thinking: the transcript shows the model's thoughts. Off by default. */
    val showThinking = SharedKey.appStorage("show-thinking", false)

    /** Settings › Sessions › Verbosity. [TranscriptVerbosity.Low] by default. */
    val transcriptVerbosity = SharedKey.appStorage("transcript-verbosity", TranscriptVerbosity.Low)

    /** Settings › Sessions › Dictation: the composer shows the mic. On by default. */
    val dictation = SharedKey.appStorage("dictation", true)

    val downloadTreeUri = SharedKey.appStorage<String?>("download-tree-uri", null)

    // Keep the stored values from builds that listed these options under Experimental.
    val hideUnusedModels = SharedKey.appStorage("experimental-hide-models", false)
    val soundEffects = SharedKey.appStorage("experimental-sound-effects", false)
    val inAppBrowser = SharedKey.appStorage("experimental-in-app-browser", true)

    /** The file viewer's Wrap Lines choice, kept across files and launches. Off by default. */
    val fileViewerWrapsLines = SharedKey.appStorage("file-viewer-wraps-lines", false)

    /** Settings › Sessions › Agent Selection: the composer shows the agent and sends with the one picked. On by default. */
    val agentSelection = SharedKey.appStorage("agent-selection", true)

    /** Agent Selection: the agent new sessions start with (an agent ID); empty is the server's default. */
    val defaultAgentID = SharedKey.appStorage("default-agent", "")

    /** Starred models pinned to the top of the model picker. */
    val favoriteModelIDs = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "favorite-models.json", emptySet())

    val manuallyUnreadSessionKeys =
        SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "manually-unread-sessions.json", emptySet())

    /** Phone-local, server-scoped (`serverID|sessionID`) like pins: muted sessions never reach Catch Up or an unread badge. */
    val mutedSessionKeys = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "muted-sessions.json", emptySet())

    /** Phone-local, server-scoped (`serverID|sessionID`) like pins: hidden sessions leave the drawer's list but still turn up in search. */
    val hiddenSessionKeys = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "hidden-sessions.json", emptySet())

    val initializedInboxServerIDs =
        SharedKey.fileStorage<Set<String>>(FileDirectory.Documents, "initialized-inbox-servers.json", emptySet())

    /** Servers (by persistence ID) whose upload route is missing this launch. In memory only. */
    val uploadUnsupportedServerIDs = SharedKey.inMemory<Set<String>>("upload-unsupported-servers", emptySet())

    val sessionReadDates = SharedKey(
        id = "session-read-dates.json",
        default = emptyMap(),
        serializer = MapSerializer(String.serializer(), InstantSerializer),
        storage = SharedStorageKind.File(FileDirectory.Documents),
    )

    /** Last root chat opened on each server. The transcript cache provides its first frame while the server revalidates. */
    val lastViewedSessionIDs =
        SharedKey.fileStorage<Map<String, String>>(FileDirectory.Documents, "last-viewed-sessions.json", emptyMap())

    /** Remembered reasoning variant per model (`model.id` → variant), restored when picking that model again. */
    val modelVariants = SharedKey.fileStorage<Map<String, String>>(FileDirectory.Documents, "model-variants.json", emptyMap())

    /** Pinned sessions. */
    val pinnedSessionKeys = SharedKey.fileStorage<List<String>>(FileDirectory.Documents, "followed-sessions.json", emptyList())

    /** Recently picked models (`model.id`), most recent first. */
    val recentModelIDs = SharedKey.fileStorage<List<String>>(FileDirectory.Documents, "recent-models.json", emptyList())

    /** Sessions opened and not closed since, the last opened first, keyed as the pins are. */

    /** The drawer keeps opened sessions in an Open section. */


    /** The saved servers (by `persistenceID`) whose sessions the drawer leaves out while another is in use. */

    /** When a release build last checked GitHub for an APK update. */
    val appUpdateLastCheckedAt = SharedKey<Instant?>(
        id = "app-update-last-checked-at",
        default = null,
        serializer = InstantSerializer.nullable,
        storage = SharedStorageKind.AppStorage,
    )

    /** Latest release version dismissed from the launch update prompt (shown again for newer versions). */
    val appUpdateDismissedVersion = SharedKey.appStorage<String?>("app-update-dismissed-version", null)
}

/** How the drawer groups the sessions under Pinned and Open. */
@Serializable

/** ISO-8601 instants, for keys that store dates. */
object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}
