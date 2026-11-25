package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ConnectorHealthTracker
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.InboxService
import dev.mariusz.sphinx.application.ManualSendConfirmationService
import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.AutomationOrchestrator
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackMessageSource
import dev.mariusz.sphinx.connectors.slack.SlackBrowserConfigLoader
import dev.mariusz.sphinx.connectors.slack.SlackIntakeService
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.infrastructure.logging.JsonlIntakeEventLogger
import dev.mariusz.sphinx.infrastructure.manul.ManulPromptAdapter
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteOutboundAuditStore
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.ReloadResult
import dev.mariusz.sphinx.mcp.LocalMcpHost
import dev.mariusz.sphinx.mcp.McpHostConfig
import dev.mariusz.sphinx.mcp.ProviderNeutralMcpServerFactory
import dev.mariusz.sphinx.mcp.McpProviderModule
import io.modelcontextprotocol.kotlin.sdk.server.Server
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SphinxDesktopRuntime private constructor(
    val repository: SqliteInboxRepository,
    val outboundAuditStore: SqliteOutboundAuditStore,
    private val scope: CoroutineScope,
    private val source: PlaywrightSlackMessageSource?,
    private val intakeService: SlackIntakeService?,
    val healthTracker: ConnectorHealthTracker,
    val mcpHost: LocalMcpHost?,
    val manualSendConfirmationService: ManualSendConfirmationService?,
    val sendMessagesSupported: Boolean,
    val startupMessage: String?,
    private val automationOrchestrator: AutomationOrchestrator?,
) : AutoCloseable {
    private var collectorJob: Job? = null
    private var mcpStartJob: Job? = null
    private val closed = AtomicBoolean(false)

    @Synchronized
    fun start() {
        check(!closed.get()) { "Sphinx desktop runtime is already closed" }
        mcpHost?.let { host ->
            if (mcpStartJob?.isActive != true && host.diagnostics().state != dev.mariusz.sphinx.mcp.McpHostState.RUNNING) {
                mcpStartJob = scope.launch {
                    try {
                        host.start()
                    } catch (_: Exception) {
                        // Failure details are exposed only as the safe MCP host diagnostic category.
                    }
                }
            }
        }

        val activeSource = source ?: return
        val activeService = intakeService ?: return
        if (collectorJob?.isActive == true) return
        healthTracker.markConfigured()
        collectorJob = scope.launch { activeService.collect(activeSource) }
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return

        val failures = mutableListOf<Throwable>()
        fun attempt(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                failures += error
            }
        }

        attempt { collectorJob?.cancel() }
        attempt { mcpStartJob?.cancel() }
        attempt { mcpHost?.close() }
        attempt { scope.cancel() }
        attempt { source?.close() }
        attempt { healthTracker.markStopped() }
        attempt { repository.close() }
        attempt { outboundAuditStore.close() }
        attempt { automationOrchestrator?.shutdown() }

        if (failures.isNotEmpty()) {
            throw IllegalStateException(
                "Sphinx desktop runtime shutdown completed with ${failures.size} failure(s).",
                failures.first(),
            ).also { shutdownError ->
                failures.drop(1).forEach(shutdownError::addSuppressed)
            }
        }
    }

    companion object {
        fun create(): SphinxDesktopRuntime = create(defaultAppDataDirectory())

        /** Creates a runtime in an explicit application-data directory (also used by isolated lifecycle tests). */
        internal fun create(appDirectory: Path): SphinxDesktopRuntime {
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
                    mcpHost = null,
                    manualSendConfirmationService = null,
                    sendMessagesSupported = false,
                    startupMessage = "Slack watcher is not configured. Create $configFile using config/sphinx.example.json; no Slack session is started.",
                    automationOrchestrator = null,
                )
            }

            var mcpHost: LocalMcpHost? = null
            var mcpConfigFailure: String? = null
            return try {
                val root = Json.parseToJsonElement(configFile.toFile().readText()).jsonObject
                val slackConnectorRef = AtomicReference<SlackMessagingConnector?>(null)
                val manualSendServiceRef = AtomicReference<ManualSendConfirmationService?>(null)
                val slackMcpProvider = SlackMcpProviderModule(
                    connectorProvider = { slackConnectorRef.get() },
                    manualSendConfirmationServiceProvider = { manualSendServiceRef.get() },
                )
                mcpHost = try {
                    createMcpHost(root, listOf(slackMcpProvider))
                } catch (error: Exception) {
                    mcpConfigFailure = error::class.simpleName ?: "INVALID_MCP_CONFIG"
                    null
                }
                val loaded = SlackBrowserConfigLoader.load(
                    file = configFile,
                    defaultProfileDirectory = appDirectory.resolve("slack-browser-profile"),
                )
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
                val allowlistConfigResult = runCatching { loadOutboundAllowlist(root) }
                val allowlistConfig = allowlistConfigResult.getOrElse { OutboundAllowlistConfig.missing() }
                val outboundPolicy = OutboundAuthorizationPolicy(allowlistConfig)
                val allowlistValid = allowlistConfigResult.isSuccess &&
                    allowlistConfig.rules.isNotEmpty() &&
                    outboundPolicy.reload(allowlistConfig) is ReloadResult.Applied

                // Load automation config and create orchestrator
                val automationConfig = loadAutomationConfig(root)
                val automationOrchestrator = AutomationOrchestrator(
                    policy = outboundPolicy,
                    config = automationConfig,
                    scope = scope,
                )
                val sendMessagesRequested = root["slack"]?.jsonObject
                    ?.get("sendMessagesEnabled")?.jsonPrimitive?.booleanOrNull ?: false
                val sendSelectors = loaded.browser.selectors
                val sendSelectorsConfigured = sendSelectors.sendComposerRootSelector != null &&
                    sendSelectors.sendComposerSelector != null &&
                    sendSelectors.sendComposerConversationIdAttribute != null &&
                    sendSelectors.sendComposerEditorSelector != null &&
                    sendSelectors.sendButtonSelector != null &&
                    sendSelectors.sendButtonLabelAttribute != null &&
                    sendSelectors.sendButtonExactLabels.isNotEmpty() &&
                    sendSelectors.directMessagePeerRowSelector != null &&
                    sendSelectors.directMessagePeerMemberSelector != null &&
                    sendSelectors.directMessagePeerMemberIdAttribute != null
                val sendMessagesEnabled = sendMessagesRequested && allowlistValid && sendSelectorsConfigured

                val slackConnector = SlackMessagingConnector(
                        source = source,
                        workspaceName = loaded.browser.workspaceName,
                        workspaceUrl = loaded.browser.workspaceUrl,
                        currentUserId = loaded.browser.currentUserId,
                        includeDirectMessages = loaded.intake.includeDirectMessages,
                        includeGroupDirectMessages = loaded.intake.includeGroupDirectMessages,
                        includeHereMentions = loaded.intake.includeHereMentions,
                        threadContextSupported = loaded.browser.selectors.threadMessageContainers != null,
                        healthTracker = healthTracker,
                        maxFreshnessAgeMillis = loaded.browser.pollIntervalMillis * 2,
                        sendMessagesEnabled = sendMessagesEnabled,
                        outboundPolicy = outboundPolicy,
                        outboundAuditRecorder = outboundAuditStore,
                        outboundDenialNotifier = outboundAuditStore,
                    )
                slackConnectorRef.set(slackConnector)
                val manualSendConfirmationService = ManualSendConfirmationService(sender = slackConnector)
                manualSendServiceRef.set(manualSendConfirmationService)

                // Create workspace reference for intake service
                val workspaceReference = WorkspaceReference(
                    id = WorkspaceId(loaded.browser.workspaceUrl),
                    provider = ProviderReference(id = ProviderId("slack")),
                )

                val service = SlackIntakeService(
                    settings = loaded.intake,
                    inboxRepository = repository,
                    taskProcessor = ManulPromptAdapter(
                        shellExecutable = shellExecutable,
                        shellCommand = shellCommand,
                    ),
                    eventLogger = log,
                    automationService = automationOrchestrator,
                    auditRecorder = outboundAuditStore,
                    denialNotifier = outboundAuditStore,
                    workspaceReference = workspaceReference,
                    scope = scope,
                )
                SphinxDesktopRuntime(
                    repository = repository,
                    outboundAuditStore = outboundAuditStore,
                    scope = scope,
                    source = source,
                    intakeService = service,
                    healthTracker = healthTracker,
                    mcpHost = mcpHost,
                    manualSendConfirmationService = manualSendConfirmationService,
                    sendMessagesSupported = slackConnector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES),
                    startupMessage = buildString {
                        append("Slack Playwright watcher configured.")
                        if (mcpHost != null) append(" Local MCP host is enabled and will bind to 127.0.0.1 when started.")
                        if (mcpConfigFailure != null) append(" Local MCP config rejected (${mcpConfigFailure}); host remains disabled.")
                        if (sendMessagesEnabled) append(" Manual Slack sending is enabled behind the outbound allowlist and explicit desktop confirmation.")
                        else append(" Manual Slack sending remains disabled; it requires slack.sendMessagesEnabled=true, a valid non-empty outbound.allowlistRegex, and the complete captured composer/peer selector profile.")
                    },
                    automationOrchestrator = automationOrchestrator,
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
                    mcpHost = mcpHost,
                    manualSendConfirmationService = null,
                    sendMessagesSupported = false,
                    startupMessage = buildString {
                        append("Slack watcher configuration failed: ${error.message ?: error::class.simpleName}. No Slack session was started.")
                        if (mcpHost != null) append(" Local MCP remains independently enabled on loopback.")
                        if (mcpConfigFailure != null) append(" Local MCP config rejected (${mcpConfigFailure}); host remains disabled.")
                    },
                    automationOrchestrator = null,
                )
            }
        }


        private fun createMcpHost(
            root: kotlinx.serialization.json.JsonObject,
            builtInProviders: List<McpProviderModule> = emptyList(),
        ): LocalMcpHost? {
            val settings = root["mcp"]?.jsonObject ?: return null
            val enabled = settings["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
            if (!enabled) return null

            val config = McpHostConfig(
                port = settings["port"]?.jsonPrimitive?.intOrNull ?: 38_765,
                endpointPath = settings["endpointPath"]?.jsonPrimitive?.contentOrNull ?: "/mcp",
                maxSessions = settings["maxSessions"]?.jsonPrimitive?.intOrNull ?: 128,
                sessionIdleTimeoutMillis = settings["sessionIdleTimeoutMillis"]?.jsonPrimitive?.longOrNull
                    ?: 30 * 60 * 1_000L,
                maxRequestBodySize = settings["maxRequestBodySize"]?.jsonPrimitive?.longOrNull ?: 1_048_576L,
            )
            val providerRegistry = ProviderNeutralMcpServerFactory(
                providerModules = configuredMcpProviders(settings, builtInProviders),
            )
            return LocalMcpHost(
                config = config,
                providerLifecycle = providerRegistry,
                serverFactory = providerRegistry::create,
            )
        }

        /**
         * Provider modules are discovered through Java ServiceLoader. The config contains only
         * stable provider IDs; the MCP host does not import or branch on Slack/other connectors.
         */
        private fun configuredMcpProviders(
            settings: kotlinx.serialization.json.JsonObject,
            builtInProviders: List<McpProviderModule>,
        ): List<McpProviderModule> {
            val configuredIds = settings["providers"]?.let { value ->
                value as? kotlinx.serialization.json.JsonArray
                    ?: throw IllegalArgumentException("MCP providers must be an array of provider IDs")
            }?.map { element ->
                val primitive = element.jsonPrimitive
                require(primitive.isString) { "MCP provider ID must be a string" }
                primitive.content
            }.orEmpty()

            require(configuredIds.distinct().size == configuredIds.size) {
                "MCP provider IDs must be unique"
            }
            if (configuredIds.isEmpty()) return emptyList()

            val discoveredModules = try {
                ServiceLoader.load(McpProviderModule::class.java).toList()
            } catch (_: java.util.ServiceConfigurationError) {
                emptyList()
            }
            val availableModules = discoveredModules + builtInProviders
            require(availableModules.map { it.providerId }.distinct().size == availableModules.size) {
                "Installed MCP provider module IDs must be unique"
            }
            val discovered = availableModules.associateBy { it.providerId }
            return configuredIds.map { providerId ->
                discovered[providerId] ?: UnavailableMcpProviderModule(providerId)
            }
        }

        private class UnavailableMcpProviderModule(
            override val providerId: String,
        ) : McpProviderModule {
            override suspend fun start() {
                throw IllegalStateException("Configured MCP provider module is not installed")
            }

            override fun registerTools(server: Server) = Unit
        }

        private fun loadOutboundAllowlist(
            root: kotlinx.serialization.json.JsonObject,
        ): OutboundAllowlistConfig {
            val value = root["outbound"]?.jsonObject?.get("allowlistRegex")
                ?: return OutboundAllowlistConfig.missing()
            val rules = value.jsonArray.map { element ->
                val primitive = element.jsonPrimitive
                require(primitive.isString) { "outbound.allowlistRegex entries must be strings" }
                primitive.content
            }
            return OutboundAllowlistConfig(rules)
        }

        private fun loadAutomationConfig(root: kotlinx.serialization.json.JsonObject): AutomationConfig {
            val automationObj = root["outbound"]?.jsonObject?.get("automation")?.jsonObject
                ?: return AutomationConfig() // disabled defaults

            return try {
                AutomationConfig(
                    automaticMessages = AutomationConfig.FeatureToggle(
                        automationObj["automaticMessages"]?.jsonObject?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: false
                    ),
                    automaticReplies = AutomationConfig.FeatureToggle(
                        automationObj["automaticReplies"]?.jsonObject?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: false
                    ),
                    rateLimitPerDestination = kotlin.run {
                        val obj = automationObj["rateLimitPerDestination"]?.jsonObject
                        AutomationConfig.RateLimitConfig(
                            maxRequests = obj?.get("maxRequests")?.jsonPrimitive?.intOrNull ?: 5,
                            windowMillis = obj?.get("windowMillis")?.jsonPrimitive?.longOrNull ?: 60_000L,
                        )
                    },
                    rateLimitPerConversation = kotlin.run {
                        val obj = automationObj["rateLimitPerConversation"]?.jsonObject
                        AutomationConfig.RateLimitConfig(
                            maxRequests = obj?.get("maxRequests")?.jsonPrimitive?.intOrNull ?: 3,
                            windowMillis = obj?.get("windowMillis")?.jsonPrimitive?.longOrNull ?: 60_000L,
                        )
                    },
                    idempotencyWindowMillis = automationObj["idempotencyWindowMillis"]?.jsonPrimitive?.longOrNull
                        .takeIf { it != null && it > 0 } ?: 5 * 60 * 1000L,
                    loopDetectionWindowMillis = automationObj["loopDetectionWindowMillis"]?.jsonPrimitive?.longOrNull
                        .takeIf { it != null && it > 0 } ?: 10 * 60 * 1000L,
                    emergencyDisable = automationObj["emergencyDisable"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            } catch (_: Exception) {
                // Fail-closed: any parse error → disabled defaults
                AutomationConfig()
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
