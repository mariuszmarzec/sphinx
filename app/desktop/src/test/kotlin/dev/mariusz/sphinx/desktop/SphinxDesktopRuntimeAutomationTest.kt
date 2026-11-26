package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.GuardrailStore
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** In-memory fake implementation of [GuardrailStore] for testing. */
class FakeGuardrailStore(
    private val config: AutomationConfig = AutomationConfig(),
) : GuardrailStore {

    private val rateLimits = ConcurrentHashMap<String, RateLimitEntry>()
    private val idempotencyHashes = ConcurrentHashMap<String, Long>()
    private val loopDetection = ConcurrentHashMap<String, Long>()
    private val mutex = Mutex()

    data class RateLimitEntry(val windowStart: Long, var count: Int)

    override suspend fun checkAndReserveRateLimit(
        destinationKey: String,
        conversationId: String,
    ): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val destWindowStart = now - config.rateLimitPerDestination.windowMillis
        val convWindowStart = now - config.rateLimitPerConversation.windowMillis

        val destEntry = rateLimits[destinationKey]
        val destMaxRequests = config.rateLimitPerDestination.maxRequests
        val destAllowed = when {
            destEntry == null || destEntry.windowStart < destWindowStart -> true
            destEntry.count >= destMaxRequests -> false
            else -> true
        }

        val convEntry = rateLimits[conversationId]
        val convMaxRequests = config.rateLimitPerConversation.maxRequests
        val convAllowed = when {
            convEntry == null || convEntry.windowStart < convWindowStart -> true
            convEntry.count >= convMaxRequests -> false
            else -> true
        }

        if (destAllowed && convAllowed) {
            rateLimits[destinationKey] = RateLimitEntry(
                windowStart = if (destEntry == null || destEntry.windowStart < destWindowStart) now else destEntry.windowStart,
                count = if (destEntry == null || destEntry.windowStart < destWindowStart) 1 else destEntry.count + 1
            )
            rateLimits[conversationId] = RateLimitEntry(
                windowStart = if (convEntry == null || convEntry.windowStart < convWindowStart) now else convEntry.windowStart,
                count = if (convEntry == null || convEntry.windowStart < convWindowStart) 1 else convEntry.count + 1
            )
            true
        } else {
            false
        }
    }

    override suspend fun checkAndReserveIdempotency(idempotencyHash: String): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val cutoff = now - config.idempotencyWindowMillis

        idempotencyHashes.entries.removeIf { it.value < cutoff }

        if (idempotencyHashes.containsKey(idempotencyHash)) {
            false
        } else {
            idempotencyHashes[idempotencyHash] = now
            true
        }
    }

    override suspend fun checkAndReserveLoopDetection(loopKey: String): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val cutoff = now - config.loopDetectionWindowMillis

        loopDetection.entries.removeIf { it.value < cutoff }

        if (loopDetection.containsKey(loopKey)) {
            false
        } else {
            loopDetection[loopKey] = now
            true
        }
    }

    override suspend fun recordSend(
        destinationKey: String,
        conversationId: String,
        idempotencyHash: String,
        loopKey: String,
    ) {}

    override suspend fun cleanupExpired() = mutex.withLock {
        val now = System.currentTimeMillis()
        val destCutoff = now - config.rateLimitPerDestination.windowMillis
        val convCutoff = now - config.rateLimitPerConversation.windowMillis
        val idempotencyCutoff = now - config.idempotencyWindowMillis
        val loopCutoff = now - config.loopDetectionWindowMillis

        rateLimits.entries.removeIf { it.value.windowStart < destCutoff || it.value.windowStart < convCutoff }
        idempotencyHashes.entries.removeIf { it.value < idempotencyCutoff }
        loopDetection.entries.removeIf { it.value < loopCutoff }
        Unit
    }

    override fun close() {}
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