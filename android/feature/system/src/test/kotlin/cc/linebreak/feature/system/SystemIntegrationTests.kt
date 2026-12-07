package cc.linebreak.feature.system

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.system.intents.AppActionActivity
import cc.linebreak.feature.system.intents.ControlIntents
import cc.linebreak.feature.system.intents.LiNEBREAKControlKind
import cc.linebreak.feature.system.intents.SessionControlValue
import cc.linebreak.feature.system.intents.SessionEntity
import cc.linebreak.feature.system.intents.SystemSearchIndex
import cc.linebreak.feature.system.intents.SystemPromptSender
import cc.linebreak.feature.system.intents.SystemQuickAction
import cc.linebreak.feature.system.intents.controlTarget
import cc.linebreak.feature.system.intents.projectEntities
import cc.linebreak.feature.system.intents.sessionEntities
import cc.linebreak.feature.system.intents.suggestedSessionEntities
import cc.linebreak.server.LiNEBREAKClient
import android.content.Intent
import android.net.Uri
import android.os.Process
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.Locale

private val server = LiNEBREAKServer(url = "https://saved.example", username = "kit", password = "test")
private val otherServer = LiNEBREAKServer(url = "https://other.example", username = "kit", password = "test")
private val serverKey = SessionDirectory.serverKey(server.persistenceID)

private fun directoryServer(lastViewed: String? = "ses_older", pinned: List<String> = emptyList()) = SessionDirectory.Server(
    key = serverKey,
    name = "saved.example",
    lastViewedSessionID = lastViewed,
    pinnedIDs = pinned,
    sessions = listOf(
        SessionDirectory.Session(id = "ses_newer", title = "Fix login", projectID = "prj_app", projectName = "app"),
        SessionDirectory.Session(id = "ses_loose", title = "Scratch", projectID = "global", projectName = null),
        SessionDirectory.Session(id = "ses_older", title = "Older work", projectID = "prj_docs", projectName = "docs"),
    ),
    projects = listOf(SessionDirectory.Project("prj_app", "app", "/work/app"), SessionDirectory.Project("prj_docs", "docs", "/work/docs")),
)

private fun directory(entry: SessionDirectory.Server = directoryServer()): SessionDirectory = SessionDirectory().publish(entry)

class SessionDirectoryTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun serverKeysAreShortStableAndHideTheAddress() {
        assertEquals(SessionDirectory.serverKey(server.persistenceID), serverKey)
        assertEquals(12, serverKey.length)
        assertFalse(serverKey.contains("saved"))
        assertTrue(serverKey != SessionDirectory.serverKey(otherServer.persistenceID))
    }

    @Test
    fun scopedIDsRoundTrip() {
        val scoped = ScopedID(serverKey, "ses_newer")
        assertEquals(scoped, ScopedID.parse(scoped.rawValue))
        assertNull(ScopedID.parse("no-colon"))
        assertNull(ScopedID.parse(":ses_x"))
    }

    @Test
    fun writesAndLoadsFromTheAppGroupFile() {
        val file = File.createTempFile("system-sessions-", ".json")
        try {
            val written = directory()
            written.write(file)
            assertEquals(written, SessionDirectory.load(file))
        } finally {
            file.delete()
        }
    }

    /** Android's `removeServer` returns the new directory, not the removed entry. */
    @Test
    fun removingTheCurrentServerClearsIt() {
        val before = directory()
        assertTrue(serverKey in before.servers)
        val after = before.removeServer(serverKey)
        assertNull(after.current)
        assertTrue(after.servers.isEmpty())
    }
}

/** `spotlightIndexesOnlyTitlesAndProjects` (an AppSearch `GenericDocument`) runs under Robolectric in [SystemEntityQueryFrameworkTests]. */
class SystemEntityQueryTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun suggestionsOfferTheChoicesThenPinnedThenRecents() {
        val suggested = directory(directoryServer(pinned = listOf("ses_older"))).suggestedSessionEntities()
        assertEquals(
            listOf(SessionEntity.LAST_VIEWED_ID, SessionEntity.NEW_SESSION_ID, "$serverKey:ses_older", "$serverKey:ses_newer", "$serverKey:ses_loose"),
            suggested.map { it.id },
        )
        assertEquals("Last Viewed Session", suggested[0].title)
        assertEquals("Older work", suggested[0].detail)
        assertEquals("app", suggested[1].detail)
        assertEquals("docs", suggested[2].detail)
    }

    @Test
    fun lastViewedFallsBackToTheNewestSession() {
        assertEquals("Fix login", SessionEntity.lastViewed(directoryServer(lastViewed = null)).detail)
        assertNull(SessionEntity.lastViewed(null).detail)
    }

    @Test
    fun resolvesStoredIDsFromAnyServer() {
        val otherKey = SessionDirectory.serverKey(otherServer.persistenceID)
        val directory = directory().publish(
            SessionDirectory.Server(
                key = otherKey, name = "other", pinnedIDs = emptyList(),
                sessions = listOf(SessionDirectory.Session(id = "ses_remote", title = "Remote", projectID = "p", projectName = null)),
                projects = emptyList(),
            ),
        )
        val resolved = directory.sessionEntities(listOf("$serverKey:ses_newer", "$otherKey:ses_remote", "$serverKey:ses_gone", SessionEntity.NEW_SESSION_ID))
        assertEquals(listOf("Fix login", "Remote", "New Session"), resolved.map { it.title })
    }

    @Test
    fun searchMatchesTitlesAndProjectsOnTheCurrentServer() {
        val directory = directory()
        assertEquals(listOf("Fix login"), directory.sessionEntities("login").map { it.title })
        assertEquals(listOf("Older work"), directory.sessionEntities("docs").map { it.title })
        assertTrue(directory.sessionEntities("nothing").isEmpty())
        assertTrue(SessionDirectory().sessionEntities("login").isEmpty())
    }

    @Test
    fun projectsResolveAndSearch() {
        val directory = directory()
        assertEquals(listOf("app", "docs"), directory.projectEntities("").map { it.name })
        assertEquals(listOf("docs"), directory.projectEntities("do").map { it.name })
        assertEquals(listOf("docs"), directory.projectEntities(listOf("$serverKey:prj_docs")).map { it.name })
    }

    @Test
    fun entitiesNameTheirActions() {
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), SessionEntity.newSession(null).action())
        val session = SessionEntity.of(directoryServer().sessions[0], serverKey)
        assertEquals(SystemAction(serverKey, SystemAction.Destination.Session("ses_newer")), session.action())
        assertNull(SessionEntity(id = "garbage", title = "", detail = null).action())
    }
}

/**
 * [SystemEntityQueryTests]' index check: Android's Spotlight item is an AppSearch
 * `GenericDocument`, built by [SystemSearchIndex.document] (Robolectric).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemEntityQueryFrameworkTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun spotlightIndexesOnlyTitlesAndProjects() {
        val document = SystemSearchIndex.document(directoryServer().sessions[0], serverKey)
        assertEquals("Fix login", document.getPropertyString("name"))
        assertEquals("app", document.getPropertyString("description"))
        // No message text: only the title, the project, the link and its Open action.
        assertEquals(setOf("name", "description", "url", "potentialActions"), document.propertyNames)
    }
}

/** Android only: App Actions and Ask LiNEBREAK can be started by any app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemCallerTests {
    @get:Rule val isolation = TestIsolationRule()

    private val assistant = "com.google.android.googlequicksearchbox"

    @Test
    fun aReferrerAloneIsNotAnAssistant() {
        val spoofed = Intent().putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://$assistant"))
        val activity = Robolectric.buildActivity(AppActionActivity::class.java, spoofed).get()
        assertEquals(assistant, activity.referrer?.host)
        assertFalse(AppActionActivity.isVerifiedAssistant(activity))
    }

    @Test
    fun onlyTheAssistantsOwnUidCounts() {
        val packages = RuntimeEnvironment.getApplication().packageManager
        shadowOf(packages).setPackagesForUid(10_123, "com.example.other")
        assertFalse(AppActionActivity.isVerifiedAssistant(null, Process.INVALID_UID, packages))
        assertFalse(AppActionActivity.isVerifiedAssistant(assistant, Process.INVALID_UID, packages))
        assertFalse(AppActionActivity.isVerifiedAssistant("com.example.other", 10_123, packages))
        assertFalse(AppActionActivity.isVerifiedAssistant(assistant, 10_123, packages))
    }
}

class SessionControlTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun aControlsChoiceBecomesItsAction() {
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), SystemAction.controlTarget(null))
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), SystemAction.controlTarget(SessionEntity.LAST_VIEWED_ID))
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), SystemAction.controlTarget(SessionEntity.NEW_SESSION_ID))
        assertEquals(SystemAction(serverKey, SystemAction.Destination.Session("ses_older")), SystemAction.controlTarget("$serverKey:ses_older"))
        // An ID that isn't a choice or a scoped session is Last Viewed Session.
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), SystemAction.controlTarget("garbage"))
    }

    @Test
    fun theControlsCopyKeepsPinsRecentsAndLastViewedButNoFolders() {
        val extra = (0 until 60).map { index ->
            SessionDirectory.Session(id = "ses_$index", title = "Work $index", projectID = "prj_app", projectName = "app")
        }
        val base = directoryServer(lastViewed = "ses_older", pinned = listOf("ses_loose"))
        val entry = base.copy(sessions = extra + base.sessions)
        val copy = directory(entry).forControls
        val server = copy.current!!
        assertEquals(SessionDirectory.MAXIMUM_CONTROL_SESSIONS + 2, server.sessions.size)
        assertEquals(listOf("ses_loose"), server.pinned.map { it.id })
        assertEquals("ses_older", server.lastViewed?.id)
        assertEquals(listOf("ses_0", "ses_1", "ses_2"), server.sessions.take(3).map { it.id })
        assertEquals(listOf("app", "docs"), server.projects.map { it.name })
        assertTrue(server.projects.all { it.directory.isEmpty() })
        assertTrue(server.name.isEmpty())
        // The configuration's suggestions and stored choices still resolve.
        assertEquals(listOf("Last Viewed Session", "New Session", "Scratch"), copy.suggestedSessionEntities().take(3).map { it.title })
        assertEquals(listOf("Older work"), copy.sessionEntities(listOf("$serverKey:ses_older")).map { it.title })
        assertEquals("app", SessionEntity.newSession(server).detail)
    }

    @Test
    fun theControlsCopyRoundTripsThroughItsStore() {
        val store = ControlDirectoryStore.inMemory()
        assertNull(store.load())
        store.save(directory().forControls)
        assertEquals(directory().forControls, store.load())
    }

    @Test
    fun aControlNamesItsChoiceAsItReadsNow() {
        val renamed = SessionEntity(id = "$serverKey:ses_older", title = "Old title", detail = "docs")
        val value = SessionControlValue.of(renamed, directory())
        assertEquals("$serverKey:ses_older", value.targetID)
        assertEquals("Older work", value.title)
        assertEquals("docs", value.detail)

        // A session the directory no longer lists keeps the name it was chosen with.
        val gone = SessionEntity(id = "$serverKey:ses_gone", title = "Deleted work", detail = null)
        assertEquals("Deleted work", SessionControlValue.of(gone, directory()).title)

        assertEquals("Last Viewed Session", SessionControlValue.of(null, directory()).title)
        assertNull(SessionControlValue.of(null, directory()).targetID)
        assertEquals("Last Viewed Session", SessionControlValue.of(SessionEntity.lastViewed(null), SessionDirectory()).title)
        val new = SessionControlValue.of(SessionEntity.newSession(null), SessionDirectory())
        assertEquals("New Session", new.title)
        assertTrue(new.isNewSession)
    }

    /** Android's `perform` returns the action `SystemActionActivity` posts. */
    @Test
    fun controlIntentsPostTheirChoice() {
        assertEquals(
            SystemAction(serverKey, SystemAction.Destination.Session("ses_newer")),
            ControlIntents.perform(LiNEBREAKControlKind.OPEN_SESSION, "$serverKey:ses_newer"),
        )
        assertEquals(
            SystemAction(destination = SystemAction.Destination.LastViewed),
            ControlIntents.perform(LiNEBREAKControlKind.OPEN_SESSION, null),
        )
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), ControlIntents.perform(LiNEBREAKControlKind.OPEN_SESSION, SessionEntity.NEW_SESSION_ID))
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), ControlIntents.perform(LiNEBREAKControlKind.NEW_SESSION, null))
    }
}

class SystemActionTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun linksOpenSessionsAndDrafts() {
        assertEquals(SystemAction(serverKey, SystemAction.Destination.Session("ses_newer")), SystemAction.fromUrl("linebreak://session/ses_newer?server=$serverKey"))
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft("prj_app")), SystemAction.fromUrl("linebreak://new-session?project=prj_app"))
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), SystemAction.fromUrl("linebreak://last-session"))
    }

    @Test
    fun linksNameServersByAddress() {
        val session = SystemAction("https://home.example", SystemAction.Destination.Session("ses_x"))
        assertEquals(session, SystemAction.fromUrl("linebreak://session/ses_x?server=https%3A%2F%2Fhome.example"))
        assertEquals(session, SystemAction.fromUrl("linebreak://server/aHR0cHM6Ly9ob21lLmV4YW1wbGU/session/ses_x"))
        assertEquals(SystemAction("https://home.example", SystemAction.Destination.LastViewed), SystemAction.fromUrl("linebreak://server/aHR0cHM6Ly9ob21lLmV4YW1wbGU"))
        assertNull(SystemAction.fromUrl("linebreak://server/aHR0cHM6Ly9ob21lLmV4YW1wbGU/files/x"))
    }

    @Test
    fun linksNeverStartCalls() {
        assertNull(SystemAction.fromUrl("linebreak://call"))
        assertNull(SystemAction.fromUrl("https://session/ses_x"))
        assertNull(SystemAction.fromUrl("linebreak://session"))
    }

    @Test
    fun spotlightIdentifiersAreScopedSessions() {
        assertEquals(SystemAction(serverKey, SystemAction.Destination.Session("ses_newer")), SystemAction.fromScopedIdentifier("$serverKey:ses_newer"))
        assertNull(SystemAction.fromScopedIdentifier("ses_newer"))
    }

    @Test
    fun theInboxHoldsActionsUntilSomeoneListens() = runBlocking {
        val inbox = SystemActionInbox()
        inbox.post(SystemAction(destination = SystemAction.Destination.LastViewed))
        val actions = inbox.actions().produceIn(this)
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), actions.receive())
        inbox.post(SystemAction(destination = SystemAction.Destination.Draft(null)))
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), actions.receive())
        actions.cancel()
    }

    @Test
    fun aNewListenerReplacesTheOld() = runBlocking {
        val inbox = SystemActionInbox()
        val first = inbox.actions().produceIn(this)
        repeat(5) { yield() }
        val second = inbox.actions().produceIn(this)
        repeat(5) { yield() }
        inbox.post(SystemAction(destination = SystemAction.Destination.LastViewed))
        assertNull(first.receiveCatching().getOrNull())
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), second.receive())
        second.cancel()
    }
}

class QuickActionTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun recentSessionsFillTheFourSlots() {
        val items = SystemQuickAction.items(directoryServer())
        assertEquals(List(3) { SystemQuickAction.Kind.OpenSession }, items.map { it.kind })
        assertEquals(listOf("Fix login", "Scratch", "Older work"), items.map { it.title })
        assertEquals(listOf("app", null, "docs"), items.map { it.subtitle })
        assertEquals(SystemQuickAction.LIMIT, items.size + SystemQuickAction.STATIC_COUNT)
    }

    @Test
    fun noServerNoDynamicItems() {
        assertTrue(SystemQuickAction.items(null).isEmpty())
    }

    @Test
    fun tappedItemsBecomeActions() {
        for (item in SystemQuickAction.items(directoryServer())) {
            assertEquals(item.action, SystemQuickAction.action(item.kind.rawValue, item.userInfo))
        }
        assertNull(SystemQuickAction.action("cc.linebreak.app.start-call", mapOf("server" to serverKey)))
        // The static New Session item carries no user info.
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), SystemQuickAction.action("cc.linebreak.app.new-session", null))
        assertNull(SystemQuickAction.action("cc.linebreak.app.open-session", null))
        assertNull(SystemQuickAction.action("com.example.other", null))
    }
}

class SystemPromptSenderTests {
    @get:Rule val isolation = TestIsolationRule()

    private class Sent {
        val prompts = mutableListOf<Triple<String, String, LiNEBREAKDelivery?>>()
        val created = mutableListOf<String>()
    }

    private fun client(sent: Sent): LiNEBREAKClient = LiNEBREAKClient.testValue.copy(
        sendDeliveredPrompt = { requested, sessionID, text, delivery ->
            assertEquals(server, requested)
            sent.prompts += Triple(sessionID, text, delivery)
            "msg_1"
        },
        createSession = { requested, directory, _ ->
            assertEquals(server, requested)
            sent.created += directory
            LiNEBREAKSession(id = "ses_created", serverTitle = "New session", projectID = "prj_app", directory = directory, updatedAt = Instant.now())
        },
    )

    @Test
    fun sendsToAChosenSessionWithItsDelivery() = runBlocking {
        val sent = Sent()
        val result = SystemPromptSender.send(" Ship it ", "$serverKey:ses_newer", LiNEBREAKDelivery.Queue, directory(), listOf(otherServer, server), client(sent))
        assertEquals(listOf("ses_newer"), sent.prompts.map { it.first })
        assertEquals(listOf("Ship it"), sent.prompts.map { it.second })
        assertEquals(listOf(LiNEBREAKDelivery.Queue), sent.prompts.map { it.third })
        assertEquals("Queued for “Fix login”", result.confirmation)
    }

    @Test
    fun defaultsToTheLastViewedSession() = runBlocking {
        val sent = Sent()
        val result = SystemPromptSender.send("Hi", null, LiNEBREAKDelivery.Steer, directory(), listOf(server), client(sent))
        assertEquals(listOf("ses_older"), sent.prompts.map { it.first })
        assertEquals("Sent to “Older work”", result.confirmation)
    }

    @Test
    fun newSessionStartsInTheMostRecentProject() = runBlocking {
        val sent = Sent()
        val result = SystemPromptSender.send("Hi", SessionEntity.NEW_SESSION_ID, LiNEBREAKDelivery.Steer, directory(), listOf(server), client(sent))
        assertEquals(listOf("/work/app"), sent.created)
        assertEquals(listOf("ses_created"), sent.prompts.map { it.first })
        assertEquals("Started a new session in app", result.confirmation)
    }

    @Test
    fun explainsWhatsMissing() = runBlocking {
        val sent = Sent()
        try {
            SystemPromptSender.send("Hi", null, LiNEBREAKDelivery.Steer, directory(), listOf(otherServer), client(sent))
            fail("Expected noServer")
        } catch (failure: SystemPromptSender.Failure) {
            assertEquals(SystemPromptSender.Failure.noServer, failure)
        }
        try {
            SystemPromptSender.send("  ", null, LiNEBREAKDelivery.Steer, directory(), listOf(server), client(sent))
            fail("Expected emptyMessage")
        } catch (failure: SystemPromptSender.Failure) {
            assertEquals(SystemPromptSender.Failure.emptyMessage, failure)
        }
        assertTrue(sent.prompts.isEmpty())
    }
}

/** The publisher's scope runs on the test's virtual clock here. */
class SystemPublisherTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun entry(key: String, title: String = "Work") = SessionDirectory.Server(
        key = key, name = key, pinnedIDs = emptyList(),
        sessions = listOf(SessionDirectory.Session(id = "ses_$key", title = title, projectID = "p", projectName = null)),
        projects = emptyList(),
    )

    private val publishers = Job()

    /** The test dispatcher's scope, so its debounce runs on virtual time; each test cancels it when done. */
    private fun TestScope.publisherScope(): CoroutineScope = CoroutineScope(coroutineContext + publishers)

    @Test
    fun removingAServerCancelsItsPendingPublish() = runTest {
        val jobs = mutableListOf<SystemIntegrationPublisher.Job>()
        val publisher = SystemIntegrationPublisher(delay = kotlin.time.Duration.parse("50ms"), scope = publisherScope()) { jobs += it }
        publisher.schedule(entry("a"))
        publisher.remove("a")
        advanceUntilIdle()
        assertEquals(listOf(SystemIntegrationPublisher.Job.Remove("a")), jobs)
        publishers.cancel()
    }

    @Test
    fun eachServerDebouncesOnItsOwn() = runTest {
        val jobs = mutableListOf<SystemIntegrationPublisher.Job>()
        val publisher = SystemIntegrationPublisher(delay = kotlin.time.Duration.parse("50ms"), scope = publisherScope()) { jobs += it }
        publisher.schedule(entry("a", title = "First"))
        publisher.schedule(entry("b"))
        publisher.schedule(entry("a", title = "Second"))
        advanceUntilIdle()
        assertEquals(2, jobs.size)
        assertTrue(SystemIntegrationPublisher.Job.Publish(entry("b")) in jobs)
        assertTrue(SystemIntegrationPublisher.Job.Publish(entry("a", title = "Second")) in jobs)
        publishers.cancel()
    }

    @Test
    fun aRemovalAfterAPublishRunsAfterIt() = runTest {
        val jobs = mutableListOf<SystemIntegrationPublisher.Job>()
        val publisher = SystemIntegrationPublisher(delay = kotlin.time.Duration.parse("20ms"), scope = publisherScope()) { jobs += it }
        publisher.schedule(entry("a"))
        advanceUntilIdle()
        publisher.remove("a")
        advanceUntilIdle()
        assertEquals(listOf(SystemIntegrationPublisher.Job.Publish(entry("a")), SystemIntegrationPublisher.Job.Remove("a")), jobs)
        publishers.cancel()
    }

    @Test
    fun anEntryThatComesOutTheSameIsntPublishedAgain() = runTest {
        val jobs = mutableListOf<SystemIntegrationPublisher.Job>()
        val publisher = SystemIntegrationPublisher(delay = kotlin.time.Duration.parse("20ms"), scope = publisherScope()) { jobs += it }
        fun publish(entry: SessionDirectory.Server) {
            publisher.schedule(entry)
            advanceUntilIdle()
        }
        // A run's activity: the entry comes out the same each time.
        repeat(5) { publish(entry("a")) }
        assertEquals(1, jobs.size)

        publish(entry("a", title = "Renamed"))
        // Another server, then the first again: it becomes the current one.
        publish(entry("b"))
        publish(entry("a", title = "Renamed"))
        assertEquals(4, jobs.size)

        // A removed server is published afresh.
        publisher.remove("a")
        publish(entry("a", title = "Renamed"))
        assertEquals(
            listOf(SystemIntegrationPublisher.Job.Remove("a"), SystemIntegrationPublisher.Job.Publish(entry("a", title = "Renamed"))),
            jobs.takeLast(2),
        )

        // So does another language: the quick actions' labels change.
        val locale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMAN)
            publish(entry("a", title = "Renamed"))
        } finally {
            Locale.setDefault(locale)
        }
        assertEquals(7, jobs.size)
        publishers.cancel()
    }
}
