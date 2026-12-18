package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tukaani.xz.XZInputStream
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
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
    fun productionMessageSourceParsesSyntheticMessagesAcrossAllCapturedDomSurfacesOffline() = runBlocking {
        data class ExpectedMessage(
            val conversationId: String,
            val messageId: String,
            val senderId: String,
            val senderDisplayName: String,
            val text: String,
        )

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
        val states = captureMap.getValue("states").jsonArray.map { it.jsonObject }
        assertEquals(110, states.size, "The parser corpus must inspect every captured state")

        val seededConversationIds = mutableListOf<String>()
        val seededSurfaceCounts = linkedMapOf<String, Int>()
        val capturedMessageHtml = mutableListOf<String>()
        val expectedMessages = mutableListOf<ExpectedMessage>()
        var nextMessageSequence = 0

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                states.forEachIndexed { stateIndex, state ->
                    val file = state.getValue("file").jsonPrimitive.content
                    val surface = state.getValue("surface").jsonPrimitive.content
                    val html = String(
                        assertNotNull(files[file], "Capture map references missing fixture " + file),
                        StandardCharsets.UTF_8,
                    )
                    page.setContent(html)

                    val conversationId = "C-MOCK-" + (stateIndex + 1).toString().padStart(4, '0')
                    val script = """
                        () => {
                          const conversationId = "CONVERSATION_ID";
                          const sequenceStart = SEQUENCE_START;
                          const messages = Array.from(
                            document.querySelectorAll("[data-qa='message_container']")
                          ).filter(message =>
                            message.querySelector("[data-qa='message-text']") &&
                            message.querySelector("[data-qa='message_sender_name']")
                          );

                          const seeded = messages.map((message, index) => {
                            const sequence = sequenceStart + index;
                            const messageId =
                              String(1794852000 + sequence) + "." +
                              String(100 + sequence).padStart(6, "0");
                            const senderId =
                              "U-MOCK-SENDER-" + String(sequence).padStart(4, "0");
                            const messageText = "Synthetic captured message " + sequence;
                            const senderName = "Synthetic captured sender " + sequence;

                            message.setAttribute("data-msg-ts", messageId);
                            message.setAttribute("data-msg-channel-id", conversationId);

                            const body = message.querySelector("[data-qa='message-text']");
                            body.textContent = messageText;

                            const sender = message.querySelector("[data-qa='message_sender_name']");
                            sender.setAttribute("data-message-sender", senderId);
                            sender.textContent = senderName;

                            let timestamp = message.querySelector("[data-ts]");
                            if (!timestamp) {
                              timestamp = document.createElement("time");
                              message.appendChild(timestamp);
                            }
                            timestamp.setAttribute("data-ts", messageId);
                            return message.outerHTML;
                          });
                          return JSON.stringify(seeded);
                        }
                    """.trimIndent()
                        .replace("CONVERSATION_ID", conversationId)
                        .replace("SEQUENCE_START", nextMessageSequence.toString())

                    val serialized = page.evaluate(script) as? String
                        ?: error("Playwright did not return serialized message nodes for " + file)
                    val messageHtml = Json.parseToJsonElement(serialized).jsonArray
                        .map { it.jsonPrimitive.content }

                    if (messageHtml.isNotEmpty()) {
                        seededConversationIds += conversationId
                        seededSurfaceCounts[surface] = (seededSurfaceCounts[surface] ?: 0) + 1
                        messageHtml.forEachIndexed { index, _ ->
                            val sequence = nextMessageSequence + index
                            val messageId = (1_794_852_000L + sequence).toString() + "." +
                                (100 + sequence).toString().padStart(6, '0')
                            expectedMessages += ExpectedMessage(
                                conversationId = conversationId,
                                messageId = messageId,
                                senderId = "U-MOCK-SENDER-" + sequence.toString().padStart(4, '0'),
                                senderDisplayName = "Synthetic captured sender " + sequence,
                                text = "Synthetic captured message " + sequence,
                            )
                        }
                        capturedMessageHtml += messageHtml
                        nextMessageSequence += messageHtml.size
                    }
                }
            } finally {
                browser.close()
            }
        }

        assertEquals(
            mapOf(
                "conversation-or-entity" to 21,
                "direct-messages" to 5,
                "workspace-shell" to 4,
            ),
            seededSurfaceCounts,
            "Every message-bearing captured surface should be represented",
        )
        assertEquals(30, seededConversationIds.size, "Expected 30 message-bearing captured states")
        assertEquals(85, capturedMessageHtml.size, "Expected 85 complete captured message DOM nodes")
        assertEquals(85, expectedMessages.size)

        val navigationHtml = seededConversationIds.mapIndexed { index, conversationId ->
            "<a data-sphinx-test-conversation=\"true\" " +
                "data-sphinx-test-channel-id=\"" + conversationId + "\" " +
                "data-sphinx-test-channel-kind=\"channel\" " +
                "data-sphinx-test-title=\"true\" " +
                "href=\"/client/T-MOCK/" + conversationId + "\">" +
                "Synthetic captured conversation " + (index + 1) + "</a>"
        }.joinToString("\n")
        val fixtureHtml = "<!doctype html><html><head><title>Sphinx fixture</title></head><body>" +
            navigationHtml +
            "<main id=\"captured-messages\">" + capturedMessageHtml.joinToString("\n") + "</main>" +
            "</body></html>"

        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-captured-parser-coverage-test")
        val fixture = temporaryDirectory.resolve("captured-messages.html")
        Files.writeString(fixture, fixtureHtml, StandardCharsets.UTF_8)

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
                maxConversationsPerCycle = seededConversationIds.size,
                maxMessagesPerConversation = 200,
            ),
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertEquals(expectedMessages.size, snapshots.size, "Every seeded captured message should be parsed")
        assertEquals(
            seededConversationIds.toSet(),
            snapshots.map { it.conversationId }.toSet(),
            "The production parser should read messages from all 30 captured states",
        )
        val snapshotsById = snapshots.associateBy { it.messageTs }
        assertEquals(expectedMessages.size, snapshotsById.size, "Synthetic message IDs must remain unique")
        expectedMessages.forEach { expected ->
            val snapshot = assertNotNull(
                snapshotsById[expected.messageId],
                "Production parser did not emit " + expected.messageId,
            )
            assertEquals(expected.conversationId, snapshot.conversationId)
            assertEquals(expected.senderId, snapshot.senderId)
            assertEquals(expected.senderDisplayName, snapshot.senderDisplayName)
            assertEquals(expected.text, snapshot.text)
            assertEquals("MOCK", snapshot.sourceMode)
        }
    }

    @Test
    fun `captured archive reveals thread reply composer send evidence`() {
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
        val summaries = mutableListOf<String>()
        var composerCount = 0
        var sendEvidenceCount = 0
        var sendOptionsEvidenceCount = 0
        var sendButtonsInsideReplyContainerCount = 0
        var sendButtonsInsideMessageInputCount = 0

        files.filterKeys { it.endsWith(".html") }.forEach { (file, bytes) ->
            val document = Jsoup.parse(String(bytes, StandardCharsets.UTF_8))
            document.select("[data-qa='reply_container'] [data-qa='message_input'][data-thread-ts]")
                .forEach { composer ->
                    composerCount++
                    val row = composer.closest("[role='listitem'][data-qa='virtual-list-item']")
                    val replyContainer = composer.closest("[data-qa='reply_container']")
                    val buttons = row?.select("button").orEmpty()
                    val sendButtons = buttons.filter { button ->
                        val dataQa = button.attr("data-qa")
                        val ariaLabel = button.attr("aria-label").trim().lowercase()
                        dataQa.equals("texty_send_button", ignoreCase = true) ||
                            ariaLabel in setOf("send", "send message", "send now")
                    }
                    val sendOptionsButtons = buttons.filter {
                        it.attr("data-qa").equals("texty_send_options_button", ignoreCase = true)
                    }
                    sendEvidenceCount += sendButtons.size
                    sendOptionsEvidenceCount += sendOptionsButtons.size
                    sendButtonsInsideReplyContainerCount += sendButtons.count { button ->
                        button.closest("[data-qa='reply_container']") === replyContainer
                    }
                    sendButtonsInsideMessageInputCount += sendButtons.count { button ->
                        button.closest("[data-qa='message_input']") === composer
                    }
                    val sendButtonFacts = sendButtons.map { button ->
                        val dataQa = button.attr("data-qa")
                        val role = button.attr("role")
                        val type = button.attr("type")
                        val disabled = button.hasAttr("disabled")
                        val ariaDisabled = button.attr("aria-disabled")
                        val labelKind = when (button.attr("aria-label").trim().lowercase()) {
                            "send" -> "send"
                            "send message" -> "send-message"
                            "send now" -> "send-now"
                            else -> "redacted-or-absent"
                        }
                        val buttonAncestors = buildList {
                            var current: org.jsoup.nodes.Element? = button
                            repeat(6) {
                                val element = current ?: return@repeat
                                add(
                                    "${element.tagName()}(qa=${element.attr("data-qa")},role=${element.attr("role")}," +
                                        "replyContainer=${element.hasAttr("data-qa") && element.attr("data-qa") == "reply_container"}," +
                                        "threadRootPresent=${element.hasAttr("data-thread-ts")})",
                                )
                                current = element.parent()
                            }
                        }
                        "sendButton(qa=$dataQa,labelKind=$labelKind,role=$role,type=$type," +
                            "disabled=$disabled,ariaDisabled=$ariaDisabled," +
                            "insideReplyContainer=${button.closest("[data-qa='reply_container']") === replyContainer}," +
                            "insideMessageInput=${button.closest("[data-qa='message_input']") === composer}," +
                            "ancestors=${buttonAncestors.joinToString(" > ")})"
                    }
                    val ancestorFacts = buildList {
                        var current: org.jsoup.nodes.Element? = composer
                        repeat(7) {
                            val element = current ?: return@repeat
                            add(
                                "${element.tagName()}(qa=${element.attr("data-qa")},role=${element.attr("role")}," +
                                    "channelPresent=${element.hasAttr("data-channel-id")}," +
                                    "threadRootPresent=${element.hasAttr("data-thread-ts")})",
                            )
                            current = element.parent()
                        }
                    }
                    summaries += buildString {
                        append("file=").append(file)
                        append("; channelIdPresent=").append(composer.hasAttr("data-channel-id"))
                        append("; threadTsPresent=").append(composer.hasAttr("data-thread-ts"))
                        append("; editorCount=").append(composer.select("[role='textbox'],[contenteditable='true']").size)
                        append("; rowFound=").append(row != null)
                        append("; sendButtonsInReplyContainer=").append(replyContainer?.select("button[data-qa='texty_send_button']")?.size ?: 0)
                        append("; sendButtonsInMessageInput=").append(composer.select("button[data-qa='texty_send_button']").size)
                        append("; sendOptionsInReplyContainer=").append(replyContainer?.select("button[data-qa='texty_send_options_button']")?.size ?: 0)
                        append("; ancestors=").append(ancestorFacts.joinToString(" > "))
                        append("; sendControls=").append(sendButtonFacts.joinToString(" | "))
                    }
                }
        }

        println("THREAD_REPLY_COMPOSER_COUNT=$composerCount")
        println("THREAD_REPLY_SEND_EVIDENCE_COUNT=$sendEvidenceCount")
        println("THREAD_REPLY_SEND_OPTIONS_EVIDENCE_COUNT=$sendOptionsEvidenceCount")
        println("THREAD_REPLY_SEND_BUTTONS_INSIDE_REPLY_CONTAINER=$sendButtonsInsideReplyContainerCount")
        println("THREAD_REPLY_SEND_BUTTONS_INSIDE_MESSAGE_INPUT=$sendButtonsInsideMessageInputCount")
        summaries.forEach { println("THREAD_REPLY_COMPOSER_EVIDENCE=$it") }

        // This is an evidence probe, not an acceptance test: an archive may omit
        // the reply pane entirely. Missing structures must be reported, not invented.
        if (composerCount == 0) {
            println("THREAD_REPLY_COMPOSER_EVIDENCE_NOT_CAPTURED")
        }
        if (sendEvidenceCount == 0) {
            println("THREAD_REPLY_SEND_CONTROL_EVIDENCE_NOT_CAPTURED")
        }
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
