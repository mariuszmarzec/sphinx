package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ConnectorHealthTracker
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.InboxService
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackMessageSource
import dev.mariusz.sphinx.connectors.slack.SlackBrowserConfigLoader
import dev.mariusz.sphinx.connectors.slack.SlackIntakeService
import dev.mariusz.sphinx.infrastructure.logging.JsonlIntakeEventLogger
import dev.mariusz.sphinx.infrastructure.manul.ManulPromptAdapter
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteOutboundAuditStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class SphinxDesktopRuntime private constructor(
    val repository: SqliteInboxRepository,
    val outboundAuditStore: SqliteOutboundAuditStore,
    private val scope: CoroutineScope,
    private val source: PlaywrightSlackMessageSource?,
    private val intakeService: SlackIntakeService?,
    val healthTracker: ConnectorHealthTracker,
    val startupMessage: String?,
) : AutoCloseable {
    private var collectorJob: Job? = null

    fun start() {
        val activeSource = source ?: return
        val activeService = intakeService ?: return
        if (collectorJob?.isActive == true) return
        healthTracker.markConfigured()
        collectorJob = scope.launch { activeService.collect(activeSource) }
    }

    override fun close() {
        collectorJob?.cancel()
        scope.cancel()
        source?.close()
        healthTracker.markStopped()
        repository.close()
        outboundAuditStore.close()
    }

    companion object {
        fun create(): SphinxDesktopRuntime {
            val appDirectory = defaultAppDataDirectory()
            Files.createDirectories(appDirectory)
            val repository = SqliteInboxRepository(appDirectory.resolve("inbox.db"))
            val outboundAuditStore = SqliteOutboundAuditStore(appDirectory.resolve("inbox.db"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val configFile = appDirectory.resolve("sphinx.json")
            val log = JsonlIntakeEventLogger(appDirectory.resolve("logs/slack-intake.jsonl"))
            val healthTracker = ConnectorHealthTracker()

            if (!Files.isRegularFile(configFile)) {
                return SphinxDesktopRuntime(
                    repository = repository,
                    outboundAuditStore = outboundAuditStore,
                    scope = scope,
                    source = null,
                    intakeService = null,
                    healthTracker = healthTracker,
                    startupMessage = "Slack watcher is not configured. Create $configFile using config/sphinx.example.json; no Slack session is started.",
                )
            }

            return try {
                val loaded = SlackBrowserConfigLoader.load(
                    file = configFile,
                    defaultProfileDirectory = appDirectory.resolve("slack-browser-profile"),
                )
                val root = Json.parseToJsonElement(configFile.toFile().readText()).jsonObject
                val manul = root["manul"]?.jsonObject
                val shellExecutable = manul?.get("shellExecutable")?.jsonPrimitive?.contentOrNull ?: "zsh"
                val shellCommand = manul?.get("shellCommand")?.jsonPrimitive?.contentOrNull
                    ?: "manul --prompt '' --todo-local --json"
                val source = PlaywrightSlackMessageSource(
                    config = loaded.browser,
                    onScanError = { error ->
                        healthTracker.scanFailed(error)
                        scope.launch {
                            val event = buildJsonObject {
                                put("kind", "PLAYWRIGHT_SCAN_ERROR")
                                put("message", error.message ?: error::class.simpleName ?: "Unknown browser error")
                            }.toString()
                            log.append(
                                IntakeLogRecord(
                                    occurredAt = Instant.now(),
                                    eventId = "collector-${Instant.now().toEpochMilli()}",
                                    stage = "COLLECTOR_ERROR",
                                    eventJson = event,
                                    error = error.message,
                                ),
                            )
                        }
                    },
                    onScanStarted = { healthTracker.scanStarted() },
                    onScanSucceeded = { cursorPersisted -> healthTracker.scanSucceeded(cursorPersisted) },
                )
                val service = SlackIntakeService(
                    settings = loaded.intake,
                    inboxRepository = repository,
                    taskProcessor = ManulPromptAdapter(
                        shellExecutable = shellExecutable,
                        shellCommand = shellCommand,
                    ),
                    eventLogger = log,
                )
                SphinxDesktopRuntime(
                    repository = repository,
                    outboundAuditStore = outboundAuditStore,
                    scope = scope,
                    source = source,
                    intakeService = service,
                    healthTracker = healthTracker,
                    startupMessage = "Slack Playwright watcher configured.",
                )
            } catch (error: Exception) {
                healthTracker.scanFailed(error)
                scope.cancel()
                repository.close()
                SphinxDesktopRuntime(
                    repository = SqliteInboxRepository(appDirectory.resolve("inbox.db")),
                    outboundAuditStore = outboundAuditStore,
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                    source = null,
                    intakeService = null,
                    healthTracker = healthTracker,
                    startupMessage = "Slack watcher configuration failed: ${error.message ?: error::class.simpleName}. No Slack session was started.",
                )
            }
        }

        private fun defaultAppDataDirectory(): Path {
            val localAppData = System.getenv("LOCALAPPDATA")
            return if (!localAppData.isNullOrBlank()) {
                Path.of(localAppData, "Sphinx")
            } else {
                Path.of(System.getProperty("user.home"), ".local", "share", "sphinx")
            }
        }
    }
}
