package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.infrastructure.manul.ManulPromptAdapter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManulPromptAdapterDiagnosticsTest {
    @Test
    fun `launch failure records only stable code and exception type`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val processor = processor(events) { _, _ -> throw IOException("C:\\Users\\private\\profile\\secret") }

        val result = processor.process(EVENT_JSON, TRACE_ID)

        assertEquals(SlackIntakeOutcome.TODO_UNAVAILABLE, result.outcome)
        assertEquals("MANUL_LAUNCH_FAILED", result.reason)
        assertEquals("MANUL_LAUNCH_FAILED", events.single().reasonCode)
        assertEquals("IOException", events.single().exceptionType)
        assertEquals(TRACE_ID, events.single().traceId)
        assertFalse(events.toString().contains("private"))
        assertFalse(events.toString().contains("secret"))
    }

    @Test
    fun `stdin failure is trace correlated and does not retain exception message`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val process = FakeProcess(stdinFailure = true)
        val result = processor(events) { _, _ -> process }.process(EVENT_JSON, TRACE_ID)

        assertEquals("MANUL_STDIN_FAILED", result.reason)
        assertEquals("MANUL_STDIN_FAILED", events.single().reasonCode)
        assertEquals(TRACE_ID, events.single().traceId)
        assertFalse(events.toString().contains("private-stdin-path"))
    }

    @Test
    fun `timeout records bounded output metadata`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val process = FakeProcess(stdout = "PRIVATE_STDOUT", stderr = "PRIVATE_STDERR", completes = false)
        val result = processor(events, timeout = Duration.ofMillis(1)) { _, _ -> process }
            .process(EVENT_JSON, TRACE_ID)

        val event = events.single()
        assertEquals("MANUL_TIMEOUT", result.reason)
        assertEquals("MANUL_TIMEOUT", event.reasonCode)
        assertEquals("TIMEOUT", event.protocolStatus)
        assertEquals("PRIVATE_STDOUT".toByteArray().size.toLong(), event.stdoutByteCount)
        assertEquals("PRIVATE_STDERR".toByteArray().size.toLong(), event.stderrByteCount)
        assertEquals(64, event.stdoutSha256?.length)
        assertEquals(64, event.stderrSha256?.length)
        assertFalse(events.toString().contains("PRIVATE_STDOUT"))
        assertFalse(events.toString().contains("PRIVATE_STDERR"))
    }

    @Test
    fun `non zero exit without envelope is reported without raw output`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val result = processor(events) { _, _ ->
            FakeProcess(stdout = "PRIVATE_MESSAGE_BODY", stderr = "PRIVATE_STDERR", exitCode = 17)
        }.process(EVENT_JSON, TRACE_ID)

        assertEquals("MANUL_NONZERO_EXIT_WITHOUT_JSON", result.reason)
        assertEquals(17, events.single().processExitCode)
        assertEquals("MANUL_NONZERO_EXIT_WITHOUT_JSON", events.single().reasonCode)
        assertFalse(events.toString().contains("PRIVATE_MESSAGE_BODY"))
        assertFalse(events.toString().contains("PRIVATE_STDERR"))
    }

    @Test
    fun `completed envelope without marker is diagnosed safely`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val output = envelope("PRIVATE_ANSWER_WITHOUT_MARKER")
        val result = processor(events) { _, _ -> FakeProcess(stdout = output) }
            .process(EVENT_JSON, TRACE_ID)

        assertEquals("MANUL_RESULT_MARKER_MISSING", result.reason)
        assertEquals(false, events.single().resultMarkerFound)
        assertEquals("RESULT_MARKER_MISSING", events.single().protocolStatus)
        assertFalse(events.toString().contains("PRIVATE_ANSWER"))
    }

    @Test
    fun `malformed result marker is reported without preserving answer text`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val result = processor(events) { _, _ ->
            FakeProcess(stdout = envelope("SPHINX_RESULT_JSON: PRIVATE_MALFORMED_RESULT"))
        }.process(EVENT_JSON, TRACE_ID)

        assertEquals("MANUL_RESULT_JSON_INVALID", result.reason)
        assertEquals("MANUL_RESULT_JSON_INVALID", events.single().reasonCode)
        assertEquals(true, events.single().resultMarkerFound)
        assertFalse(events.toString().contains("PRIVATE_MALFORMED_RESULT"))
    }

    @Test
    fun `Todo Local unavailable reason is normalized to a stable code`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val output = buildJsonObject {
            put("status", "UNAVAILABLE")
            put("reason", "PRIVATE_TODO_CONNECTION_STRING")
        }.toString()
        val result = processor(events) { _, _ -> FakeProcess(stdout = output) }
            .process(EVENT_JSON, TRACE_ID)

        assertEquals("MANUL_TODO_LOCAL_UNAVAILABLE", result.reason)
        assertEquals("MANUL_TODO_LOCAL_UNAVAILABLE", events.single().reasonCode)
        assertFalse(events.toString().contains("PRIVATE_TODO_CONNECTION_STRING"))
    }

    @Test
    fun `success records task IDs only through normal result and safe process metadata`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val answer = """Model answer PRIVATE_ANSWER
            |SPHINX_RESULT_JSON: {"outcome":"TASK_CREATED","rootTaskId":41,"replyTaskId":42,"suggestedReply":"PRIVATE_SUGGESTED_REPLY","reason":"PRIVATE_REASON_TEXT"}
        """.trimMargin()
        val result = processor(events) { _, _ -> FakeProcess(stdout = envelope(answer)) }
            .process(EVENT_JSON, TRACE_ID)

        assertEquals(SlackIntakeOutcome.TASK_CREATED, result.outcome)
        assertEquals(41, result.rootTaskId)
        assertEquals(42, result.replyTaskId)
        assertEquals("PRIVATE_SUGGESTED_REPLY", result.suggestedReply)
        assertNull(result.rawResponse)
        assertNull(result.reason)
        val event = events.single()
        assertEquals(TRACE_ID, event.traceId)
        assertEquals("MANUL_TASK_CREATED", event.reasonCode)
        assertEquals("RESULT_VALID", event.protocolStatus)
        assertEquals(0, event.processExitCode)
        assertNotNull(event.stdoutSha256)
        assertFalse(events.toString().contains("PRIVATE_ANSWER"))
        assertFalse(events.toString().contains("PRIVATE_SUGGESTED_REPLY"))
        assertFalse(events.toString().contains("PRIVATE_MESSAGE_BODY"))
    }

    private fun processor(
        events: MutableList<SlackDiagnosticEvent>,
        timeout: Duration = Duration.ofSeconds(2),
        starter: (String, String) -> Process,
    ) = ManulPromptAdapter(
        shellExecutable = "test-shell",
        shellCommand = "test-command",
        timeout = timeout,
        diagnostics = SlackDiagnosticLogger { events += it },
        processStarter = starter,
    )

    private fun envelope(answer: String): String = buildJsonObject {
        put("status", "COMPLETED")
        put("answer", answer)
    }.toString()

    private class FakeProcess(
        stdout: String = "",
        stderr: String = "",
        private val exitCode: Int = 0,
        private val completes: Boolean = true,
        private val stdinFailure: Boolean = false,
    ) : Process() {
        private val stdoutStream = ByteArrayInputStream(stdout.toByteArray())
        private val stderrStream = ByteArrayInputStream(stderr.toByteArray())
        private val stdinStream = object : OutputStream() {
            override fun write(value: Int) {
                if (stdinFailure) throw IOException("private-stdin-path")
            }
        }

        override fun getOutputStream(): OutputStream = stdinStream
        override fun getInputStream() = stdoutStream
        override fun getErrorStream() = stderrStream
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = completes
        override fun waitFor(): Int = exitCode
        override fun exitValue(): Int {
            if (!completes) throw IllegalThreadStateException()
            return exitCode
        }
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = !completes
    }

    private companion object {
        val TRACE_ID = "a".repeat(64)
        const val EVENT_JSON = """{"message":{"text":"PRIVATE_MESSAGE_BODY","permalink":"https://private.example/message"}}"""
    }
}
