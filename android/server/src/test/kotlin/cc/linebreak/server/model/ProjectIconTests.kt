package cc.linebreak.server.model

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.LiNEBREAKServerEvent
import cc.linebreak.server.live.decodeStreamFrame
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class ProjectIconTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun derivesDisplayNameAndDisambiguatedInitials() {
        // Explicit name wins over repository and canonical folder.
        assertEquals("Board", ProjectMark.displayName(name = "Board", repository = "team-board", canonical = "/src/rewrite"))
        // Repository name from git remote wins when no custom name is set.
        assertEquals("team-board", ProjectMark.displayName(name = null, repository = "team-board", canonical = "/src/rewrite"))
        assertEquals(
            "hex",
            ProjectMark.displayName(name = null, repository = "git@example.com:team/hex.git", canonical = "/Users/kit/code/open-source/voice-control"),
        )
        assertEquals(
            "team-board",
            ProjectMark.displayName(
                name = null,
                repository = "https://github.com/kitlangton/team-board.git",
                canonical = "/Users/kit/code/worktrees/team-board/rewrite",
            ),
        )
        assertEquals("tool", ProjectMark.displayName(name = null, repository = "ssh://git@gitlab.com/group/sub/tool.git/", canonical = "/src/checkout"))
        // Known gaps (`file:` remotes, `host:path` without `user@`, or no remote) fall back to the folder basename.
        assertEquals("rewrite", ProjectMark.displayName(name = null, repository = "file:///tmp/repo.git", canonical = "/src/rewrite/"))
        assertEquals("rewrite", ProjectMark.displayName(name = null, repository = "github.com:acme/team-board.git", canonical = "/src/rewrite/"))
        assertEquals("rewrite", ProjectMark.displayName(name = null, repository = null, canonical = "/src/rewrite/"))
        assertEquals("scrawl", ProjectMark.displayName(name = null, repository = null, canonical = "/Users/kit/code/open-source/scrawl"))

        assertEquals("O", ProjectMark.initial("open-project"))
        assertEquals("L", ProjectMark.initial("linebreak-tools"))
        assertEquals("H", ProjectMark.initial("hex"))
        assertEquals("T", ProjectMark.initial("team-board"))
        assertEquals("K", ProjectMark.initial("knobs"))
        assertEquals("?", ProjectMark.initial(""))
    }

    @Test
    fun decodesProjectIconSchemaAndAppliesOverridePrecedence() {
        val discoveredJSON = """
            {
              "url": "data:image/svg+xml;base64,PHN2Zy8+"
            }
        """.trimIndent()
        val discovered = Json.decodeFromString(LiNEBREAKProjectIconSerializer, discoveredJSON)
        assertEquals("data:image/svg+xml;base64,PHN2Zy8+", discovered.url)
        assertEquals(discovered.url, discovered.resolvedSource)

        // Round-trip through serialization (as used by cachedHomeSnapshots).
        val encoded = Json.encodeToString(LiNEBREAKProjectIconSerializer, discovered)
        val roundTripped = Json.decodeFromString(LiNEBREAKProjectIconSerializer, encoded)
        assertEquals(discovered, roundTripped)
        assertEquals(discovered.url, roundTripped.resolvedSource)

        // Explicit color choice suppresses the supplied URL.
        val colored = LiNEBREAKProjectIcon(url = "https://example.com/icon.png", color = "blue")
        assertNull(colored.resolvedSource)

        // User override wins over color and URL.
        val overridden = LiNEBREAKProjectIcon(url = "https://example.com/icon.png", override = "data:image/png;base64,iVBORw0KGgo=", color = "blue")
        assertEquals("data:image/png;base64,iVBORw0KGgo=", overridden.resolvedSource)
        assertNull(ProjectMark.avatarSource(null))
        assertEquals(discovered.url, ProjectMark.avatarSource(discovered))

        // The superseded discovery proposal must not override the shipped URL or hit a nonexistent route.
        val obsolete = """{"url":"data:current","discovered":{"url":"/api/project/abc/icon?v=1"}}"""
        val current = Json.decodeFromString(LiNEBREAKProjectIconSerializer, obsolete)
        assertEquals("data:current", ProjectMark.avatarSource(current))
    }

    @Test
    fun decodesProjectUpdatedStreamFrame() {
        val frame =
            """{"type":"project.updated","data":{"id":"prj_hex","canonical":"/Users/kit/code/open-source/voice-control","vcs":"git","repository":"hex","icon":{"url":"data:image/svg+xml;base64,PHN2Zy8+"},"time":{"created":1,"updated":2,"active":3},"sandboxes":[]}}"""
        val event = decodeStreamFrame(frame)
        assertEquals(
            LiNEBREAKServerEvent.ProjectUpdated(
                LiNEBREAKProject(
                    id = "prj_hex",
                    name = "hex",
                    directory = "/Users/kit/code/open-source/voice-control",
                    repository = "hex",
                    icon = LiNEBREAKProjectIcon(url = "data:image/svg+xml;base64,PHN2Zy8+"),
                ),
            ),
            event,
        )
    }
}
