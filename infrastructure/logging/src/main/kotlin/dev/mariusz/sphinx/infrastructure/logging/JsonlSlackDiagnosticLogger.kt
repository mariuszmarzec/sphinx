package dev.mariusz.sphinx.infrastructure.logging

import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Append-only, privacy-safe diagnostics for debugging the Slack ingestion pipeline.
 *
 * Unlike [JsonlIntakeEventLogger], this log intentionally never stores message bodies or
 * task payloads. Every record is correlated by traceId and uses only bounded identifiers,
 * outcome codes, durations and counters.
 *
 * A diagnostics write is best-effort: logging failures are reported to [onWriteFailure]
 * but never interrupt scanning, intake, cursor persistence or task dispatch.
 */
class JsonlSlackDiagnosticLogger(
    private val logFile: Path,
    private val onWriteFailure: (Throwable) -> Unit = {},
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxArchives: Int = DEFAULT_MAX_ARCHIVES,
) : SlackDiagnosticLogger {
    private val lock = Any()

    init {
        require(maxBytes > 0) { "Diagnostic log size limit must be positive." }
        require(maxArchives in 1..20) { "Diagnostic archive count must be between 1 and 20." }
    }

    override fun record(event: SlackDiagnosticEvent) {
        try {
            synchronized(lock) {
                val target = logFile.toAbsolutePath()
                val parent = target.parent ?: error("Diagnostic log file must have a parent directory")
                Files.createDirectories(parent)
                restrictDirectoryPermissions(parent)

                ensurePrivateFile(target)

                val line = buildJsonObject {
                    put("occurredAt", event.occurredAt.toString())
                    put("traceId", event.traceId)
                    put("component", event.component)
                    put("operationName", event.operationName?.let(::JsonPrimitive) ?: JsonNull)
                    put("sourceTraceId", event.sourceTraceId?.let(::JsonPrimitive) ?: JsonNull)
                    put("hasHereMention", event.hasHereMention?.let(::JsonPrimitive) ?: JsonNull)
                    put("expectedWorkspaceId", event.expectedWorkspaceId?.let(::JsonPrimitive) ?: JsonNull)
                    put("actualWorkspaceId", event.actualWorkspaceId?.let(::JsonPrimitive) ?: JsonNull)
                    put("expectedConversationId", event.expectedConversationId?.let(::JsonPrimitive) ?: JsonNull)
                    put("actualConversationId", event.actualConversationId?.let(::JsonPrimitive) ?: JsonNull)
                    put("processExitCode", event.processExitCode?.let(::JsonPrimitive) ?: JsonNull)
                    put("stdoutByteCount", event.stdoutByteCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("stderrByteCount", event.stderrByteCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("stdoutLineCount", event.stdoutLineCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("stderrLineCount", event.stderrLineCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("stdoutSha256", event.stdoutSha256?.let(::JsonPrimitive) ?: JsonNull)
                    put("stderrSha256", event.stderrSha256?.let(::JsonPrimitive) ?: JsonNull)
                    put("resultMarkerFound", event.resultMarkerFound?.let(::JsonPrimitive) ?: JsonNull)
                    put("protocolStatus", event.protocolStatus?.let(::JsonPrimitive) ?: JsonNull)
                    put("exceptionType", event.exceptionType?.let(::JsonPrimitive) ?: JsonNull)
                    put("diagnosticSchemaVersion", event.diagnosticSchemaVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("appVersion", event.appVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("buildCommit", event.buildCommit?.let(::JsonPrimitive) ?: JsonNull)
                    put("runtimeOs", event.runtimeOs?.let(::JsonPrimitive) ?: JsonNull)
                    put("runtimeOsVersion", event.runtimeOsVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("runtimeArchitecture", event.runtimeArchitecture?.let(::JsonPrimitive) ?: JsonNull)
                    put("runtimeVersion", event.runtimeVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("playwrightVersion", event.playwrightVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("chromiumVersion", event.chromiumVersion?.let(::JsonPrimitive) ?: JsonNull)
                    put("configFingerprint", event.configFingerprint?.let(::JsonPrimitive) ?: JsonNull)
                    put("stage", event.stage)
                    put("outcome", event.outcome)
                    put("sourceMode", event.sourceMode?.let(::JsonPrimitive) ?: JsonNull)
                    put("workspaceId", event.workspaceId?.let(::JsonPrimitive) ?: JsonNull)
                    put("conversationId", event.conversationId?.let(::JsonPrimitive) ?: JsonNull)
                    put("messageId", event.messageId?.let(::JsonPrimitive) ?: JsonNull)
                    put("reasonCode", event.reasonCode?.let(::JsonPrimitive) ?: JsonNull)
                    put("durationMillis", event.durationMillis?.let(::JsonPrimitive) ?: JsonNull)
                    put("conversationCount", event.conversationCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("messageCount", event.messageCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("mentionCount", event.mentionCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("threadReplyCount", event.threadReplyCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("attachmentCount", event.attachmentCount?.let(::JsonPrimitive) ?: JsonNull)
                    put("cursorPersisted", event.cursorPersisted?.let(::JsonPrimitive) ?: JsonNull)
                }.toString() + "\n"

                val encodedLine = line.toByteArray(Charsets.UTF_8)
                if (encodedLine.size.toLong() > maxBytes) {
                    runCatching {
                        onWriteFailure(IllegalArgumentException("Structured diagnostic record exceeded the configured log size limit."))
                    }
                    return
                }
                rotateIfNeeded(target, encodedLine.size.toLong())
                // Rotation moves the active file away; recreate it with private permissions.
                ensurePrivateFile(target)

                FileChannel.open(
                    target,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND,
                ).use { channel ->
                    channel.lock().use {
                        val buffer = ByteBuffer.wrap(encodedLine)
                        while (buffer.hasRemaining()) channel.write(buffer)
                        channel.force(true)
                    }
                }
            }
        } catch (error: Exception) {
            runCatching { onWriteFailure(error) }
        }
    }


    /**
     * Retain the active JSONL file plus a fixed number of numbered generations.
     * Recovery/intake data is deliberately not handled by this logger or policy.
     */
    private fun rotateIfNeeded(target: Path, incomingBytes: Long) {
        if (!Files.exists(target)) return
        val currentBytes = runCatching { Files.size(target) }.getOrDefault(0L)
        if (currentBytes == 0L || currentBytes + incomingBytes <= maxBytes) return

        for (index in maxArchives downTo 1) {
            val destination = target.resolveSibling("${target.fileName}.$index")
            val source = if (index == 1) target else target.resolveSibling("${target.fileName}.${index - 1}")
            if (index == maxArchives) Files.deleteIfExists(destination)
            if (Files.exists(source)) {
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
                restrictFilePermissions(destination)
            }
        }
    }

    private companion object {
        const val DEFAULT_MAX_BYTES = 5L * 1024 * 1024
        const val DEFAULT_MAX_ARCHIVES = 5
    }

    /** Create the file with owner-only permissions before the first byte is appended. */
    private fun ensurePrivateFile(path: Path) {
        if (!Files.exists(path)) {
            try {
                Files.createFile(
                    path,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
            } catch (_: UnsupportedOperationException) {
                try {
                    Files.createFile(path)
                } catch (_: FileAlreadyExistsException) {
                    // Another writer created it; permissions are restricted below before append.
                }
            } catch (_: FileAlreadyExistsException) {
                // Existing file is handled by the permission restriction below.
            }
        }
        restrictFilePermissions(path)
    }

    private fun restrictDirectoryPermissions(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        }
    }

    private fun restrictFilePermissions(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        }
    }
}
