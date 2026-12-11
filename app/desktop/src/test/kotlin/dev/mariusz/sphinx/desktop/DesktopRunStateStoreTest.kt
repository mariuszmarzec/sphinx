package dev.mariusz.sphinx.desktop

import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopRunStateStoreTest {
    @Test
    fun `unclean previous process is detected with last event and heartbeat after restart`() {
        val directory = Files.createTempDirectory("sphinx-run-state-unclean")
        val stateFile = directory.resolve("desktop-run-state.properties")
        val firstStore = DesktopRunStateStore(stateFile)
        val firstRunId = UUID.randomUUID()
        val startedAt = Instant.parse("2026-12-11T18:00:00Z")

        val first = firstStore.beginRun(
            runId = firstRunId,
            processId = 41001L,
            appVersion = "1.2.3",
            buildCommit = "a".repeat(40),
            at = startedAt,
            processIsAlive = { false },
        )
        assertEquals(PreviousDesktopRunKind.NONE, first.kind)

        firstStore.recordEvent("RUNTIME_STARTED", startedAt.plusSeconds(5))
        firstStore.heartbeat(startedAt.plusSeconds(30))

        val persisted = assertNotNull(firstStore.read())
        assertEquals("RUNNING", persisted.status)
        assertEquals(firstRunId.toString(), persisted.runId)
        assertEquals("RUNTIME_STARTED", persisted.lastEvent)
        assertEquals(startedAt.plusSeconds(30), persisted.heartbeatAt)

        val secondRun = DesktopRunStateStore(stateFile).beginRun(
            runId = UUID.randomUUID(),
            processId = 41002L,
            appVersion = "1.2.4",
            buildCommit = "b".repeat(40),
            at = startedAt.plusSeconds(60),
            processIsAlive = { false },
        )

        assertEquals(PreviousDesktopRunKind.UNCLEAN, secondRun.kind)
        assertEquals("RUNTIME_STARTED", secondRun.state?.lastEvent)
        assertEquals(startedAt.plusSeconds(30), secondRun.state?.heartbeatAt)
        assertEquals("RUNNING", assertNotNull(DesktopRunStateStore(stateFile).read()).status)
    }

    @Test
    fun `clean shutdown is distinguished from a process that disappeared`() {
        val stateFile = Files.createTempDirectory("sphinx-run-state-clean")
            .resolve("desktop-run-state.properties")
        val store = DesktopRunStateStore(stateFile)
        val at = Instant.parse("2026-12-11T19:00:00Z")

        store.beginRun(
            runId = UUID.randomUUID(),
            processId = 42001L,
            appVersion = "dev",
            buildCommit = "unknown",
            at = at,
            processIsAlive = { false },
        )
        store.markCleanShutdown(at = at.plusSeconds(10))

        val next = store.beginRun(
            runId = UUID.randomUUID(),
            processId = 42002L,
            appVersion = "dev",
            buildCommit = "unknown",
            at = at.plusSeconds(20),
            processIsAlive = { false },
        )

        assertEquals(PreviousDesktopRunKind.CLEAN, next.kind)
        assertEquals("CLEAN_SHUTDOWN", next.state?.status)
    }

    @Test
    fun `still alive previous pid is not falsely reported as a crash`() {
        val stateFile = Files.createTempDirectory("sphinx-run-state-active")
            .resolve("desktop-run-state.properties")
        val store = DesktopRunStateStore(stateFile)
        store.beginRun(
            runId = UUID.randomUUID(),
            processId = 43001L,
            appVersion = "dev",
            buildCommit = "unknown",
            processIsAlive = { false },
        )

        val next = store.beginRun(
            runId = UUID.randomUUID(),
            processId = 43002L,
            appVersion = "dev",
            buildCommit = "unknown",
            processIsAlive = { true },
        )

        assertEquals(PreviousDesktopRunKind.STILL_RUNNING, next.kind)
    }

    @Test
    fun `event names are restricted to safe stable diagnostic codes`() {
        val stateFile = Files.createTempDirectory("sphinx-run-state-event")
            .resolve("desktop-run-state.properties")
        val store = DesktopRunStateStore(stateFile)
        store.beginRun(
            runId = UUID.randomUUID(),
            processId = 44001L,
            appVersion = "dev",
            buildCommit = "unknown",
            processIsAlive = { false },
        )

        kotlin.test.assertFailsWith<IllegalArgumentException> {
            store.recordEvent("message-body-should-not-be-stored")
        }
        assertEquals("PROCESS_STARTED", assertNotNull(store.read()).lastEvent)
    }

    @Test
    fun `invalid state file is ignored rather than partially trusted`() {
        val stateFile = Files.createTempDirectory("sphinx-run-state-corrupt")
            .resolve("desktop-run-state.properties")
        Files.writeString(stateFile, "status=RUNNING\nprocessId=not-a-pid\n")
        assertNull(DesktopRunStateStore(stateFile).read())
        assertTrue(Files.size(stateFile) > 0L)
    }
}
