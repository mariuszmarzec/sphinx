package dev.mariusz.sphinx.recorder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BoundedRecorderEventBufferTest {
    @Test
    fun retainsEventsUpToTheConfiguredCapacity() {
        val buffer = BoundedRecorderEventBuffer<Int>(3)

        buffer.add(1)
        buffer.add(2)
        buffer.add(3)

        val snapshot = buffer.snapshot()
        assertEquals(listOf(1, 2, 3), snapshot.events)
        assertFalse(snapshot.truncated)
    }

    @Test
    fun discardsEventsAfterCapacityAndReportsTruncation() {
        val buffer = BoundedRecorderEventBuffer<Int>(2)

        buffer.add(1)
        buffer.add(2)
        buffer.add(3)
        buffer.add(4)

        val snapshot = buffer.snapshot()
        assertEquals(listOf(1, 2), snapshot.events)
        assertTrue(snapshot.truncated)
    }

    @Test
    fun rejectsNonPositiveCapacity() {
        assertFailsWith<IllegalArgumentException> { BoundedRecorderEventBuffer<String>(0) }
        assertFailsWith<IllegalArgumentException> { BoundedRecorderEventBuffer<String>(-1) }
    }
}
