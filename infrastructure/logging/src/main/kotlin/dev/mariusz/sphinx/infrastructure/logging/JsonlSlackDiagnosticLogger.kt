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
) : SlackDiagnosticLogger {
    private val lock = Any()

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

                FileChannel.open(
                    target,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND,
                ).use { channel ->
                    channel.lock().use {
                        val buffer = ByteBuffer.wrap(line.toByteArray(Charsets.UTF_8))
                        while (buffer.hasRemaining()) channel.write(buffer)
                        channel.force(true)
                    }
                }
            }
        } catch (error: Exception) {
            runCatching { onWriteFailure(error) }
        }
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
