package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.application.InboxRepository
import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.SlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import dev.mariusz.sphinx.automation.AutomationDecision
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.AutomationType
import dev.mariusz.sphinx.automation.DenialReason as AutomationDenialReason
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.application.OutboundAuditUnavailableException
import dev.mariusz.sphinx.security.DenialReason
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock

class SlackIntakeService(
    private val settings: SlackIntakeSettings,
    private val inboxRepository: InboxRepository,
    private val taskProcessor: SlackEventTaskProcessor,
    private val eventLogger: IntakeEventLogger,
    private val automationService: AutomationService? = null,
    private val auditRecorder: OutboundAuditRecorder? = null,
    private val denialNotifier: OutboundDenialNotifier? = null,
    private val workspaceReference: WorkspaceReference,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val policy = SlackIntakePolicy(settings)
    private val mapper = SlackMessageMapper(settings.currentUserId)

    suspend fun collect(source: PlaywrightSlackMessageSource) {
        source.observeSnapshots().collect { process(it) }
    }

    /**
     * Requests an immediate source scan for on-demand consumers such as MCP.
     * It shares the watcher's profile lock and advances the source cursor only
     * after this service has completed intake processing for each message.
     */
    suspend fun refreshNow(source: PlaywrightSlackMessageSource) {
        source.refreshNow { process(it) }
    }

    suspend fun process(message: SlackMessageSnapshot): SlackIntakeResult? {
        val trigger = policy.classify(message) ?: return null
        val eventId = stableEventId(message)
        val eventJson = buildPayload(eventId, trigger, message).toString()
        val incoming = mapper.map(message)

        if (!inboxRepository.addIncomingMessage(incoming)) {
            runCatching {
                eventLogger.append(
                    IntakeLogRecord(
                        occurredAt = clock.instant(),
                        eventId = eventId,
                        stage = "DUPLICATE_SKIPPED",
                        eventJson = eventJson,
                    ),
                )
            }
            return null
        }

        // Persist the full message before calling Manul. If the log filesystem
        // is unavailable, the Inbox row remains the durable fallback and the
        // Manul attempt must still proceed rather than dropping this event.
        var logFailure: String? = null
        runCatching {
            eventLogger.append(
                IntakeLogRecord(
                    occurredAt = clock.instant(),
                    eventId = eventId,
                    stage = "RECEIVED",
                    eventJson = eventJson,
                ),
            )
        }.onFailure {
            logFailure = "Intake log write failed: ${it.message ?: it::class.simpleName}"
        }

        var result = try {
            taskProcessor.process(eventJson)
        } catch (error: Exception) {
            SlackIntakeResult(
                outcome = SlackIntakeOutcome.TODO_UNAVAILABLE,
                reason = error.message ?: error::class.simpleName ?: "Manul execution failed",
            )
        }
        if (logFailure != null) {
            result = result.copy(reason = listOfNotNull(result.reason, logFailure, "Original message is retained in the local Inbox database.").joinToString("; "))
        }

        // If Manul created a reply task, evaluate automation guardrails for automatic reply
        if (result.replyTaskId != null && automationService != null) {
            val destination = buildDestination(message)
            val automationDecision = automationService.evaluate(
                type = AutomationType.AUTOMATIC_REPLY,
                destination = destination,
                conversationId = message.conversationId,
                messageBody = message.text,
                triggerRuleId = "slack-trigger-${trigger.name}",
                triggerRuleVersion = "1",
            )
            if (automationDecision is AutomationDecision.Denied) {
                // Log denial and create audit record (suspend: awaits audit + notification)
                recordAutomationDenial(
                    decision = automationDecision,
                    destination = destination,
                    message = message,
                    eventId = eventId,
                    triggerRuleId = "slack-trigger-${trigger.name}",
                    triggerRuleVersion = "1",
                )
                // Note: Task processor still ran and created the Todo task; the actual send
                // will be gated by GuardedMessageSender when the reply is attempted.
            }
        }

        val resultJson = buildJsonObject {
            put("outcome", result.outcome.name)
            put("rootTaskId", result.rootTaskId?.let(::JsonPrimitive) ?: JsonNull)
            put("replyTaskId", result.replyTaskId?.let(::JsonPrimitive) ?: JsonNull)
            put("reason", result.reason?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()

        runCatching {
            eventLogger.append(
                IntakeLogRecord(
                    occurredAt = clock.instant(),
                    eventId = eventId,
                    stage = when (result.outcome) {
                        SlackIntakeOutcome.TASK_CREATED -> "TODO_TASKS_CREATED"
                        SlackIntakeOutcome.EXISTING_TASK -> "TODO_TASK_ALREADY_EXISTS"
                        SlackIntakeOutcome.IGNORED -> "MANUL_IGNORED"
                        SlackIntakeOutcome.PARTIAL -> "TODO_PARTIAL"
                        SlackIntakeOutcome.TODO_UNAVAILABLE -> "TODO_UNAVAILABLE_FALLBACK_LOGGED"
                    },
                    eventJson = eventJson,
                    resultJson = resultJson,
                    error = result.reason,
                ),
            )
        }.onFailure {
            result = result.copy(
                reason = listOfNotNull(result.reason, "Result log write failed: ${it.message ?: it::class.simpleName}").joinToString("; "),
            )
        }
        return result
    }

    private fun stableEventId(message: SlackMessageSnapshot): String {
        val source = "${message.workspaceUrl}|${message.conversationId}|${message.messageTs}"
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun buildPayload(
        eventId: String,
        trigger: SlackTriggerType,
        message: SlackMessageSnapshot,
    ) = buildJsonObject {
        put("eventId", eventId)
        put("triggerType", trigger.name)
        put("configuredUserId", settings.currentUserId)
        put("workspace", buildJsonObject {
            put("name", message.workspaceName)
            put("url", message.workspaceUrl)
        })
        put("conversation", buildJsonObject {
            put("id", message.conversationId)
            put("name", message.conversationName)
            put("kind", message.conversationKind.name)
            put("permalink", message.permalink?.let(::JsonPrimitive) ?: JsonNull)
        })
        put("message", buildJsonObject {
            put("id", message.messageTs)
            put("sender", buildJsonObject {
                put("userId", message.senderId)
                put("displayName", message.senderDisplayName)
                put("username", message.senderUsername?.let(::JsonPrimitive) ?: JsonNull)
            })
            put("text", message.text)
            put("sentAt", message.sentAt.toString())
            put("permalink", message.permalink?.let(::JsonPrimitive) ?: JsonNull)
            put("threadRootMessageId", message.threadRootTs?.let(::JsonPrimitive) ?: JsonNull)
            put("threadContextText", message.threadContextText?.let(::JsonPrimitive) ?: JsonNull)
            put("mentionedUserIds", JsonArray(message.mentionedUserIds.sorted().map(::JsonPrimitive)))
            put("hasHereMention", message.hasHereMention)
            put("threadMessages", JsonArray(message.threadMessages.map { reply ->
                buildJsonObject {
                    put("messageId", reply.messageId?.let(::JsonPrimitive) ?: JsonNull)
                    put("senderId", reply.senderId?.let(::JsonPrimitive) ?: JsonNull)
                    put("senderName", reply.senderName?.let(::JsonPrimitive) ?: JsonNull)
                    put("sentAt", reply.sentAt?.let(::JsonPrimitive) ?: JsonNull)
                    put("text", reply.text)
                    put("permalink", reply.permalink?.let(::JsonPrimitive) ?: JsonNull)
                    put("mentionedUserIds", JsonArray(reply.mentionedUserIds.sorted().map(::JsonPrimitive)))
                    put("hasHereMention", reply.hasHereMention)
                    put("attachments", JsonArray(reply.attachments.map { attachment ->
                        buildJsonObject {
                            put("name", attachment.name?.let(::JsonPrimitive) ?: JsonNull)
                            put("url", attachment.url)
                        }
                    }))
                }
            }))
            put("attachments", JsonArray(message.attachments.map { attachment ->
                buildJsonObject {
                    put("name", attachment.name?.let(::JsonPrimitive) ?: JsonNull)
                    put("url", attachment.url)
                }
            }))
        })
    }

    private fun buildDestination(message: SlackMessageSnapshot): MessagingDestination {
        return when (message.conversationKind) {
            ConversationKind.DIRECT_MESSAGE,
            ConversationKind.GROUP_DIRECT_MESSAGE ->
                MessagingDestination.User(
                    workspace = workspaceReference,
                    userId = dev.mariusz.sphinx.domain.UserId(message.senderId),
                    displayName = message.senderDisplayName,
                )
            ConversationKind.PUBLIC_CHANNEL,
            ConversationKind.PRIVATE_CHANNEL ->
                MessagingDestination.Channel(
                    workspace = workspaceReference,
                    conversationId = dev.mariusz.sphinx.domain.ConversationId(message.conversationId),
                    displayName = message.conversationName,
                )
            else -> throw IllegalStateException("Unknown conversation kind: ${message.conversationKind}")
        }
    }

    private suspend fun recordAutomationDenial(
        decision: AutomationDecision.Denied,
        destination: MessagingDestination,
        message: SlackMessageSnapshot,
        eventId: String,
        triggerRuleId: String,
        triggerRuleVersion: String,
    ) {
        val auditRecorder = this.auditRecorder ?: return
        val denialNotifier = this.denialNotifier ?: return

        val operationType = OutboundOperationType.AUTOMATIC_REPLY

        val record = OutboundAuditRecord(
            occurredAt = clock.instant(),
            correlationId = eventId,
            provider = "slack",
            workspaceId = workspaceReference.id.value,
            destinationKind = when (destination) {
                is MessagingDestination.User -> "user"
                is MessagingDestination.Channel -> "channel"
                else -> throw IllegalStateException("Unknown destination type: $destination")
            },
            destinationId = when (destination) {
                is MessagingDestination.User -> destination.userId.value
                is MessagingDestination.Channel -> destination.conversationId.value
                else -> throw IllegalStateException("Unknown destination type: $destination")
            },
            operationType = operationType,
            policyVersion = 0, // Automation doesn't have a policy version like allowlist
            outcome = OutboundOutcome.DENIED,
            reason = null, // Not an allowlist denial - use security.DenialReason for allowlist failures
            matchedRuleIndex = null,
            bodyDigest = computeBodyDigest(message.text),
            bodyLength = message.text.length,
            providerMessageId = null,
            providerPermalink = null,
            error = decision.reason.code, // Automation denial reason code as string
            errorRetryable = null, // Retryability not applicable to automation denials
            triggerRuleId = triggerRuleId,
            triggerRuleVersion = triggerRuleVersion,
        )

        // Await audit recording with fail-closed: denial evidence must be durable
        try {
            auditRecorder.record(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OutboundAuditUnavailableException(OutboundOutcome.DENIED, e)
        }

        // Await notification; failure doesn't change denial outcome
        try {
            denialNotifier.notify(record)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Notification failure never changes the denial outcome
        }
    }

    private fun computeBodyDigest(body: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val hash = digest.digest(bytes)
        return hash.joinToString("") { "%02x".format(it) }.substring(0, 16)
    }
}
