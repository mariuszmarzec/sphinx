package dev.mariusz.sphinx.connectors.slack

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SlackWorkspaceCaptureProgressTest {
    @Test
    fun `new capture reports every scenario as not started`() {
        val output = Files.createTempDirectory("slack-capture-progress-new")
        val progress = SlackWorkspaceCaptureProgress(output)

        val report = progress.renderReport()
        assertContains(report, "0/${SlackWorkspaceScenarioCatalog.scenarios.size} captured")
        assertContains(report, "not started: ${SlackWorkspaceScenarioCatalog.scenarios.size}")
        assertTrue(Files.exists(output.resolve("scenario-progress.json")))
    }

    @Test
    fun `completed scenarios survive restart and are not replayed as incomplete`() {
        val output = Files.createTempDirectory("slack-capture-progress-resume")
        val first = SlackWorkspaceCaptureProgress(output)
        first.start("workspace-shell")
        first.complete("workspace-shell")

        val resumed = SlackWorkspaceCaptureProgress(output)
        val report = resumed.renderReport()

        assertContains(report, "1/${SlackWorkspaceScenarioCatalog.scenarios.size} captured")
        assertContains(report, "workspace-shell — captured")
        assertContains(report, "not started: ${SlackWorkspaceScenarioCatalog.scenarios.size - 1}")
    }

    @Test
    fun `interrupted scenario is marked interrupted after recorder restart`() {
        val output = Files.createTempDirectory("slack-capture-progress-interrupted")
        SlackWorkspaceCaptureProgress(output).start("emoji-picker-open")

        val resumed = SlackWorkspaceCaptureProgress(output)
        val report = resumed.renderReport()

        assertContains(report, "interrupted: 1")
        assertContains(report, "emoji-picker-open — interrupted")
        assertContains(report, "Recorder restarted before scenario completion.")
    }

    @Test
    fun `skipped scenario requires a reason and is visible in the report`() {
        val output = Files.createTempDirectory("slack-capture-progress-skipped")
        val progress = SlackWorkspaceCaptureProgress(output)

        assertFailsWith<IllegalArgumentException> { progress.skip("thread-panel", " ") }
        progress.skip("thread-panel", "Would change unread state")

        assertContains(progress.renderReport(), "thread-panel — skipped (Would change unread state)")
    }

    @Test
    fun `unknown scenarios and invalid state transitions are rejected`() {
        val progress = SlackWorkspaceCaptureProgress(Files.createTempDirectory("slack-capture-progress-invalid"))

        assertFailsWith<IllegalArgumentException> { progress.start("send-message") }
        assertFailsWith<IllegalArgumentException> { progress.complete("workspace-shell") }
        progress.start("workspace-shell")
        assertFailsWith<IllegalArgumentException> { progress.complete("emoji-picker-open") }
    }

    @Test
    fun `null reasons remain absent after progress is reloaded`() {
        val output = Files.createTempDirectory("slack-capture-progress-null-reason")
        SlackWorkspaceCaptureProgress(output)

        val report = SlackWorkspaceCaptureProgress(output).renderReport()
        assertTrue(!report.contains("(null)"))
    }

    @Test
    fun `skip status and reason survive restart`() {
        val output = Files.createTempDirectory("slack-capture-progress-skip-resume")
        SlackWorkspaceCaptureProgress(output).skip("thread-panel", "Unread state could change")

        val report = SlackWorkspaceCaptureProgress(output).renderReport()
        assertContains(report, "thread-panel — skipped (Unread state could change)")
    }

}
