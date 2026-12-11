package dev.mariusz.sphinx.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopCrashPersistenceProcessTest {
    @Test
    fun `uncaught child JVM persists crash stack and next launch detects unclean previous run`() {
        val userHome = Files.createTempDirectory("sphinx-crash-child-home")
        val outputFile = userHome.resolve("child-output.log")
        val process = startProbe(userHome, outputFile, "throw")
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Crash probe child JVM did not exit")
        assertEquals(1, process.exitValue(), "Uncaught exception must keep a failing process exit code")

        val logDirectory = logsDirectory(userHome)
        val crashLog = logDirectory.resolve("desktop-crash.log")
        val lifecycleLog = logDirectory.resolve("desktop-lifecycle.log")
        val stateFile = logDirectory.resolve("desktop-run-state.properties")
        assertTrue(Files.isRegularFile(crashLog), "Missing persistent crash log")
        assertTrue(Files.readString(crashLog).contains("IllegalStateException"))
        assertTrue(Files.readString(crashLog).contains("synthetic controlled crash"))
        assertTrue(Files.readString(lifecycleLog).contains("event=CONTROLLED_CRASH_PROBE"))
        assertTrue(Files.readString(lifecycleLog).contains("event=UNCAUGHT_EXCEPTION"))

        val stateStore = DesktopRunStateStore(stateFile)
        val state = assertNotNull(stateStore.read())
        assertEquals("RUNNING", state.status)
        assertEquals("UNCAUGHT_EXCEPTION", state.lastEvent)

        val recovered = stateStore.beginRun(
            runId = UUID.randomUUID(),
            processId = ProcessHandle.current().pid(),
            appVersion = "test",
            buildCommit = "unknown",
            at = Instant.now(),
            processIsAlive = { false },
        )
        assertEquals(PreviousDesktopRunKind.UNCLEAN, recovered.kind)
        assertEquals("UNCAUGHT_EXCEPTION", recovered.state?.lastEvent)
    }

    @Test
    fun `forced child JVM termination bypasses handlers but leaves recoverable run marker`() {
        val userHome = Files.createTempDirectory("sphinx-halt-child-home")
        val outputFile = userHome.resolve("child-output.log")
        val process = startProbe(userHome, outputFile, "halt")
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Halt probe child JVM did not exit")
        assertEquals(23, process.exitValue(), "Runtime.halt must bypass shutdown/uncaught handlers")

        val logDirectory = logsDirectory(userHome)
        val crashLog = logDirectory.resolve("desktop-crash.log")
        val lifecycleLog = logDirectory.resolve("desktop-lifecycle.log")
        val stateFile = logDirectory.resolve("desktop-run-state.properties")
        assertTrue(!Files.exists(crashLog), "Forced termination must not fabricate an uncaught-exception report")
        assertTrue(Files.readString(lifecycleLog).contains("event=CONTROLLED_CRASH_PROBE"))

        val stateStore = DesktopRunStateStore(stateFile)
        val state = assertNotNull(stateStore.read())
        assertEquals("RUNNING", state.status)
        assertEquals("CONTROLLED_CRASH_PROBE", state.lastEvent)
        val recovered = stateStore.beginRun(
            runId = UUID.randomUUID(),
            processId = ProcessHandle.current().pid(),
            appVersion = "test",
            buildCommit = "unknown",
            processIsAlive = { false },
        )
        assertEquals(PreviousDesktopRunKind.UNCLEAN, recovered.kind)
    }

    @Test
    fun `successful diagnostics export marks its process exit cleanly without a runtime hook`() {
        val userHome = Files.createTempDirectory("sphinx-clean-export-child-home")
        val outputFile = userHome.resolve("child-output.log")
        val process = startProbe(userHome, outputFile, "clean-export")
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Clean export probe child JVM did not exit")
        assertEquals(0, process.exitValue(), "Successful diagnostics export must exit normally")

        val stateFile = logsDirectory(userHome).resolve("desktop-run-state.properties")
        val store = DesktopRunStateStore(stateFile)
        val state = assertNotNull(store.read())
        assertEquals("CLEAN_SHUTDOWN", state.status)
        assertEquals("PROCESS_EXITED_CLEANLY", state.lastEvent)

        val nextRun = store.beginRun(
            runId = UUID.randomUUID(),
            processId = ProcessHandle.current().pid(),
            appVersion = "test",
            buildCommit = "unknown",
            processIsAlive = { false },
        )
        assertEquals(PreviousDesktopRunKind.CLEAN, nextRun.kind)
        assertEquals("PROCESS_EXITED_CLEANLY", nextRun.state?.lastEvent)
    }

    private fun startProbe(userHome: Path, outputFile: Path, mode: String): Process {
        val classpath = System.getProperty("sphinx.test.runtimeClasspath")
        assertTrue(!classpath.isNullOrBlank(), "Gradle must provide the complete desktop test runtime classpath")
        val javaName = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "java.exe" else "java"
        val javaExecutable = Path.of(System.getProperty("java.home"), "bin", javaName)
        assertTrue(Files.isRegularFile(javaExecutable), "The current JDK java executable must exist: $javaExecutable")
        val builder = ProcessBuilder(
            javaExecutable.toString(),
            "-Duser.home=$userHome",
            "-cp",
            classpath,
            "dev.mariusz.sphinx.desktop.SphinxDesktopCrashProbe",
            mode,
        ).redirectErrorStream(true).redirectOutput(outputFile.toFile())
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            builder.environment()["LOCALAPPDATA"] = userHome.resolve("LocalAppData").toString()
        }
        return builder.start()
    }

    private fun logsDirectory(userHome: Path): Path =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            userHome.resolve("LocalAppData").resolve("Sphinx").resolve("logs")
        } else {
            userHome.resolve(".local/share/sphinx/logs")
        }
}
