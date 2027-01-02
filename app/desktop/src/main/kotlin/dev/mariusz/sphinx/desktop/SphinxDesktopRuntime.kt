package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ConnectorHealthTracker
import dev.mariusz.sphinx.application.EmojiReactionProposalService
import dev.mariusz.sphinx.application.EmojiReactionProposalStore
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.InboxService
import dev.mariusz.sphinx.application.ManualSendConfirmationService
import dev.mariusz.sphinx.application.MessagingApplicationApi
import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.AutomationOrchestrator
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.application.MessageSender
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackMessageSource
import dev.mariusz.sphinx.connectors.slack.SlackBrowserConfigLoader
import dev.mariusz.sphinx.connectors.slack.SlackIntakeService
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.slackapi.history.SlackApiHistoryClient
import dev.mariusz.sphinx.slackapi.search.SlackApiSearchClient
import dev.mariusz.sphinx.slackapi.mutations.SlackApiMutationClient
import dev.mariusz.sphinx.infrastructure.logging.DiagnosticSupportBundleExporter
import dev.mariusz.sphinx.infrastructure.logging.JsonlIntakeEventLogger
import dev.mariusz.sphinx.infrastructure.logging.JsonlSlackDiagnosticLogger
import dev.mariusz.sphinx.infrastructure.manul.ManulPromptAdapter
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteAutomationGuardrailStore
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteEmojiReactionProposalStore
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteOutboundAuditStore
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteSlackUserDirectoryStore
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.SlackNameAllowlistRule
import dev.mariusz.sphinx.security.SlackNameDestinationKind
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.mcp.LocalMcpHost
import dev.mariusz.sphinx.mcp.McpHostConfig
import dev.mariusz.sphinx.mcp.ProviderNeutralMcpServerFactory
import dev.mariusz.sphinx.mcp.McpProviderModule
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.CoroutineExceptionHandler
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
    private val guardrailStore: SqliteAutomationGuardrailStore?,
    private val scope: CoroutineScope,
    private val source: PlaywrightSlackMessageSource?,
    private val intakeService: SlackIntakeService?,
    val healthTracker: ConnectorHealthTracker,
    val mcpHost: LocalMcpHost?,
    val manualSendConfirmationService: ManualSendConfirmationService?,
    val emojiReactionProposalService: EmojiReactionProposalService?,
    val sendMessagesSupported: Boolean,
    val startupMessage: String?,
    private val automationOrchestrator: AutomationOrchestrator?,
    private val userDirectoryStore: SqliteSlackUserDirectoryStore? = null,
    val applicationApi: SlackApplicationApi? = null,
) : AutoCloseable {
    private var collectorJob: Job? = null
    private var mcpStartJob: Job? = null
    private val closed = AtomicBoolean(false)

    @Synchronized
    fun start() {
        // Compose may dispatch its initial DisposableEffect after the JVM shutdown hook
        // has already closed the runtime. Treat that late start as a no-op; it must not
        // turn an orderly shutdown into an uncaught IllegalStateException.
        if (closed.get()) return
        mcpHost?.let { host ->
            if (mcpStartJob?.isActive != true && host.diagnostics().state != dev.mariusz.sphinx.mcp.McpHostState.RUNNING) {
                mcpStartJob = scope.launch {
                    try {
                        host.start()
                    } catch (error: Exception) {
                        DesktopCrashDiagnostics.recordBackgroundFailure("MCP_HOST", "START", error)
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
        attempt { userDirectoryStore?.close() }
        attempt { emojiReactionProposalService?.close() }
        attempt { automationOrchestrator?.shutdown() }
        attempt { guardrailStore?.close() }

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
        fun create(): SphinxDesktopRuntime =
            create(SlackBackendMode.PLAYWRIGHT)

        /** Starts the shared MCP facade with the backend selected for this process. */
        fun create(backendMode: SlackBackendMode): SphinxDesktopRuntime =
            create(
                defaultAppDataDirectory(),
                defaultConfigFile(),
                defaultWorkspaceConfigFile(),
                backendMode = backendMode,
            )

        /** Exports only privacy-filtered diagnostics; recovery payloads and browser state are never included. */
        fun exportDiagnostics(destination: Path): Path =
            DiagnosticSupportBundleExporter(defaultAppDataDirectory(), defaultConfigFile()).export(destination)

        /** Creates a runtime in an explicit application-data directory (also used by isolated lifecycle tests). */
        internal fun create(appDirectory: Path): SphinxDesktopRuntime =
            create(appDirectory, appDirectory.resolve("sphinx.json"), appDirectory.resolve("workspace.json"))

        /** Creates an isolated runtime with an explicitly selected Slack backend. */
        internal fun create(appDirectory: Path, backendMode: SlackBackendMode): SphinxDesktopRuntime =
            create(
                appDirectory = appDirectory,
                configFile = appDirectory.resolve("sphinx.json"),
                workspaceConfigFile = appDirectory.resolve("workspace.json"),
                backendMode = backendMode,
            )

        /**
         * Builds the same Slack connector/application API for a local E2E process without
         * starting MCP, the background watcher, or constructing/invoking the Manul intake adapter.
         * The caller owns the runtime and must not call [start] for a test-only session.
         */
        internal fun createForE2E(
            appDirectory: Path,
            workspaceConfigFile: Path,
            browserProfileDirectory: Path = defaultAppDataDirectory().resolve("slack-browser-profile"),
        ): SphinxDesktopRuntime = create(
            appDirectory = appDirectory,
            configFile = appDirectory.resolve("sphinx.json"),
            workspaceConfigFile = workspaceConfigFile,
            defaultProfileDirectory = browserProfileDirectory,
            enableMcp = false,
            enableBackgroundIntake = false,
        )

        /**
         * Test seam for exercising the degraded-runtime path after the Slack source,
         * automation service and MCP provider references have been initialized.
         * Production callers use [create] and never supply a hook.
         */
        internal fun createWithInitializationHook(
            appDirectory: Path,
            onInitialized: (PlaywrightSlackMessageSource, AutomationOrchestrator, CoroutineScope) -> Unit,
        ): SphinxDesktopRuntime =
            create(
                appDirectory,
                appDirectory.resolve("sphinx.json"),
                appDirectory.resolve("workspace.json"),
                onInitialized,
            )

        private fun create(
            appDirectory: Path,
            configFile: Path,
            workspaceConfigFile: Path,
            initializationHook: ((PlaywrightSlackMessageSource, AutomationOrchestrator, CoroutineScope) -> Unit)? = null,
            defaultProfileDirectory: Path = appDirectory.resolve("slack-browser-profile"),
            enableMcp: Boolean = true,
            enableBackgroundIntake: Boolean = true,
            backendMode: SlackBackendMode = SlackBackendMode.PLAYWRIGHT,
        ): SphinxDesktopRuntime {
            Files.createDirectories(appDirectory)
            configFile.parent?.let { Files.createDirectories(it) }
            val repository = SqliteInboxRepository(appDirectory.resolve("inbox.db"))
            val outboundAuditStore = SqliteOutboundAuditStore(appDirectory.resolve("inbox.db"))
            val userDirectoryStore = SqliteSlackUserDirectoryStore(appDirectory.resolve("inbox.db"))
            var guardrailStore: SqliteAutomationGuardrailStore? = null
            var initializedSlackSource: PlaywrightSlackMessageSource? = null
            var initializedAutomationOrchestrator: AutomationOrchestrator? = null
            var slackApplicationApiReference: AtomicReference<SlackApplicationApi?>? = null
            var manualSendServiceReference: AtomicReference<ManualSendConfirmationService?>? = null
            var emojiReactionProposalServiceReference: AtomicReference<EmojiReactionProposalService?>? = null
            val crashHandler = CoroutineExceptionHandler { _, error ->
                DesktopCrashDiagnostics.recordBackgroundFailure("COROUTINE", "UNHANDLED_CHILD_FAILURE", error)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashHandler)
            val log = JsonlIntakeEventLogger(appDirectory.resolve("logs/slack-intake.jsonl"))
            val diagnostics = JsonlSlackDiagnosticLogger(
                logFile = appDirectory.resolve("logs/slack-diagnostics.jsonl"),
                onWriteFailure = { error ->
                    System.err.println(
                        "Sphinx Slack diagnostic logging unavailable (${error::class.simpleName ?: "IO_ERROR"}); application flow continues.",
                    )
                },
            )
            val startupExporter = DiagnosticSupportBundleExporter(appDirectory, configFile)
            val playwrightVersion = runCatching {
                Class.forName("com.microsoft.playwright.Playwright").getPackage()?.implementationVersion
            }.getOrNull()?.takeIf { it.matches(Regex("^[A-Za-z0-9.+_:-]{1,48}$")) }
            val buildCommit = System.getenv("SPHINX_BUILD_COMMIT")
                ?.takeIf { it.matches(Regex("^[a-fA-F0-9]{40}$")) }
            diagnostics.record(
                SlackDiagnosticEvent(
                    occurredAt = Instant.now(),
                    traceId = "startup-${Instant.now().toEpochMilli()}",
                    component = "SPHINX_DESKTOP",
                    stage = "APPLICATION_START",
                    outcome = "STARTED",
                    reasonCode = "DIAGNOSTIC_SCHEMA_V1",
                    diagnosticSchemaVersion = 1,
                    appVersion = SphinxDesktopRuntime::class.java.getPackage()?.implementationVersion ?: "0.1.0-SNAPSHOT",
                    buildCommit = buildCommit,
                    runtimeOs = System.getProperty("os.name")?.takeIf { it.matches(Regex("^[A-Za-z0-9 ._()+-]{1,48}$")) },
                    runtimeOsVersion = System.getProperty("os.version")?.takeIf { it.matches(Regex("^[A-Za-z0-9 ._()+-]{1,48}$")) },
                    runtimeArchitecture = System.getProperty("os.arch")?.takeIf { it.matches(Regex("^[A-Za-z0-9 ._()+-]{1,48}$")) },
                    runtimeVersion = System.getProperty("java.version")?.takeIf { it.matches(Regex("^[A-Za-z0-9.+_:-]{1,48}$")) },
                    playwrightVersion = playwrightVersion,
                    chromiumVersion = null,
                    configFingerprint = startupExporter.configurationFingerprint(),
                ),
            )
            val healthTracker = ConnectorHealthTracker()

            if (!Files.isRegularFile(workspaceConfigFile)) {
                return SphinxDesktopRuntime(
                    repository = repository,
                    outboundAuditStore = outboundAuditStore,
                    guardrailStore = null,
                    scope = scope,
                    source = null,
                    intakeService = null,
                    healthTracker = healthTracker,
                    mcpHost = null,
                    manualSendConfirmationService = null,
                    emojiReactionProposalService = null,
                    sendMessagesSupported = false,
                    startupMessage = "Slack watcher is not configured. Create $workspaceConfigFile using config/sphinx.workspace.example.json; no Slack session is started.",
                    automationOrchestrator = null,
                    userDirectoryStore = userDirectoryStore,
                )
            }

            var mcpHost: LocalMcpHost? = null
            var mcpConfigFailure: String? = null
            return try {
                val root = if (Files.isRegularFile(configFile)) {
                    Json.parseToJsonElement(configFile.toFile().readText()).jsonObject
                } else {
                    kotlinx.serialization.json.JsonObject(emptyMap())
                }
                val workspaceRoot = Json.parseToJsonElement(workspaceConfigFile.toFile().readText()).jsonObject
                val slackApplicationApiRef = AtomicReference<SlackApplicationApi?>(null)
                val manualSendServiceRef = AtomicReference<ManualSendConfirmationService?>(null)
                val emojiReactionProposalServiceRef = AtomicReference<EmojiReactionProposalService?>(null)
                slackApplicationApiReference = slackApplicationApiRef
                manualSendServiceReference = manualSendServiceRef
                emojiReactionProposalServiceReference = emojiReactionProposalServiceRef
                val slackMcpProvider = SlackMcpProviderModule(
                    applicationApiProvider = { slackApplicationApiRef.get() },
                    manualSendConfirmationServiceProvider = { manualSendServiceRef.get() },
                    emojiReactionProposalServiceProvider = { emojiReactionProposalServiceRef.get() },
                )
                mcpHost = if (enableMcp) {
                    try {
                        createMcpHost(root, listOf(slackMcpProvider))
                    } catch (error: Exception) {
                        mcpConfigFailure = error::class.simpleName ?: "INVALID_MCP_CONFIG"
                        DesktopCrashDiagnostics.recordBackgroundFailure("MCP_HOST", "CONFIGURATION", error)
                        null
                    }
                } else {
                    null
                }
                if (backendMode == SlackBackendMode.API) {
                    // API mode does not construct or launch Playwright. The shared MCP facade
                    // is still available, but this bootstrap deliberately fails closed until
                    // OAuth and the Kotlin Web API transport are installed.
                    val workspaceConfig = workspaceRoot["workspace"]?.jsonObject
                        ?: throw IllegalArgumentException("workspace.json is missing the workspace object")
                    val configuredProvider = workspaceConfig["provider"]?.jsonPrimitive?.contentOrNull
                    require(configuredProvider == "slack") {
                        "sphinx api requires workspace.provider=slack"
                    }
                    val workspaceId = workspaceConfig["id"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotBlank)
                        ?: throw IllegalArgumentException("workspace.id is required for Slack API mode")
                    val workspaceName = workspaceConfig["name"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotBlank)
                        ?: "Slack workspace"
                    val currentUserId = workspaceConfig["currentUserId"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotBlank)
                        ?: throw IllegalArgumentException("workspace.currentUserId is required for Slack API mode")
                    val workspaceReference = WorkspaceReference(
                        provider = ProviderReference(ProviderId("slack"), "Slack"),
                        id = WorkspaceId(workspaceId),
                        displayName = workspaceName,
                    )
                    val currentUser = UserReference(workspaceReference, UserId(currentUserId))
                    val allowlistConfig = runCatching { loadOutboundAllowlist(workspaceRoot) }
                        .getOrElse { OutboundAllowlistConfig.missing() }
                    val outboundPolicy = OutboundAuthorizationPolicy(allowlistConfig)
                    val apiMutationSettings = SlackApiMutationSettings.from(root)
                    val apiSetup: Triple<SlackApiDirectoryApplicationApi, EmojiReactionProposalService?, Boolean>? = runCatching {
                        val oauthClient = SlackApiOAuthClientFactory.create()
                        val directoryContext = SlackApiDirectoryClientFactory.create(
                            oauthClient = oauthClient,
                            workspaceConfigFile = workspaceConfigFile,
                        )
                        require(directoryContext.workspaceId == workspaceId &&
                            directoryContext.currentUserId == currentUserId
                        ) { "Slack API directory account selection does not match the active workspace config." }
                        val unavailableOperations = SlackApiAuthenticationRequired(
                            workspace = workspaceReference,
                            currentUser = currentUser,
                            outboundPolicy = outboundPolicy,
                            protectedOperationError = ConnectorError.Failed(
                                code = "SLACK_API_OPERATION_NOT_IMPLEMENTED",
                                detail = "The selected Slack OAuth account is connected, but this operation is not implemented for the Web API backend yet.",
                                retryable = false,
                            ),
                        )
                        val outboundConnector = SlackApiOutboundMessagingConnector(
                            workspace = workspaceReference,
                            currentUser = currentUser,
                            directory = directoryContext.directory,
                            mutations = SlackApiMutationClient(directoryContext.workspaceId, directoryContext.api),
                            outboundPolicy = outboundPolicy,
                            auditRecorder = outboundAuditStore,
                            denialNotifier = outboundAuditStore,
                            sendEnabled = apiMutationSettings.sendEnabled,
                            reactionsEnabled = apiMutationSettings.reactionsEnabled,
                        )
                        val apiReactionService = if (apiMutationSettings.reactionsEnabled) {
                            EmojiReactionProposalService(
                                store = SqliteEmojiReactionProposalStore(appDirectory.resolve("emoji_reactions_api.db")),
                                policy = outboundPolicy,
                                auditRecorder = outboundAuditStore,
                                denialNotifier = outboundAuditStore,
                                connector = outboundConnector,
                                clock = Clock.systemUTC(),
                            )
                        } else {
                            null
                        }
                        val outboundMessaging = MessagingApplicationApi(
                            connector = outboundConnector,
                            workspace = workspaceReference,
                            currentUser = currentUser,
                            reactionProposalService = apiReactionService,
                        )
                        val api = SlackApiDirectoryApplicationApi(
                            unavailableApi = unavailableOperations,
                            directory = directoryContext.directory,
                            history = SlackApiHistoryClient(
                                workspace = workspaceReference,
                                api = directoryContext.api,
                            ),
                            search = SlackApiSearchClient(directoryContext.api),
                            outboundMessaging = outboundMessaging,
                            unread = directoryContext.unread,
                            workspaceFeatures = directoryContext.features,
                        )
                        Triple(api, apiReactionService, outboundConnector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
                    }.getOrNull()
                    val directoryApplication = apiSetup?.first
                    val apiReactionProposalService = apiSetup?.second
                    val sendApiMutationSupported = apiSetup?.third == true
                    emojiReactionProposalServiceRef.set(apiReactionProposalService)
                    val apiApplication: SlackApplicationApi = directoryApplication
                        ?: SlackApiAuthenticationRequired(
                            workspace = workspaceReference,
                            currentUser = currentUser,
                            outboundPolicy = outboundPolicy,
                        )
                    slackApplicationApiRef.set(apiApplication)
                    val authenticationRequiredSender = MessageSender { command ->
                        apiApplication.sendMessage(command)
                    }
                    val manualSendConfirmationService = ManualSendConfirmationService(
                        sender = authenticationRequiredSender,
                        operatorApprovedSender = apiApplication::sendMessage,
                    )
                    manualSendServiceRef.set(manualSendConfirmationService)

                    return SphinxDesktopRuntime(
                        repository = repository,
                        outboundAuditStore = outboundAuditStore,
                        guardrailStore = null,
                        scope = scope,
                        source = null,
                        intakeService = null,
                        healthTracker = healthTracker,
                        mcpHost = mcpHost,
                        manualSendConfirmationService = manualSendConfirmationService,
                        emojiReactionProposalService = apiReactionProposalService,
                        sendMessagesSupported = sendApiMutationSupported,
                        startupMessage = buildString {
                            append("Kotlin Slack API backend selected. No browser session was started. ")
                            if (directoryApplication != null) {
                                append("The workspace-matched OAuth account is connected; user/channel/MPIM directory resolution, conversation history/threads and message search are available through the official Slack API. ")
                                if (apiMutationSettings.sendEnabled) {
                                    append("Guarded message sending is enabled at the capability layer; the shared outbound allowlist and durable audit remain mandatory.")
                                } else {
                                    append("API message sending is disabled; set slackApi.mutations.sendEnabled=true to opt in.")
                                }
                                if (apiMutationSettings.reactionsEnabled) {
                                    append(" Guarded reactions are enabled at the capability layer; the shared outbound allowlist, durable audit and single-use proposal store remain mandatory.")
                                } else {
                                    append(" API reactions are disabled; set slackApi.mutations.reactionsEnabled=true to opt in.")
                                }
                            } else {
                                append("No OAuth account matches workspace.id and workspace.currentUserId. Run 'sphinx api login'; protected Slack operations fail closed with AUTHENTICATION_REQUIRED.")
                            }
                            if (mcpHost != null) append(" The shared MCP facade is enabled on loopback.")
                            if (mcpConfigFailure != null) append(" Local MCP config rejected (${mcpConfigFailure}); host remains disabled.")
                        },
                        automationOrchestrator = null,
                        userDirectoryStore = userDirectoryStore,
                        applicationApi = apiApplication,
                    )
                }

                val loaded = SlackBrowserConfigLoader.load(
                    file = workspaceConfigFile,
                    defaultProfileDirectory = defaultProfileDirectory,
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
                    diagnostics = diagnostics,
                    onUsersObserved = { snapshots ->
                        val workspaceId = loaded.browser.workspaceId
                            ?: Regex("/client/([A-Z0-9-]+)/?").find(loaded.browser.workspaceUrl)?.groupValues?.get(1)
                            ?: throw IllegalStateException("SLACK_WORKSPACE_ID_UNAVAILABLE_FOR_USER_INDEX")
                        val indexedAt = Instant.now()
                        val entries = buildList {
                            add(
                                dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry(
                                    workspaceId = workspaceId,
                                    userId = loaded.browser.currentUserId,
                                    firstSeenAt = indexedAt,
                                    lastSeenAt = indexedAt,
                                    updatedAt = indexedAt,
                                ),
                            )
                            snapshots.forEach { snapshot ->
                                add(
                                    dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry(
                                        workspaceId = workspaceId,
                                        userId = snapshot.senderId,
                                        displayName = snapshot.senderDisplayName.takeIf(String::isNotBlank),
                                        username = snapshot.senderUsername?.takeIf(String::isNotBlank),
                                        firstSeenAt = snapshot.collectedAt,
                                        lastSeenAt = snapshot.collectedAt,
                                        updatedAt = indexedAt,
                                    ),
                                )
                                snapshot.mentionedUserIds.forEach { userId ->
                                    add(
                                        dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry(
                                            workspaceId = workspaceId,
                                            userId = userId,
                                            firstSeenAt = snapshot.collectedAt,
                                            lastSeenAt = snapshot.collectedAt,
                                            updatedAt = indexedAt,
                                        ),
                                    )
                                }
                            }
                        }
                        userDirectoryStore.upsert(entries)
                    },
                    onUserDirectoryEntriesObserved = { entries ->
                        userDirectoryStore.upsert(entries)
                    },
                )
                initializedSlackSource = source
                val allowlistConfig = runCatching { loadOutboundAllowlist(workspaceRoot) }
                    .getOrElse { OutboundAllowlistConfig.missing() }
                val outboundPolicy = OutboundAuthorizationPolicy(allowlistConfig)

                // Load automation config and create orchestrator
                val automationConfig = AutomationConfig.load(root)
                val activeGuardrailStore = SqliteAutomationGuardrailStore(appDirectory.resolve("inbox.db"), automationConfig)
                guardrailStore = activeGuardrailStore
                val automationOrchestrator = AutomationOrchestrator(
                    policy = outboundPolicy,
                    config = automationConfig,
                    guardrailStore = activeGuardrailStore,
                    scope = scope,
                )
                initializedAutomationOrchestrator = automationOrchestrator
                // Capability discovery is force-enabled. Each attempted send still validates
                // exact destination/peer identity, the current composer, allowlist, durable audit
                // and post-send verification before any provider-side action.
                val sendMessagesEnabled = loaded.sendMessagesEnabled

                val slackConnector = SlackMessagingConnector(
                        source = source,
                        workspaceName = loaded.browser.workspaceName,
                        workspaceUrl = loaded.browser.workspaceUrl,
                        currentUserId = loaded.browser.currentUserId,
                        includeDirectMessages = loaded.intake.includeDirectMessages,
                        includeGroupDirectMessages = loaded.intake.includeGroupDirectMessages,
                        includeHereMentions = loaded.intake.includeHereMentions,
                        threadContextSupported = loaded.readThreadsEnabled,
                        healthTracker = healthTracker,
                        maxFreshnessAgeMillis = loaded.browser.pollIntervalMillis * 2,
                        sendMessagesEnabled = sendMessagesEnabled,
                        outboundPolicy = outboundPolicy,
                        outboundAuditRecorder = outboundAuditStore,
                        outboundDenialNotifier = outboundAuditStore,
                        diagnostics = diagnostics,
                        userDirectoryStore = userDirectoryStore,
                    )
                val manualSendConfirmationService = ManualSendConfirmationService(
                    sender = slackConnector,
                    operatorApprovedSender = slackConnector::sendAfterOperatorApproval,
                )
                manualSendServiceRef.set(manualSendConfirmationService)

                val workspaceReference = slackConnector.workspaceReference

                val service = if (enableBackgroundIntake) {
                    SlackIntakeService(
                        settings = loaded.intake,
                        inboxRepository = repository,
                        taskProcessor = ManulPromptAdapter(
                            shellExecutable = shellExecutable,
                            shellCommand = shellCommand,
                            diagnostics = diagnostics,
                        ),
                        eventLogger = log,
                        automationService = automationOrchestrator,
                        automaticMessageSender = { command, type, trigger ->
                            slackConnector.sendAutomatedMessage(command, type, trigger, automationOrchestrator)
                        },
                        workspaceReference = workspaceReference,
                        scope = scope,
                        diagnostics = diagnostics,
                    )
                } else {
                    null
                }
                initializationHook?.invoke(source, automationOrchestrator, scope)
                val emojiReactionProposalStore = SqliteEmojiReactionProposalStore(appDirectory.resolve("emoji_reactions.db"))
                val emojiReactionProposalService = EmojiReactionProposalService(
                    store = emojiReactionProposalStore,
                    policy = outboundPolicy,
                    auditRecorder = outboundAuditStore,
                    denialNotifier = outboundAuditStore,
                    connector = slackConnector,
                    clock = Clock.systemUTC(),
                )
                emojiReactionProposalServiceRef.set(emojiReactionProposalService)
                val completePlaywrightApplicationApi = PlaywrightSlackApplicationApi(
                    messaging = MessagingApplicationApi(
                        connector = slackConnector,
                        workspace = slackConnector.workspaceReference,
                        currentUser = slackConnector.operatorReference,
                        reactionProposalService = emojiReactionProposalService,
                    ),
                    connector = slackConnector,
                )
                slackApplicationApiRef.set(completePlaywrightApplicationApi)

                SphinxDesktopRuntime(
                    repository = repository,
                    outboundAuditStore = outboundAuditStore,
                    guardrailStore = activeGuardrailStore,
                    scope = scope,
                    source = source,
                    intakeService = service,
                    healthTracker = healthTracker,
                    mcpHost = mcpHost,
                    manualSendConfirmationService = manualSendConfirmationService,
                    emojiReactionProposalService = emojiReactionProposalService,
                    sendMessagesSupported = slackConnector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES),
                    startupMessage = buildString {
                        append("Playwright Slack backend selected. Browser session and existing workspace profile remain in use.")
                        if (mcpHost != null) append(" Local MCP host is enabled and will bind to 127.0.0.1 when started.")
                        if (mcpConfigFailure != null) append(" Local MCP config rejected (${mcpConfigFailure}); host remains disabled.")
                        if (sendMessagesEnabled) {
                            append(" Manual Slack sending capability is enabled; direct sends still require an exact outbound allowlist match, verified destination/composer identity, durable audit and post-send verification.")
                        } else {
                            append(" Manual Slack sending capability is unavailable because the repository-owned profile disables it or lacks a complete captured composer selector set.")
                        }
                    },
                    automationOrchestrator = automationOrchestrator,
                    userDirectoryStore = userDirectoryStore,
                    applicationApi = completePlaywrightApplicationApi,
                )
            } catch (error: Exception) {
                DesktopCrashDiagnostics.recordBackgroundFailure("RUNTIME_CREATE", "INITIALIZATION", error)
                healthTracker.scanFailed(error)

                // The Slack provider may already have captured these references. Clear
                // them first so the retained, independently managed MCP host fails closed.
                fun cleanupInitializationResource(action: () -> Unit) {
                    try {
                        action()
                    } catch (cleanupError: Throwable) {
                        if (cleanupError !== error) error.addSuppressed(cleanupError)
                        DesktopCrashDiagnostics.recordBackgroundFailure(
                            "RUNTIME_CREATE",
                            "INITIALIZATION_CLEANUP",
                            cleanupError,
                        )
                    }
                }
                cleanupInitializationResource { manualSendServiceReference?.set(null) }
                cleanupInitializationResource { slackApplicationApiReference?.set(null) }
                cleanupInitializationResource { emojiReactionProposalServiceReference?.set(null) }
                cleanupInitializationResource { initializedSlackSource?.close() }
                cleanupInitializationResource { initializedAutomationOrchestrator?.shutdown() }
                cleanupInitializationResource { scope.cancel() }
                cleanupInitializationResource { userDirectoryStore.close() }
                cleanupInitializationResource { repository.close() }

                SphinxDesktopRuntime(
                    repository = SqliteInboxRepository(appDirectory.resolve("inbox.db")),
                    outboundAuditStore = outboundAuditStore,
                    guardrailStore = guardrailStore,
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashHandler),
                    source = null,
                    intakeService = null,
                    healthTracker = healthTracker,
                    mcpHost = mcpHost,
                    manualSendConfirmationService = null,
                    emojiReactionProposalService = null,
                    sendMessagesSupported = false,
                    startupMessage = buildString {
                        append("Slack watcher configuration failed: ${error.message ?: error::class.simpleName}. No Slack session was started.")
                        if (mcpHost != null) append(" Local MCP remains independently enabled on loopback.")
                        if (mcpConfigFailure != null) append(" Local MCP config rejected (${mcpConfigFailure}); host remains disabled.")
                    },
                    automationOrchestrator = null,
                    userDirectoryStore = userDirectoryStore,
                )
            }
        }


        private fun createMcpHost(
            root: kotlinx.serialization.json.JsonObject,
            builtInProviders: List<McpProviderModule> = emptyList(),
        ): LocalMcpHost? {
            val settings = root["mcp"]?.jsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap())
            // The local MCP surface is always enabled; every provider capability must be discoverable.
            val config = McpHostConfig(
                port = settings["port"]?.jsonPrimitive?.intOrNull ?: 38_700,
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
            val discoveredModules = try {
                ServiceLoader.load(McpProviderModule::class.java).toList()
            } catch (_: java.util.ServiceConfigurationError) {
                emptyList()
            }
            val availableModules = discoveredModules + builtInProviders
            require(availableModules.map { it.providerId }.distinct().size == availableModules.size) {
                "Installed MCP provider module IDs must be unique"
            }
            // An omitted provider list means expose every installed provider, not none.
            if (configuredIds.isEmpty()) return availableModules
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
            workspaceRoot: kotlinx.serialization.json.JsonObject,
        ): OutboundAllowlistConfig {
            val security = workspaceRoot["security"]?.jsonObject
                ?: return OutboundAllowlistConfig.missing()
            val rules = security["outboundAllowlistRegex"]?.jsonArray?.map { element ->
                val primitive = element.jsonPrimitive
                require(primitive.isString) { "workspace.security.outboundAllowlistRegex entries must be strings" }
                primitive.content
            }.orEmpty()
            val slackNameRules = security["slackNameAllowlist"]?.jsonArray?.mapIndexed { index, element ->
                val rule = element.jsonObject
                val workspaceId = rule["workspaceId"]?.jsonPrimitive?.content
                    ?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("workspace.security.slackNameAllowlist[$index].workspaceId is required")
                val kind = when (rule["destinationKind"]?.jsonPrimitive?.content) {
                    "USER" -> SlackNameDestinationKind.USER
                    "CHANNEL" -> SlackNameDestinationKind.CHANNEL
                    else -> throw IllegalArgumentException(
                        "workspace.security.slackNameAllowlist[$index].destinationKind must be USER or CHANNEL",
                    )
                }
                val regex = rule["regex"]?.jsonPrimitive?.content
                    ?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("workspace.security.slackNameAllowlist[$index].regex is required")
                SlackNameAllowlistRule(workspaceId, kind, regex)
            }.orEmpty()
            return OutboundAllowlistConfig(rules = rules, slackNameRules = slackNameRules)
        }

        internal fun defaultWorkspaceConfigFile(
            environment: Map<String, String> = System.getenv(),
            userHome: Path = Path.of(System.getProperty("user.home")),
            isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
        ): Path {
            val configDirectory = explicitDirectory(environment, "SPHINX_CONFIG_DIR")
            if (configDirectory != null) return configDirectory.resolve("workspace.json")
            val localAppData = environment["LOCALAPPDATA"]
            return if (isWindows && !localAppData.isNullOrBlank()) {
                Path.of(localAppData, "Sphinx", "workspace.json")
            } else {
                userHome.resolve(".config").resolve("sphinx").resolve("workspace.json")
            }
        }

        internal fun defaultConfigFile(
            environment: Map<String, String> = System.getenv(),
            userHome: Path = Path.of(System.getProperty("user.home")),
            isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
        ): Path {
            val configDirectory = explicitDirectory(environment, "SPHINX_CONFIG_DIR")
            if (configDirectory != null) return configDirectory.resolve("sphinx.json")
            val localAppData = environment["LOCALAPPDATA"]
            return if (isWindows && !localAppData.isNullOrBlank()) {
                Path.of(localAppData, "Sphinx", "sphinx.json")
            } else {
                userHome.resolve(".config").resolve("sphinx").resolve("sphinx.json")
            }
        }

        internal fun defaultAppDataDirectory(
            environment: Map<String, String> = System.getenv(),
            userHome: Path = Path.of(System.getProperty("user.home")),
            isWindows: Boolean = System.getProperty("os.name").orEmpty()
                .startsWith("Windows", ignoreCase = true),
        ): Path {
            val dataDirectory = explicitDirectory(environment, "SPHINX_DATA_DIR")
            if (dataDirectory != null) return dataDirectory
            val localAppData = environment["LOCALAPPDATA"]
            return if (isWindows && !localAppData.isNullOrBlank()) {
                Path.of(localAppData, "Sphinx")
            } else {
                userHome.resolve(".local").resolve("share").resolve("sphinx")
            }
        }

        /**
         * Optional absolute directory overrides allow independent Playwright/API instances.
         * Defaults remain the existing per-user locations for backward compatibility.
         */
        private fun explicitDirectory(environment: Map<String, String>, key: String): Path? {
            val raw = environment[key]?.takeIf(String::isNotBlank) ?: return null
            val path = Path.of(raw)
            require(path.isAbsolute) { "$key must be an absolute path." }
            return path.normalize()
        }
    }
}
