package cc.linebreak.server

import cc.linebreak.core.dependencies.withDependencies
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.LiNEBREAKLiveContentEvent.ReasoningDelta
import cc.linebreak.server.LiNEBREAKLiveContentEvent.ReasoningEnded
import cc.linebreak.server.LiNEBREAKLiveContentEvent.TextDelta
import cc.linebreak.server.LiNEBREAKLiveContentEvent.TextEnded
import cc.linebreak.server.LiNEBREAKLiveContentEvent.ToolInputDelta
import cc.linebreak.server.live.decodeStreamFrame
import cc.linebreak.server.live.decodeTranscriptPage
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKJSONValue
import cc.linebreak.server.model.LiNEBREAKJob
import cc.linebreak.server.model.LiNEBREAKShell
import cc.linebreak.server.model.LiNEBREAKToolBounds
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class LiNEBREAKEventDecodingTests {
    @Test fun projectUpdatedCarriesGatewayFolderPermissionAndDefaultsMissingToFalse() {
        val eligible = decodeStreamFrame("""{"type":"project.updated","data":{"id":"child","canonical":"/work/child","deletableFolder":true,"harnessID":"codex"}}""") as LiNEBREAKServerEvent.ProjectUpdated
        val legacy = decodeStreamFrame("""{"type":"project.updated","data":{"id":"root","canonical":"/work","harnessID":"codex"}}""") as LiNEBREAKServerEvent.ProjectUpdated
        assertTrue(eligible.project.deletableFolder)
        assertFalse(legacy.project.deletableFolder)
        assertEquals("codex", eligible.harnessID)
    }

    @Test fun projectDeletedCarriesItsHarnessAndRejectsMissingIDs() {
        assertEquals(
            LiNEBREAKServerEvent.ProjectDeleted("prj_shared", "codex"),
            decodeStreamFrame("""{"type":"project.deleted","data":{"id":"prj_shared","harnessID":"codex"}}"""),
        )
        assertNull(decodeStreamFrame("""{"type":"project.deleted","data":{"harnessID":"codex"}}"""))
    }

    @Test
    fun eventsAndPermissionMetadataPreserveHarnessRoutingAndChoices() {
        val ask = decodeStreamFrame("""{"type":"form.created","data":{"form":{"sessionID":"global"},"location":{"directory":"/work"},"harnessID":"codex"}}""")
        assertEquals(LiNEBREAKServerEvent.AttentionChanged("global", "/work", "codex"), ask)
        val delta = decodeStreamFrame("""{"type":"session.text.delta","data":{"sessionID":"ses_x","assistantMessageID":"msg_x","ordinal":0,"delta":"ok","harnessID":"claude"}}""")
        assertEquals("claude", delta?.harnessID)
        assertEquals("mock", decodeStreamFrame("""{"type":"agent.updated","data":{"harnessID":"mock"}}""")?.harnessID)
        val permission = cc.linebreak.server.internal.WireJson.decodeFromString<cc.linebreak.server.model.LiNEBREAKPermissionRequest>(
            """{"id":"per_1","sessionID":"ses_x","action":"shell","resources":[],"metadata":{"permissionOptions":[{"optionID":"permit","name":"Allow","kind":"allow_once"}]}}""",
        )
        assertEquals(cc.linebreak.server.model.LiNEBREAKPermissionRequest.PermissionOption("permit", "Allow", "allow_once"), permission.permissionOptions.single())
    }

    @Test
    fun dockVisibleOptionsHidesSingleRejectOnceWhileKeepingOtherChoices() {
        val standard = cc.linebreak.server.internal.WireJson.decodeFromString<cc.linebreak.server.model.LiNEBREAKPermissionRequest>(
            """{"id":"per_1","sessionID":"ses_x","action":"shell","resources":[],"metadata":{"permissionOptions":[
                {"optionID":"yes","name":"Yes","kind":"allow_once"},
                {"optionID":"always","name":"Yes, always","kind":"allow_always"},
                {"optionID":"no","name":"No","kind":"reject_once"}
            ]}}""",
        )
        assertEquals(listOf("yes", "always"), standard.dockVisibleOptions().map { it.optionID })

        val withPermanentReject = cc.linebreak.server.internal.WireJson.decodeFromString<cc.linebreak.server.model.LiNEBREAKPermissionRequest>(
            """{"id":"per_2","sessionID":"ses_x","action":"shell","resources":[],"metadata":{"permissionOptions":[
                {"optionID":"yes","name":"Yes","kind":"allow_once"},
                {"optionID":"no","name":"No","kind":"reject_once"},
                {"optionID":"never","name":"Never allow","kind":"reject_always"}
            ]}}""",
        )
        assertEquals(listOf("yes", "never"), withPermanentReject.dockVisibleOptions().map { it.optionID })

        val multipleRejectOnce = cc.linebreak.server.internal.WireJson.decodeFromString<cc.linebreak.server.model.LiNEBREAKPermissionRequest>(
            """{"id":"per_3","sessionID":"ses_x","action":"shell","resources":[],"metadata":{"permissionOptions":[
                {"optionID":"yes","name":"Yes","kind":"allow_once"},
                {"optionID":"no1","name":"Reject once A","kind":"reject_once"},
                {"optionID":"no2","name":"Reject once B","kind":"reject_once"}
            ]}}""",
        )
        assertEquals(listOf("yes", "no1", "no2"), multipleRejectOnce.dockVisibleOptions().map { it.optionID })
    }

    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun decodesSanitizedLiveSessionContract() {
        val lines = """
            {"type":"server.connected","data":{}}
            {"type":"session.step.started","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture"}}
            {"type":"session.text.started","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","ordinal":0}}
            {"type":"session.text.delta","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","ordinal":0,"delta":"Hel"}}
            {"type":"session.text.ended","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","ordinal":0,"text":"Hello"}}
            {"type":"session.reasoning.started","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","ordinal":0}}
            {"type":"session.reasoning.delta","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","ordinal":0,"delta":"Why"}}
            {"type":"session.reasoning.ended","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","ordinal":0,"text":"Why"}}
            {"type":"session.tool.input.started","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","name":"shell"}}
            {"type":"session.tool.input.delta","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","delta":"{}"}}
            {"type":"session.tool.input.ended","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","text":"{}"}}
            {"type":"session.tool.called","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","input":{},"executed":false}}
            {"type":"session.tool.progress","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","metadata":{"state":"running"}}}
            {"type":"session.tool.success","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","content":[{"type":"text","text":"done"}],"executed":false}}
            {"type":"session.tool.failed","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture","id":"tool_fixture","error":{"message":"failed"},"executed":false}}
            {"type":"session.step.streamed","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture"}}
            {"type":"session.step.ended","data":{"sessionID":"ses_fixture","assistantMessageID":"msg_fixture"}}
            {"type":"session.inbox.enqueued","data":{"sessionID":"ses_fixture","inboxID":"msg_input","item":{"type":"user"}}}
            {"type":"session.inbox.delivered","data":{"sessionID":"ses_fixture","inboxID":"msg_input"}}
        """.trimIndent().split("\n")

        val events = lines.mapNotNull(::decodeStreamFrame)
        assertEquals(lines.size, events.size)
        assertEquals(LiNEBREAKServerEvent.Connected, events.first())
        assertTrue(events.any { it is LiNEBREAKServerEvent.InputEnqueued && it.sessionID == "ses_fixture" })
        val content = events.flatMap { (it as? LiNEBREAKServerEvent.ContentBatch)?.events ?: emptyList() }
        assertEquals(16, content.size)
        assertTrue(TextEnded("msg_fixture", 0, "Hello") in content)
        assertTrue(LiNEBREAKLiveContentEvent.ToolSucceeded("msg_fixture", "tool_fixture", listOf("done"), emptyMap()) in content)
    }

    /**
     * V2's `session.created`, `session.forked` and `session.viewed` frames
     * (packages/schema/src/session-event.ts), as `GET /api/event` sends them.
     */
    @Test
    fun sessionLifecycleFramesCarryAncestryAndTheViewedWatermark() {
        assertEquals(
            LiNEBREAKServerEvent.SessionCreated("ses_child", "ses_root"),
            decodeStreamFrame("""{"type":"session.created","data":{"sessionID":"ses_child","projectID":"p","location":{"directory":"/p"},"parentID":"ses_root","slug":"s","version":"2"}}"""),
        )
        assertEquals(
            LiNEBREAKServerEvent.SessionCreated("ses_root", null),
            decodeStreamFrame("""{"type":"session.created","data":{"sessionID":"ses_root","projectID":"p","location":{"directory":"/p"},"slug":"s","version":"2"}}"""),
        )
        // A fork is a new root: its parentID is the session it was copied from.
        assertEquals(
            LiNEBREAKServerEvent.SessionCreated("ses_fork", null),
            decodeStreamFrame("""{"type":"session.forked","data":{"sessionID":"ses_fork","parentID":"ses_source","boundary":{"type":"through","messageID":"msg_1"}}}"""),
        )
        assertEquals(
            LiNEBREAKServerEvent.SessionViewChanged("ses_root", 1789440123456),
            decodeStreamFrame("""{"type":"session.viewed","data":{"sessionID":"ses_root","idle":1789440123456}}"""),
        )
        assertNull(decodeStreamFrame("""{"type":"session.viewed","data":{"sessionID":"ses_root"}}"""))
        assertEquals(
            LiNEBREAKServerEvent.SessionArchiveChanged("ses_root", isArchived = true),
            decodeStreamFrame("""{"type":"session.archived","data":{"sessionID":"ses_root"}}"""),
        )
        assertEquals(
            LiNEBREAKServerEvent.SessionArchiveChanged("ses_root", isArchived = false),
            decodeStreamFrame("""{"type":"session.unarchived","data":{"sessionID":"ses_root"}}"""),
        )
    }

    /**
     * `session.moved` (Move to, or the server reviving a session whose folder
     * is gone) carries where the session lives now.
     */
    @Test
    fun sessionMovedFramesCarryTheNewFolder() {
        assertEquals(
            LiNEBREAKServerEvent.SessionMoved("ses_1", "/work/repo"),
            decodeStreamFrame("""{"type":"session.moved","data":{"sessionID":"ses_1","location":{"directory":"/work/repo","workspaceID":"w"},"projectID":"p"}}"""),
        )
        // Without a folder it still settles the session's messages from REST.
        assertEquals(
            LiNEBREAKServerEvent.MessageInvalidated("ses_1"),
            decodeStreamFrame("""{"type":"session.moved","data":{"sessionID":"ses_1","location":{},"projectID":"p"}}"""),
        )
        // Another event's odd location never spoils its payload.
        assertEquals(
            LiNEBREAKServerEvent.SessionRenamed("ses_1", "T"),
            decodeStreamFrame("""{"type":"session.renamed","data":{"sessionID":"ses_1","title":"T","location":"/p"}}"""),
        )
    }

    @Test
    fun shellLifecycleFramesNameTheOwnerAndEnd() {
        val created = """{"type":"shell.created","location":{"directory":"/repo"},"data":{"info":{"id":"sh_1","status":"running","command":"bun dev\n--port 3000","cwd":"/repo","shell":"/bin/zsh","file":"/tmp/sh_1.out","pid":4,"metadata":{"sessionID":"ses_1"},"time":{"started":1}}}}"""
        val user = """{"type":"shell.created","data":{"info":{"id":"sh_2","status":"running","command":"ls","cwd":"/repo","shell":"/bin/zsh","file":"/tmp/sh_2.out","metadata":{"sessionID":"ses_1","background":true},"time":{"started":1}}}}"""
        val started = decodeStreamFrame(created)
        assertEquals(
            LiNEBREAKServerEvent.ShellStarted(LiNEBREAKShell(id = "sh_1", command = "bun dev\n--port 3000", sessionID = "ses_1", startedAt = Instant.ofEpochMilli(1))),
            started,
        )
        assertEquals("bun dev", (started as LiNEBREAKServerEvent.ShellStarted).shell.title)
        assertEquals(
            LiNEBREAKServerEvent.ShellStarted(
                LiNEBREAKShell(id = "sh_2", command = "ls", sessionID = "ses_1", isUserCommand = true, startedAt = Instant.ofEpochMilli(1)),
            ),
            decodeStreamFrame(user),
        )
        for (type in listOf("shell.exited", "shell.deleted")) {
            val frame = """{"type":"$type","location":{"directory":"/repo"},"data":{"id":"sh_1","exit":0,"status":"exited"}}"""
            assertEquals(LiNEBREAKServerEvent.ShellEnded("sh_1"), decodeStreamFrame(frame))
        }
    }

    @Test
    fun jobUpdatedFramesDecodeEveryKind() {
        fun frame(info: String) = """{"type":"experimental.job.updated","data":{"info":$info}}"""
        val time = """"time":{"started":7}"""
        val cases = listOf(
            """{"kind":"shell","id":"j1","sessionID":"s","status":"running","shellID":"sh","command":"ls",$time}""" to LiNEBREAKJob.Kind.Shell,
            """{"kind":"subagent","id":"j2","sessionID":"s","status":"running","childSessionID":"c","agent":"a","description":"d",$time}""" to LiNEBREAKJob.Kind.Subagent,
            """{"kind":"image","id":"j3","sessionID":"s","status":"running","path":"/p","model":"m",$time}""" to LiNEBREAKJob.Kind.Image,
            """{"kind":"video","id":"j4","sessionID":"s","status":"running","path":"/p",$time}""" to LiNEBREAKJob.Kind.Video,
            """{"kind":"codemode","id":"j5","sessionID":"s","status":"running",$time}""" to LiNEBREAKJob.Kind.CodeMode,
        )
        for ((info, kind) in cases) {
            val job = (decodeStreamFrame(frame(info)) as LiNEBREAKServerEvent.JobUpdated).job
            assertEquals(kind, job.kind)
            assertTrue(job.isRunning)
            assertEquals(Instant.ofEpochMilli(7), job.startedAt)
        }
        val child = (decodeStreamFrame(frame(cases[1].first)) as LiNEBREAKServerEvent.JobUpdated).job
        assertEquals("c", child.ownerSessionID)
        for (status in listOf("completed", "error", "cancelled")) {
            val ended = decodeStreamFrame(frame("""{"kind":"codemode","id":"j5","sessionID":"s","status":"$status",$time}"""))
            assertEquals(LiNEBREAKServerEvent.JobUpdated(LiNEBREAKJob(id = "j5", kind = LiNEBREAKJob.Kind.CodeMode, sessionID = "s", isRunning = false, startedAt = Instant.ofEpochMilli(7))), ended)
        }
        assertNull(decodeStreamFrame("""{"type":"experimental.job.updated","data":{"info":{"id":"j"}}}"""))
    }

    @Test
    fun streamFramesDecodeOnceAndThrowOnServerFailure() {
        // The bytes after `data:` keep their leading space; JSON tolerates it.
        val frame = """ {"type":"session.text.delta","data":{"sessionID":"s","assistantMessageID":"m","ordinal":0,"delta":"Hi"}}"""
        assertEquals(LiNEBREAKServerEvent.ContentBatch("s", listOf(TextDelta("m", 0, "Hi"))), decodeStreamFrame(frame))
        assertNull(decodeStreamFrame("""{"type":"unknown.event"}"""))
        assertNull(decodeStreamFrame("not json"))

        val failure = LiNEBREAKClientError("The event stream reported a server failure.")
        for (failed in listOf("""{"_tag":"Die","cause":{}}""", """{"type":"server.connected","_tag":"Fail"}""")) {
            try {
                decodeStreamFrame(failed)
                fail("Expected $failed to throw")
            } catch (error: LiNEBREAKClientError) {
                assertEquals(failure, error)
            }
        }
    }

    @Test
    fun liveToolPayloadsAreBoundedLikeTheSettledRead() {
        val big = "0123456789\n".repeat(20_000)
        val bigJSON = JsonPrimitive(big).toString()
        val content = """[{"type":"text","text":$bigJSON}]"""
        val metadata = """{"diff":$bigJSON,"title":"ok"}"""
        val input = """{"command":$bigJSON}"""
        fun live(type: String, data: String): LiNEBREAKLiveContentEvent? {
            val frame = """{"type":"$type","data":{"sessionID":"s","assistantMessageID":"m","id":"t",$data}}"""
            return (decodeStreamFrame(frame) as? LiNEBREAKServerEvent.ContentBatch)?.events?.firstOrNull()
        }
        val state = """{"status":"completed","input":$input,"content":$content,"metadata":$metadata}"""
        val page = decodeTranscriptPage(
            """{"data":[{"id":"m","type":"assistant","content":[{"type":"tool","id":"t","name":"shell","state":$state}]}]}""".toByteArray(),
            null,
        )
        val settled = (page.items.first() as LiNEBREAKTranscriptItem.Tool).call
        val succeeded = live("session.tool.success", """"content":$content,"metadata":$metadata""") as LiNEBREAKLiveContentEvent.ToolSucceeded
        val called = live("session.tool.called", """"input":$input""") as LiNEBREAKLiveContentEvent.ToolCalled
        val inputEnded = live("session.tool.input.ended", """"text":$bigJSON""") as LiNEBREAKLiveContentEvent.ToolInputEnded
        assertEquals(settled.output, succeeded.output)
        assertEquals(settled.metadata, succeeded.metadata)
        assertEquals(settled.input, called.input)
        assertEquals(LiNEBREAKJSONValue.Str("ok"), succeeded.metadata["title"])
        val truncated = LiNEBREAKToolBounds.TEXT_LIMIT + "\n… output truncated".toByteArray().size
        assertEquals(listOf(truncated), succeeded.output.map { it.toByteArray().size })
        assertEquals(truncated, inputEnded.text.toByteArray().size)
    }

    @Test
    fun reasoningFramesDecodeWithoutTheirText() {
        val thinking = "hmm ".repeat(10_000)
        val cases = listOf(
            Triple("session.reasoning.delta", "delta", ReasoningDelta("m", 2)),
            Triple("session.reasoning.ended", "text", ReasoningEnded("m", 2)),
        )
        for ((type, key, event) in cases) {
            val frame = "{\"type\":\"$type\",\"data\":{\"sessionID\":\"s\",\"assistantMessageID\":\"m\",\"ordinal\":2,\"$key\":\"$thinking\"}}"
            assertEquals(LiNEBREAKServerEvent.ContentBatch("s", listOf(event)), decodeStreamFrame(frame))
        }
    }

    @Test
    fun reasoningFramesCarryTheirTextWhileThinkingIsShown() {
        val delta = "{\"type\":\"session.reasoning.delta\",\"data\":{\"sessionID\":\"s\",\"assistantMessageID\":\"m\",\"ordinal\":2,\"delta\":\"hm\"}}"
        val end = "{\"type\":\"session.reasoning.ended\",\"data\":{\"sessionID\":\"s\",\"assistantMessageID\":\"m\",\"ordinal\":2,\"text\":\"hmm\"}}"
        withDependencies({ this[SharedStore] = SharedStore.inMemory() }) {
            shared(SharedKeys.showThinking).set(true)
            val streamed = ReasoningDelta("m", 2, "hm")
            val ended = ReasoningEnded("m", 2, "hmm")
            assertEquals(LiNEBREAKServerEvent.ContentBatch("s", listOf(streamed)), decodeStreamFrame(delta))
            assertEquals(LiNEBREAKServerEvent.ContentBatch("s", listOf(ended)), decodeStreamFrame(end))
            assertEquals("m-reasoning-2", streamed.transcriptItemID)
            assertEquals("m-reasoning-2", ended.transcriptItemID)
            assertNull(ReasoningDelta("m", 2).transcriptItemID)
            assertNull(ReasoningEnded("m", 2).transcriptItemID)
        }
    }

    @Test
    fun adjacentDeltasForOnePartCoalesceWithoutReordering() {
        val pending = mutableListOf<LiNEBREAKLiveContentEvent>()
        pending.appendCoalescingDeltas(
            listOf(
                TextDelta("m", 0, "Hel"),
                TextDelta("m", 0, "lo"),
                TextDelta("m", 1, "Other part"),
                ReasoningDelta("m", 0),
                ReasoningDelta("m", 0),
                ReasoningDelta("m", 1, "Hm"),
                ReasoningDelta("m", 1, "m"),
                ToolInputDelta("m", "t", "{\"a\""),
            ),
        )
        pending.appendCoalescingDeltas(
            listOf(
                ToolInputDelta("m", "t", ":1}"),
                ToolInputDelta("m", "u", "{}"),
                TextDelta("m", 0, "!"),
                TextEnded("m", 0, "Hello!"),
                TextDelta("m", 0, "late"),
            ),
        )

        assertEquals(
            listOf(
                TextDelta("m", 0, "Hello"),
                TextDelta("m", 1, "Other part"),
                ReasoningDelta("m", 0),
                ReasoningDelta("m", 1, "Hmm"),
                ToolInputDelta("m", "t", "{\"a\":1}"),
                ToolInputDelta("m", "u", "{}"),
                TextDelta("m", 0, "!"),
                TextEnded("m", 0, "Hello!"),
                TextDelta("m", 0, "late"),
            ),
            pending,
        )
    }

    @Test
    fun decodesInboxEvents() {
        for (type in listOf("session.inbox.enqueued", "session.inbox.delivery.changed")) {
            assertEquals(
                LiNEBREAKServerEvent.InputEnqueued("ses_fixture", null),
                decodeStreamFrame("{\"type\":\"$type\",\"data\":{\"sessionID\":\"ses_fixture\"}}"),
            )
        }
        assertEquals(
            LiNEBREAKServerEvent.InputCancelled("ses_fixture", "msg_cancel"),
            decodeStreamFrame("{\"type\":\"session.inbox.cancelled\",\"data\":{\"sessionID\":\"ses_fixture\",\"inboxID\":\"msg_cancel\"}}"),
        )
        for (type in listOf("session.inbox.delivered")) {
            assertEquals(
                LiNEBREAKServerEvent.InputQueueChanged("ses_fixture", "msg_input"),
                decodeStreamFrame("{\"type\":\"$type\",\"data\":{\"sessionID\":\"ses_fixture\",\"inboxID\":\"msg_input\"}}"),
            )
        }
    }

    /**
     * A V2 server's `session.inbox.enqueued` frame (captured from an isolated server) carries
     * the admitted message, so it shows without an inbox read.
     */
    @Test
    fun enqueuedEventCarriesTheAdmittedMessage() {
        val frame = """{"id":"evt_1","created":1791607104311,"type":"session.inbox.enqueued","location":{"directory":"/tmp/demo"},"data":{"inboxID":"msg_ABC123","sessionID":"ses_demo","item":{"type":"user","payload":{"text":"hello there","metadata":{"displayText":"hi"}},"delivery":"queue"}},"durable":{"aggregateID":"ses_demo","seq":1,"version":1}}"""
        val event = decodeStreamFrame(frame)
        val enqueued = event as? LiNEBREAKServerEvent.InputEnqueued
        val input = enqueued?.input ?: return fail("Expected an enqueued input, got $event")
        assertEquals("ses_demo", enqueued.sessionID)
        assertEquals("msg_ABC123", input.id)
        assertEquals("hello there", input.text)
        assertEquals(LiNEBREAKDelivery.Queue, input.delivery)

        // An item the app can't read leaves the event itself intact.
        val odd = """{"type":"session.inbox.enqueued","data":{"inboxID":"msg_x","sessionID":"ses_demo","item":{"kind":42}}}"""
        assertEquals(LiNEBREAKServerEvent.InputEnqueued("ses_demo", null), decodeStreamFrame(odd))
    }

    @Test
    fun compactionLifecycleInvalidatesOnlyOnStartEndAndFailure() {
        for (type in listOf("session.compaction.started", "session.compaction.ended", "session.compaction.failed")) {
            assertEquals(
                LiNEBREAKServerEvent.MessageInvalidated("ses_compact"),
                decodeStreamFrame("""{"type":"$type","data":{"sessionID":"ses_compact"}}"""),
            )
        }
        assertNull(decodeStreamFrame("""{"type":"session.compaction.delta","data":{"sessionID":"ses_compact","text":"Summary"}}"""))
        assertFalse(LiNEBREAKLiveContentEvent.ReasoningEnded("m", 0).isDurableBoundary)
        assertTrue(TextEnded("m", 0, "hello").isDurableBoundary)
    }

    @Test
    fun catalogUpdatesDecodeAsCatalogChanges() {
        val location = ""","location":{"directory":"/tmp/demo"}"""
        assertEquals(LiNEBREAKServerEvent.ModelsChanged(), decodeStreamFrame("""{"type":"model.updated"$location,"data":{}}"""))
        assertEquals(LiNEBREAKServerEvent.ModelsChanged(), decodeStreamFrame("""{"type":"provider.updated","data":{"providers":[1,2,3]}}"""))
        assertEquals(LiNEBREAKServerEvent.AgentsChanged(), decodeStreamFrame("""{"type":"agent.updated"$location,"data":{}}"""))
        assertEquals(LiNEBREAKServerEvent.ModelsChanged(), decodeStreamFrame("""{"type":"model.updated"}"""))
    }
}
