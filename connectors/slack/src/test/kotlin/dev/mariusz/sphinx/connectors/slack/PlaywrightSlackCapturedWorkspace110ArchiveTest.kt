package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaywrightSlackCapturedWorkspace110ArchiveTest {
    @Test
    fun validatesAll110CapturedStatesAndTheirRedactedViewGraphOffline() {
        val archiveBytes = ByteArrayOutputStream().use { output ->
            (0..4).forEach { part ->
                val resource = "/slack/captured-workspace-fixtures-110.tar.xz.part-%02d".format(part)
                requireNotNull(javaClass.getResourceAsStream(resource)) {
                    "110-state captured Slack fixture archive segment is missing: " + resource
                }.use { it.copyTo(output) }
            }
            output.toByteArray()
        }
        assertEquals(
            "955a2b3d62b949023ee7ab56a4b4cd92d15c3b8826d0de29d6a11b88fcde4112",
            MessageDigest.getInstance("SHA-256").digest(archiveBytes)
                .joinToString("") { "%02x".format(it) },
            "The segmented fixture archive was truncated or corrupted",
        )
        val tarBytes = XZInputStream(ByteArrayInputStream(archiveBytes)).use { it.readBytes() }
        val files = readTarFiles(tarBytes, "slack-workspace-fixtures-110")

        assertEquals(114, files.size, "Expected 110 HTML states, manifest, capture map, index and provenance")
        val manifest = Json.parseToJsonElement(
            String(assertNotNull(files["manifest.json"]), StandardCharsets.UTF_8),
        ).jsonObject
        assertEquals(1, manifest.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals("sanitized-slack-dom", manifest.getValue("fixtureKind").jsonPrimitive.content)
        assertEquals(110, manifest.getValue("stateCount").jsonPrimitive.int)
        assertFalse(manifest.getValue("textContentPreserved").jsonPrimitive.boolean)
        assertFalse(manifest.getValue("dynamicAttributeValuesPreserved").jsonPrimitive.boolean)
        assertTrue(manifest.getValue("structuralSelectorsPreserved").jsonPrimitive.boolean)
        listOf(
            "screenshotsIncluded",
            "tracesIncluded",
            "networkEventsIncluded",
            "browserProfileIncluded",
        ).forEach { key -> assertFalse(manifest.getValue(key).jsonPrimitive.boolean, key + " must be false") }

        val captureMap = Json.parseToJsonElement(
            String(assertNotNull(files["capture-map.json"]), StandardCharsets.UTF_8),
        ).jsonObject
        assertEquals(1, captureMap.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals("redacted-capture-map", captureMap.getValue("kind").jsonPrimitive.content)
        assertEquals(110, captureMap.getValue("stateCount").jsonPrimitive.int)

        val manifestStates = manifest.getValue("states").jsonArray
        val mappedStates = captureMap.getValue("states").jsonArray
        assertEquals(110, manifestStates.size)
        assertEquals(110, mappedStates.size)

        val expectedFiles = manifestStates.mapIndexed { index, element ->
            val state = element.jsonObject
            val file = state.getValue("file").jsonPrimitive.content
            assertEquals("scenario-%03d".format(index + 1), state.getValue("id").jsonPrimitive.content)
            assertEquals(index + 1, state.getValue("sequence").jsonPrimitive.int)
            assertTrue(Regex("state-\\d{3}-scenario-\\d{3}\\.html").matches(file), file)
            file
        }
        assertEquals(expectedFiles, mappedStates.map { it.jsonObject.getValue("file").jsonPrimitive.content })
        assertEquals(
            expectedFiles.indices.map { "scenario-%03d".format(it + 1) },
            mappedStates.map { it.jsonObject.getValue("id").jsonPrimitive.content },
        )
        assertEquals(110, expectedFiles.toSet().size)
        assertEquals(
            expectedFiles.toSet() + setOf("manifest.json", "capture-map.json", "index.html", "CAPTURE-PROVENANCE.txt"),
            files.keys,
        )

        val allowedSurfaces = setOf(
            "workspace-shell",
            "conversation-or-entity",
            "files",
            "direct-messages",
            "platform",
            "activity",
        )
        mappedStates.forEach { element ->
            val state = element.jsonObject
            val route = state.getValue("route").jsonPrimitive.content
            assertTrue(route == "/client/{workspace}" || route.startsWith("/client/{workspace}/"), route)
            assertTrue(state.getValue("surface").jsonPrimitive.content in allowedSurfaces)
        }

        val graph = captureMap.getValue("viewGraph").jsonObject
        val nodes = graph.getValue("nodes").jsonArray
        val edges = graph.getValue("edges").jsonArray
        assertEquals(36, nodes.size)
        assertEquals(142, edges.size)
        val nodeIds = nodes.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(nodeIds.size, nodeIds.toSet().size)
        val stateIds = mappedStates.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet()
        nodes.forEach { node ->
            assertTrue(node.jsonObject.getValue("stateId").jsonPrimitive.content in stateIds)
        }
        val nodeIdSet = nodeIds.toSet()
        edges.forEach { edge ->
            val value = edge.jsonObject
            assertTrue(value.getValue("from").jsonPrimitive.content in nodeIdSet)
            assertTrue(value.getValue("to").jsonPrimitive.content in nodeIdSet)
        }
        assertEquals(34, nodes.count { it.jsonObject.getValue("visited").jsonPrimitive.boolean })
        assertEquals(2, nodes.count { !it.jsonObject.getValue("visited").jsonPrimitive.boolean })

        val crawlReport = captureMap.getValue("crawlReport").jsonObject
        assertEquals(110, crawlReport.getValue("statesCaptured").jsonPrimitive.int)
        assertEquals(142, crawlReport.getValue("actionsAttempted").jsonPrimitive.int)
        assertEquals(0, crawlReport.getValue("actionFailures").jsonPrimitive.int)
        assertEquals(34, crawlReport.getValue("visitedViewNodes").jsonPrimitive.int)
        assertEquals(2, crawlReport.getValue("unvisitedViewNodes").jsonPrimitive.int)
        assertFalse(crawlReport.getValue("coverageComplete").jsonPrimitive.boolean)
        assertFalse(crawlReport.getValue("workspaceCoverageComplete").jsonPrimitive.boolean)

        val index = String(assertNotNull(files["index.html"]), StandardCharsets.UTF_8)
        assertTrue(index.contains("scenario-001"))
        assertTrue(index.contains("scenario-110"))

        val forbidden = listOf(
            Regex("\\b(?:T|C|D|G|U|W)[A-Z0-9]{8,}\\b"),
            Regex("(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}"),
            Regex("(?i)(?:xox[baprs]-[a-z0-9-]{8,}|bearer\\s+[a-z0-9._-]{8,})"),
            Regex("\\b\\d{10}(?:\\.\\d{1,9})?\\b"),
            Regex("(?i)<\\s*(?:script|style|noscript|template|iframe|object|embed|meta|link)\\b"),
            Regex("(?i)\\son[a-z]+\\s*="),
            Regex("(?i)https?://"),
        )

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val requests = mutableListOf<String>()
                page.onRequest { request -> requests += request.url() }

                expectedFiles.forEach { file ->
                    val html = String(
                        assertNotNull(files[file], "Manifest references missing fixture " + file),
                        StandardCharsets.UTF_8,
                    )
                    forbidden.forEachIndexed { index, pattern ->
                        assertFalse(pattern.containsMatchIn(html), "Privacy/safety rule " + index + " failed for " + file)
                    }

                    page.setContent(html)
                    assertEquals("Sphinx fixture", page.title(), "Unexpected title in " + file)
                    assertEquals(1, page.locator("body").count(), "Fixture body did not load for " + file)
                    assertTrue(
                        page.locator("[data-qa], [data-testid], [role]").count() > 0,
                        "No structural DOM hooks survived in " + file,
                    )
                }
                assertTrue(requests.isEmpty(), "Static snapshots must not issue network requests: " + requests)
            } finally {
                browser.close()
            }
        }
    }


    @Test
    fun productionMessageSourceParsesSyntheticMessageFromCapturedDomSnapshotOffline() = runBlocking {
        val archiveBytes = ByteArrayOutputStream().use { output ->
            (0..4).forEach { part ->
                val resource = "/slack/captured-workspace-fixtures-110.tar.xz.part-%02d".format(part)
                requireNotNull(javaClass.getResourceAsStream(resource)) {
                    "110-state captured Slack fixture archive segment is missing: " + resource
                }.use { it.copyTo(output) }
            }
            output.toByteArray()
        }
        val tarBytes = XZInputStream(ByteArrayInputStream(archiveBytes)).use { it.readBytes() }
        val files = readTarFiles(tarBytes, "slack-workspace-fixtures-110")
        val captureMap = Json.parseToJsonElement(
            String(assertNotNull(files["capture-map.json"]), StandardCharsets.UTF_8),
        ).jsonObject
        val candidateFiles = captureMap.getValue("states").jsonArray
            .map { it.jsonObject }
            .filter { it.getValue("surface").jsonPrimitive.content == "conversation-or-entity" }
            .map { it.getValue("file").jsonPrimitive.content }
        assertTrue(candidateFiles.isNotEmpty(), "Capture map must contain conversation/entity states")

        var capturedHtml: String? = null
        var selectedFile: String? = null
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                for (file in candidateFiles) {
                    val html = String(
                        assertNotNull(files[file], "Capture map references missing fixture " + file),
                        StandardCharsets.UTF_8,
                    )
                    page.setContent(html)
                    val seeded = page.evaluate(
                        """
                        () => {
                          const message = Array.from(
                            document.querySelectorAll("[data-qa='message_container']")
                          ).find(node =>
                            node.querySelector("[data-qa='message-text']") &&
                            node.querySelector("[data-qa='message_sender_name']")
                          );
                          if (!message) return false;

                          const conversationId = "C-MOCK-CHANNEL";
                          const messageId = "1794852000.000100";
                          const senderId = "U-MOCK-SENDER";
                          const messageText = "Synthetic message from captured Slack DOM";

                          message.setAttribute("data-msg-ts", messageId);
                          message.setAttribute("data-msg-channel-id", conversationId);

                          const body = message.querySelector("[data-qa='message-text']");
                          body.textContent = messageText;

                          const sender = message.querySelector("[data-qa='message_sender_name']");
                          sender.setAttribute("data-message-sender", senderId);
                          sender.textContent = "Synthetic captured sender";

                          let timestamp = message.querySelector("[data-ts]");
                          if (!timestamp) {
                            timestamp = document.createElement("time");
                            message.appendChild(timestamp);
                          }
                          timestamp.setAttribute("data-ts", messageId);

                          const navigation = document.createElement("a");
                          navigation.setAttribute("data-sphinx-test-conversation", "true");
                          navigation.setAttribute("data-sphinx-test-channel-id", conversationId);
                          navigation.setAttribute("data-sphinx-test-channel-kind", "channel");
                          navigation.setAttribute("data-sphinx-test-title", "true");
                          navigation.setAttribute("href", "/client/T-MOCK/" + conversationId);
                          navigation.textContent = "Synthetic captured conversation";
                          document.body.appendChild(navigation);
                          return true;
                        }
                        """.trimIndent(),
                    ) as? Boolean ?: false
                    if (seeded) {
                        capturedHtml = page.content()
                        selectedFile = file
                        break
                    }
                }
            } finally {
                browser.close()
            }
        }

        val fixtureHtml = assertNotNull(
            capturedHtml,
            "No conversation/entity snapshot retained the message DOM hooks required by the production parser",
        )
        assertNotNull(selectedFile, "The selected fixture filename should be recorded")
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-captured-parser-test")
        val fixture = temporaryDirectory.resolve("captured-message.html")
        Files.writeString(fixture, fixtureHtml, StandardCharsets.UTF_8)

        val conversationId = "C-MOCK-CHANNEL"
        val messageId = "1794852000.000100"
        val senderId = "U-MOCK-SENDER"
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Captured Mock",
                workspaceUrl = "https://mock.invalid/client/T-MOCK",
                currentUserId = "U-MOCK-CURRENT",
                profileDirectory = temporaryDirectory.resolve("browser-profile"),
                cursorFile = temporaryDirectory.resolve("cursor.json"),
                selectors = SlackDomSelectors(
                    conversationItems = "[data-sphinx-test-conversation='true']",
                    conversationIdAttribute = "data-sphinx-test-channel-id",
                    conversationKindAttribute = "data-sphinx-test-channel-kind",
                    conversationTitle = "[data-sphinx-test-title]",
                    messageContainers = "[data-qa='message_container']",
                    messageIdAttribute = "data-msg-ts",
                    messageConversationIdAttribute = "data-msg-channel-id",
                    messageText = "[data-qa='message-text']",
                    senderName = "[data-qa='message_sender_name']",
                    senderIdSelector = "[data-qa='message_sender_name']",
                    senderIdAttribute = "data-message-sender",
                    timestampSelector = "[data-ts]",
                    timestampAttribute = "data-ts",
                    mentionTargetSelector = "[data-sphinx-synthetic-mention]",
                    mentionTargetAttribute = "data-user-id",
                    threads = null,
                ),
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                headless = true,
                maxConversationsPerCycle = 1,
                maxMessagesPerConversation = 1,
            ),
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertEquals(1, snapshots.size, "Only the synthetically seeded captured message should be parsed")
        val snapshot = snapshots.single()
        assertEquals(conversationId, snapshot.conversationId)
        assertEquals(messageId, snapshot.messageTs)
        assertEquals(senderId, snapshot.senderId)
        assertEquals("Synthetic captured sender", snapshot.senderDisplayName)
        assertEquals("Synthetic message from captured Slack DOM", snapshot.text)
        assertEquals("MOCK", snapshot.sourceMode)
    }

    private fun readTarFiles(bytes: ByteArray, archiveRoot: String): Map<String, ByteArray> {
        val files = linkedMapOf<String, ByteArray>()
        var offset = 0

        while (offset + TAR_BLOCK_SIZE <= bytes.size) {
            val header = bytes.copyOfRange(offset, offset + TAR_BLOCK_SIZE)
            if (header.all { it == 0.toByte() }) break

            val name = header.tarString(0, 100)
            val prefix = header.tarString(345, 155)
            val path = if (prefix.isBlank()) name else prefix + "/" + name
            val size = header.tarOctal(124, 12)
            val dataStart = offset + TAR_BLOCK_SIZE
            val dataEnd = dataStart + size
            require(
                path.isNotBlank() && !path.startsWith('/') &&
                    path.split('/').none { it == ".." } && size >= 0,
            ) { "Unsafe tar entry: " + path }
            require(path == archiveRoot || path.startsWith(archiveRoot + "/")) {
                "Unexpected top-level tar entry: " + path
            }
            require(dataEnd <= bytes.size) { "Truncated tar entry: " + path }

            val relativePath = if (path == archiveRoot) "" else path.removePrefix(archiveRoot + "/").trimEnd('/')
            when (val type = header[156].toInt().toChar()) {
                '5' -> require(relativePath.isEmpty() && size == 0) {
                    "Unexpected directory entry: " + path
                }
                '\u0000', '0' -> {
                    require(relativePath.isNotBlank()) { "Empty tar file path: " + path }
                    require(files.put(relativePath, bytes.copyOfRange(dataStart, dataEnd)) == null) {
                        "Duplicate tar path: " + relativePath
                    }
                }
                else -> error("Unsupported tar entry type '" + type + "': " + path)
            }
            offset = dataStart + ((size + TAR_BLOCK_SIZE - 1) / TAR_BLOCK_SIZE) * TAR_BLOCK_SIZE
        }
        return files
    }

    private fun ByteArray.tarString(start: Int, length: Int): String =
        String(copyOfRange(start, start + length), StandardCharsets.US_ASCII)
            .substringBefore('\u0000')
            .trim()

    private fun ByteArray.tarOctal(start: Int, length: Int): Int {
        val value = tarString(start, length)
        return if (value.isBlank()) 0 else value.toInt(8)
    }

    private companion object {
        const val TAR_BLOCK_SIZE = 512
    }
}
