package dev.mariusz.sphinx.desktop

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.Properties
import java.util.UUID

internal data class DesktopRunState(
    val status: String,
    val runId: String,
    val processId: Long,
    val appVersion: String,
    val buildCommit: String,
    val startedAt: Instant,
    val heartbeatAt: Instant,
    val lastEvent: String,
    val lastEventAt: Instant,
    val processStartInstant: Instant? = null,
)

internal enum class PreviousDesktopRunKind {
    NONE,
    CLEAN,
    STILL_RUNNING,
    UNCLEAN,
}

internal data class PreviousDesktopRun(
    val kind: PreviousDesktopRunKind,
    val state: DesktopRunState?,
)

/**
 * Durable, privacy-safe marker for detecting a desktop process that disappeared
 * without running its shutdown hook. Writes are fsynced to a sibling file and
 * atomically replaced, so a partially-written marker is not mistaken for a run.
 */
internal class DesktopRunStateStore(private val stateFile: Path) {
    @Synchronized
    fun beginRun(
        runId: UUID,
        processId: Long,
        appVersion: String,
        buildCommit: String,
        at: Instant = Instant.now(),
        processIsAlive: (Long) -> Boolean = { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        },
        processStartInstant: (Long) -> Instant? = { pid ->
            ProcessHandle.of(pid).map { handle ->
                handle.info().startInstant().orElse(null)
            }.orElse(null)
        },
    ): PreviousDesktopRun {
        val previous = read()
        val previousKind = when {
            previous == null -> PreviousDesktopRunKind.NONE
            previous.status == CLEAN_SHUTDOWN -> PreviousDesktopRunKind.CLEAN
            previous.status == RUNNING && isSameLiveProcess(previous, processIsAlive, processStartInstant) ->
                PreviousDesktopRunKind.STILL_RUNNING
            previous.status == RUNNING -> PreviousDesktopRunKind.UNCLEAN
            else -> PreviousDesktopRunKind.UNCLEAN
        }
        write(
            DesktopRunState(
                status = RUNNING,
                runId = runId.toString(),
                processId = processId,
                processStartInstant = safeProcessStartInstant(processStartInstant, processId),
                appVersion = safeVersion(appVersion),
                buildCommit = safeCommit(buildCommit),
                startedAt = at,
                heartbeatAt = at,
                lastEvent = "PROCESS_STARTED",
                lastEventAt = at,
            ),
        )
        return PreviousDesktopRun(previousKind, previous)
    }

    @Synchronized
    fun recordEvent(event: String, at: Instant = Instant.now()) {
        require(isSafeEvent(event)) { "Desktop lifecycle event must be a stable code" }
        val state = read() ?: return
        write(state.copy(
            status = RUNNING,
            heartbeatAt = at,
            lastEvent = event,
            lastEventAt = at,
        ))
    }

    @Synchronized
    fun heartbeat(at: Instant = Instant.now()) {
        val state = read() ?: return
        if (state.status != RUNNING) return
        write(state.copy(heartbeatAt = at))
    }

    @Synchronized
    fun markCleanShutdown(event: String = "SHUTDOWN_COMPLETE", at: Instant = Instant.now()) {
        require(isSafeEvent(event)) { "Desktop lifecycle event must be a stable code" }
        val state = read() ?: return
        write(state.copy(
            status = CLEAN_SHUTDOWN,
            heartbeatAt = at,
            lastEvent = event,
            lastEventAt = at,
        ))
    }

    @Synchronized
    fun read(): DesktopRunState? {
        if (!Files.isRegularFile(stateFile)) return null
        return runCatching {
            val properties = Properties()
            Files.newInputStream(stateFile).use { input -> properties.load(input) }
            DesktopRunState(
                status = properties.getProperty("status") ?: return null,
                runId = properties.getProperty("runId") ?: return null,
                processId = properties.getProperty("processId")?.toLongOrNull() ?: return null,
                processStartInstant = properties.getProperty("processStartInstant")
                    ?.let { value -> runCatching { Instant.parse(value) }.getOrNull() },
                appVersion = properties.getProperty("appVersion") ?: "unknown",
                buildCommit = properties.getProperty("buildCommit") ?: "unknown",
                startedAt = Instant.parse(properties.getProperty("startedAt")),
                heartbeatAt = Instant.parse(properties.getProperty("heartbeatAt")),
                lastEvent = properties.getProperty("lastEvent")?.takeIf(::isSafeEvent) ?: "UNKNOWN",
                lastEventAt = Instant.parse(properties.getProperty("lastEventAt")),
            )
        }.getOrNull()
    }

    private fun write(state: DesktopRunState) {
        val parent = stateFile.toAbsolutePath().parent
        Files.createDirectories(parent)
        val body = buildString {
            appendLine("status=${state.status}")
            appendLine("runId=${state.runId}")
            appendLine("processId=${state.processId}")
            state.processStartInstant?.let { appendLine("processStartInstant=$it") }
            appendLine("appVersion=${state.appVersion}")
            appendLine("buildCommit=${state.buildCommit}")
            appendLine("startedAt=${state.startedAt}")
            appendLine("heartbeatAt=${state.heartbeatAt}")
            appendLine("lastEvent=${state.lastEvent}")
            appendLine("lastEventAt=${state.lastEventAt}")
        }
        val temporary = stateFile.resolveSibling("${stateFile.fileName}.tmp-${UUID.randomUUID()}")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val bytes = ByteBuffer.wrap(body.toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
            try {
                Files.move(
                    temporary,
                    stateFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun isSameLiveProcess(
        previous: DesktopRunState,
        processIsAlive: (Long) -> Boolean,
        processStartInstant: (Long) -> Instant?,
    ): Boolean {
        if (!runCatching { processIsAlive(previous.processId) }.getOrDefault(false)) return false
        val expectedStart = previous.processStartInstant ?: return true
        val actualStart = safeProcessStartInstant(processStartInstant, previous.processId) ?: return true
        return expectedStart == actualStart
    }

    private fun safeProcessStartInstant(
        resolver: (Long) -> Instant?,
        processId: Long,
    ): Instant? = runCatching { resolver(processId) }.getOrNull()

    private fun safeVersion(value: String): String =
        value.takeIf { it.matches(Regex("^[A-Za-z0-9._+-]{1,64}$")) } ?: "unknown"

    private fun safeCommit(value: String): String =
        value.takeIf { it.matches(Regex("^[a-fA-F0-9]{40}$")) } ?: "unknown"

    private fun isSafeEvent(value: String): Boolean = value.matches(Regex("^[A-Z0-9_]{1,48}$"))

    private companion object {
        const val RUNNING = "RUNNING"
        const val CLEAN_SHUTDOWN = "CLEAN_SHUTDOWN"
    }
}
