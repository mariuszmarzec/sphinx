package dev.mariusz.sphinx.infrastructure.logging

import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Append-only local recovery log. Full message content is stored because this
 * is the fallback when Manul cannot create the Todo Local task.
 */
class JsonlIntakeEventLogger(
    private val logFile: Path,
) : IntakeEventLogger {
    private val mutex = Mutex()

    override suspend fun append(record: IntakeLogRecord) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = logFile.toAbsolutePath()
            val parent = target.parent ?: error("Log file must have a parent directory")
            createPrivateDirectory(parent)
            val event = buildJsonObject {
                put("occurredAt", record.occurredAt.toString())
                put("eventId", record.eventId)
                put("traceId", record.traceId?.let(::JsonPrimitive) ?: JsonNull)
                put("stage", record.stage)
                put("event", parseOrString(record.eventJson))
                put("result", record.resultJson?.let(::parseOrString) ?: JsonNull)
                put("error", record.error?.let(::JsonPrimitive) ?: JsonNull)
            }.toString() + "\n"

            FileChannel.open(
                target,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            ).use { channel ->
                channel.lock().use {
                    val buffer = ByteBuffer.wrap(event.toByteArray(Charsets.UTF_8))
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
            }
            restrictFilePermissions(target)
        }
    }

    private fun parseOrString(value: String) =
        runCatching { Json.parseToJsonElement(value) }.getOrElse { JsonPrimitive(value) }

    private fun createPrivateDirectory(path: Path) {
        Files.createDirectories(path)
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
