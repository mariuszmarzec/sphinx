package dev.mariusz.sphinx.connectors.slack

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * Durable per-scenario progress for a long-running Slack workspace capture.
 *
 * The progress file is written beside the raw capture and must remain local
 * until the capture has been reviewed and sanitized.
 */
class SlackWorkspaceCaptureProgress(outputDirectory: Path) {
    private val file = outputDirectory.resolve("scenario-progress.json")
    private val json = Json { prettyPrint = true }
    private val records = linkedMapOf<String, Record>()

    init {
        require(!Files.isSymbolicLink(outputDirectory)) {
            "Capture progress directory must not be a symbolic link: $outputDirectory"
        }
        Files.createDirectories(outputDirectory)
        if (Files.exists(file)) {
            require(!Files.isSymbolicLink(file)) {
                "Capture progress file must not be a symbolic link: $file"
            }
            val root = runCatching {
                json.parseToJsonElement(Files.readString(file)).jsonObject
            }.getOrElse {
                throw IllegalStateException(
                    "Capture progress file is unreadable and was left untouched: $file",
                    it,
                )
            }
            val schemaVersion = root["schemaVersion"]?.jsonPrimitive?.intOrNull
            require(schemaVersion == 1) {
                "Unsupported capture progress schema version: $schemaVersion (expected 1)."
            }
            val scenarios = root["scenarios"]?.jsonObject
                ?: throw IllegalArgumentException("Capture progress file has no scenarios object: $file")
            val knownIds = SlackWorkspaceScenarioCatalog.scenarios.map { it.id }.toSet()
            val unknownIds = scenarios.keys - knownIds
            require(unknownIds.isEmpty()) {
                "Capture progress file contains unknown scenario IDs: ${unknownIds.sorted().joinToString()}"
            }
            scenarios.forEach { (id, value) ->
                val item = value.jsonObject
                val status = item["status"]?.jsonPrimitive?.content ?: Status.NOT_STARTED.name
                require(Status.values().any { it.name == status }) {
                    "Capture progress file has an invalid status for '$id': $status"
                }
                val attempts = item["attempts"]?.jsonPrimitive?.intOrNull ?: 0
                require(attempts >= 0) {
                    "Capture progress file has a negative attempt count for '$id'."
                }
                val reasonElement = item["reason"]
                val reason = if (reasonElement == null || reasonElement == JsonNull) {
                    null
                } else {
                    reasonElement.jsonPrimitive.content
                }
                records[id] = Record(
                    status = status,
                    updatedAt = item["updatedAt"]?.jsonPrimitive?.content ?: "",
                    reason = reason,
                    attempts = attempts,
                )
            }
        }
        // An in-progress action at process start means the previous run ended
        // before its after-state was safely recorded. Do not count it as captured.
        records.filterValues { it.status == Status.IN_PROGRESS.name }.keys.toList().forEach { id ->
            val previous = records.getValue(id)
            records[id] = previous.copy(
                status = Status.INTERRUPTED.name,
                updatedAt = Instant.now().toString(),
                reason = "Recorder restarted before scenario completion.",
            )
        }
        persist()
    }

    @Synchronized
    fun start(id: String) {
        requireKnown(id)
        val current = records[id]
        require(current?.status != Status.CAPTURED.name) {
            "Captured scenario '$id' cannot be restarted; completed evidence is immutable."
        }
        require(current?.status != Status.IN_PROGRESS.name) { "Scenario '$id' is already in progress." }
        val otherActiveScenario = records.entries.firstOrNull {
            it.key != id && it.value.status == Status.IN_PROGRESS.name
        }
        require(otherActiveScenario == null) {
            "Scenario '${otherActiveScenario?.key}' is already in progress; finish or interrupt it first."
        }
        records[id] = Record(
            status = Status.IN_PROGRESS.name,
            updatedAt = Instant.now().toString(),
            reason = null,
            attempts = (current?.attempts ?: 0) + 1,
        )
        persist()
    }

    @Synchronized
    fun complete(id: String) {
        requireKnown(id)
        require(records[id]?.status == Status.IN_PROGRESS.name) {
            "Scenario '$id' must be started before it can be completed."
        }
        val current = records.getValue(id)
        records[id] = current.copy(
            status = Status.CAPTURED.name,
            updatedAt = Instant.now().toString(),
            reason = null,
        )
        persist()
    }

    @Synchronized
    fun skip(id: String, reason: String) {
        requireKnown(id)
        require(reason.isNotBlank()) { "A skip reason is required." }
        require(records[id]?.status != Status.CAPTURED.name) { "Captured scenario '$id' cannot be marked skipped." }
        val activeScenario = records.entries.firstOrNull {
            it.value.status == Status.IN_PROGRESS.name
        }
        require(activeScenario == null) {
            "Finish or interrupt active scenario '${activeScenario?.key}' before skipping another one."
        }
        val current = records[id]
        records[id] = Record(
            status = Status.SKIPPED.name,
            updatedAt = Instant.now().toString(),
            reason = reason.trim().take(500),
            attempts = current?.attempts ?: 0,
        )
        persist()
    }

    @Synchronized
    fun renderReport(): String = buildString {
        val all = SlackWorkspaceScenarioCatalog.scenarios.map { scenario ->
            scenario.id to (records[scenario.id] ?: Record(Status.NOT_STARTED.name, "", null, 0))
        }
        val counts = all.groupingBy { it.second.status }.eachCount()
        appendLine("Slack capture coverage: ${all.count { it.second.status == Status.CAPTURED.name }}/${all.size} captured")
        appendLine("Captured: ${counts[Status.CAPTURED.name] ?: 0}; in progress: ${counts[Status.IN_PROGRESS.name] ?: 0}; interrupted: ${counts[Status.INTERRUPTED.name] ?: 0}; skipped: ${counts[Status.SKIPPED.name] ?: 0}; not started: ${counts[Status.NOT_STARTED.name] ?: 0}")
        all.forEach { (id, record) ->
            append(id)
            append(" — ")
            append(record.status.lowercase().replace('_', ' '))
            if (!record.reason.isNullOrBlank()) {
                append(" (")
                append(record.reason)
                append(')')
            }
            appendLine()
        }
        appendLine("Coverage is complete only when all required scenarios are captured or explicitly reviewed as not applicable.")
    }

    @Synchronized
    private fun persist() {
        val scenarios = buildJsonObject {
            SlackWorkspaceScenarioCatalog.scenarios.forEach { scenario ->
                val record = records[scenario.id] ?: Record(Status.NOT_STARTED.name, "", null, 0)
                put(scenario.id, buildJsonObject {
                    put("status", record.status)
                    put("updatedAt", record.updatedAt)
                    put("reason", record.reason)
                    put("attempts", record.attempts)
                })
            }
        }
        val root = buildJsonObject {
            put("schemaVersion", 1)
            put("updatedAt", Instant.now().toString())
            put("scenarios", scenarios)
        }
        val temporary = file.resolveSibling(file.fileName.toString() + ".tmp")
        Files.writeString(temporary, json.encodeToString(root))
        try {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun requireKnown(id: String) {
        require(SlackWorkspaceScenarioCatalog.find(id) != null) { "Unknown scenario '$id'. Use scenarios to list valid IDs." }
    }

    private data class Record(
        val status: String,
        val updatedAt: String,
        val reason: String?,
        val attempts: Int,
    )

    enum class Status { NOT_STARTED, IN_PROGRESS, CAPTURED, SKIPPED, INTERRUPTED }
}
