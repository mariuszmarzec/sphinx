package dev.mariusz.sphinx.application

import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * Privacy-safe snapshot of the last known connector pipeline state.
 *
 * Error messages and message content are intentionally excluded. The UI can
 * distinguish an unconfigured/disconnected collector from a healthy collector
 * whose Inbox happens to be empty.
 */
enum class ConnectorHealthState {
    NOT_CONFIGURED,
    CONNECTING,
    SCANNING,
    CONNECTED,
    DEGRADED,
    STOPPED,
}

data class ConnectorHealthSnapshot(
    val state: ConnectorHealthState = ConnectorHealthState.NOT_CONFIGURED,
    val lastScanStartedAt: Instant? = null,
    val lastSuccessfulScanAt: Instant? = null,
    val lastCursorPersistedAt: Instant? = null,
    val lastErrorCode: String? = null,
    val lastErrorAt: Instant? = null,
)

class ConnectorHealthTracker(
    private val clock: Clock = Clock.systemUTC(),
) {
    private val current = AtomicReference(ConnectorHealthSnapshot())

    fun snapshot(): ConnectorHealthSnapshot = current.get()

    fun markConfigured() = update { it.copy(state = ConnectorHealthState.CONNECTING) }

    fun scanStarted() {
        val now = clock.instant()
        update {
            it.copy(
                state = ConnectorHealthState.SCANNING,
                lastScanStartedAt = now,
            )
        }
    }

    fun scanSucceeded(cursorPersisted: Boolean) {
        val now = clock.instant()
        update {
            it.copy(
                state = ConnectorHealthState.CONNECTED,
                lastSuccessfulScanAt = now,
                lastCursorPersistedAt = if (cursorPersisted) now else it.lastCursorPersistedAt,
                lastErrorCode = null,
                lastErrorAt = null,
            )
        }
    }

    /**
     * Record only a stable exception type, never the exception message, which
     * may contain URLs, local paths, or provider diagnostics.
     */
    fun scanFailed(error: Throwable) {
        val code = error::class.simpleName
            ?.takeIf { it.isNotBlank() }
            ?.take(64)
            ?: "UNKNOWN_ERROR"
        update {
            it.copy(
                state = ConnectorHealthState.DEGRADED,
                lastErrorCode = code,
                lastErrorAt = clock.instant(),
            )
        }
    }

    fun markStopped() = update { it.copy(state = ConnectorHealthState.STOPPED) }

    private inline fun update(crossinline transform: (ConnectorHealthSnapshot) -> ConnectorHealthSnapshot) {
        current.updateAndGet { previous -> transform(previous) }
    }
}
