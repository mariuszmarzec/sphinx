package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.infrastructure.logging.DiagnosticSupportBundleExporter
import dev.mariusz.sphinx.infrastructure.logging.JsonlSlackDiagnosticLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticSupportBundleExporterTest {
    @Test
    fun `default archive contains safe diagnostics and a sanitized intake index only`() {
        val appDirectory = Files.createTempDirectory("sphinx-diagnostic-export")
        val logs = Files.createDirectories(appDirectory.resolve("logs"))
        val eventId = "a".repeat(64)
        val timestamp = "2026-11-28T16:00:00Z"
        val diagnosticLine = """
            {"occurredAt":"$timestamp","traceId":"$eventId","component":"MANUL","stage":"MANUL_PROCESS","outcome":"FAILED","reasonCode":"MANUL_LAUNCH_FAILED","processExitCode":null,"stdoutByteCount":45,"stderrByteCount":12,"stdoutSha256":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","exceptionType":"IOException","rawOutput":"PRIVATE_ANSWER","workspaceUrl":"https://private.example/workspace","profilePath":"C:\\Users\\private\\profile"}
        """.trimIndent()
        val intakeLine = """
            {"occurredAt":"$timestamp","eventId":"$eventId","traceId":"trace-verified-109","stage":"TODO_TASKS_CREATED","event":{"message":{"text":"PRIVATE_MESSAGE_BODY","permalink":"https://private.example/message"}},"result":{"outcome":"TASK_CREATED","rootTaskId":41,"replyTaskId":42,"reason":"PRIVATE_SUGGESTED_REPLY"},"error":"PRIVATE_COOKIE"}
        """.trimIndent()
        val unsafeReasonDiagnosticLine = """{"occurredAt":"$timestamp","traceId":"trace-unsafe-reason","component":"MANUL","stage":"MANUL_PROCESS","outcome":"FAILED","reasonCode":"PRIVATE_REASON_TEXT"}"""
        Files.writeString(
            logs.resolve("slack-diagnostics.jsonl"),
            listOf(diagnosticLine, unsafeReasonDiagnosticLine).joinToString(separator = "\n", postfix = "\n"),
        )
        Files.writeString(logs.resolve("slack-intake.jsonl"), intakeLine + "\n")
        Files.writeString(
            appDirectory.resolve("sphinx.json"),
            """{"slack":{"sendMessagesEnabled":false,"apiToken":"PRIVATE_TOKEN","workspaceUrl":"https://private.example"},"mcp":{"enabled":true,"providers":["slack"]},"outbound":{"automation":{"automaticMessages":{"enabled":false},"automaticReplies":{"enabled":false},"emergencyDisable":true}}}""",
        )
        Files.writeString(appDirectory.resolve("inbox.db"), "PRIVATE_DATABASE")
        Files.writeString(appDirectory.resolve("slack-message-cursor.json"), "PRIVATE_CURSOR")
        Files.createDirectories(appDirectory.resolve("slack-browser-profile"))
        Files.writeString(appDirectory.resolve("slack-browser-profile/cookies.json"), "PRIVATE_COOKIE")

        val archive = DiagnosticSupportBundleExporter(appDirectory).export(appDirectory.resolve("support.zip"))

        ZipFile(archive.toFile()).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertEquals(
                setOf("metadata.json", "slack-diagnostics.jsonl", "intake-index.jsonl", "manifest.json"),
                names,
            )
            val diagnostics = zip.getInputStream(zip.getEntry("slack-diagnostics.jsonl"))
                .bufferedReader().use { it.readText() }
            val intakeIndex = zip.getInputStream(zip.getEntry("intake-index.jsonl"))
                .bufferedReader().use { it.readText() }
            val metadata = zip.getInputStream(zip.getEntry("metadata.json"))
                .bufferedReader().use { it.readText() }

            assertTrue(diagnostics.contains("MANUL_LAUNCH_FAILED"))
            val diagnosticRecords = diagnostics.lineSequence()
                .filter { it.isNotBlank() }
                .map { Json.parseToJsonElement(it).jsonObject }
                .toList()
            assertEquals(2, diagnosticRecords.size, "Exported diagnostics must remain valid JSONL")
            assertEquals(
                "MANUL_LAUNCH_FAILED",
                diagnosticRecords.first().getValue("reasonCode").jsonPrimitive.content,
            )
            assertFalse("reasonCode" in diagnosticRecords[1])
            assertTrue(diagnostics.contains(eventId))
            assertFalse(diagnostics.contains("PRIVATE_REASON_TEXT"))
            assertFalse(diagnostics.contains("PRIVATE_ANSWER"))
            assertFalse(diagnostics.contains("https://"))
            assertFalse(diagnostics.contains("C:\\Users"))
            assertFalse(diagnostics.contains("PRIVATE_COOKIE"))

            assertTrue(intakeIndex.contains(eventId))
            assertTrue(intakeIndex.contains("trace-verified-109"))
            assertTrue(intakeIndex.contains("TASK_CREATED"))
            assertTrue(intakeIndex.contains("41"))
            assertTrue(intakeIndex.contains("42"))
            assertFalse(intakeIndex.contains("PRIVATE_MESSAGE_BODY"))
            assertFalse(intakeIndex.contains("PRIVATE_SUGGESTED_REPLY"))
            assertFalse(intakeIndex.contains("https://"))
            assertFalse(intakeIndex.contains("PRIVATE_COOKIE"))

            assertTrue(metadata.contains("runtimeVersion"))
            assertTrue(metadata.contains("excludedData"))
            assertFalse(metadata.contains("PRIVATE_DATABASE"))
            assertFalse(metadata.contains("PRIVATE_TOKEN"))
            assertFalse(metadata.contains("https://private.example"))
            assertTrue(metadata.contains("configFingerprint"))
            assertEquals(intakeLine + "\n", Files.readString(logs.resolve("slack-intake.jsonl")))
            assertTrue(Files.exists(appDirectory.resolve("inbox.db")))
            assertTrue(Files.exists(appDirectory.resolve("slack-browser-profile/cookies.json")))
            assertTrue(Files.exists(appDirectory.resolve("slack-message-cursor.json")))

            val manifest = Json.parseToJsonElement(
                zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() },
            ).jsonObject
            val listed = manifest["files"]!!.jsonArray
            assertEquals(names - "manifest.json", listed.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet())
            listed.forEach { item ->
                val file = item.jsonObject
                val name = file["name"]!!.jsonPrimitive.content
                val expected = file["sha256"]!!.jsonPrimitive.content
                val bytes = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                assertEquals(expected, sha256(bytes))
                assertEquals(bytes.size.toLong(), file["bytes"]!!.jsonPrimitive.content.toLong())
                assertTrue(file["timestamp"]!!.jsonPrimitive.content.endsWith("Z"))
            }
        }
    }

    @Test
    fun `configuration fingerprint reads config outside runtime state directory`() {
        val appDirectory = Files.createTempDirectory("sphinx-config-fingerprint")
        val configDirectory = Files.createDirectories(appDirectory.resolveSibling("sphinx-user-config"))
        val configFile = configDirectory.resolve("sphinx.json")
        Files.writeString(configFile, """{"mcp":{"enabled":true,"providers":["slack"]}}""")

        val exporter = DiagnosticSupportBundleExporter(appDirectory, configFile)

        assertTrue(exporter.configurationFingerprint() != null)
    }

    @Test
    fun `intake index retains trace-correlated automatic send outcomes and safe reason codes`() {
        val appDirectory = Files.createTempDirectory("sphinx-automatic-send-index")
        val logs = Files.createDirectories(appDirectory.resolve("logs"))
        val eventId = "a".repeat(64)
        val timestamp = "2026-11-28T16:00:00Z"
        val sent = """{"occurredAt":"$timestamp","eventId":"$eventId:automatic-message","traceId":"trace-send-success","stage":"AUTOMATIC_MESSAGE_SENT","event":{"message":{"text":"PRIVATE_MESSAGE_BODY"}},"result":{"outcome":"SENT","providerMessageId":"PRIVATE_PROVIDER_ID"}}"""
        val failed = """{"occurredAt":"$timestamp","eventId":"$eventId:automatic-reply","traceId":"trace-send-failed","stage":"AUTOMATIC_REPLY_FAILED","event":{"message":{"text":"PRIVATE_MESSAGE_BODY"}},"result":{"outcome":"FAILED","reason":"AUTOMATION_SEND_RUNTIME_FAILURE","providerMessageId":"PRIVATE_PROVIDER_ID"}}"""
        Files.writeString(
            logs.resolve("slack-intake.jsonl"),
            listOf(sent, failed).joinToString(separator = "\n", postfix = "\n"),
        )

        val archive = DiagnosticSupportBundleExporter(appDirectory).export(appDirectory.resolve("support.zip"))

        ZipFile(archive.toFile()).use { zip ->
            val index = zip.getInputStream(zip.getEntry("intake-index.jsonl"))
                .bufferedReader().use { it.readText() }
            val records = index.lineSequence()
                .filter { it.isNotBlank() }
                .map { Json.parseToJsonElement(it).jsonObject }
                .toList()

            assertEquals(2, records.size)
            assertEquals("trace-send-success", records[0].getValue("traceId").jsonPrimitive.content)
            assertEquals("AUTOMATIC_MESSAGE_SENT", records[0].getValue("stage").jsonPrimitive.content)
            assertEquals("SENT", records[0].getValue("outcome").jsonPrimitive.content)
            assertEquals("trace-send-failed", records[1].getValue("traceId").jsonPrimitive.content)
            assertEquals("AUTOMATIC_REPLY_FAILED", records[1].getValue("stage").jsonPrimitive.content)
            assertEquals("FAILED", records[1].getValue("outcome").jsonPrimitive.content)
            assertEquals(
                "AUTOMATION_SEND_RUNTIME_FAILURE",
                records[1].getValue("reasonCode").jsonPrimitive.content,
            )
            assertFalse(index.contains("PRIVATE_MESSAGE_BODY"))
            assertFalse(index.contains("PRIVATE_PROVIDER_ID"))
        }
    }

    @Test
    fun `oversized historical diagnostics export keeps newest records within five MiB`() {
        val appDirectory = Files.createTempDirectory("sphinx-diagnostic-export-bound")
        val logs = Files.createDirectories(appDirectory.resolve("logs"))
        val padding = "A".repeat(60)
        val source = buildString {
            // The sanitized representation itself must exceed 5 MiB so the retention
            // assertion verifies exporter behavior rather than only source-file size.
            repeat(24_000) { index ->
                val traceId = ("t" + index.toString().padStart(6, '0') + "x".repeat(121)).take(128)
                append(
                    """{"occurredAt":"2026-11-28T16:00:00Z","traceId":"$traceId","component":"$padding","operationName":"$padding","sourceTraceId":"$padding","stage":"$padding","outcome":"FAILED","sourceMode":"$padding","reasonCode":"$padding"}""",
                )
                append('\n')
            }
        }
        Files.writeString(logs.resolve("slack-diagnostics.jsonl"), source)

        val archive = DiagnosticSupportBundleExporter(appDirectory).export(appDirectory.resolve("support.zip"))

        ZipFile(archive.toFile()).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("slack-diagnostics.jsonl")).use { it.readBytes() }
            assertTrue(bytes.size <= 5 * 1024 * 1024)
            val exported = bytes.toString(Charsets.UTF_8)
            assertTrue(exported.contains("t023999"))
            assertFalse(exported.contains("t000000"))
        }
        // Export is read-only; oversized historical source remains untouched.
        assertEquals(source, Files.readString(logs.resolve("slack-diagnostics.jsonl")))
    }

    @Test
    fun `export validates zip destination and never overwrites an existing file`() {
        val appDirectory = Files.createTempDirectory("sphinx-diagnostic-paths")
        val exporter = DiagnosticSupportBundleExporter(appDirectory)
        val invalidExtension = appDirectory.resolve("support.txt")
        val existing = appDirectory.resolve("existing.zip")
        Files.writeString(existing, "DO_NOT_OVERWRITE")

        var invalidRejected = false
        try {
            exporter.export(invalidExtension)
        } catch (_: IllegalArgumentException) {
            invalidRejected = true
        }
        assertTrue(invalidRejected)
        assertFalse(Files.exists(invalidExtension))

        var existingRejected = false
        try {
            exporter.export(existing)
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            existingRejected = true
        }
        assertTrue(existingRejected)
        assertEquals("DO_NOT_OVERWRITE", Files.readString(existing))
    }

    @Test
    fun `diagnostic rotation retains only bounded recent generations`() {
        val logs = Files.createTempDirectory("sphinx-diagnostic-rotation")
        val logFile = logs.resolve("slack-diagnostics.jsonl")
        val logger = JsonlSlackDiagnosticLogger(logFile, maxBytes = 1_500, maxArchives = 2)

        repeat(18) { index ->
            logger.record(
                SlackDiagnosticEvent(
                    occurredAt = Instant.parse("2026-11-28T16:00:00Z").plusSeconds(index.toLong()),
                    traceId = "trace-$index",
                    component = "TEST",
                    stage = "TEST_STAGE",
                    outcome = "OK",
                    reasonCode = "ROTATION_$index",
                ),
            )
        }

        assertTrue(Files.exists(logFile))
        assertTrue(Files.exists(logFile.resolveSibling("slack-diagnostics.jsonl.1")))
        assertTrue(Files.exists(logFile.resolveSibling("slack-diagnostics.jsonl.2")))
        assertFalse(Files.exists(logFile.resolveSibling("slack-diagnostics.jsonl.3")))
        val recentContents = listOf(
            logFile,
            logFile.resolveSibling("slack-diagnostics.jsonl.1"),
            logFile.resolveSibling("slack-diagnostics.jsonl.2"),
        ).joinToString("\n") { Files.readString(it) }
        assertTrue(recentContents.contains("ROTATION_17"))
        assertTrue(recentContents.contains("ROTATION_16"))
        assertTrue(recentContents.contains("ROTATION_15"))
        assertFalse(recentContents.contains("ROTATION_0"))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
