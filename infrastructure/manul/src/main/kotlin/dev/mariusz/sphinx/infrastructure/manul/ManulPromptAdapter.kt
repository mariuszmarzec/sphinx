package dev.mariusz.sphinx.infrastructure.manul

import dev.mariusz.sphinx.application.PromptExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Thin process adapter around the installed `manul --prompt` CLI.
 * It deliberately knows nothing about Slack, inbox state, or reply sending.
 */
class ManulPromptAdapter(
    private val executable: String = "manul",
    private val timeout: Duration = Duration.ofMinutes(2),
) : PromptExecutor {
    override suspend fun execute(prompt: String): String = withContext(Dispatchers.IO) {
        require(prompt.isNotBlank()) { "Prompt must not be blank." }
        require(!timeout.isNegative && !timeout.isZero) { "Timeout must be positive." }

        val process = try {
            ProcessBuilder(executable, "--prompt", prompt)
                .redirectErrorStream(true)
                .start()
        } catch (error: Exception) {
            throw ManulExecutionException("Could not start '$executable'. Is Manul installed and on PATH?", error)
        }

        val output = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader().use { it.readText() }
        }

        val completed = try {
            process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw ManulExecutionException("Manul execution was interrupted.", error)
        }

        if (!completed) {
            process.destroyForcibly()
            output.cancel(true)
            throw ManulExecutionException("Manul did not finish within $timeout.")
        }

        val outputText = try {
            output.get(5, TimeUnit.SECONDS).trim()
        } catch (error: Exception) {
            throw ManulExecutionException("Could not read Manul output.", error)
        }

        if (process.exitValue() != 0) {
            throw ManulExecutionException(
                message = "Manul exited with code ${process.exitValue()}: ${outputText.take(2_000)}",
            )
        }

        outputText
    }
}

class ManulExecutionException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
