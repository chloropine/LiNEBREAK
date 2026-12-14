package cc.linebreak.server

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.withDependenciesSuspending
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.live.LOCATION_BOOT_TIMEOUT
import cc.linebreak.server.live.WAIT_POLL_TIMEOUT
import cc.linebreak.server.live.awaitResponse
import cc.linebreak.server.model.FileReadTarget
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKJob
import cc.linebreak.server.model.LiNEBREAKShell
import cc.linebreak.server.model.LiNEBREAKShellOutputPage
import cc.linebreak.server.testing.WireFixture
import cc.linebreak.server.testing.WireFixture.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody

/** Exact request bodies and failure handling for the live HTTP transport, captured below OkHttp. */
class WireRequestTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private suspend fun <T> withFixture(fixture: WireFixture, block: suspend (WireFixture) -> T): T =
        try { block(fixture) } finally { fixture.close() }

    private suspend fun expectClientError(block: suspend () -> Unit): LiNEBREAKClientError {
        try {
            block()
        } catch (error: LiNEBREAKClientError) {
            return error
        }
        fail("Expected an LiNEBREAKClientError")
        throw AssertionError()
    }

    @Test
    fun scopedSessionAndGatewayDiscoveryUseTheSameAuthenticatedTransport() = runTest {
        val registry = """{"data":[{"id":"codex","name":"Codex","icon":null,"status":"ready","capabilities":["create"]},
            {"id":"claude","name":"Claude Code","icon":"/icon","status":"auth_required","capabilities":[]},
            {"id":"mock","name":"Mock","icon":null,"status":"unavailable","capabilities":[]}]}"""
        val session = """{"data":{"id":"ses_1","projectID":"p","readOnly":true,"time":{"updated":1},"location":{"directory":"/work"}}}"""
        withFixture(WireFixture { request ->
            when (request.path) {
                "/api/harnesses" -> Reply.Json(200, registry)
                "/api/session/ses_1" -> Reply.Json(200, session)
                else -> Reply.status(204)
            }
        }) { fixture ->
            val server = fixture.server.copy(harnessID = "codex", username = "", password = "", headers = listOf(
                LiNEBREAKServer.Header("Authorization", "Bearer example"), LiNEBREAKServer.Header("x-linebreak-harness", "foreign"),
            ))
            val client = LiNEBREAKClient.liveValue
            val harnesses = client.harnesses(server)
            assertEquals(listOf(HarnessStatus.Ready, HarnessStatus.AuthRequired, HarnessStatus.Unavailable), harnesses.map { it.status })
            assertEquals(HarnessInfo("codex", "Codex", null, HarnessStatus.Ready, listOf("create")), harnesses.first())
            assertTrue(client.getSession(server, "ses_1").readOnly)
            client.replyPermission(server, "ses_1", "per_1", cc.linebreak.server.model.LiNEBREAKPermissionReply.Once, null, "choice")
            assertEquals(json("""{"decision":"once","optionID":"choice"}"""), fixture.requests.last().json())
            client.setPushSessionMuted(server, "phone", "ses_1", false)
            client.removePushDevice(server, "phone")
            assertEquals(listOf(null, "codex", "codex", "codex", null), fixture.requests.map { it.header(LiNEBREAKServer.HARNESS_HEADER) })
            for (request in fixture.requests) {
                assertEquals("Bearer example", request.header("Authorization"))
                assertEquals("1", request.header("X-LiNEBREAK-Attempt"))
                assertTrue(!request.header("X-LiNEBREAK-Op").isNullOrEmpty())
                assertTrue(!request.header("X-LiNEBREAK-Req").isNullOrEmpty())
                assertEquals("experimental-media-uri", request.header("X-LiNEBREAK-Capabilities"))
            }
            for (path in listOf("/api/event", "/api/info", "/auth/connect/example", "/api/experimental/push", "/api/update")) {
                val request = server.authorize(okhttp3.Request.Builder().url(server.endpoint(path)!!)).build()
                assertNull(request.header(LiNEBREAKServer.HARNESS_HEADER))
            }
            assertEquals("codex", server.fileReadRequest("/work", "image.png")!!.header(LiNEBREAKServer.HARNESS_HEADER))
            assertNull(server.copy(harnessID = null).fileReadRequest("/work", "image.png")!!.header(LiNEBREAKServer.HARNESS_HEADER))
        }
    }

    @Test
    fun modelVariantSelectionUsesAScopedPostWithTheExactVariantID() = runTest {
        withFixture(WireFixture { Reply.status(204) }) { fixture ->
            val server = fixture.server.copy(harnessID = "codex")
            val client = LiNEBREAKClient.liveValue
            client.switchModel(server, "ses_1", LiNEBREAKModelRef("gpt", "codex", "xhigh"))
            val request = fixture.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/api/session/ses_1/model", request.path)
            assertEquals("codex", request.header(LiNEBREAKServer.HARNESS_HEADER))
            assertEquals(json("""{"model":{"id":"gpt","providerID":"codex","variant":"xhigh"}}"""), request.json())
        }
    }

    @Test
    fun gatewayUpdateEndpointsOmitHarnessHeaderAndEncodeBody() = runTest {
        withFixture(WireFixture { request ->
            when (request.route) {
                "GET /api/update" -> Reply.Json(
                    200,
                    """{"current":"0.2.0","latest":"0.3.0","updateAvailable":true,"canSelfUpdate":true,"restartMode":"systemd","inProgress":false,"activeSessions":1,"notes":"Highlights"}""",
                )
                "POST /api/update" -> Reply.Json(
                    200,
                    """{"updated":true,"from":"0.2.0","to":"0.3.0","restarting":true,"restartMode":"systemd","pid":4242}""",
                )
                "GET /api/info" -> Reply.Json(
                    200,
                    """{"version":"0.3.0","pid":5151,"urls":[],"paths":{"tmp":"/tmp"}}""",
                )
                else -> Reply.status(404)
            }
        }) { fixture ->
            val server = fixture.server.copy(harnessID = "codex")
            val client = LiNEBREAKClient.liveValue

            val status = client.gatewayUpdateStatus(server, true)
            assertEquals("0.2.0", status.current)
            assertEquals("0.3.0", status.latest)
            assertTrue(status.updateAvailable)
            assertTrue(status.canSelfUpdate)
            assertEquals(1, status.activeSessions)
            assertEquals("Highlights", status.notes)

            val applied = client.applyGatewayUpdate(server, true)
            assertTrue(applied.updated)
            assertTrue(applied.restarting)
            assertEquals("0.3.0", applied.to)
            assertEquals(4242L, applied.pid)

            val info = client.serverInfo(server)
            assertEquals("0.3.0", info.version)
            assertEquals(5151L, info.pid)

            assertEquals(listOf(null, null, null), fixture.requests.map { it.header(LiNEBREAKServer.HARNESS_HEADER) })
            assertEquals("refresh=true", fixture.requests[0].query)
            assertEquals(json("""{"allowActiveSessions":true}"""), fixture.requests[1].json())
        }
    }

    @Test
    fun gatewayControlUsesPairedCredentialsWithoutAHarness() = runTest {
        val source = "[server]\nlisten = '127.0.0.1:4096'\n"
        val config = """{"path":"~/.linebreak/config.toml","text":"[server]\nlisten = '127.0.0.1:4096'\n","revision":"rev","restartRequired":false}"""
        withFixture(WireFixture { request ->
            when (request.route) {
                "GET /api/control" -> Reply.Json(200, """{"managedService":true}""")
                "GET /api/control/config", "PUT /api/control/config" -> Reply.Json(200, config)
                "POST /api/control" -> Reply.Json(200, """{"pid":4242}""")
                else -> Reply.status(404)
            }
        }) { fixture ->
            val server = fixture.server.copy(harnessID = "codex", needsHarnessSelection = true, paired = true)
            val client = LiNEBREAKClient.liveValue
            assertTrue(client.gatewayControl(server).managedService)
            val current = client.gatewayConfig(server)
            assertEquals(source, current.text)
            client.saveGatewayConfig(server, current.text, current.revision)
            val result = client.controlGatewayService(server, cc.linebreak.server.model.LiNEBREAKServiceAction.Restart)
            assertEquals(4242L, result.pid)
            assertEquals(json("""{"text":"[server]\nlisten = '127.0.0.1:4096'\n","revision":"rev"}"""), fixture.requests[2].json())
            assertEquals(json("""{"action":"restart"}"""), fixture.requests[3].json())
            for (request in fixture.requests) {
                assertNull(request.header(LiNEBREAKServer.HARNESS_HEADER))
                assertEquals(server.basicAuthorization, request.header("Authorization"))
            }
        }
    }

    @Test
    fun scopedErrorsKeepTheirWireDiscriminator() = runTest {
        for (tag in GatewayErrorTag.entries) {
            withFixture(WireFixture { Reply.Json(tag.status, """{"_tag":"$tag"}""") }) { fixture ->
                val error = expectClientError { LiNEBREAKClient.liveValue.getSession(fixture.server, "ses_1") }
                assertEquals(tag, error.tag)
                assertEquals(tag.status, error.statusCode)
            }
        }
    }

    @Test
    fun basicPasswordRequiresAnExplicitUsername() {
        val server = LiNEBREAKServer("https://box.example", "   ", "password")
        org.junit.Assert.assertThrows(LiNEBREAKClientError::class.java) { server.basicAuthorization }
        assertEquals("Basic " + Base64.getEncoder().encodeToString("mobile:password".toByteArray()),
            server.copy(username = "mobile").basicAuthorization)
        assertNull(server.copy(password = "").basicAuthorization)
    }

    @Test
    fun aSendToAFolderThatIsGoneSaysSo() = runTest {
        val body = """{"_tag":"LocationNotFoundError","location":{"directory":"/work/linked"},"message":"Location not found: /work/linked"}"""
        withFixture(WireFixture { Reply.Json(404, body) }) { fixture ->
            val error = expectClientError {
                LiNEBREAKClient.liveValue.sendPrompt(fixture.server, "ses_1", "hello", emptyList(), emptyList(), "msg_1", LiNEBREAKDelivery.Steer)
            }
            assertTrue(error.isLocationMissing)
            assertEquals(404, error.statusCode)
            assertEquals(LiNEBREAKClientError.FOLDER_GONE_MESSAGE, error.message)
        }
        // A bare 404 (a missing route or message) isn't a missing folder.
        assertFalse(LiNEBREAKClientError.isLocationMissing(status = 404, body = ByteArray(0)))
        assertFalse(LiNEBREAKClientError.isLocationMissing(status = 404, body = """{"_tag":"NotFoundError"}""".encodeToByteArray()))
        assertFalse(LiNEBREAKClientError.isLocationMissing(status = 400, body = """{"_tag":"LocationNotFoundError"}""".encodeToByteArray()))
    }

    @Test
    fun movingASessionPostsItsNewFolderOnce() = runTest {
        withFixture(WireFixture { Reply.status(204) }) { fixture ->
            LiNEBREAKClient.liveValue.moveSession(fixture.server, "ses_1", "/work/repo")

            val request = fixture.requests.first()
            assertEquals(1, fixture.requests.size)
            assertEquals("POST /api/session/ses_1/move", request.route)
            assertEquals(json("""{"directory":"/work/repo"}"""), request.json())
        }
    }

    @Test
    fun pushRegistrationSendsTheCallbackAndReadsTheServerKey() = runTest {
        withFixture(WireFixture { Reply.Json(200, """{"data":{"publicKey":"server-public"}}""") }) { fixture ->
            val url = "https://relay.example/v2/notify/sealed"
            val key = LiNEBREAKClient.liveValue.registerPushDevice(fixture.server, "device", url, 1795644290720, "phone-public", "Pixel 8", "attention")
            assertEquals("server-public", key)
            val request = fixture.requests.first()
            assertEquals("PUT /api/experimental/push/device/device", request.route)
            assertEquals(
                json("""{"callbackURL":"$url","expiresAt":1795644290720,"publicKey":"phone-public","platform":"android","name":"Pixel 8","settings":{"default":"attention"}}"""),
                request.json(),
            )
        }
    }

    @Test
    fun mutingASessionsPushesSetsThisPhonesBellToNone() = runTest {
        withFixture(WireFixture { Reply.Json(200, """{"data":{"level":"none"}}""") }) { fixture ->
            LiNEBREAKClient.liveValue.setPushSessionMuted(fixture.server, "device", "ses_1", true)
            val request = fixture.requests.first()
            assertEquals("PUT /api/experimental/push/device/device/session/ses_1", request.route)
            assertEquals(json("""{"level":"none"}"""), request.json())
        }
        withFixture(WireFixture { Reply.status(204) }) { fixture ->
            LiNEBREAKClient.liveValue.setPushSessionMuted(fixture.server, "device", "ses_1", false)
            assertEquals("DELETE /api/experimental/push/device/device/session/ses_1", fixture.requests.first().route)
        }
    }

    @Test
    fun mutedPushSessionsAreThisPhonesBellsAtNone() = runTest {
        val reply = """{"data":{"settings":{"default":"all"},"sessions":{"ses_shared":{"level":"none"}},"devices":[
            {"id":"other","name":"Tablet","platform":"android","settings":{"default":"all"},"paused":false,"sessions":{"ses_other":{"level":"none"}}},
            {"id":"device","name":"Pixel 8","platform":"android","settings":{"default":"all"},"paused":false,"sessions":{"ses_1":{"level":"none"},"ses_2":{"level":"all","until":1795644290720}}}
        ]}}"""
        withFixture(WireFixture { Reply.Json(200, reply) }) { fixture ->
            assertEquals(setOf("ses_1"), LiNEBREAKClient.liveValue.mutedPushSessions(fixture.server, "device"))
            assertEquals("GET /api/experimental/push", fixture.requests.first().route)
            assertEquals(null, LiNEBREAKClient.liveValue.mutedPushSessions(fixture.server, "unregistered"))
        }
    }

    /** Stop asks the server to resume steering messages, as the web app and the TUI do, and reads whether a run was going. */
    @Test
    fun interruptResumesSteeringAndReadsWhetherARunWasGoing() = runTest {
        for (interrupted in listOf(true, false)) {
            withFixture(WireFixture { Reply.Json(200, """{"interrupted":$interrupted}""") }) { fixture ->
                val result = LiNEBREAKClient.liveValue.interrupt(fixture.server, "ses_1")

                assertEquals(interrupted, result)
                val request = fixture.requests.first()
                assertEquals(1, fixture.requests.size)
                assertEquals("POST", request.method)
                assertEquals("/api/session/ses_1/interrupt", request.path)
                assertEquals(listOf("resume" to "true"), request.queryItems)
            }
        }
    }

    @Test
    fun interruptWithoutItsAnswerIsAnError() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            expectClientError { LiNEBREAKClient.liveValue.interrupt(fixture.server, "ses_1") }
        }
    }

    @Test
    fun sendsWithoutACallbackCarryNoNotificationMetadata() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            LiNEBREAKClient.liveValue.sendDeliveredPrompt(fixture.server, "ses_1", "steer", LiNEBREAKDelivery.Steer)

            val body = fixture.requests.first().json()
            assertNull(body["metadata"])
        }
    }

    @Test
    fun composerPromptPostsFilesAndExplicitDelivery() = runTest {
        for (delivery in listOf(LiNEBREAKDelivery.Steer, LiNEBREAKDelivery.Queue)) {
            withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
                val image = LiNEBREAKOutgoingAttachment(
                    data = byteArrayOf(1, 2), mime = "image/png", videoDuration = 4.0,
                    localVideoURI = "content://media/example/movie",
                )

                LiNEBREAKClient.liveValue.sendPrompt(fixture.server, "ses_1", "hello", listOf(image), emptyList(), "msg_1", delivery)

                val request = fixture.requests.first()
                assertEquals(1, fixture.requests.size)
                assertEquals("POST", request.method)
                assertEquals("/api/session/ses_1/prompt", request.path)
                assertEquals(
                    json("""{"id":"msg_1","text":"hello","files":[{"uri":"${image.dataURL}"}],"delivery":"${delivery.rawValue}"}"""),
                    request.json(),
                )
            }
        }
    }

    @Test
    fun voicePromptPostsDeliveryWithGeneratedID() = runTest {
        withFixture(WireFixture { Reply.Json(200, "{}") }) { fixture ->
            val messageID = LiNEBREAKClient.liveValue.sendDeliveredPrompt(fixture.server, "ses_1", "steer", LiNEBREAKDelivery.Steer)

            val request = fixture.requests.first()
            assertTrue(messageID.startsWith("msg_"))
            assertEquals("/api/session/ses_1/prompt", request.path)
            assertEquals(json("""{"id":"$messageID","text":"steer","delivery":"steer"}"""), request.json())
        }
    }

    @Test
    fun runningShellsReadOnlyTheSessionLocation() = runTest {
        val fixture = WireFixture {
            Reply.Json(200, """{"location":{"directory":"/a b"},"data":[{"id":"sh_1","status":"running","command":"bun dev","cwd":"/a b","shell":"/bin/zsh","file":"/tmp/o","metadata":{"sessionID":"ses_1"},"time":{"started":1}},{"id":"sh_2","status":"exited","command":"ls","cwd":"/a b","shell":"/bin/zsh","file":"/tmp/p","metadata":{},"time":{"started":1}}]}""")
        }
        withFixture(fixture) {
            val shells = LiNEBREAKClient.liveValue.runningShells(fixture.server, "/a b")

            assertEquals(
                listOf(LiNEBREAKShell(id = "sh_1", command = "bun dev", sessionID = "ses_1", isListed = true, startedAt = Instant.ofEpochMilli(1))),
                shells,
            )
            val request = fixture.requests.first()
            assertEquals("GET", request.method)
            assertEquals("/api/shell", request.path)
            assertEquals(listOf("location[directory]" to "/a b"), request.queryItems)
        }
    }

    @Test
    fun runningJobsReadTheSessionTreeAndCancelPosts() = runTest {
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "GET" to "/api/experimental/job" -> Reply.Json(
                    200,
                    """{"data":[{"kind":"codemode","id":"cm_1","sessionID":"ses_1","status":"running","time":{"started":5}},{"kind":"subagent","id":"job_2","sessionID":"ses_1","status":"running","childSessionID":"ses_2","agent":"general","description":"Look","time":{"started":6}}]}""",
                )
                else -> Reply.Json(204, "")
            }
        }
        withFixture(fixture) {
            val jobs = LiNEBREAKClient.liveValue.runningJobs(fixture.server, "ses_1")
            assertEquals(
                listOf(
                    LiNEBREAKJob(id = "cm_1", kind = LiNEBREAKJob.Kind.CodeMode, sessionID = "ses_1", isRunning = true, startedAt = Instant.ofEpochMilli(5)),
                    LiNEBREAKJob(
                        id = "job_2", kind = LiNEBREAKJob.Kind.Subagent, sessionID = "ses_1", isRunning = true,
                        childSessionID = "ses_2", startedAt = Instant.ofEpochMilli(6),
                    ),
                ),
                jobs,
            )
            LiNEBREAKClient.liveValue.cancelJob(fixture.server, "cm_1")

            val requests = fixture.requests
            assertEquals(listOf("GET /api/experimental/job", "POST /api/experimental/job/cm_1/cancel"), requests.map { it.route })
            assertEquals(listOf("sessionID" to "ses_1", "descendants" to "true", "status" to "running"), requests[0].queryItems)
            assertTrue(requests[1].queryItems.isEmpty())
        }
    }

    @Test
    fun shellDetailOutputAndStopUseTheShellRoutes() = runTest {
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "GET" to "/api/shell/sh_1" ->
                    Reply.Json(200, """{"location":{"directory":"/a b"},"data":{"id":"sh_1","status":"exited","command":"bun test","cwd":"/a b","shell":"/bin/zsh","file":"/tmp/o","exit":1,"metadata":{"sessionID":"ses_1"},"time":{"started":1000,"completed":4000}}}""")
                "GET" to "/api/shell/sh_1/output" ->
                    Reply.Json(200, """{"location":{"directory":"/a b"},"data":{"output":"FAIL\n","cursor":105,"size":105,"truncated":false}}""")
                else -> Reply.Json(204, "")
            }
        }
        withFixture(fixture) {
            val shell = LiNEBREAKClient.liveValue.shell(fixture.server, "/a b", "sh_1")
            assertEquals(LiNEBREAKShell.Status.Exited, shell.status)
            assertEquals(1, shell.exitCode)
            assertEquals(Instant.ofEpochSecond(1), shell.startedAt)
            assertEquals(Instant.ofEpochSecond(4), shell.completedAt)
            val page = LiNEBREAKClient.liveValue.shellOutput(fixture.server, "/a b", "sh_1", 100, 65_536)
            assertEquals(LiNEBREAKShellOutputPage(output = "FAIL\n", cursor = 105, size = 105), page)
            LiNEBREAKClient.liveValue.stopShell(fixture.server, "/a b", "sh_1")
            LiNEBREAKClient.liveValue.moveToBackground(fixture.server, "ses_1")

            val requests = fixture.requests
            assertEquals(
                listOf("GET /api/shell/sh_1", "GET /api/shell/sh_1/output", "DELETE /api/shell/sh_1", "POST /api/session/ses_1/background"),
                requests.map { it.route },
            )
            assertEquals(
                listOf("location[directory]" to "/a b", "cursor" to "100", "limit" to "65536"),
                requests[1].queryItems,
            )
            assertEquals(listOf("location[directory]" to "/a b"), requests[2].queryItems)
        }
    }

    @Test
    fun serverEndpointReplacesPathQueryAndFragment() {
        val server = LiNEBREAKServer(url = "  https://host.example:4096/base?token=x#part \n", username = "u", password = "p")
        assertEquals("https://host.example:4096/api/event", server.endpoint("/api/event")?.toString())
        assertEquals(
            "https://host.example:4096/api/model?directory=/a%20b",
            server.endpoint("/api/model", listOf("directory" to "/a b"))?.toString(),
        )
        assertEquals("Basic " + Base64.getEncoder().encodeToString("u:p".toByteArray()), server.basicAuthorization)
        assertNull(LiNEBREAKServer(url = "https://host.example", username = "u", password = "").basicAuthorization)
        for (url in listOf("ftp://example.invalid", "https://", "not a url")) {
            assertNull(url, LiNEBREAKServer(url = url, username = "", password = "").endpoint("/api/event"))
        }
    }

    @Test
    fun imageRequestReadsProjectFilesThroughTheServer() {
        val server = LiNEBREAKServer(url = "https://host.example:4096", username = "u", password = "p")
        val file = server.imageRequest("/work/proj/shots/a b/ü 100%.png", "/work/proj")
        assertEquals(
            "https://host.example:4096/api/fs/read/shots/a%20b/%C3%BC%20100%25.png?location%5Bdirectory%5D=/work/proj",
            file?.url?.toString(),
        )
        assertEquals(server.basicAuthorization, file?.header("Authorization"))
        fun decodedPath(source: String) = server.imageRequest(source, "/work/proj")?.url?.let { "/" + it.pathSegments.joinToString("/") }
        assertEquals("/api/fs/read/a b.png", decodedPath("file:///work/proj/a%20b.png"))
        assertEquals("/api/fs/read/docs/x.png", decodedPath("sandbox:docs/x.png"))
        assertNull(server.imageRequest("/elsewhere/x.png", "/work/proj"))
        assertNull(server.imageRequest("x.png", null))

        val remote = server.imageRequest("https://cdn.example/x.png", null)
        assertEquals("https://cdn.example/x.png", remote?.url?.toString())
        assertNull(remote?.header("Authorization"))
    }

    @Test
    fun retryReadsAnOutsideMarkdownImageFromItsOwnFolderAgain() = runTest {
        withFixture(WireFixture { Reply.status(404) }) { fixture ->
            val client = LiNEBREAKClient.testValue
            val target = FileReadTarget("/elsewhere", "missing.png")
            repeat(2) {
                assertNull(client.markdownImage(fixture.server, "/work/proj", "/elsewhere/missing.png", target))
            }
            assertEquals(2, fixture.requests.size)
            for (request in fixture.requests) {
                assertEquals("GET /api/fs/read/missing.png", request.route)
                assertEquals(listOf("location[directory]" to "/elsewhere"), request.queryItems)
            }
        }
    }

    @Test
    fun assistantReplyStopsAtNextUserMessage() = runTest {
        fun message(id: String, type: String, text: String?): String {
            val part = if (text == null) """{"type":"text"}""" else """{"type":"text","text":${Json.encodeToString(String.serializer(), text)}}"""
            return """{"id":"$id","type":"$type","time":{"created":1},"content":[$part]}"""
        }
        val body = """{"data":[""" + listOf(
            message("msg_a4", "assistant", "Final answer for third request."),
            message("msg_a3", "assistant", null),
            message("msg_3", "user", "Third request"),
            message("msg_a2", "assistant", "Interim answer for second request."),
            message("msg_2", "user", "Second request"),
            message("msg_a1", "assistant", null),
            message("msg_1", "user", "First request"),
        ).joinToString(",") + "]}"
        withFixture(WireFixture { Reply.Json(200, body) }) { fixture ->
            val first = LiNEBREAKClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_1")
            val second = LiNEBREAKClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_2")
            val third = LiNEBREAKClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_3")

            assertNull("An unanswered prompt does not use a later prompt's reply", first)
            assertEquals("Interim answer for second request.", second)
            assertEquals("Final answer for third request.", third)
        }
    }

    @Test
    fun waitForIdleRewaitsWhenWaitTimesOutWhileSessionRemainsActive() = runTest {
        val waitAttempts = AtomicInteger(0)
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" ->
                    if (waitAttempts.incrementAndGet() < 3) Reply.Json(500, "{}") else Reply.Json(204, "")
                "GET" to "/api/session/active" -> Reply.Json(200, """{"data":{"ses_1":{"type":"busy"}}}""")
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
                LiNEBREAKClient.liveValue.waitForIdle(fixture.server, "ses_1")
            }
            assertEquals(3, waitAttempts.get())
        }
    }

    @Test
    fun waitForIdleDoesNotRetryClientErrorsAndBoundsFastActiveRetries() = runTest {
        val fourXXAttempts = AtomicInteger(0)
        val activeChecks = AtomicInteger(0)
        val nonRetryable = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" -> {
                    fourXXAttempts.incrementAndGet()
                    Reply.Json(404, "{}")
                }
                "GET" to "/api/session/active" -> {
                    activeChecks.incrementAndGet()
                    Reply.Json(200, """{"data":{"ses_1":{"type":"busy"}}}""")
                }
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(nonRetryable) {
            expectClientError { LiNEBREAKClient.liveValue.waitForIdle(nonRetryable.server, "ses_1") }
            assertEquals("4xx (other than 408/429) must not retry", 1, fourXXAttempts.get())
            assertEquals(0, activeChecks.get())
        }

        val fastFailAttempts = AtomicInteger(0)
        val wedgedActiveChecks = AtomicInteger(0)
        val wedged = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" -> {
                    fastFailAttempts.incrementAndGet()
                    Reply.Json(500, "{}")
                }
                "GET" to "/api/session/active" -> {
                    wedgedActiveChecks.incrementAndGet()
                    Reply.Json(200, """{"data":{"ses_1":{"type":"busy"}}}""")
                }
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(wedged) {
            expectClientError {
                withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
                    LiNEBREAKClient.liveValue.waitForIdle(wedged.server, "ses_1")
                }
            }
            assertEquals("Fast-failing /wait with active=true must terminate at the pass bound", 12, fastFailAttempts.get())
            assertEquals(11, wedgedActiveChecks.get())
        }
    }

    @Test
    fun waitForIdleReturnsImmediatelyWhenWaitFailsAndSessionIsNoLongerActive() = runTest {
        assertEquals(25.seconds, WAIT_POLL_TIMEOUT)
        val waitAttempts = AtomicInteger(0)
        val activeChecks = AtomicInteger(0)
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "POST" to "/api/experimental/session/ses_1/wait" -> {
                    waitAttempts.incrementAndGet()
                    Reply.Json(502, "{}")
                }
                "GET" to "/api/session/active" -> {
                    activeChecks.incrementAndGet()
                    Reply.Json(200, """{"data":{}}""")
                }
                "GET" to "/api/session/ses_1/message" -> Reply.Json(
                    200,
                    """
                    {"data":[
                      {"id":"msg_a1","type":"assistant","time":{"created":2},"content":[{"type":"text","text":"Finished during the network blip."}]},
                      {"id":"msg_1","type":"user","time":{"created":1},"content":[{"type":"text","text":"Run the tests"}]}
                    ]}
                    """.trimIndent(),
                )
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            withDependenciesSuspending({ this[Clock] = ImmediateClock() }) {
                LiNEBREAKClient.liveValue.waitForIdle(fixture.server, "ses_1")
                val reply = LiNEBREAKClient.liveValue.assistantReply(fixture.server, "ses_1", "msg_1")
                assertEquals("Finished during the network blip.", reply)
            }
            assertEquals(1, waitAttempts.get())
            assertEquals(1, activeChecks.get())
        }
    }

    @Test
    fun modelCatalogUsesLocationBootTimeout() = runTest {
        val fixture = WireFixture { request ->
            when (request.method to request.path) {
                "GET" to "/api/model" -> Reply.Json(
                    200,
                    """{"data":[{"id":"gpt-5.4","modelID":"gpt-5.4","providerID":"openai","name":"GPT-5.4","enabled":true,"status":"active"}]}""",
                )
                "GET" to "/api/model/default" -> Reply.Json(
                    200,
                    """{"data":{"id":"gpt-5.4","modelID":"gpt-5.4","providerID":"openai","name":"GPT-5.4","enabled":true,"status":"active"}}""",
                )
                else -> Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            val catalog = LiNEBREAKClient.liveValue.modelCatalog(fixture.server, "/work/cold-boot")
            assertEquals(listOf("gpt-5.4"), catalog.models.map { it.modelID })
            assertEquals("gpt-5.4", catalog.defaultModel?.modelID)
            assertEquals(listOf("GET /api/model", "GET /api/model/default"), fixture.requests.map { it.route }.sorted())
            assertTrue(fixture.requests.all { it.queryValue("location[directory]") == "/work/cold-boot" })
            assertTrue(fixture.requests.all { it.timeoutInterval == LOCATION_BOOT_TIMEOUT.inWholeMilliseconds / 1000.0 })
        }
    }

    @Test fun homeAttentionAsksHotDirectoriesAtOnce() = runBlocking {
        val fixture = WireFixture { request ->
            if (request.queryValue("location[directory]") == "/booting") {
                Reply.Open(200, "")
            } else if (request.route == "GET /api/permission/request" || request.route == "GET /api/form") {
                Reply.Json(200, """{"data":[]}""")
            } else {
                Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            val held = launch(Dispatchers.Default) { LiNEBREAKClient.liveValue.homeAttention(fixture.server, emptyList(), listOf("/booting", "/ready")) }
            for (attempt in 0 until 500) {
                if (fixture.requests.count { it.queryValue("location[directory]") == "/ready" } >= 2) break
                delay(10)
            }
            held.cancel()
            assertEquals(2, fixture.requests.count { it.queryValue("location[directory]") == "/ready" })
        }
    }

    @Test fun harnessScopedHomeAttentionIssuesSingleUnscopedPair() = runBlocking {
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/permission/request" || request.route == "GET /api/form") {
                Reply.Json(200, """{"data":[]}""")
            } else {
                Reply.Json(404, "{}")
            }
        }
        withFixture(fixture) {
            val scoped = fixture.server.withHarness(HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, emptyList()))
            val attention = LiNEBREAKClient.liveValue.homeAttention(scoped, emptyList(), listOf("/work/a", "/work/b", "/work/c"))
            assertTrue(attention.isEmpty())
            assertEquals(
                listOf("GET /api/form", "GET /api/permission/request"),
                fixture.requests.map { it.route }.sorted(),
            )
            assertTrue(fixture.requests.all { it.queryValue("location[directory]") == null })
        }
    }

    @Test fun modelCatalogReadsTheListAndDefaultTogether() = runBlocking {
        val fixture = WireFixture { request -> if (request.route == "GET /api/model") Reply.Open(200, "") else Reply.Json(200, "{}") }
        withFixture(fixture) {
            val held = launch(Dispatchers.Default) { LiNEBREAKClient.liveValue.modelCatalog(fixture.server, "/work/held") }
            for (attempt in 0 until 500) {
                if (fixture.requests.size >= 2) break
                delay(10)
            }
            held.cancel()
            assertEquals(setOf("GET /api/model", "GET /api/model/default"), fixture.requests.map { it.route }.toSet())
        }

        val failing = WireFixture { request ->
            if (request.route == "GET /api/model") {
                Reply.Json(200, """{"data":[{"id":"gpt-5.4","modelID":"gpt-5.4","providerID":"openai","name":"GPT-5.4","enabled":true,"status":"active"}]}""")
            } else {
                Reply.Json(404, "{}")
            }
        }
        withFixture(failing) {
            val catalog = LiNEBREAKClient.liveValue.modelCatalog(failing.server, "/work/no-default")
            assertEquals(listOf("gpt-5.4"), catalog.models.map { it.modelID })
            assertNull(catalog.defaultModel)
        }
    }

    /**
     * Plain HTTP reaches private networks and overlays only; the live guard refuses the rest as the
     * platform's cleartext refusal, before anything is sent.
     */
    @Test
    fun transportSecurityAllowsPrivateOverlays() {
        val allowed = listOf(
            "http://100.64.0.1:9", "http://100.96.0.1:9", "http://100.127.255.254:9",
            "http://[fc00::1]:9", "http://[fd7a:115c:a1e0::1]:9", "http://[fdff:ffff::1]:9",
            "http://peer.tailnet-0000.ts.net:9", "http://peer.netbird.cloud:9", "http://peer.netbird.selfhosted:9",
            "http://nas.home.arpa:9", "http://build.internal:9",
            // NSAllowsLocalNetworking itself: RFC 1918, loopback, unqualified and .local names.
            "http://10.0.2.2:4096", "http://192.168.1.20:4096", "http://172.31.7.134:4096", "http://127.0.0.1:4096",
            "http://my-mac:4096", "http://my-mac.local:4096",
        )
        val blocked = listOf(
            "http://100.63.255.254:9", "http://100.128.0.1:9", "http://8.8.8.8:9",
            "http://[fbff::1]:9", "http://[fe00::1]:9", "http://[2606:4700:4700::1111]:9",
            "http://linebreak-cleartext-probe.example.com:9", "http://ts.net.example.com:9",
        )
        fun refused(address: String): Boolean {
            val client = okhttp3.OkHttpClient.Builder().addInterceptor(TransportSecurity.interceptor)
                .addInterceptor { chain ->
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(204).message("").body(ByteArray(0).toResponseBody()).build()
                }
                .build()
            return try {
                client.newCall(okhttp3.Request.Builder().url(address).build()).execute().close()
                false
            } catch (error: java.net.UnknownServiceException) {
                error.message.orEmpty().startsWith("CLEARTEXT communication to ")
            }
        }
        for (address in allowed) assertTrue("should allow $address", !refused(address))
        for (address in blocked) assertTrue("should block $address", refused(address))
        assertTrue("HTTPS is never refused", !refused("https://8.8.8.8:9"))
    }

    @Test
    fun aResponseTooLargeToHoldIsAnError() = runBlocking {
        fun call(body: okhttp3.ResponseBody): okhttp3.Call {
            val client = okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("").body(body).build()
                }
                .build()
            return client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:9/api/session/ses_1/message").build())
        }
        val tooLarge = "The server’s response is too large for this device."
        assertEquals(tooLarge, expectClientError { call(ByteArray(17).toResponseBody()).awaitResponse(maxBytes = 16) }.message)
        val streamed = okio.Buffer().write(ByteArray(17)).asResponseBody(contentLength = -1)
        assertEquals(tooLarge, expectClientError { call(streamed).awaitResponse(maxBytes = 16) }.message)
        assertEquals(16, call(ByteArray(16).toResponseBody()).awaitResponse(maxBytes = 16).body.size)
    }
}
