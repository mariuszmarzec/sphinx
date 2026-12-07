package dev.mariusz.sphinx.infrastructure.logging

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Creates a privacy-reduced support archive. The full recovery JSONL, SQLite database,
 * browser profile, cursor and configuration file are never copied to the archive.
 */
class DiagnosticSupportBundleExporter(
    private val appDirectory: Path,
    private val configFile: Path = appDirectory.resolve("sphinx.json"),
    private val clock: Clock = Clock.systemUTC(),
) {
    fun export(destination: Path): Path {
        val target = destination.toAbsolutePath().normalize()
        require(target.fileName?.toString()?.endsWith(".zip", ignoreCase = true) == true) {
            "Diagnostic export destination must have a .zip extension."
        }
        val parent = requireNotNull(target.parent) { "Diagnostic export destination must have a parent directory." }
        require(target != appDirectory.resolve("logs/slack-diagnostics.jsonl").toAbsolutePath().normalize()) {
            "Diagnostic export cannot overwrite an input file."
        }
        Files.createDirectories(parent)

        val files = LinkedHashMap<String, ByteArray>()
        files["metadata.json"] = metadata().toByteArray(StandardCharsets.UTF_8)
        files["slack-diagnostics.jsonl"] = sanitizedDiagnostics(
            appDirectory.resolve("logs/slack-diagnostics.jsonl"),
        ).toByteArray(StandardCharsets.UTF_8)
        for (generation in 1..MAX_DIAGNOSTIC_ARCHIVES) {
            val archived = appDirectory.resolve("logs/slack-diagnostics.jsonl.$generation")
            if (Files.isRegularFile(archived)) {
                files["slack-diagnostics.jsonl.$generation"] =
                    sanitizedDiagnostics(archived).toByteArray(StandardCharsets.UTF_8)
            }
        }
        files["intake-index.jsonl"] = sanitizedIntakeIndex(
            appDirectory.resolve("logs/slack-intake.jsonl"),
        ).toByteArray(StandardCharsets.UTF_8)

        val generatedAt = clock.instant()
        val manifest = buildManifest(files, generatedAt).toByteArray(StandardCharsets.UTF_8)
        createPrivateFile(target)
        try {
            ZipOutputStream(Files.newOutputStream(target, StandardOpenOption.WRITE)).use { zip ->
                (files + ("manifest.json" to manifest)).forEach { (name, bytes) ->
                    val entry = ZipEntry(name).apply { time = generatedAt.toEpochMilli() }
                    zip.putNextEntry(entry)
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(target) }
            throw error
        }
        restrictFilePermissions(target)
        return target
    }

    private fun metadata(): String {
        val appVersion = safeVersion(
            DiagnosticSupportBundleExporter::class.java.getPackage()?.implementationVersion ?: "unknown",
        ) ?: "unknown"
        val buildCommit = System.getenv("SPHINX_BUILD_COMMIT")?.takeIf { BUILD_COMMIT.matches(it) }
        val playwrightVersion = runCatching {
            Class.forName("com.microsoft.playwright.Playwright").getPackage()?.implementationVersion
        }.getOrNull()?.let(::safeVersion)
        val configFingerprint = configFingerprint(configFile)
        return buildJsonObject {
            put("schemaVersion", BUNDLE_SCHEMA_VERSION)
            put("diagnosticSchemaVersion", DIAGNOSTIC_SCHEMA_VERSION)
            put("generatedAt", clock.instant().toString())
            put("appVersion", appVersion)
            put("buildCommit", buildCommit?.let(::JsonPrimitive) ?: JsonNull)
            put("runtimeOs", safePlatformValue(System.getProperty("os.name")) ?: "unknown")
            put("runtimeOsVersion", safePlatformValue(System.getProperty("os.version")) ?: "unknown")
            put("runtimeArchitecture", safePlatformValue(System.getProperty("os.arch")) ?: "unknown")
            put("runtimeVersion", safeVersion(System.getProperty("java.version")) ?: "unknown")
            put("playwrightVersion", playwrightVersion?.let(::JsonPrimitive) ?: JsonNull)
            // Chromium is not launched during export. Do not open a browser just to populate provenance.
            put("chromiumVersion", JsonNull)
            put("configFingerprint", configFingerprint?.let(::JsonPrimitive) ?: JsonNull)
            put("configFingerprintScope", "allowlisted non-secret capability switches and provider IDs only")
            put("includedData", JsonArray(listOf(
                kotlinx.serialization.json.JsonPrimitive("privacy-filtered structured diagnostics"),
                kotlinx.serialization.json.JsonPrimitive("sanitized intake event index"),
                kotlinx.serialization.json.JsonPrimitive("runtime/build metadata"),
            )))
            put("excludedData", JsonArray(listOf(
                kotlinx.serialization.json.JsonPrimitive("full intake/recovery payloads"),
                kotlinx.serialization.json.JsonPrimitive("Inbox SQLite database"),
                kotlinx.serialization.json.JsonPrimitive("browser profile and session data"),
                kotlinx.serialization.json.JsonPrimitive("message cursor"),
                kotlinx.serialization.json.JsonPrimitive("configuration contents and credentials"),
            )))
        }.toString()
    }

    fun configurationFingerprint(): String? = configFingerprint(configFile)

    private fun configFingerprint(configPath: Path): String? {
        if (!Files.isRegularFile(configPath)) return null
        return runCatching {
            val root = Json.parseToJsonElement(Files.readString(configPath)).jsonObject
            val slack = root["slack"]?.jsonObject
            val mcp = root["mcp"]?.jsonObject
            val automation = root["outbound"]?.jsonObject?.get("automation")?.jsonObject
            val safe = buildJsonObject {
                put("sendMessagesEnabled", slack?.get("sendMessagesEnabled")?.jsonPrimitive?.contentOrNull == "true")
                put("mcpEnabled", mcp?.get("enabled")?.jsonPrimitive?.contentOrNull == "true")
                val providers = (mcp?.get("providers") as? JsonArray).orEmpty()
                    .mapNotNull { value ->
                        value.jsonPrimitive.contentOrNull
                            ?.takeIf { provider -> SAFE_PROVIDER_ID.matches(provider) }
                            ?.let(::JsonPrimitive)
                    }
                put("mcpProviders", JsonArray(providers))
                put("automaticMessagesEnabled", automation?.get("automaticMessages")?.jsonObject
                    ?.get("enabled")?.jsonPrimitive?.contentOrNull == "true")
                put("automaticRepliesEnabled", automation?.get("automaticReplies")?.jsonObject
                    ?.get("enabled")?.jsonPrimitive?.contentOrNull == "true")
                put("emergencyDisable", automation?.get("emergencyDisable")?.jsonPrimitive?.contentOrNull == "true")
            }
            sha256(safe.toString().toByteArray(StandardCharsets.UTF_8))
        }.getOrNull()
    }

    private fun sanitizedDiagnostics(path: Path): String {
        if (!Files.isRegularFile(path)) return ""
        // Older installations may have created a large diagnostics file before rotation
        // existed. Keep only the newest sanitized records and cap each archive entry.
        val recent = ArrayDeque<String>()
        var retainedBytes = 0
        Files.newBufferedReader(path, StandardCharsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val safe = sanitizeDiagnosticLine(line) ?: return@forEach
                val encodedBytes = safe.toByteArray(StandardCharsets.UTF_8).size + 1
                if (encodedBytes > MAX_DIAGNOSTIC_EXPORT_BYTES) return@forEach
                while (recent.isNotEmpty() && retainedBytes + encodedBytes > MAX_DIAGNOSTIC_EXPORT_BYTES) {
                    retainedBytes -= recent.removeFirst().toByteArray(StandardCharsets.UTF_8).size + 1
                }
                recent.addLast(safe)
                retainedBytes += encodedBytes
            }
        }
        return recent.joinToString(separator = "\n", postfix = if (recent.isEmpty()) "" else "\n")
    }

    private fun sanitizeDiagnosticLine(line: String): String? = runCatching {
        if (line.length > MAX_DIAGNOSTIC_LINE_CHARS) return null
        val source = Json.parseToJsonElement(line).jsonObject
        buildJsonObject {
            for (key in SAFE_DIAGNOSTIC_STRING_FIELDS) {
                val primitive = source[key] as? JsonPrimitive ?: continue
                if (!primitive.isString) continue
                val value = primitive.content
                if (isSafeDiagnosticString(key, value)) put(key, value)
            }
            for (key in SAFE_DIAGNOSTIC_INTEGER_FIELDS) {
                val primitive = source[key] as? JsonPrimitive ?: continue
                val value = primitive.longOrNull ?: continue
                if (value >= 0 || key == "processExitCode") put(key, value)
            }
            for (key in SAFE_DIAGNOSTIC_BOOLEAN_FIELDS) {
                val primitive = source[key] as? JsonPrimitive ?: continue
                val value = primitive.contentOrNull?.toBooleanStrictOrNull() ?: continue
                put(key, value)
            }
        }.takeIf { it.isNotEmpty() }?.toString()
    }.getOrNull()

    private fun isSafeDiagnosticString(key: String, value: String): Boolean = when (key) {
        "occurredAt" -> runCatching { Instant.parse(value) }.isSuccess
        "traceId", "sourceTraceId" -> SAFE_TRACE_ID.matches(value)
        "workspaceId", "expectedWorkspaceId", "actualWorkspaceId" -> SAFE_WORKSPACE_ID.matches(value)
        "conversationId", "expectedConversationId", "actualConversationId" -> SAFE_CONVERSATION_ID.matches(value)
        "messageId" -> SAFE_MESSAGE_ID.matches(value)
        "stdoutSha256", "stderrSha256", "configFingerprint" -> SHA256.matches(value)
        "buildCommit" -> BUILD_COMMIT.matches(value)
        "appVersion", "runtimeVersion", "playwrightVersion", "chromiumVersion" -> safeVersion(value) != null
        "runtimeOs", "runtimeOsVersion", "runtimeArchitecture" -> safePlatformValue(value) != null
        "exceptionType" -> SAFE_EXCEPTION_TYPE.matches(value)
        "reasonCode" -> SAFE_DIAGNOSTIC_REASON_CODES.contains(value)
        "stage", "outcome", "component", "protocolStatus" -> SAFE_CODE.matches(value)
        "sourceMode", "operationName" -> SAFE_LABEL.matches(value)
        else -> false
    }

    /**
     * Extract only event IDs, timestamps, pipeline stages, outcomes and numeric Todo IDs.
     * The source JSONL may contain full message text, URLs and model output; none is copied.
     */
    private fun sanitizedIntakeIndex(path: Path): String {
        if (!Files.isRegularFile(path)) return ""
        val recent = ArrayDeque<String>()
        Files.newBufferedReader(path, StandardCharsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.length > MAX_INTAKE_LINE_CHARS) continue
                val safe = sanitizeIntakeLine(line) ?: continue
                if (recent.size == MAX_INTAKE_INDEX_LINES) recent.removeFirst()
                recent.addLast(safe)
            }
        }
        return recent.joinToString(separator = "\n", postfix = if (recent.isEmpty()) "" else "\n")
    }

    private fun sanitizeIntakeLine(line: String): String? = runCatching {
        val source = Json.parseToJsonElement(line).jsonObject
        val eventId = source["eventId"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { SAFE_EVENT_ID.matches(it) } ?: return null
        val occurredAt = source["occurredAt"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { runCatching { Instant.parse(it) }.isSuccess } ?: return null
        val stage = source["stage"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { SAFE_CODE.matches(it) } ?: return null
        val traceId = source["traceId"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { SAFE_TRACE_ID.matches(it) } ?: eventId.substringBefore(':')
        val result = source["result"]?.let { value ->
            runCatching { value.jsonObject }.getOrNull()
        }
        buildJsonObject {
            put("occurredAt", occurredAt)
            put("eventId", eventId)
            put("traceId", traceId)
            put("stage", stage)
            result?.get("outcome")?.jsonPrimitive?.contentOrNull
                ?.takeIf { INTAKE_OUTCOMES.contains(it) }?.let { put("outcome", it) }
            result?.get("reason")?.let { value ->
                val reason = (value as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
                    ?.takeIf { SAFE_INTAKE_REASON_CODES.contains(it) }
                reason?.let { put("reasonCode", it) }
            }
            result?.get("rootTaskId")?.jsonPrimitive?.intOrNull
                ?.takeIf { it > 0 }?.let { put("rootTaskId", it) }
            result?.get("replyTaskId")?.jsonPrimitive?.intOrNull
                ?.takeIf { it > 0 }?.let { put("replyTaskId", it) }
        }.toString()
    }.getOrNull()

    private fun buildManifest(files: Map<String, ByteArray>, generatedAt: Instant): String =
        buildJsonObject {
            put("schemaVersion", BUNDLE_SCHEMA_VERSION)
            put("generatedAt", generatedAt.toString())
            put("files", JsonArray(files.map { (name, bytes) ->
                buildJsonObject {
                    put("name", name)
                    put("bytes", bytes.size)
                    put("sha256", sha256(bytes))
                    put("schemaVersion", when (name) {
                        "slack-diagnostics.jsonl", "slack-diagnostics.jsonl.1",
                        "slack-diagnostics.jsonl.2", "slack-diagnostics.jsonl.3",
                        "slack-diagnostics.jsonl.4", "slack-diagnostics.jsonl.5" -> DIAGNOSTIC_SCHEMA_VERSION
                        "intake-index.jsonl" -> INTAKE_INDEX_SCHEMA_VERSION
                        "metadata.json" -> METADATA_SCHEMA_VERSION
                        else -> BUNDLE_SCHEMA_VERSION
                    })
                    put("timestamp", sourceTimestamp(name, generatedAt).toString())
                }
            }))
        }.toString()

    private fun sourceTimestamp(name: String, fallback: Instant): Instant {
        val source = when {
            name == "intake-index.jsonl" -> appDirectory.resolve("logs/slack-intake.jsonl")
            name == "metadata.json" -> null
            name.startsWith("slack-diagnostics.jsonl") -> appDirectory.resolve("logs").resolve(name)
            else -> null
        } ?: return fallback
        return runCatching { Files.getLastModifiedTime(source).toInstant() }.getOrDefault(fallback)
    }

    private fun createPrivateFile(path: Path) {
        try {
            Files.createFile(
                path,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        } catch (_: UnsupportedOperationException) {
            Files.createFile(path)
        }
    }

    private fun restrictFilePermissions(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        }
    }

    private fun safePlatformValue(value: String?): String? =
        value?.takeIf { it.length <= 48 && SAFE_PLATFORM_VALUE.matches(it) }

    private fun safeVersion(value: String?): String? =
        value?.takeIf { it.length <= 48 && SAFE_VERSION.matches(it) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val BUNDLE_SCHEMA_VERSION = 1
        const val DIAGNOSTIC_SCHEMA_VERSION = 1
        const val INTAKE_INDEX_SCHEMA_VERSION = 1
        const val METADATA_SCHEMA_VERSION = 1
        const val MAX_DIAGNOSTIC_ARCHIVES = 5
        const val MAX_DIAGNOSTIC_LINE_CHARS = 64 * 1024
        const val MAX_DIAGNOSTIC_EXPORT_BYTES = 5 * 1024 * 1024
        const val MAX_INTAKE_LINE_CHARS = 1024 * 1024
        const val MAX_INTAKE_INDEX_LINES = 50_000

        val SAFE_TRACE_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        val SAFE_EVENT_ID = Regex("^(?:[a-fA-F0-9]{64})(?::(?:automatic-message|automatic-reply))?$")
        val SAFE_WORKSPACE_ID = Regex("^T[A-Z0-9]{6,30}$")
        val SAFE_CONVERSATION_ID = Regex("^[CDG][A-Z0-9]{4,30}$")
        val SAFE_MESSAGE_ID = Regex("^\\d{10}\\.\\d{6}$")
        val SHA256 = Regex("^[a-fA-F0-9]{64}$")
        val BUILD_COMMIT = Regex("^[a-fA-F0-9]{40}$")
        val SAFE_EXCEPTION_TYPE = Regex("^[A-Za-z][A-Za-z0-9_]{0,63}$")
        val SAFE_CODE = Regex("^[A-Z0-9_]{1,64}$")
        // Reason values can originate in provider/model output. Keep only codes defined by
        // this application; an uppercase regex alone is not a privacy boundary.
        val SAFE_DIAGNOSTIC_REASON_CODES = setOf(
            "DIAGNOSTIC_SCHEMA_V1",
            "NO_ELIGIBLE_TRIGGER", "DIRECT_MESSAGE", "USER_MENTION", "HERE_MENTION",
            "INBOX_PERSISTENCE_FAILED", "DUPLICATE_LOG_WRITE_FAILED", "MESSAGE_ALREADY_EXISTS",
            "INTAKE_LOG_WRITE_FAILED", "PROCESSOR_UNAVAILABLE", "RESULT_LOG_WRITE_FAILED",
            "INTAKE_AND_RESULT_LOG_WRITE_FAILED", "INVALID_CONVERSATION_ID", "INVALID_MESSAGE_ID",
            "MANUL_LAUNCH_FAILED", "MANUL_STDIN_FAILED", "MANUL_INTERRUPTED", "MANUL_TIMEOUT",
            "MANUL_STDOUT_LIMIT_EXCEEDED", "MANUL_NO_JSON_ENVELOPE", "MANUL_NONZERO_EXIT_WITHOUT_JSON",
            "MANUL_NONZERO_EXIT", "MANUL_TODO_LOCAL_UNAVAILABLE", "MANUL_UNSUPPORTED_ENVELOPE_STATUS",
            "MANUL_RESULT_MARKER_MISSING", "MANUL_RESULT_JSON_INVALID", "MANUL_OUTCOME_UNSUPPORTED",
            "MANUL_SUGGESTED_REPLY_INVALID", "MANUL_SUGGESTED_MESSAGE_INVALID",
            "MANUL_SUGGESTED_REPLY_TOO_LONG", "MANUL_SUGGESTED_MESSAGE_TOO_LONG", "MANUL_TASK_IDS_MISSING",
            "MANUL_TASK_CREATED", "MANUL_TASK_REUSED", "MANUL_IGNORED", "MANUL_PARTIAL",
            "MANUL_TODO_UNAVAILABLE_RESULT",
        )
        val SAFE_INTAKE_REASON_CODES = setOf(
            "AUTOMATION_SEND_RUNTIME_FAILURE",
            "UNSUPPORTED_CAPABILITY", "AUTHENTICATION_REQUIRED", "PROVIDER_UNAVAILABLE",
        )
        val SAFE_LABEL = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        val SAFE_PLATFORM_VALUE = Regex("^[A-Za-z0-9 ._()+-]{1,48}$")
        val SAFE_VERSION = Regex("^[A-Za-z0-9.+_:-]{1,48}$")
        val SAFE_PROVIDER_ID = Regex("^[a-z][a-z0-9-]{0,31}$")
        val INTAKE_OUTCOMES = setOf("TASK_CREATED", "EXISTING_TASK", "IGNORED", "PARTIAL", "TODO_UNAVAILABLE", "SENT", "FAILED")
        val SAFE_DIAGNOSTIC_STRING_FIELDS = setOf(
            "occurredAt", "traceId", "sourceTraceId", "component", "operationName", "stage", "outcome",
            "sourceMode", "workspaceId", "conversationId", "messageId", "reasonCode",
            "expectedWorkspaceId", "actualWorkspaceId", "expectedConversationId", "actualConversationId",
            "stdoutSha256", "stderrSha256", "protocolStatus", "exceptionType", "appVersion",
            "buildCommit", "runtimeOs", "runtimeOsVersion", "runtimeArchitecture", "runtimeVersion",
            "playwrightVersion", "chromiumVersion", "configFingerprint",
        )
        val SAFE_DIAGNOSTIC_INTEGER_FIELDS = setOf(
            "durationMillis", "conversationCount", "messageCount", "mentionCount", "threadReplyCount",
            "attachmentCount", "processExitCode", "stdoutByteCount", "stderrByteCount",
            "stdoutLineCount", "stderrLineCount", "diagnosticSchemaVersion",
        )
        val SAFE_DIAGNOSTIC_BOOLEAN_FIELDS = setOf("hasHereMention", "cursorPersisted", "resultMarkerFound")
    }
}
