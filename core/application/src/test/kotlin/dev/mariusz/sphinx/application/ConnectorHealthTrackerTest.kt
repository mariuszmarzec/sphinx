package dev.mariusz.sphinx.application

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ConnectorHealthTrackerTest {
    private val now = Instant.parse("2026-11-18T16:00:00Z")
    private val tracker = ConnectorHealthTracker(Clock.fixed(now, ZoneOffset.UTC))

    @Test
    fun `healthy empty inbox is distinct from unconfigured connector`() {
        assertEquals(ConnectorHealthState.NOT_CONFIGURED, tracker.snapshot().state)

        tracker.markConfigured()
        assertEquals(ConnectorHealthState.CONNECTING, tracker.snapshot().state)

        tracker.scanStarted()
        assertEquals(ConnectorHealthState.SCANNING, tracker.snapshot().state)

        tracker.scanSucceeded(cursorPersisted = false)
        val healthy = tracker.snapshot()
        assertEquals(ConnectorHealthState.CONNECTED, healthy.state)
        assertEquals(now, healthy.lastSuccessfulScanAt)
        assertNull(healthy.lastCursorPersistedAt)
        assertNull(healthy.lastErrorCode)
    }

    @Test
    fun `failed scan preserves last successful scan and exposes only safe error type`() {
        tracker.markConfigured()
        tracker.scanSucceeded(cursorPersisted = true)

        tracker.scanFailed(IllegalStateException("https://private.example/path?token=secret"))

        val snapshot = tracker.snapshot()
        assertEquals(ConnectorHealthState.DEGRADED, snapshot.state)
        assertEquals(now, snapshot.lastSuccessfulScanAt)
        assertEquals(now, snapshot.lastCursorPersistedAt)
        assertEquals("IllegalStateException", snapshot.lastErrorCode)
        assertEquals(now, snapshot.lastErrorAt)
        assertFalse(snapshot.lastErrorCode.orEmpty().contains("private"))
        assertFalse(snapshot.lastErrorCode.orEmpty().contains("secret"))
    }

    @Test
    fun `successful scan clears prior error and preserves cursor timestamp when unchanged`() {
        tracker.markConfigured()
        tracker.scanSucceeded(cursorPersisted = true)
        tracker.scanFailed(IllegalArgumentException("sensitive detail"))
        tracker.scanSucceeded(cursorPersisted = false)

        val snapshot = tracker.snapshot()
        assertEquals(ConnectorHealthState.CONNECTED, snapshot.state)
        assertEquals(now, snapshot.lastSuccessfulScanAt)
        assertEquals(now, snapshot.lastCursorPersistedAt)
        assertNull(snapshot.lastErrorCode)
        assertNull(snapshot.lastErrorAt)
    }

    @Test
    fun `stopping collector retains its last useful health evidence`() {
        tracker.markConfigured()
        tracker.scanSucceeded(cursorPersisted = false)
        tracker.markStopped()

        val snapshot = tracker.snapshot()
        assertEquals(ConnectorHealthState.STOPPED, snapshot.state)
        assertEquals(now, snapshot.lastSuccessfulScanAt)
    }
}
