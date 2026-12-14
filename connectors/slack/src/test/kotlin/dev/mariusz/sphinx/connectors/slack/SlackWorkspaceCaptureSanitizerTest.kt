package dev.mariusz.sphinx.connectors.slack

import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackWorkspaceCaptureSanitizerTest {
    @Test
    fun sanitizerPreservesStructureAndSelectorsButRemovesContentAndIdentifiers() {
        val raw = Files.createTempDirectory("slack-raw-capture")
        val output = raw.resolveSibling(raw.fileName.toString() + "-sanitized")
        Files.writeString(
            raw.resolve("state-001-workspace-shell.html"),
            """
            <!-- Mariusz Example in a top-level comment must be removed. -->
            <!doctype html>
            <html><head><title>Mariusz private workspace</title><script>window.secret='xoxb-1234567890-secret';</script></head>
            <body>
              <main id="T0ABCDEF12" data-qa="workspace">
                <button class="button primaryAction" data-qa="message_container" role="button"
                    aria-expanded="false" aria-label="Mariusz Marzec">
                  Alice Example <span data-user-id="U1234567890">hello secret message</span>
                </button>
                <input type="text" value="private search term" placeholder="Search for Iga"
                    aria-label="private@example.com" />
                <a href="https://app.slack.com/client/T0ABCDEF12/C12345678?token=private">channel</a>
              </main>
            </body></html>
            """.trimIndent(),
        )
        Files.writeString(
            raw.resolve("manifest.json"),
            """
            {
              "schemaVersion": 1,
              "states": [
                {"label":"workspace-shell","url":"https://app.slack.com/client/T0ABCDEF12/C12345678?secret=abc",
                 "capturedAt":"2026-12-13T08:00:00Z","html":"state-001-workspace-shell.html","screenshot":"state-001.png"}
              ],
              "networkEvents":[{"url":"https://app.slack.com/private?token=secret"}]
            }
            """.trimIndent(),
        )
        Files.writeString(raw.resolve("state-001.png"), "not copied")
        Files.writeString(raw.resolve("trace.zip"), "not copied")

        val result = SlackWorkspaceCaptureSanitizer.sanitize(raw, output)

        assertEquals(1, result.stateCount)
        val html = Files.readString(output.resolve("state-001-workspace-shell.html"))
        assertTrue(html.contains("data-qa=\"workspace\""))
        assertTrue(html.contains("data-qa=\"message_container\""))
        assertTrue(html.contains("role=\"button\""))
        assertTrue(html.contains("aria-expanded=\"false\""))
        assertTrue(html.contains("fixture-class-"))
        assertTrue(html.contains("Fixture text"))
        assertFalse(html.contains("Mariusz"))
        assertFalse(html.contains("Mariusz Example"))
        assertFalse(html.contains("Alice"))
        assertFalse(html.contains("private search term"))
        assertFalse(html.contains("private@example.com"))
        assertFalse(html.contains("T0ABCDEF12"))
        assertFalse(html.contains("U1234567890"))
        assertFalse(html.contains("xoxb-"))
        assertFalse(html.contains("token=private"))
        assertFalse(Files.exists(output.resolve("state-001.png")))
        assertFalse(Files.exists(output.resolve("trace.zip")))
        val sanitizedManifest = Json.parseToJsonElement(Files.readString(output.resolve("manifest.json"))).jsonObject
        assertFalse("networkEvents" in sanitizedManifest)
        assertTrue(Files.exists(output.resolve("index.html")))
    }

    @Test
    fun repeatedDynamicIdentifiersReceiveTheSameDeterministicAlias() {
        val raw = Files.createTempDirectory("slack-raw-aliases")
        val output = raw.resolveSibling(raw.fileName.toString() + "-sanitized")
        Files.writeString(
            raw.resolve("state.html"),
            """<html><body><div data-user-id="U1234567890"></div><span data-user-id="U1234567890"></span></body></html>""",
        )
        Files.writeString(
            raw.resolve("manifest.json"),
            """{"states":[{"label":"workspace-shell","html":"state.html"}]}""",
        )

        SlackWorkspaceCaptureSanitizer.sanitize(raw, output)
        val html = Files.readString(output.resolve("state-001-workspace-shell.html"))

        assertEquals(2, Regex("fixture-ref-0001").findAll(html).count())
        assertTrue(html.contains("data-user-id=\"fixture-ref-0001\""))
    }


    @Test
    fun selectorHooksArePreservedWhileDynamicWorkspaceValuesAreRedacted() {
        val raw = Files.createTempDirectory("slack-raw-selector-sanitization")
        val output = raw.resolveSibling(raw.fileName.toString() + "-sanitized")
        Files.writeString(
            raw.resolve("state.html"),
            """
            <html><body>
              <button data-qa="unstyled-button"></button>
              <div data-qa="virtual-list-item"></div>
              <div data-qa="channel_sidebar_name_private-channel"></div>
              <div data-qa="channel_sidebar_name_private-channel"></div>
              <span data-qa="aria-labelledby-primary-C0ABCDEF12-1795900415.971279-date_time"></span>
              <span data-qa="mariusz"></span>
              <button data-testid="user-profile-trigger"></button>
            </body></html>
            """.trimIndent(),
        )
        Files.writeString(
            raw.resolve("manifest.json"),
            """{"states":[{"label":"workspace-shell","html":"state.html"}]}""",
        )

        SlackWorkspaceCaptureSanitizer.sanitize(raw, output)
        val html = Files.readString(output.resolve("state-001-workspace-shell.html"))
        val document = Jsoup.parse(html)
        val qaValues = document.select("[data-qa]").map { it.attr("data-qa") }
        val testIds = document.select("[data-testid]").map { it.attr("data-testid") }

        assertTrue("unstyled-button" in qaValues)
        assertTrue("virtual-list-item" in qaValues)
        assertTrue("user-profile-trigger" in testIds)
        assertEquals(2, qaValues.count { it.startsWith("channel_sidebar_name_fixture-ref-") })
        assertTrue(qaValues.any { it.startsWith("aria-labelledby-primary-fixture-ref-") })
        assertFalse("private-channel" in html)
        assertFalse("1795900415.971279" in html)
        assertFalse("C0ABCDEF12" in html)
        assertFalse("mariusz" in html)
    }

    @Test
    fun manifestCannotEscapeTheRawCaptureDirectory() {
        val raw = Files.createTempDirectory("slack-raw-traversal")
        val output = raw.resolveSibling(raw.fileName.toString() + "-sanitized")
        Files.writeString(raw.resolve("manifest.json"), """{"states":[{"label":"workspace-shell","html":"../outside.html"}]}""")

        assertFailsWith<IllegalArgumentException> {
            SlackWorkspaceCaptureSanitizer.sanitize(raw, output)
        }
        assertFalse(Files.exists(output))

        Files.writeString(
            raw.resolve("manifest.json"),
            """{"states":[{"label":"workspace-shell","html":"..\\outside.html"}]}""",
        )
        assertFailsWith<IllegalArgumentException> {
            SlackWorkspaceCaptureSanitizer.sanitize(raw, output)
        }
        assertFalse(Files.exists(output))
    }

    @Test
    fun `real path resolution prevents output from being nested through a symlinked parent`() {
        val root = Files.createTempDirectory("slack-capture-symlink-parent")
        val actualParent = Files.createDirectory(root.resolve("actual"))
        val raw = Files.createDirectory(actualParent.resolve("raw"))
        Files.writeString(
            raw.resolve("manifest.json"),
            """{"states":[{"label":"workspace-shell","html":"state.html"}]}""",
        )
        Files.writeString(raw.resolve("state.html"), "<html><body>Fixture</body></html>")
        val aliasParent = root.resolve("alias")
        try {
            Files.createSymbolicLink(aliasParent, actualParent)
        } catch (_: Exception) {
            // Symlink creation may be unavailable on Windows without Developer Mode.
            return
        }

        val aliasedInput = aliasParent.resolve("raw")
        val outputInsideRaw = raw.resolve("sanitized")
        assertFailsWith<IllegalArgumentException> {
            SlackWorkspaceCaptureSanitizer.sanitize(aliasedInput, outputInsideRaw)
        }
        assertFalse(Files.exists(outputInsideRaw))
    }

    @Test
    fun outputCannotBeNestedAndExistingOutputIsNeverOverwritten() {
        val raw = Files.createTempDirectory("slack-raw-output-guards")
        assertFailsWith<IllegalArgumentException> {
            SlackWorkspaceCaptureSanitizer.sanitize(raw, raw.resolve("sanitized"))
        }

        val existing = Files.createTempDirectory("slack-existing-output")
        assertFailsWith<IllegalArgumentException> {
            SlackWorkspaceCaptureSanitizer.sanitize(raw, existing)
        }
        assertTrue(Files.exists(existing))
    }
}
