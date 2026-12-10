package dev.mariusz.sphinx.desktop

import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertTrue

class DesktopCrashDiagnosticsTest {
    @Test
    fun `appends uncaught failure stack traces to the local crash log`() {
        val directory = Files.createTempDirectory("sphinx-desktop-crash")
        val logFile = directory.resolve("logs/desktop-crash.log")
        val occurredAt = Instant.parse("2026-12-08T21:00:00Z")

        val written = DesktopCrashDiagnostics.appendCrashReport(
            logFile = logFile,
            threadName = "AWT-EventQueue-0",
            error = IllegalStateException("desktop test failure"),
            occurredAt = occurredAt,
        )

        assertTrue(Files.isRegularFile(written))
        val content = Files.readString(written)
        assertContains(content, "occurredAt=$occurredAt")
        assertContains(content, "thread=AWT-EventQueue-0")
        assertContains(content, "IllegalStateException: desktop test failure")
    }

    @Test
    fun `records startup lifecycle events even when no uncaught exception occurs`() {
        val directory = Files.createTempDirectory("sphinx-desktop-lifecycle")
        val logFile = directory.resolve("logs/desktop-lifecycle.log")
        val occurredAt = Instant.parse("2026-12-09T22:00:00Z")

        val written = DesktopCrashDiagnostics.appendLifecycleEvent(
            logFile = logFile,
            event = "MAIN_ENTERED",
            threadName = "main",
            occurredAt = occurredAt,
        )

        assertTrue(Files.isRegularFile(written))
        val content = Files.readString(written)
        assertContains(content, "occurredAt=$occurredAt")
        assertContains(content, "event=MAIN_ENTERED")
        assertContains(content, "thread=main")
    }
}
