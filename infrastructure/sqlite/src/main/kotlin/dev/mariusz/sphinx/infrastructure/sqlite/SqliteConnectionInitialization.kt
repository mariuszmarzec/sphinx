package dev.mariusz.sphinx.infrastructure.sqlite

import java.sql.Connection

/**
 * Applies per-connection settings before schema work.
 *
 * busy_timeout must be set before requesting WAL mode: changing/confirming the
 * journal mode itself can need a database write lock, so configuring the timeout
 * afterwards leaves the first contended operation unprotected.
 *
 * A failed schema or migration callback must not leak the JDBC connection. This
 * matters during Desktop startup, where several stores may initialize the same
 * inbox.db file and a failed constructor otherwise leaves a stale SQLite handle.
 */
internal fun initializeSqliteConnection(
    connection: Connection,
    initializeSchema: (Connection) -> Unit,
) {
    try {
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA busy_timeout = 10000")
            statement.execute("PRAGMA foreign_keys = ON")
            statement.execute("PRAGMA journal_mode = WAL")
        }
        initializeSchema(connection)
    } catch (error: Throwable) {
        runCatching { connection.close() }
            .onFailure { closeError ->
                if (closeError !== error) error.addSuppressed(closeError)
            }
        throw error
    }
}
