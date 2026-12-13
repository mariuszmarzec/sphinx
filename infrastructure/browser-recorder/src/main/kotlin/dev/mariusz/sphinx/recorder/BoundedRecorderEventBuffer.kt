package dev.mariusz.sphinx.recorder

/**
 * Thread-safe bounded buffer for diagnostic metadata. Once capacity is reached,
 * additional entries are discarded and the truncation flag remains set.
 */
internal class BoundedRecorderEventBuffer<T>(private val capacity: Int) {
    private val events = ArrayList<T>()
    private var didTruncate = false

    init {
        require(capacity > 0) { "Event buffer capacity must be positive." }
    }

    @Synchronized
    fun add(event: T) {
        if (events.size >= capacity) {
            didTruncate = true
            return
        }
        events += event
    }

    @Synchronized
    fun snapshot(): Snapshot<T> = Snapshot(
        events = events.toList(),
        truncated = didTruncate,
    )

    data class Snapshot<T>(
        val events: List<T>,
        val truncated: Boolean,
    )
}
