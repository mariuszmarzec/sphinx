package dev.mariusz.sphinx.infrastructure.manul

import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.application.NoOpSlackDiagnosticLogger
import dev.mariusz.sphinx.application.TraceAwareSlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Calls the installed Manul zsh function through a login+interactive shell.
 * The Slack event is sent on stdin, never placed in process arguments.
 *
 * Process output is used only in memory to parse the protocol. Diagnostics persist
 * bounded metadata and SHA-256 digests, never stdout/stderr text.
 */
class ManulPromptAdapter(
    private val shellExecutable: String = "zsh",
    private val shellCommand: String = "manul --prompt '' --todo-local --json",
    private val timeout: Duration = Duration.ofMinutes(5),
    private val diagnostics: SlackDiagnosticLogger = NoOpSlackDiagnosticLogger,
    private val clock: Clock = Clock.systemUTC(),
    private val processStarter: (String, String) -> Process = { executable, command ->
        ProcessBuilder(executable, "-lic", command).start()
    },
) : TraceAwareSlackEventTaskProcessor {

    override suspend fun process(eventJson: String): SlackIntakeResult =
        process(eventJson, "UNSCOPED")

    override suspend fun process(eventJson: String, traceId: String): SlackIntakeResult =
        withContext(Dispatchers.IO) {
            require(eventJson.isNotBlank()) { "Slack event JSON must not be blank." }
            require(!timeout.isNegative && !timeout.isZero) { "Timeout must be positive." }

            val startedAt = System.nanoTime()
            val process = try {
                processStarter(shellExecutable, shellCommand)
            } catch (error: Exception) {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_LAUNCH_FAILED",
                    protocolStatus = "NOT_STARTED",
                    elapsedMillis = elapsedMillis(startedAt),
                    exceptionType = safeExceptionType(error),
                )
                return@withContext unavailable("MANUL_LAUNCH_FAILED")
            }

            val stdoutFuture = CompletableFuture.supplyAsync {
                capture(process.inputStream, retainText = true)
            }
            val stderrFuture = CompletableFuture.supplyAsync {
                capture(process.errorStream, retainText = false)
            }

            try {
                process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    writer.write(eventJson)
                    writer.newLine()
                }
            } catch (error: Exception) {
                process.destroyForcibly()
                val stdout = await(stdoutFuture)
                val stderr = await(stderrFuture)
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_STDIN_FAILED",
                    protocolStatus = "INPUT_FAILED",
                    exitCode = safeExitCode(process),
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                    exceptionType = safeExceptionType(error),
                )
                return@withContext unavailable("MANUL_STDIN_FAILED")
            }

            val completed = try {
                process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                val stdout = await(stdoutFuture)
                val stderr = await(stderrFuture)
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_INTERRUPTED",
                    protocolStatus = "INTERRUPTED",
                    exitCode = safeExitCode(process),
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                    exceptionType = safeExceptionType(error),
                )
                return@withContext unavailable("MANUL_INTERRUPTED")
            }

            if (!completed) {
                process.destroyForcibly()
                runCatching { process.waitFor(5, TimeUnit.SECONDS) }
                val stdout = await(stdoutFuture)
                val stderr = await(stderrFuture)
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_TIMEOUT",
                    protocolStatus = "TIMEOUT",
                    exitCode = safeExitCode(process),
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable("MANUL_TIMEOUT")
            }

            val stdout = await(stdoutFuture)
            val stderr = await(stderrFuture)
            val exitCode = process.exitValue()
            if (stdout.truncated) {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_STDOUT_LIMIT_EXCEEDED",
                    protocolStatus = "OUTPUT_TRUNCATED",
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable("MANUL_STDOUT_LIMIT_EXCEEDED")
            }

            val output = stdout.text.orEmpty()
            val envelope = findJsonEnvelope(output)
            if (envelope == null) {
                val code = if (exitCode == 0) "MANUL_NO_JSON_ENVELOPE" else "MANUL_NONZERO_EXIT_WITHOUT_JSON"
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = code,
                    protocolStatus = if (looksLikeJson(output)) "MALFORMED_ENVELOPE" else "NO_ENVELOPE",
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable(code)
            }

            val status = runCatching { envelope["status"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            if (exitCode != 0) {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_NONZERO_EXIT",
                    protocolStatus = safeProtocolStatus(status),
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable("MANUL_NONZERO_EXIT")
            }

            if (status == "UNAVAILABLE") {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_TODO_LOCAL_UNAVAILABLE",
                    protocolStatus = "UNAVAILABLE",
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable("MANUL_TODO_LOCAL_UNAVAILABLE")
            }

            if (status != "COMPLETED") {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_UNSUPPORTED_ENVELOPE_STATUS",
                    protocolStatus = safeProtocolStatus(status),
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable("MANUL_UNSUPPORTED_ENVELOPE_STATUS")
            }

            val answer = runCatching { envelope["answer"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
            val resultLine = answer.lineSequence()
                .map(String::trim)
                .lastOrNull { it.startsWith(RESULT_MARKER) }
            if (resultLine == null) {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_RESULT_MARKER_MISSING",
                    protocolStatus = "RESULT_MARKER_MISSING",
                    exitCode = exitCode,
                    resultMarkerFound = false,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                )
                return@withContext unavailable("MANUL_RESULT_MARKER_MISSING")
            }

            val resultObject = runCatching {
                Json.parseToJsonElement(resultLine.substringAfter(RESULT_MARKER).trim()).jsonObject
            }.getOrNull()
            if (resultObject == null) {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_RESULT_JSON_INVALID",
                    protocolStatus = "RESULT_JSON_INVALID",
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                    resultMarkerFound = true,
                )
                return@withContext unavailable("MANUL_RESULT_JSON_INVALID")
            }

            val outcomeName = runCatching { resultObject["outcome"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            val outcome = runCatching { SlackIntakeOutcome.valueOf(outcomeName.orEmpty()) }.getOrNull()
            if (outcome == null) {
                record(
                    traceId = traceId,
                    outcome = "FAILED",
                    reasonCode = "MANUL_OUTCOME_UNSUPPORTED",
                    protocolStatus = "OUTCOME_UNSUPPORTED",
                    exitCode = exitCode,
                    stdout = stdout,
                    stderr = stderr,
                    elapsedMillis = elapsedMillis(startedAt),
                    resultMarkerFound = true,
                )
                return@withContext unavailable("MANUL_OUTCOME_UNSUPPORTED")
            }

            val rootTaskId = runCatching { resultObject["rootTaskId"]?.jsonPrimitive?.intOrNull }.getOrNull()
            val replyTaskId = runCatching { resultObject["replyTaskId"]?.jsonPrimitive?.intOrNull }.getOrNull()
            val safeReasonCode = runCatching {
                resultObject["reason"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { SAFE_REASON_CODE.matches(it) }
            }.getOrNull()
            val suggestedReplyElement = resultObject["suggestedReply"]
            val suggestedReply = runCatching { suggestedReplyElement?.jsonPrimitive?.contentOrNull }
                .getOrNull()?.takeIf(String::isNotBlank)
            if (suggestedReplyElement != null && suggestedReply == null) {
                recordFailure("MANUL_SUGGESTED_REPLY_INVALID", traceId, exitCode, stdout, stderr, startedAt, true)
                return@withContext unavailable("MANUL_SUGGESTED_REPLY_INVALID")
            }

            val suggestedMessageElement = resultObject["suggestedMessage"]
            val suggestedMessage = runCatching { suggestedMessageElement?.jsonPrimitive?.contentOrNull }
                .getOrNull()?.takeIf(String::isNotBlank)
            if (suggestedMessageElement != null && suggestedMessage == null) {
                recordFailure("MANUL_SUGGESTED_MESSAGE_INVALID", traceId, exitCode, stdout, stderr, startedAt, true)
                return@withContext unavailable("MANUL_SUGGESTED_MESSAGE_INVALID")
            }
            if (suggestedReply != null && suggestedReply.length > MAX_AUTOMATION_MESSAGE_LENGTH) {
                recordFailure("MANUL_SUGGESTED_REPLY_TOO_LONG", traceId, exitCode, stdout, stderr, startedAt, true)
                return@withContext unavailable("MANUL_SUGGESTED_REPLY_TOO_LONG")
            }
            if (suggestedMessage != null && suggestedMessage.length > MAX_AUTOMATION_MESSAGE_LENGTH) {
                recordFailure("MANUL_SUGGESTED_MESSAGE_TOO_LONG", traceId, exitCode, stdout, stderr, startedAt, true)
                return@withContext unavailable("MANUL_SUGGESTED_MESSAGE_TOO_LONG")
            }

            val resultIsConsistent = when (outcome) {
                SlackIntakeOutcome.TASK_CREATED -> rootTaskId != null && replyTaskId != null
                SlackIntakeOutcome.EXISTING_TASK -> rootTaskId != null
                SlackIntakeOutcome.PARTIAL -> rootTaskId != null
                SlackIntakeOutcome.IGNORED,
                SlackIntakeOutcome.TODO_UNAVAILABLE -> true
            } && (suggestedReply == null || replyTaskId != null) && (suggestedMessage == null || rootTaskId != null)
            if (!resultIsConsistent) {
                recordFailure("MANUL_TASK_IDS_MISSING", traceId, exitCode, stdout, stderr, startedAt, true)
                return@withContext unavailable("MANUL_TASK_IDS_MISSING")
            }

            record(
                traceId = traceId,
                outcome = "SUCCEEDED",
                reasonCode = when (outcome) {
                    SlackIntakeOutcome.TASK_CREATED -> "MANUL_TASK_CREATED"
                    SlackIntakeOutcome.EXISTING_TASK -> "MANUL_TASK_REUSED"
                    SlackIntakeOutcome.IGNORED -> "MANUL_IGNORED"
                    SlackIntakeOutcome.PARTIAL -> "MANUL_PARTIAL"
                    SlackIntakeOutcome.TODO_UNAVAILABLE -> "MANUL_TODO_UNAVAILABLE_RESULT"
                },
                protocolStatus = "RESULT_VALID",
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                elapsedMillis = elapsedMillis(startedAt),
                resultMarkerFound = true,
            )

            SlackIntakeResult(
                outcome = outcome,
                rootTaskId = rootTaskId,
                replyTaskId = replyTaskId,
                // Free-form reason text is intentionally not retained in the diagnostics path.
                reason = safeReasonCode,
                rawResponse = null,
                suggestedReply = suggestedReply,
                suggestedMessage = suggestedMessage,
            )
        }

    private fun recordFailure(
        reasonCode: String,
        traceId: String,
        exitCode: Int?,
        stdout: CapturedOutput,
        stderr: CapturedOutput,
        startedAt: Long,
        markerFound: Boolean,
    ) = record(
        traceId = traceId,
        outcome = "FAILED",
        reasonCode = reasonCode,
        protocolStatus = "RESULT_INVALID",
        exitCode = exitCode,
        stdout = stdout,
        stderr = stderr,
        elapsedMillis = elapsedMillis(startedAt),
        resultMarkerFound = markerFound,
    )

    private fun record(
        traceId: String,
        outcome: String,
        reasonCode: String,
        protocolStatus: String,
        exitCode: Int? = null,
        stdout: CapturedOutput? = null,
        stderr: CapturedOutput? = null,
        elapsedMillis: Long,
        exceptionType: String? = null,
        resultMarkerFound: Boolean? = null,
    ) {
        val safeTraceId = traceId.takeIf { TRACE_ID.matches(it) } ?: sha256(traceId.toByteArray(StandardCharsets.UTF_8))
        runCatching {
            diagnostics.record(
                SlackDiagnosticEvent(
                    occurredAt = clock.instant(),
                    traceId = safeTraceId,
                    component = "MANUL",
                    stage = "MANUL_PROCESS",
                    outcome = outcome,
                    reasonCode = reasonCode,
                    durationMillis = elapsedMillis,
                    processExitCode = exitCode,
                    stdoutByteCount = stdout?.byteCount,
                    stderrByteCount = stderr?.byteCount,
                    stdoutLineCount = stdout?.lineCount,
                    stderrLineCount = stderr?.lineCount,
                    stdoutSha256 = stdout?.sha256,
                    stderrSha256 = stderr?.sha256,
                    resultMarkerFound = resultMarkerFound,
                    protocolStatus = protocolStatus,
                    exceptionType = exceptionType,
                    diagnosticSchemaVersion = DIAGNOSTIC_SCHEMA_VERSION,
                ),
            )
        }
    }

    private fun unavailable(reasonCode: String) = SlackIntakeResult(
        outcome = SlackIntakeOutcome.TODO_UNAVAILABLE,
        reason = reasonCode,
        rawResponse = null,
    )

    private fun capture(input: InputStream, retainText: Boolean): CapturedOutput {
        val digest = MessageDigest.getInstance("SHA-256")
        val retained = if (retainText) ByteArrayOutputStream() else null
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var byteCount = 0L
        var lineCount = 0
        var lastByte = -1
        var truncated = false
        input.use { stream ->
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                digest.update(buffer, 0, count)
                byteCount += count
                for (index in 0 until count) {
                    if (buffer[index].toInt() == 10) lineCount++
                    lastByte = buffer[index].toInt() and 0xff
                }
                if (retained != null) {
                    val remaining = MAX_RETAINED_STDOUT_BYTES - retained.size()
                    if (remaining > 0) {
                        val keep = minOf(remaining, count)
                        retained.write(buffer, 0, keep)
                        if (keep < count) truncated = true
                    } else {
                        truncated = true
                    }
                }
            }
        }
        if (byteCount > 0 && lastByte != 10) lineCount++
        return CapturedOutput(
            text = retained?.toString(StandardCharsets.UTF_8.name()),
            byteCount = byteCount,
            lineCount = lineCount,
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
            truncated = truncated,
        )
    }

    private fun await(future: CompletableFuture<CapturedOutput>): CapturedOutput =
        runCatching { future.get(5, TimeUnit.SECONDS) }.getOrDefault(EMPTY_CAPTURE)

    private fun safeExitCode(process: Process): Int? = runCatching { process.exitValue() }.getOrNull()

    private fun elapsedMillis(startedAt: Long): Long =
        ((System.nanoTime() - startedAt).coerceAtLeast(0L)) / 1_000_000L

    private fun safeExceptionType(error: Exception): String? =
        error::class.simpleName?.takeIf { EXCEPTION_TYPE.matches(it) }

    private fun safeProtocolStatus(status: String?): String = when (status) {
        "COMPLETED" -> "COMPLETED"
        "UNAVAILABLE" -> "UNAVAILABLE"
        null -> "MISSING_STATUS"
        else -> "UNSUPPORTED_STATUS"
    }

    private fun looksLikeJson(output: String): Boolean = output.lineSequence().any { it.trimStart().startsWith("{") }

    private fun findJsonEnvelope(stdout: String): JsonObject? =
        stdout.lineSequence()
            .mapNotNull { line ->
                runCatching { Json.parseToJsonElement(line.trim()).jsonObject }.getOrNull()
            }
            .lastOrNull { it["status"] != null }

    private data class CapturedOutput(
        val text: String?,
        val byteCount: Long,
        val lineCount: Int,
        val sha256: String,
        val truncated: Boolean,
    )

    private companion object {
        const val MAX_AUTOMATION_MESSAGE_LENGTH = 4_000
        const val MAX_RETAINED_STDOUT_BYTES = 512 * 1024
        const val DIAGNOSTIC_SCHEMA_VERSION = 1
        const val RESULT_MARKER = "SPHINX_RESULT_JSON:"
        val TRACE_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        val EXCEPTION_TYPE = Regex("^[A-Za-z0-9_]{1,64}$")
        val SAFE_REASON_CODE = Regex("^[A-Z0-9_]{1,64}$")
        val EMPTY_CAPTURE = CapturedOutput(
            null,
            0,
            0,
            MessageDigest.getInstance("SHA-256").digest(ByteArray(0))
                .joinToString("") { "%02x".format(it) },
            false,
        )
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
