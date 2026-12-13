package dev.mariusz.sphinx.connectors.slack

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `only one scenario may be in progress at a time`() {
        val output = Files.createTempDirectory("slack-capture-progress-single-active")
        val progress = SlackWorkspaceCaptureProgress(output)

        progress.start("workspace-shell")
        assertFailsWith<IllegalArgumentException> { progress.start("channel-list") }
        assertFailsWith<IllegalArgumentException> {
            progress.skip("channel-list", "Not safe to inspect")
        }

        progress.complete("workspace-shell")
        progress.skip("channel-list", "Not safe to inspect")
        assertContains(progress.renderReport(), "channel-list — skipped (Not safe to inspect)")
    }

    @Test
    fun capturedScenariosCannotBeRestartedOrHaveCompletedEvidenceOverwritten() {
        val output = Files.createTempDirectory("slack-capture-progress-immutable")
        val progress = SlackWorkspaceCaptureProgress(output)
        progress.start("workspace-shell")
        progress.complete("workspace-shell")

        assertFailsWith<IllegalArgumentException> { progress.start("workspace-shell") }

        val report = SlackWorkspaceCaptureProgress(output).renderReport()
        assertContains(report, "1/${SlackWorkspaceScenarioCatalog.scenarios.size} captured")
        assertContains(report, "workspace-shell — captured")
    }

    @Test
    fun interruptedAndSkippedScenariosRemainRetryable() {
        val output = Files.createTempDirectory("slack-capture-progress-retry")
        SlackWorkspaceCaptureProgress(output).start("emoji-picker-open")

        var resumed = SlackWorkspaceCaptureProgress(output)
        resumed.start("emoji-picker-open")
        resumed.complete("emoji-picker-open")

        resumed.skip("channel-details", "Not safe in this session")
        resumed = SlackWorkspaceCaptureProgress(output)
        resumed.start("channel-details")
        resumed.complete("channel-details")

        val report = resumed.renderReport()
        assertContains(report, "emoji-picker-open — captured")
        assertContains(report, "channel-details — captured")
    }

    @Test
    fun `malformed progress file is preserved and fails with a recovery message`() {
        val output = Files.createTempDirectory("slack-capture-progress-corrupt")
        val progressFile = output.resolve("scenario-progress.json")
        val malformed = """{"schemaVersion":1,"scenarios":"""
        Files.writeString(progressFile, malformed)

        val error = assertFailsWith<IllegalStateException> {
            SlackWorkspaceCaptureProgress(output)
        }

        assertContains(error.message.orEmpty(), "was left untouched")
        assertEquals(malformed, Files.readString(progressFile))
    }

    @Test
    fun `unsupported schema and unknown statuses are rejected`() {
        val output = Files.createTempDirectory("slack-capture-progress-schema")
        val progressFile = output.resolve("scenario-progress.json")
        Files.writeString(
            progressFile,
            """{"schemaVersion":2,"scenarios":{}}""",
        )
        assertFailsWith<IllegalArgumentException> { SlackWorkspaceCaptureProgress(output) }

        Files.writeString(
            progressFile,
            """{"schemaVersion":1,"scenarios":{"workspace-shell":{"status":"DONE","attempts":0}}}""",
        )
        assertFailsWith<IllegalArgumentException> { SlackWorkspaceCaptureProgress(output) }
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
