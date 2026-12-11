package dev.mariusz.sphinx.desktop

import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertTrue

/**
 * Regression tests for lifecycle session correlation and bounded log rotation.
 * Follows the existing isolated temp-directory pattern used by the desktop tests.
 */
class DesktopLifecycleRotationTest {

    @Test
    fun `lifecycle event includes sessionId`() {
        val directory = Files.createTempDirectory("sphinx-lifecycle-session-id")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val sessionUuid = UUID.randomUUID()

        DesktopCrashDiagnostics.appendLifecycleEvent(
            logFile = logFile,
            event = "TEST_EVENT",
            threadName = "test-thread",
            sessionId = sessionUuid,
        )

        val content = Files.readString(logFile)
        assertContains(content, "sessionId=$sessionUuid")
        assertContains(content, "event=TEST_EVENT")
    }

    @Test
    fun `lifecycle event includes parentPid`() {
        val directory = Files.createTempDirectory("sphinx-lifecycle-parent-pid")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val parentPid = ProcessHandle.current().parent().map { it.pid() }.orElse(-1L)

        DesktopCrashDiagnostics.appendLifecycleEvent(
            logFile = logFile,
            event = "TEST_EVENT",
            threadName = "test-thread",
            parentPid = parentPid,
        )

        val content = Files.readString(logFile)
        assertContains(content, "parentPid=$parentPid")
    }

    @Test
    fun `lifecycle event includes buildCommit`() {
        val directory = Files.createTempDirectory("sphinx-lifecycle-build-commit")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val buildCommit = "abc1234567890abcdef1234567890abcdef123456"

        DesktopCrashDiagnostics.appendLifecycleEvent(
            logFile = logFile,
            event = "TEST_EVENT",
            threadName = "test-thread",
            buildCommit = buildCommit,
        )

        val content = Files.readString(logFile)
        assertContains(content, "buildCommit=$buildCommit")
    }

    @Test
    fun `lifecycle event uses unknown when buildCommit is blank`() {
        val directory = Files.createTempDirectory("sphinx-lifecycle-build-blank")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")

        DesktopCrashDiagnostics.appendLifecycleEvent(
            logFile = logFile,
            event = "TEST_EVENT",
            threadName = "test-thread",
            buildCommit = "",
        )

        val content = Files.readString(logFile)
        assertContains(content, "buildCommit=unknown")
    }

    @Test
    fun `lifecycle event records SHUTDOWN_START`() {
        val directory = Files.createTempDirectory("sphinx-shutdown-start")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val sessionUuid = UUID.randomUUID()

        DesktopCrashDiagnostics.recordShutdownStart(sessionId = sessionUuid, logFile = logFile)

        val content = Files.readString(logFile)
        assertContains(content, "event=SHUTDOWN_START")
        assertContains(content, "sessionId=$sessionUuid")
    }

    @Test
    fun `lifecycle event records SHUTDOWN_COMPLETE`() {
        val directory = Files.createTempDirectory("sphinx-shutdown-complete")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val sessionUuid = UUID.randomUUID()

        DesktopCrashDiagnostics.recordShutdownComplete(sessionId = sessionUuid, logFile = logFile)

        val content = Files.readString(logFile)
        assertContains(content, "event=SHUTDOWN_COMPLETE")
        assertContains(content, "sessionId=$sessionUuid")
    }

    @Test
    fun `lifecycle event records SHUTDOWN_FAILURE with error`() {
        val directory = Files.createTempDirectory("sphinx-shutdown-failure")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val sessionUuid = UUID.randomUUID()
        val error = IllegalStateException("Shutdown test failure")

        DesktopCrashDiagnostics.recordShutdownFailure(
            sessionId = sessionUuid,
            error = error,
            logFile = logFile,
        )

        val content = Files.readString(logFile)
        assertContains(content, "event=SHUTDOWN_FAILURE")
        assertContains(content, "sessionId=$sessionUuid")
        assertContains(content, "error=java.lang.IllegalStateException: Shutdown test failure")
    }

    @Test
    fun `rotation bounds the number of retained log files`() {
        val directory = Files.createTempDirectory("sphinx-rotation-bound")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val rotationSize = 64L // Force a rotation on every write.
        val maxFiles = 5

        repeat(8) { index ->
            DesktopCrashDiagnostics.appendLifecycleEvent(
                logFile = logFile,
                event = "EVT_$index",
                threadName = "test",
                rotationSize = rotationSize,
                maxFiles = maxFiles,
            )
        }

        val retained = Files.list(directory.resolve("logs")).use { stream ->
            stream
                .filter { it.fileName.toString().startsWith("desktop-lifecycle.log") }
                .toList()
        }

        assertTrue(
            retained.size <= maxFiles + 1,
            "Retained log files must not exceed maxFiles + active file, got ${retained.size}",
        )
    }

    @Test
    fun `rotation never loses events within the retained window`() {
        val directory = Files.createTempDirectory("sphinx-rotation-keep")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val rotationSize = 64L
        val maxFiles = 5

        // Writing maxFiles + 1 events evicts only the oldest one; the rest must survive.
        repeat(maxFiles + 1) { index ->
            DesktopCrashDiagnostics.appendLifecycleEvent(
                logFile = logFile,
                event = "EVT_$index",
                threadName = "test",
                rotationSize = rotationSize,
                maxFiles = maxFiles,
            )
        }

        val retained = Files.list(directory.resolve("logs")).use { stream ->
            stream
                .filter { it.fileName.toString().startsWith("desktop-lifecycle.log") }
                .toList()
        }
        val allContent = retained.joinToString("\n") { Files.readString(it) }

        for (index in 1..maxFiles) {
            assertContains(allContent, "event=EVT_$index")
        }
    }
}
