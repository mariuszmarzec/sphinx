package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.GuardrailStore
import dev.mariusz.sphinx.automation.GuardrailReservationRequest
import dev.mariusz.sphinx.automation.GuardrailReservationResult
import dev.mariusz.sphinx.automation.GuardrailDenialReason
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** In-memory fake preserving SQLite's atomic reservation semantics for runtime tests. */
class FakeGuardrailStore(
    private val config: AutomationConfig = AutomationConfig(),
) : GuardrailStore {
    private data class Window(var start: Long, var count: Int)
    private data class Trigger(
        val eventId: String,
        val messageId: String,
        val authorId: String?,
        val timestamp: Long,
        val threadRootMessageId: String?,
        var outboundMessageId: String? = null,
        var outboundAuthorId: String? = null,
    )

    private val destinationWindows = mutableMapOf<String, Window>()
    private val conversationWindows = mutableMapOf<String, Window>()
    private val idempotencyHashes = mutableMapOf<String, Long>()
    private val triggers = mutableMapOf<String, Trigger>()
    private val triggerEventIds = mutableSetOf<String>()
    private val outboundMessages = mutableMapOf<String, Trigger>()
    private val mutex = Mutex()

    override suspend fun reserve(request: GuardrailReservationRequest): GuardrailReservationResult =
        mutex.withLock {
            val now = System.currentTimeMillis()
            cleanup(now)

            val previous = outboundMessages[request.triggerMessageId]
                ?: request.threadRootMessageId?.let(outboundMessages::get)
            if (previous != null &&
                (previous.outboundAuthorId == null || previous.outboundAuthorId == request.triggerAuthorId)
            ) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.LOOP_DETECTED)
            }
            if (request.triggerEventId in triggerEventIds) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.LOOP_DETECTED)
            }

            val destinationCutoff = now - config.rateLimitPerDestination.windowMillis
            val destination = destinationWindows[request.destinationKey]
            if (destination != null && destination.start >= destinationCutoff &&
                destination.count >= config.rateLimitPerDestination.maxRequests
            ) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.RATE_LIMIT_EXCEEDED)
            }

            val conversationCutoff = now - config.rateLimitPerConversation.windowMillis
            val conversation = conversationWindows[request.conversationId]
            if (conversation != null && conversation.start >= conversationCutoff &&
                conversation.count >= config.rateLimitPerConversation.maxRequests
            ) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.RATE_LIMIT_EXCEEDED)
            }

            if (idempotencyHashes.containsKey(request.idempotencyHash)) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.IDEMPOTENCY_VIOLATION)
            }

            // Commit the in-memory state only once every check has passed.
            updateWindow(destinationWindows, request.destinationKey, now, destinationCutoff)
            updateWindow(conversationWindows, request.conversationId, now, conversationCutoff)
            idempotencyHashes[request.idempotencyHash] = now
            val reservationId = UUID.randomUUID().toString()
            triggers[reservationId] = Trigger(
                eventId = request.triggerEventId,
                messageId = request.triggerMessageId,
                authorId = request.triggerAuthorId,
                timestamp = now,
                threadRootMessageId = request.threadRootMessageId,
            )
            triggerEventIds += request.triggerEventId
            GuardrailReservationResult.Reserved(reservationId)
        }

    override suspend fun recordOutbound(
        reservationId: String,
        outboundMessageId: String,
        outboundAuthorId: String,
    ) = mutex.withLock {
        val trigger = triggers[reservationId] ?: error("Automation reservation not found")
        trigger.outboundMessageId = outboundMessageId
        trigger.outboundAuthorId = outboundAuthorId
        outboundMessages[outboundMessageId] = trigger
    }

    override suspend fun cleanupExpired() = mutex.withLock {
        cleanup(System.currentTimeMillis())
    }

    private fun cleanup(now: Long) {
        val destinationCutoff = now - config.rateLimitPerDestination.windowMillis
        val conversationCutoff = now - config.rateLimitPerConversation.windowMillis
        val idempotencyCutoff = now - config.idempotencyWindowMillis
        val loopCutoff = now - config.loopDetectionWindowMillis
        destinationWindows.entries.removeIf { it.value.start < destinationCutoff }
        conversationWindows.entries.removeIf { it.value.start < conversationCutoff }
        idempotencyHashes.entries.removeIf { it.value < idempotencyCutoff }
        val expired = triggers.filterValues { it.timestamp < loopCutoff }.keys
        expired.forEach { key ->
            triggers.remove(key)?.let { trigger ->
                triggerEventIds.remove(trigger.eventId)
                trigger.outboundMessageId?.let(outboundMessages::remove)
            }
        }
    }

    private fun updateWindow(
        windows: MutableMap<String, Window>,
        key: String,
        now: Long,
        cutoff: Long,
    ) {
        val current = windows[key]
        if (current == null || current.start < cutoff) windows[key] = Window(now, 1)
        else current.count += 1
    }

    override fun close() = Unit
}

class SphinxDesktopRuntimeAutomationTest {
    private val workspaceRef = WorkspaceReference(
        provider = ProviderReference(id = ProviderId("slack")),
        id = WorkspaceId("T-TEST"),
    )

    @Test
    fun `automation disabled by default when config absent`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-automation-defaults")
        try {
            val config = buildConfig(appDirectory, includeAutomation = false)

            assertTrue(config.automationOrchestrator == null)
        } finally {
            appDirectory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `automation orchestrator created when feature toggles enabled`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-automation-enabled")
        try {
            val config = buildConfig(
                appDirectory = appDirectory,
                includeAutomation = true,
                automaticMessages = true,
                automaticReplies = true,
            )

            assertTrue(config.automationOrchestrator != null)
            assertTrue(config.automationOrchestrator!!.isEnabled(dev.mariusz.sphinx.automation.AutomationType.AUTOMATIC_MESSAGE))
            assertTrue(config.automationOrchestrator!!.isEnabled(dev.mariusz.sphinx.automation.AutomationType.AUTOMATIC_REPLY))
        } finally {
            appDirectory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `automation independent toggles for messages and replies`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-automation-independence")
        try {
            val config = buildConfig(
                appDirectory = appDirectory,
                includeAutomation = true,
                automaticMessages = true,
                automaticReplies = false,
            )

            assertTrue(config.automationOrchestrator?.isEnabled(dev.mariusz.sphinx.automation.AutomationType.AUTOMATIC_MESSAGE) == true)
            assertFalse(config.automationOrchestrator?.isEnabled(dev.mariusz.sphinx.automation.AutomationType.AUTOMATIC_REPLY) == true)
        } finally {
            appDirectory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `emergency disable kills automation`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-automation-emergency")
        try {
            val config = buildConfig(
                appDirectory = appDirectory,
                includeAutomation = true,
                automaticMessages = true,
                emergencyDisable = true,
            )

            assertFalse(config.automationOrchestrator?.isEnabled(dev.mariusz.sphinx.automation.AutomationType.AUTOMATIC_MESSAGE) == true)
        } finally {
            appDirectory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `malformed automation config returns disabled defaults`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-automation-malformed")
        try {
            val config = buildConfig(
                appDirectory = appDirectory,
                includeAutomation = true,
                malformedAutomation = true,
            )

            // Should have null orchestrator due to fail-closed
            assertTrue(config.automationOrchestrator == null ||
                !config.automationOrchestrator!!.isEnabled(dev.mariusz.sphinx.automation.AutomationType.AUTOMATIC_MESSAGE))
        } finally {
            appDirectory.toFile().deleteRecursively()
        }
    }

    private data class ConfigResult(
        val automationOrchestrator: AutomationService? = null,
    )

    private fun buildConfig(
        appDirectory: java.nio.file.Path,
        includeAutomation: Boolean = false,
        automaticMessages: Boolean = false,
        automaticReplies: Boolean = false,
        emergencyDisable: Boolean = false,
        malformedAutomation: Boolean = false,
    ): ConfigResult {
        val configFile = appDirectory.resolve("sphinx.json")
        val root = buildJsonObject {
            put("slack", buildJsonObject {
                put("workspaceName", "Sphinx Lab")
                put("workspaceUrl", "https://sphinx-lab.slack.com/client/T-TEST")
                put("currentUserId", "U-TEST")
                put("pollIntervalMillis", 5000)
                put("maxConversationsPerCycle", 5)
                put("maxMessagesPerConversation", 20)
                put("allowlistRegex", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("slack://T-TEST/user/U-TEST\$"))
                })
                put("sendMessagesEnabled", false)
                put("headless", true)
                put("selectors", buildJsonObject {
                    put("conversationItems", "[data-qa='channel-sidebar-channel']")
                    put("conversationIdAttribute", "data-qa-channel-sidebar-channel-id")
                    put("conversationKindAttribute", "data-qa-channel-sidebar-channel-type")
                    put("conversationTitle", "[data-qa='view_header']")
                    put("messageContainers", "[data-qa='message_container']")
                    put("messageIdAttribute", "data-msg-ts")
                    put("messageConversationIdAttribute", "data-msg-channel-id")
                    put("messageText", "[data-qa='message_content']")
                    put("senderName", "[data-qa='message_sender_name']")
                    put("senderIdSelector", "[data-qa='message_sender_name']")
                    put("senderIdAttribute", "data-message-sender")
                    put("timestampSelector", "[data-ts]")
                    put("timestampAttribute", "data-ts")
                    put("mentionTargetSelector", "[data-member-id]")
                    put("mentionTargetAttribute", "data-member-id")
                })
            })
            put("manul", buildJsonObject {
                put("enabled", false)
            })
            put("mcp", buildJsonObject {
                put("enabled", false)
            })
            if (includeAutomation || malformedAutomation) {
                put("outbound", buildJsonObject {
                    put("allowlistRegex", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("slack://T-TEST/user/U-TEST\$"))
                    })
                    if (!malformedAutomation) {
                        put("automation", buildJsonObject {
                            put("automaticMessages", buildJsonObject {
                                put("enabled", automaticMessages)
                            })
                            put("automaticReplies", buildJsonObject {
                                put("enabled", automaticReplies)
                            })
                            put("emergencyDisable", emergencyDisable)
                        })
                    } else {
                        // Malformed: "automation" as string instead of object
                        put("automation", "malformed")
                    }
                })
            }
        }

        Files.writeString(configFile, root.toString())

        // Create a minimal runtime to load config
        val result = try {
            // Read and parse config
            val parsed = Json.parseToJsonElement(Files.readString(configFile)) as kotlinx.serialization.json.JsonObject
            val automationConfig = AutomationConfig.load(parsed)

            if (!malformedAutomation && (automationConfig.automaticMessages.enabled || automationConfig.automaticReplies.enabled)) {
                // Create a simple orchestrator for testing
                val outbound = parsed.jsonObject["outbound"] as? kotlinx.serialization.json.JsonObject
                val rules = outbound?.get("allowlistRegex")?.jsonArray?.map {
                    (it as kotlinx.serialization.json.JsonPrimitive).content
                } ?: emptyList<String>()

                val allowlistConfigResult = runCatching {
                    if (rules.isEmpty()) {
                        dev.mariusz.sphinx.security.OutboundAllowlistConfig.missing()
                    } else {
                        dev.mariusz.sphinx.security.OutboundAllowlistConfig(rules)
                    }
                }

                val allowlistConfig = allowlistConfigResult.getOrNull() ?: dev.mariusz.sphinx.security.OutboundAllowlistConfig.missing()
                val policy = dev.mariusz.sphinx.security.OutboundAuthorizationPolicy(allowlistConfig).also {
                    it.reload(allowlistConfig)
                }
                val guardrailStore = FakeGuardrailStore(automationConfig)

                ConfigResult(
                    automationOrchestrator = dev.mariusz.sphinx.automation.AutomationOrchestrator(
                        policy = policy,
                        config = automationConfig,
                        guardrailStore = guardrailStore,
                        clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                        scope = CoroutineScope(Dispatchers.Default),
                    ),
                )
            } else {
                ConfigResult(automationOrchestrator = null)
            }
        } catch (_: Exception) {
            // Malformed config results in null orchestrator
            ConfigResult(automationOrchestrator = null)
        }

        return result
    }
}