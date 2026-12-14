package cc.linebreak.server

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DependencyKey
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.server.live.DataPayload
import cc.linebreak.server.live.request
import cc.linebreak.server.live.MarkdownImageCache
import cc.linebreak.server.live.markdownImageCacheKey
import cc.linebreak.server.live.requestActiveSessionParents
import cc.linebreak.server.live.requestAgents
import cc.linebreak.server.live.requestApplyGatewayUpdate
import cc.linebreak.server.live.requestArchiveSession
import cc.linebreak.server.live.requestArchivedSessions
import cc.linebreak.server.live.requestAssistantReply
import cc.linebreak.server.live.requestCancelForm
import cc.linebreak.server.live.requestCancelIntegrationOAuth
import cc.linebreak.server.live.requestCancelPendingInput
import cc.linebreak.server.live.requestClearRevert
import cc.linebreak.server.live.requestCommands
import cc.linebreak.server.live.requestCompactSession
import cc.linebreak.server.live.requestCompleteIntegrationOAuth
import cc.linebreak.server.live.requestContextUsage
import cc.linebreak.server.live.requestCreateSession
import cc.linebreak.server.live.requestDeleteSession
import cc.linebreak.server.live.requestCreateProject
import cc.linebreak.server.live.requestDeleteProject
import cc.linebreak.server.live.requestExportSession
import cc.linebreak.server.live.requestFamilyPendingRequests
import cc.linebreak.server.live.requestFindFiles
import cc.linebreak.server.live.requestForkSession
import cc.linebreak.server.live.requestGatewayUpdateStatus
import cc.linebreak.server.live.requestGatewayControl
import cc.linebreak.server.live.requestGatewayConfig
import cc.linebreak.server.live.requestSaveGatewayConfig
import cc.linebreak.server.live.requestControlGatewayService
import cc.linebreak.server.live.requestGetSession
import cc.linebreak.server.live.requestHealth
import cc.linebreak.server.live.requestHistoryPage
import cc.linebreak.server.live.requestHomeAttentionSharingWindows
import cc.linebreak.server.live.requestHomeSnapshotSharingWindows
import cc.linebreak.server.live.requestIntegrationOAuthStatus
import cc.linebreak.server.live.requestInterrupt
import cc.linebreak.server.live.requestIsSessionActive
import cc.linebreak.server.live.requestListDirectory
import cc.linebreak.server.live.requestMarkdownImage
import cc.linebreak.server.live.requestMentionSessions
import cc.linebreak.server.live.requestMessage
import cc.linebreak.server.live.requestModelCatalog
import cc.linebreak.server.live.requestMoveSession
import cc.linebreak.server.live.requestMoveToBackground
import cc.linebreak.server.live.requestPendingInputs
import cc.linebreak.server.live.requestPrimaryAgents
import cc.linebreak.server.live.requestRedeemPairing
import cc.linebreak.server.live.requestRenameSession
import cc.linebreak.server.live.requestReplyForm
import cc.linebreak.server.live.requestMutedPushSessions
import cc.linebreak.server.live.requestOffersPush
import cc.linebreak.server.live.requestRegisterPushDevice
import cc.linebreak.server.live.requestRemovePushDevice
import cc.linebreak.server.live.requestReplyPermission
import cc.linebreak.server.live.requestRunningShells
import cc.linebreak.server.live.requestSearchSessions
import cc.linebreak.server.live.requestSessionPage
import cc.linebreak.server.live.requestSendCommand
import cc.linebreak.server.live.requestSendDeliveredPrompt
import cc.linebreak.server.live.requestSendPrompt
import cc.linebreak.server.live.requestServerCapabilities
import cc.linebreak.server.live.requestServerInfo
import cc.linebreak.server.live.requestSessionFamily
import cc.linebreak.server.live.requestSetMCPConnected
import cc.linebreak.server.live.requestSetPendingInputDelivery
import cc.linebreak.server.live.requestSetPushSessionMuted
import cc.linebreak.server.live.requestShell
import cc.linebreak.server.live.requestShellOutput
import cc.linebreak.server.live.requestSkills
import cc.linebreak.server.live.requestStageRevert
import cc.linebreak.server.live.requestStartIntegrationOAuth
import cc.linebreak.server.live.requestStopShell
import cc.linebreak.server.live.requestRunningJobs
import cc.linebreak.server.live.requestCancelJob
import cc.linebreak.server.live.requestSwitchAgent
import cc.linebreak.server.live.requestSwitchModel
import cc.linebreak.server.live.requestTranscript
import cc.linebreak.server.live.requestUnarchiveSession
import cc.linebreak.server.live.requestViewSession
import cc.linebreak.server.live.requestWaitForIdle
import cc.linebreak.server.live.subscribeEventsSharingWindows
import cc.linebreak.server.live.uploadFile
import cc.linebreak.server.model.FileReadTarget
import cc.linebreak.server.model.LiNEBREAKAutocompleteAgent
import cc.linebreak.server.model.LiNEBREAKAutocompleteCommand
import cc.linebreak.server.model.LiNEBREAKAutocompleteFile
import cc.linebreak.server.model.LiNEBREAKAutocompleteMentions
import cc.linebreak.server.model.LiNEBREAKAutocompleteSkill
import cc.linebreak.server.model.LiNEBREAKContextReading
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKDirectoryListing
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKFileReference
import cc.linebreak.server.model.LiNEBREAKFormValue
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateResult
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateStatus
import cc.linebreak.server.model.LiNEBREAKGatewayConfig
import cc.linebreak.server.model.LiNEBREAKGatewayControl
import cc.linebreak.server.model.LiNEBREAKServiceAction
import cc.linebreak.server.model.LiNEBREAKServiceResult
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKOAuthAttempt
import cc.linebreak.server.model.LiNEBREAKOAuthStatus
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.LiNEBREAKPendingInput
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKPermissionReply
import cc.linebreak.server.model.LiNEBREAKServerCapabilities
import cc.linebreak.server.model.LiNEBREAKServerInfo
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKSessionPage
import cc.linebreak.server.model.LiNEBREAKSessionPageRequest
import cc.linebreak.server.model.LiNEBREAKSessionFamily
import cc.linebreak.server.model.LiNEBREAKShell
import cc.linebreak.server.model.LiNEBREAKJob
import cc.linebreak.server.model.LiNEBREAKShellOutputPage
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import cc.linebreak.server.model.LiNEBREAKTranscriptPage
import cc.linebreak.server.model.LiNEBREAKUploadEvent
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * The V2 LiNEBREAK server client: a value of suspend functions, read with
 * `dependency(LiNEBREAKClient)` and overridden in tests with `copy(...)`. Every call throws
 * [LiNEBREAKClientError] (or `CancellationException`); every request goes through `NetworkRetry`
 * exactly once. Run a loop that owns its retries under `withRetryPolicy(RetryPolicy.once) { … }`.
 */
data class LiNEBREAKClient(
    val harnesses: suspend (LiNEBREAKServer) -> List<HarnessInfo> = emptyRegistry,
    val health: suspend (server: LiNEBREAKServer) -> Unit,
    /** Redeems a one-time `linebreak pair` link for a token-authenticated server, with its other addresses. */
    val redeemPairing: suspend (link: LiNEBREAKPairingLink) -> LiNEBREAKServer,
    val homeSnapshot: suspend (server: LiNEBREAKServer) -> LiNEBREAKHomeSnapshot,
    /** Resolves `childID → parentID` links for active sessions after the Home snapshot publishes. */
    val activeSessionParents: suspend (server: LiNEBREAKServer, activeIDs: Set<String>, roots: List<String>) -> Map<String, String>,
    /**
     * Root sessions with a pending request among [directories]. Each directory costs location-scoped
     * reads that boot that location: pass a bounded hot set, never the whole history.
     */
    val homeAttention: suspend (server: LiNEBREAKServer, roots: List<LiNEBREAKSession>, directories: List<String>) -> Set<String>,
    /** Root sessions whose title contains `query`, newest first (`GET /api/session?search=`). */
    val searchSessions: suspend (server: LiNEBREAKServer, query: String, limit: Int) -> List<LiNEBREAKSession>,
    /**
     * One page of root sessions for the drawer: a search's first page, or the page after a
     * cursor (`GET /api/session`). Not location-scoped.
     */
    val sessionPage: suspend (server: LiNEBREAKServer, request: LiNEBREAKSessionPageRequest, limit: Int) -> LiNEBREAKSessionPage =
        { _, _, _ -> LiNEBREAKSessionPage(emptyList(), null) },
    val transcript: suspend (server: LiNEBREAKServer, sessionID: String, limit: Int) -> List<LiNEBREAKTranscriptItem>,
    /** One authoritative message projection. */
    val message: suspend (server: LiNEBREAKServer, sessionID: String, messageID: String) -> List<LiNEBREAKTranscriptItem>,
    /** `text` is what the user typed; `files` are uploaded path references folded into the model-visible text. */
    val sendPrompt: suspend (
        server: LiNEBREAKServer,
        sessionID: String,
        text: String,
        attachments: List<LiNEBREAKOutgoingAttachment>,
        files: List<LiNEBREAKFileReference>,
        messageID: String,
        delivery: LiNEBREAKDelivery,
    ) -> Unit,
    val sendDeliveredPrompt: suspend (server: LiNEBREAKServer, sessionID: String, text: String, delivery: LiNEBREAKDelivery?) -> String,
    /** The first completed assistant text after `afterMessageID`, or null when the run produced none. */
    val assistantReply: suspend (server: LiNEBREAKServer, sessionID: String, afterMessageID: String) -> String?,
    /** Streams a local file into the server's temporary directory and finishes with its absolute path. */
    val uploadFile: (server: LiNEBREAKServer, directory: String?, file: File, name: String) -> Flow<LiNEBREAKUploadEvent>,
    val waitForIdle: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    val isSessionActive: suspend (server: LiNEBREAKServer, sessionID: String) -> Boolean,
    /** Stops the run and resumes its pending steering messages (`resume=true`). True when a run was going. */
    val interrupt: suspend (server: LiNEBREAKServer, sessionID: String) -> Boolean,
    /** `id`, when given, names the session: creating it again returns the same one. */
    val createSession: suspend (server: LiNEBREAKServer, directory: String, id: String?) -> LiNEBREAKSession,
    val deleteSession: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    val sessionFamily: suspend (server: LiNEBREAKServer, root: LiNEBREAKSession) -> LiNEBREAKSessionFamily,
    val modelCatalog: suspend (server: LiNEBREAKServer, directory: String?) -> LiNEBREAKModelCatalog,
    /** The folders in one directory on the server (its default folder when `path` is null). Never location-scoped. */
    val listDirectory: suspend (server: LiNEBREAKServer, path: String?) -> LiNEBREAKDirectoryListing,
    val createProject: suspend (server: LiNEBREAKServer, parentDirectory: String, name: String) -> LiNEBREAKProject,
    val deleteProject: suspend (server: LiNEBREAKServer, projectID: String, deleteFolder: Boolean, deleteSessions: Boolean) -> Unit,
    val switchModel: suspend (server: LiNEBREAKServer, sessionID: String, model: LiNEBREAKModelRef) -> Unit,
    val familyPendingRequests: suspend (server: LiNEBREAKServer, sessionIDs: List<String>, directory: String) -> LiNEBREAKPendingRequests,
    val pendingInputs: suspend (server: LiNEBREAKServer, sessionID: String) -> List<LiNEBREAKPendingInput>,
    /** Moves an undelivered message between steering and queued delivery. */
    val setPendingInputDelivery: suspend (server: LiNEBREAKServer, sessionID: String, inputID: String, delivery: LiNEBREAKDelivery) -> Unit,
    /** Withdraws an undelivered message. Already delivered items are a no-op. */
    val cancelPendingInput: suspend (server: LiNEBREAKServer, sessionID: String, inputID: String) -> Unit,
    /** `message` tells the agent what to do instead; with one, a denial lets it continue. */
    val replyPermission: suspend (server: LiNEBREAKServer, sessionID: String, requestID: String, reply: LiNEBREAKPermissionReply, message: String?, optionID: String?) -> Unit,
    val replyForm: suspend (server: LiNEBREAKServer, sessionID: String, formID: String, answer: Map<String, LiNEBREAKFormValue>) -> Unit,
    val cancelForm: suspend (server: LiNEBREAKServer, sessionID: String, formID: String, message: String?) -> Unit,
    val getSession: suspend (server: LiNEBREAKServer, sessionID: String) -> LiNEBREAKSession,
    /** Location-scoped: pass only the open session's directory. */
    val runningShells: suspend (server: LiNEBREAKServer, directory: String) -> List<LiNEBREAKShell>,
    /** The session's running background jobs, its descendants' included (`GET /api/experimental/job`). */
    val runningJobs: suspend (server: LiNEBREAKServer, sessionID: String) -> List<LiNEBREAKJob>,
    /** Cancels a running job and the work it started; one already finished is a no-op. */
    val cancelJob: suspend (server: LiNEBREAKServer, jobID: String) -> Unit,
    /** One shell's status, including exited ones the server still retains. */
    val shell: suspend (server: LiNEBREAKServer, directory: String, shellID: String) -> LiNEBREAKShell,
    val shellOutput: suspend (server: LiNEBREAKServer, directory: String, shellID: String, cursor: Int, limit: Int) -> LiNEBREAKShellOutputPage,
    /** Terminates the shell and discards its retained output. */
    val stopShell: suspend (server: LiNEBREAKServer, directory: String, shellID: String) -> Unit,
    /** Moves the session's blocking shells to the background. */
    val moveToBackground: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    val viewSession: suspend (server: LiNEBREAKServer, sessionID: String, idle: Long) -> Unit,
    /** Reads the session's newest messages for the context the last reply filled. */
    val contextUsage: suspend (server: LiNEBREAKServer, sessionID: String) -> LiNEBREAKContextReading,
    val renameSession: suspend (server: LiNEBREAKServer, sessionID: String, title: String) -> Unit,
    /** Moves the session to another folder on the computer (`POST …/move`), at once when its own folder is gone. */
    val moveSession: suspend (server: LiNEBREAKServer, sessionID: String, directory: String) -> Unit,
    /** Archives the session (`PATCH {archived: true}`), as the desktop Inbox does. */
    val archiveSession: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    /** Unarchives the session (`PATCH {archived: false}`), as desktop's Unarchive does. */
    val unarchiveSession: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    /** The newest archived root sessions (`archived=true`) matching `search` (all when empty), as desktop's Archived list. */
    val archivedSessions: suspend (server: LiNEBREAKServer, search: String, limit: Int) -> List<LiNEBREAKSession>,
    /** Queues a compaction; it runs after the session's current run. */
    val compactSession: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    /** Undoes from a message on (V2's `revert/stage`, as the TUI's `/undo`). */
    val stageRevert: suspend (server: LiNEBREAKServer, sessionID: String, messageID: String) -> Unit,
    /** Redo: brings back what `stageRevert` hid, files included. */
    val clearRevert: suspend (server: LiNEBREAKServer, sessionID: String) -> Unit,
    /** Copies the whole session into a new root session. */
    val forkSession: suspend (server: LiNEBREAKServer, sessionID: String) -> LiNEBREAKSession,
    /** The `SessionTransfer` JSON body (`{"data": {"info", "messages"}}`). */
    val exportSession: suspend (server: LiNEBREAKServer, sessionID: String) -> ByteArray,
    val historyPage: suspend (server: LiNEBREAKServer, sessionID: String, cursor: String?) -> LiNEBREAKTranscriptPage,
    /** Settings › Developer › Server Details: MCP servers, skills, and sign-ins for the server's own location. */
    val serverCapabilities: suspend (server: LiNEBREAKServer) -> LiNEBREAKServerCapabilities,
    val setMCPConnected: suspend (server: LiNEBREAKServer, name: String, connected: Boolean) -> Unit,
    val startIntegrationOAuth: suspend (server: LiNEBREAKServer, integrationID: String) -> LiNEBREAKOAuthAttempt,
    val integrationOAuthStatus: suspend (server: LiNEBREAKServer, integrationID: String, attemptID: String) -> LiNEBREAKOAuthStatus,
    val completeIntegrationOAuth: suspend (server: LiNEBREAKServer, integrationID: String, attemptID: String, code: String) -> Unit,
    val cancelIntegrationOAuth: suspend (server: LiNEBREAKServer, integrationID: String, attemptID: String) -> Unit,
    /** Skills available in `directory` (`GET /api/skill`). */
    val skills: suspend (server: LiNEBREAKServer, directory: String?) -> List<LiNEBREAKAutocompleteSkill>,
    /** Subagents available in `directory` (`GET /api/agent`). */
    val agents: suspend (server: LiNEBREAKServer, directory: String?) -> List<LiNEBREAKAutocompleteAgent>,
    /** Primary agents a person can choose in `directory`. */
    val primaryAgents: suspend (server: LiNEBREAKServer, directory: String?) -> List<LiNEBREAKAutocompleteAgent>,
    /** Switches the agent for the session's next turns (`POST /api/session/{id}/agent`). */
    val switchAgent: suspend (server: LiNEBREAKServer, sessionID: String, agent: String) -> Unit,
    /** Slash commands available in `directory` (`GET /api/command`). */
    val commands: suspend (server: LiNEBREAKServer, directory: String?) -> List<LiNEBREAKAutocompleteCommand>,
    /** Files matching `query` in `directory` (`GET /api/fs/find`). */
    val findFiles: suspend (server: LiNEBREAKServer, directory: String, query: String, limit: Int) -> List<LiNEBREAKAutocompleteFile>,
    /** Root, unarchived sessions to @-mention, newest first. */
    val mentionSessions: suspend (server: LiNEBREAKServer, search: String, limit: Int) -> List<LiNEBREAKSession>,
    /** Runs a slash command in `sessionID` (`POST /api/session/{id}/command`). */
    val sendCommand: suspend (
        server: LiNEBREAKServer,
        sessionID: String,
        name: String,
        text: String,
        mentions: LiNEBREAKAutocompleteMentions,
        delivery: LiNEBREAKDelivery,
    ) -> Unit,
    /** Previously fetched Markdown image bytes for a [markdownImageCacheKey], if cached in memory. */
    val cachedMarkdownImage: (cacheKey: String) -> ByteArray?,
    /** Decodes a `data:image/` URL or fetches and caches a Markdown image's bytes from `server`. */
    val markdownImage: suspend (server: LiNEBREAKServer, directory: String?, source: String, fallback: FileReadTarget?) -> ByteArray?,
    /** Long-lived SSE subscription; the flow throws on disconnect and the caller owns reconnecting. */
    val events: (server: LiNEBREAKServer) -> Flow<LiNEBREAKServerEvent>,
    /**
     * Registers this phone for the server's push notifications
     * (`PUT /api/experimental/push/device/:deviceID`) and returns the server's public key for it.
     * `expiresAt` is the callback's expiry in milliseconds since the epoch; `level` is `all` or `attention`.
     */
    val registerPushDevice: suspend (
        server: LiNEBREAKServer,
        deviceID: String,
        callbackURL: String,
        expiresAt: Long,
        publicKey: String,
        name: String,
        level: String,
    ) -> String,
    /** Stops the server's push notifications to this phone (`DELETE /api/experimental/push/device/:deviceID`). */
    val removePushDevice: suspend (server: LiNEBREAKServer, deviceID: String) -> Unit,
    /** Whether the server sends push notifications at all (`GET /api/experimental/push`). */
    val offersPush: suspend (server: LiNEBREAKServer) -> Boolean,
    /**
     * The sessions this phone gets no push notifications for (`GET /api/experimental/push`: its
     * session bells at level `none`); null when the phone isn't registered.
     */
    val mutedPushSessions: suspend (server: LiNEBREAKServer, deviceID: String) -> Set<String>?,
    /**
     * Stops this phone's push notifications for one session, or lets them follow its level again
     * (`PUT` or `DELETE /api/experimental/push/device/:deviceID/session/:sessionID`).
     */
    val setPushSessionMuted: suspend (server: LiNEBREAKServer, deviceID: String, sessionID: String, muted: Boolean) -> Unit,
    /** Reads the server's live identity (`GET /api/info`), used after a gateway restart. */
    val serverInfo: suspend (server: LiNEBREAKServer) -> LiNEBREAKServerInfo = { throw LiNEBREAKClientError("Unstubbed") },
    /** Checks whether a newer gateway release is available (`GET /api/update`). */
    val gatewayUpdateStatus: suspend (server: LiNEBREAKServer, refresh: Boolean) -> LiNEBREAKGatewayUpdateStatus = { _, _ -> throw LiNEBREAKClientError("Unstubbed", statusCode = 404) },
    /** Installs the latest gateway release and triggers a restart (`POST /api/update`). */
    val applyGatewayUpdate: suspend (server: LiNEBREAKServer, allowActiveSessions: Boolean) -> LiNEBREAKGatewayUpdateResult = { _, _ -> throw LiNEBREAKClientError("Unstubbed", statusCode = 404) },
    val gatewayControl: suspend (LiNEBREAKServer) -> LiNEBREAKGatewayControl = { throw LiNEBREAKClientError("Unstubbed", statusCode = 404) },
    val gatewayConfig: suspend (LiNEBREAKServer) -> LiNEBREAKGatewayConfig = { throw LiNEBREAKClientError("Unstubbed", statusCode = 404) },
    val saveGatewayConfig: suspend (LiNEBREAKServer, text: String, revision: String) -> LiNEBREAKGatewayConfig =
        { _, _, _ -> throw LiNEBREAKClientError("Unstubbed", statusCode = 404) },
    val controlGatewayService: suspend (LiNEBREAKServer, LiNEBREAKServiceAction) -> LiNEBREAKServiceResult =
        { _, _ -> throw LiNEBREAKClientError("Unstubbed", statusCode = 404) },
) {
    suspend fun replyPermission(server: LiNEBREAKServer, sessionID: String, requestID: String, reply: LiNEBREAKPermissionReply, message: String?) =
        replyPermission(server, sessionID, requestID, reply, message, null)

    val hasHarnessRegistry get() = harnesses !== emptyRegistry

    companion object Key : DependencyKey<LiNEBREAKClient> {
        private val emptyRegistry: suspend (LiNEBREAKServer) -> List<HarnessInfo> = { emptyList() }
        /** The cache key [cachedMarkdownImage] takes for a Markdown image on `server`. */
        fun markdownImageKey(server: LiNEBREAKServer, directory: String?, source: String): String =
            markdownImageCacheKey(server, directory, source).removePrefix("markdown:")

        /** A prompt's reply in a `/message` page. */
        fun assistantReply(messagesJSON: ByteArray, afterMessageID: String): String? =
            cc.linebreak.server.live.assistantReply(messagesJSON, afterMessageID)

        /** A `/message` page's transcript items. */
        fun decodeTranscript(data: ByteArray): List<cc.linebreak.server.model.LiNEBREAKTranscriptItem> =
            cc.linebreak.server.live.decodeTranscript(data)

        override val liveValue: LiNEBREAKClient = LiNEBREAKClient(
            harnesses = { request<DataPayload<List<HarnessInfo>>>("/api/harnesses", server = it).data },
            health = ::requestHealth,
            redeemPairing = ::requestRedeemPairing,
            homeSnapshot = ::requestHomeSnapshotSharingWindows,
            activeSessionParents = ::requestActiveSessionParents,
            homeAttention = ::requestHomeAttentionSharingWindows,
            searchSessions = ::requestSearchSessions,
            sessionPage = ::requestSessionPage,
            transcript = ::requestTranscript,
            message = ::requestMessage,
            sendPrompt = ::requestSendPrompt,
            sendDeliveredPrompt = ::requestSendDeliveredPrompt,
            assistantReply = ::requestAssistantReply,
            uploadFile = ::uploadFile,
            waitForIdle = { server, sessionID -> requestWaitForIdle(server, sessionID, dependency(Clock)) },
            isSessionActive = ::requestIsSessionActive,
            interrupt = ::requestInterrupt,
            createSession = ::requestCreateSession,
            deleteSession = ::requestDeleteSession,
            sessionFamily = ::requestSessionFamily,
            modelCatalog = ::requestModelCatalog,
            listDirectory = ::requestListDirectory,
            createProject = ::requestCreateProject,
            deleteProject = ::requestDeleteProject,
            switchModel = ::requestSwitchModel,
            familyPendingRequests = ::requestFamilyPendingRequests,
            pendingInputs = ::requestPendingInputs,
            setPendingInputDelivery = ::requestSetPendingInputDelivery,
            cancelPendingInput = ::requestCancelPendingInput,
            replyPermission = ::requestReplyPermission,
            replyForm = ::requestReplyForm,
            cancelForm = ::requestCancelForm,
            getSession = ::requestGetSession,
            runningShells = ::requestRunningShells,
            runningJobs = ::requestRunningJobs,
            cancelJob = ::requestCancelJob,
            shell = ::requestShell,
            shellOutput = ::requestShellOutput,
            stopShell = ::requestStopShell,
            moveToBackground = ::requestMoveToBackground,
            viewSession = ::requestViewSession,
            contextUsage = ::requestContextUsage,
            renameSession = ::requestRenameSession,
            moveSession = ::requestMoveSession,
            archiveSession = ::requestArchiveSession,
            unarchiveSession = ::requestUnarchiveSession,
            archivedSessions = ::requestArchivedSessions,
            compactSession = ::requestCompactSession,
            stageRevert = ::requestStageRevert,
            clearRevert = ::requestClearRevert,
            forkSession = ::requestForkSession,
            exportSession = ::requestExportSession,
            historyPage = ::requestHistoryPage,
            serverCapabilities = ::requestServerCapabilities,
            setMCPConnected = ::requestSetMCPConnected,
            startIntegrationOAuth = ::requestStartIntegrationOAuth,
            integrationOAuthStatus = ::requestIntegrationOAuthStatus,
            completeIntegrationOAuth = ::requestCompleteIntegrationOAuth,
            cancelIntegrationOAuth = ::requestCancelIntegrationOAuth,
            skills = ::requestSkills,
            agents = ::requestAgents,
            primaryAgents = ::requestPrimaryAgents,
            switchAgent = ::requestSwitchAgent,
            commands = ::requestCommands,
            findFiles = ::requestFindFiles,
            mentionSessions = ::requestMentionSessions,
            sendCommand = ::requestSendCommand,
            cachedMarkdownImage = { dependency(MarkdownImageCache).image("markdown:$it") },
            markdownImage = { server, directory, source, fallback -> requestMarkdownImage(server, directory, source, fallback) },
            events = ::subscribeEventsSharingWindows,
            registerPushDevice = ::requestRegisterPushDevice,
            removePushDevice = ::requestRemovePushDevice,
            offersPush = ::requestOffersPush,
            mutedPushSessions = ::requestMutedPushSessions,
            setPushSessionMuted = ::requestSetPushSessionMuted,
            serverInfo = ::requestServerInfo,
            gatewayUpdateStatus = ::requestGatewayUpdateStatus,
            applyGatewayUpdate = ::requestApplyGatewayUpdate,
            gatewayControl = ::requestGatewayControl,
            gatewayConfig = ::requestGatewayConfig,
            saveGatewayConfig = ::requestSaveGatewayConfig,
            controlGatewayService = ::requestControlGatewayService,
        )

        /**
         * Inert: endpoints a test doesn't override throw `AssertionError`, except routine reads
         * (context, capabilities, autocomplete, background moves, Markdown images), which default
         * to inert values.
         */
        override val testValue: LiNEBREAKClient
            get() {
                val images = MarkdownImageCache()
                return LiNEBREAKClient(
                    health = { unimplemented("health") },
                    redeemPairing = { unimplemented("redeemPairing") },
                    homeSnapshot = { unimplemented("homeSnapshot") },
                    activeSessionParents = { _, _, _ -> emptyMap() },
                    homeAttention = { _, _, _ -> unimplemented("homeAttention") },
                    searchSessions = { _, _, _ -> unimplemented("searchSessions") },
                    transcript = { _, _, _ -> unimplemented("transcript") },
                    message = { _, _, _ -> unimplemented("message") },
                    sendPrompt = { _, _, _, _, _, _, _ -> unimplemented("sendPrompt") },
                    sendDeliveredPrompt = { _, _, _, _ -> unimplemented("sendDeliveredPrompt") },
                    assistantReply = { _, _, _ -> unimplemented("assistantReply") },
                    uploadFile = { _, _, _, _ -> unimplemented("uploadFile") },
                    waitForIdle = { _, _ -> unimplemented("waitForIdle") },
                    isSessionActive = { _, _ -> unimplemented("isSessionActive") },
                    interrupt = { _, _ -> unimplemented("interrupt") },
                    createSession = { _, _, _ -> unimplemented("createSession") },
                    deleteSession = { _, _ -> unimplemented("deleteSession") },
                    sessionFamily = { _, _ -> unimplemented("sessionFamily") },
                    modelCatalog = { _, _ -> unimplemented("modelCatalog") },
                    listDirectory = { _, _ -> unimplemented("listDirectory") },
                    createProject = { _, _, _ -> unimplemented("createProject") },
                    deleteProject = { _, _, _, _ -> unimplemented("deleteProject") },
                    switchModel = { _, _, _ -> unimplemented("switchModel") },
                    familyPendingRequests = { _, _, _ -> unimplemented("familyPendingRequests") },
                    pendingInputs = { _, _ -> unimplemented("pendingInputs") },
                    setPendingInputDelivery = { _, _, _, _ -> unimplemented("setPendingInputDelivery") },
                    cancelPendingInput = { _, _, _ -> unimplemented("cancelPendingInput") },
                    replyPermission = { _, _, _, _, _, _ -> unimplemented("replyPermission") },
                    replyForm = { _, _, _, _ -> unimplemented("replyForm") },
                    cancelForm = { _, _, _, _ -> unimplemented("cancelForm") },
                    getSession = { _, _ -> unimplemented("getSession") },
                    runningShells = { _, _ -> unimplemented("runningShells") },
                    runningJobs = { _, _ -> emptyList() },
                    cancelJob = { _, _ -> },
                    shell = { _, _, _ -> unimplemented("shell") },
                    shellOutput = { _, _, _, _, _ -> unimplemented("shellOutput") },
                    stopShell = { _, _, _ -> unimplemented("stopShell") },
                    moveToBackground = { _, _ -> },
                    viewSession = { _, _, _ -> unimplemented("viewSession") },
                    contextUsage = { _, _ -> LiNEBREAKContextReading.Inconclusive },
                    renameSession = { _, _, _ -> unimplemented("renameSession") },
                    moveSession = { _, _, _ -> throw LiNEBREAKClientError("Unstubbed") },
                    archiveSession = { _, _ -> unimplemented("archiveSession") },
                    unarchiveSession = { _, _ -> unimplemented("unarchiveSession") },
                    archivedSessions = { _, _, _ -> unimplemented("archivedSessions") },
                    compactSession = { _, _ -> unimplemented("compactSession") },
                    stageRevert = { _, _, _ -> unimplemented("stageRevert") },
                    clearRevert = { _, _ -> unimplemented("clearRevert") },
                    forkSession = { _, _ -> unimplemented("forkSession") },
                    exportSession = { _, _ -> unimplemented("exportSession") },
                    historyPage = { _, _, _ -> unimplemented("historyPage") },
                    serverCapabilities = { LiNEBREAKServerCapabilities.empty },
                    setMCPConnected = { _, _, _ -> },
                    startIntegrationOAuth = { _, _ -> throw LiNEBREAKClientError("Unstubbed") },
                    integrationOAuthStatus = { _, _, _ -> LiNEBREAKOAuthStatus.Pending },
                    completeIntegrationOAuth = { _, _, _, _ -> },
                    cancelIntegrationOAuth = { _, _, _ -> },
                    skills = { _, _ -> emptyList() },
                    agents = { _, _ -> emptyList() },
                    primaryAgents = { _, _ -> emptyList() },
                    switchAgent = { _, _, _ -> },
                    commands = { _, _ -> emptyList() },
                    findFiles = { _, _, _, _ -> emptyList() },
                    mentionSessions = { _, _, _ -> emptyList() },
                    sendCommand = { _, _, _, _, _, _ -> },
                    cachedMarkdownImage = { images.image("markdown:$it") },
                    markdownImage = { server, directory, source, fallback -> requestMarkdownImage(server, directory, source, fallback, images) },
                    events = { unimplemented("events") },
                    registerPushDevice = { _, _, _, _, _, _, _ -> unimplemented("registerPushDevice") },
                    removePushDevice = { _, _ -> unimplemented("removePushDevice") },
                    offersPush = { unimplemented("offersPush") },
                    mutedPushSessions = { _, _ -> unimplemented("mutedPushSessions") },
                    setPushSessionMuted = { _, _, _, _ -> unimplemented("setPushSessionMuted") },
                )
            }

        private fun unimplemented(name: String): Nothing = throw AssertionError("Unimplemented: LiNEBREAKClient.$name")
    }
}
