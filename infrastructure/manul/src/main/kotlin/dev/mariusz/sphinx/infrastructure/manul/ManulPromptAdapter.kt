package dev.mariusz.sphinx.infrastructure.manul

import dev.mariusz.sphinx.application.SlackEventTaskProcessor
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
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Calls the installed Manul zsh function through a login+interactive shell.
 * The Slack event is sent on stdin, never placed in process arguments.
 */
class ManulPromptAdapter(
    private val shellExecutable: String = "zsh",
    private val shellCommand: String = "manul --prompt '' --todo-local --json",
    private val timeout: Duration = Duration.ofMinutes(5),
) : SlackEventTaskProcessor {
    override suspend fun process(eventJson: String): SlackIntakeResult = withContext(Dispatchers.IO) {
        require(eventJson.isNotBlank()) { "Slack event JSON must not be blank." }
        require(!timeout.isNegative && !timeout.isZero) { "Timeout must be positive." }

        val process = try {
            ProcessBuilder(shellExecutable, "-lic", shellCommand).start()
        } catch (error: Exception) {
            return@withContext unavailable("Could not start the Manul login shell: ${error.message ?: error::class.simpleName}")
        }

        val stdout = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader().use { it.readText() }
        }
        val stderr = CompletableFuture.supplyAsync {
            process.errorStream.bufferedReader().use { it.readText() }
        }

        try {
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(eventJson)
                writer.newLine()
            }
        } catch (error: Exception) {
            process.destroyForcibly()
            return@withContext unavailable("Could not pass the Slack event to Manul stdin: ${error.message ?: error::class.simpleName}")
        }

        val completed = try {
            process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            return@withContext unavailable("Manul intake was interrupted.")
        }

        if (!completed) {
            process.destroyForcibly()
            stdout.cancel(true)
            stderr.cancel(true)
            return@withContext unavailable("Manul intake timed out after $timeout.")
        }

        val output = runCatching { stdout.get(5, TimeUnit.SECONDS) }.getOrDefault("")
        // Drain diagnostics without retaining them; stderr can include machine paths.
        runCatching { stderr.get(5, TimeUnit.SECONDS) }

        val envelope = findJsonEnvelope(output)
            ?: return@withContext unavailable(
                if (process.exitValue() == 0) "Manul returned no machine-readable result." else "Manul exited with code ${process.exitValue()} without a machine-readable result.",
                output,
            )

        val status = envelope["status"]?.jsonPrimitive?.contentOrNull
        if (status == "UNAVAILABLE") {
            return@withContext unavailable(
                envelope["reason"]?.jsonPrimitive?.contentOrNull ?: "Manul Todo Local action mode is unavailable.",
                output,
            )
        }

        if (status != "COMPLETED") {
            return@withContext unavailable(
                envelope["error"]?.jsonPrimitive?.contentOrNull
                    ?: envelope["summary"]?.jsonPrimitive?.contentOrNull
                    ?: "Manul did not complete the Slack intake action.",
                output,
            )
        }

        val answer = envelope["answer"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val resultLine = answer.lineSequence()
            .map(String::trim)
            .lastOrNull { it.startsWith("SPHINX_RESULT_JSON:") }
            ?: return@withContext unavailable("Manul completed without the required Sphinx result marker.", output)

        val resultObject = runCatching {
            Json.parseToJsonElement(resultLine.substringAfter("SPHINX_RESULT_JSON:").trim()).jsonObject
        }.getOrNull() ?: return@withContext unavailable("Manul returned an invalid Sphinx result JSON object.", output)

        val outcomeName = resultObject["outcome"]?.jsonPrimitive?.contentOrNull
        val outcome = runCatching { SlackIntakeOutcome.valueOf(outcomeName.orEmpty()) }.getOrNull()
            ?: return@withContext unavailable("Manul returned an unsupported Slack intake outcome.", output)

        val rootTaskId = resultObject["rootTaskId"]?.jsonPrimitive?.intOrNull
        val replyTaskId = resultObject["replyTaskId"]?.jsonPrimitive?.intOrNull
        val suggestedReplyElement = resultObject["suggestedReply"]
        val suggestedReply = runCatching { suggestedReplyElement?.jsonPrimitive?.contentOrNull }
            .getOrNull()?.takeIf(String::isNotBlank)
        if (suggestedReplyElement != null && suggestedReply == null) {
            return@withContext unavailable("Manul suggestedReply must be a string.", output)
        }

        val suggestedMessageElement = resultObject["suggestedMessage"]
        val suggestedMessage = runCatching { suggestedMessageElement?.jsonPrimitive?.contentOrNull }
            .getOrNull()?.takeIf(String::isNotBlank)
        if (suggestedMessageElement != null && suggestedMessage == null) {
            return@withContext unavailable("Manul suggestedMessage must be a string.", output)
        }
        if (suggestedReply != null && suggestedReply.length > MAX_AUTOMATION_MESSAGE_LENGTH) {
            return@withContext unavailable("Manul suggested reply exceeds the configured safe length.", output)
        }
        if (suggestedMessage != null && suggestedMessage.length > MAX_AUTOMATION_MESSAGE_LENGTH) {
            return@withContext unavailable("Manul suggested message exceeds the configured safe length.", output)
        }

        val reason = resultObject["reason"]?.jsonPrimitive?.contentOrNull

        val resultIsConsistent = when (outcome) {
            SlackIntakeOutcome.TASK_CREATED -> rootTaskId != null && replyTaskId != null
            SlackIntakeOutcome.EXISTING_TASK -> rootTaskId != null
            SlackIntakeOutcome.PARTIAL -> rootTaskId != null
            SlackIntakeOutcome.IGNORED,
            SlackIntakeOutcome.TODO_UNAVAILABLE -> true
        } && (suggestedReply == null || replyTaskId != null) && (suggestedMessage == null || rootTaskId != null)
        if (!resultIsConsistent) {
            return@withContext unavailable(
                "Manul returned $outcome without the task IDs required by the result contract.",
                output,
            )
        }

        SlackIntakeResult(
            outcome = outcome,
            rootTaskId = rootTaskId,
            replyTaskId = replyTaskId,
            reason = reason,
            rawResponse = output,
            suggestedReply = suggestedReply,
            suggestedMessage = suggestedMessage,
        )
    }

    private companion object {
        const val MAX_AUTOMATION_MESSAGE_LENGTH = 4_000
    }

    private fun findJsonEnvelope(stdout: String): JsonObject? =
        stdout.lineSequence()
            .mapNotNull { line ->
                runCatching { Json.parseToJsonElement(line.trim()).jsonObject }.getOrNull()
            }
            .lastOrNull { it["status"] != null }

    private fun unavailable(reason: String, rawResponse: String? = null) = SlackIntakeResult(
        outcome = SlackIntakeOutcome.TODO_UNAVAILABLE,
        reason = reason,
        rawResponse = rawResponse,
    )
}
