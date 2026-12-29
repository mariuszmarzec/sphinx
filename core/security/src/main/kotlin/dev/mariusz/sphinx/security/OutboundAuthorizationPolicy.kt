package dev.mariusz.sphinx.security

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.SendMessageCommand
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Outcome of an outbound authorization decision.
 */
sealed interface OutboundDecision {
    val canonicalAddress: String
    val policyVersion: Long

    data class Allowed(
        override val canonicalAddress: String,
        override val policyVersion: Long,
        val matchedRuleIndex: Int? = null,
    ) : OutboundDecision

    data class Denied(
        override val canonicalAddress: String,
        override val policyVersion: Long,
        val reason: DenialReason,
    ) : OutboundDecision
}

/**
 * Reason for outbound denial. These codes are stable and free of secrets.
 */
enum class DenialReason(val code: String) {
    POLICY_INVALID("POLICY_INVALID"),                // invalid regex / config at load/reload
    NO_RULES_CONFIGURED("NO_RULES_CONFIGURED"),     // missing or empty allowlist
    NO_MATCH("NO_MATCH"),                           // no rule fully matched the destination
    TARGET_IDENTITY_CHANGED("TARGET_IDENTITY_CHANGED"), // provider identity changed during authorization
}

enum class SlackNameDestinationKind {
    USER,
    CHANNEL,
    GROUP_DIRECT_MESSAGE,
}

/**
 * A Slack name selector scoped to one workspace and destination kind.
 * USER selectors match a provider-resolved username or display name.
 * CHANNEL selectors match a provider-resolved channel name or display name.
 * GROUP_DIRECT_MESSAGE selectors match only the exact conversation display name;
 * group members are never treated as the destination identity.
 */
data class SlackNameAllowlistRule(
    val workspaceId: String,
    val destinationKind: SlackNameDestinationKind,
    val regex: String,
) {
    init {
        require(workspaceId.matches(Regex("^T[A-Z0-9]{6,30}$"))) {
            "Slack name allowlist workspaceId must be a canonical Slack workspace ID"
        }
        require(regex.isNotBlank()) { "Slack name allowlist regex must not be blank" }
    }
}

/**
 * Configuration for the outbound allowlist.
 *
 * Legacy rules match canonical opaque-ID addresses. Slack name rules are
 * additional typed selectors that still authorize the resolved canonical ID.
 * Both lists empty means "deny all" — this is the secure default.
 */
data class OutboundAllowlistConfig(
    val rules: List<String> = emptyList(),
    val slackNameRules: List<SlackNameAllowlistRule> = emptyList(),
) {
    init {
        require(rules.all { it.isNotBlank() }) {
            "Allowlist rules must not be blank; remove empty entries or supply a valid regex"
        }
    }

    companion object {
        fun missing() = OutboundAllowlistConfig(emptyList(), emptyList())
    }
}

/**
 * Result of a policy reload attempt.
 */
sealed interface ReloadResult {
    val version: Long

    data class Applied(
        override val version: Long,
        val ruleCount: Int,
    ) : ReloadResult

    data class Rejected(
        override val version: Long,
        val reason: String,
        val invalidRuleIndex: Int?,
    ) : ReloadResult
}

/**
 * Shared outbound authorization policy.
 *
 * - Evaluates canonical destination against RE2/J full-match allowlist rules.
 * - Fail-closed: invalid config → deny-all with actionable diagnostic.
 * - Atomic reload: callers always see a complete, consistent policy (either the
 *   previous valid snapshot or the new valid one), never a partially loaded mix.
 * - ReDoS-safe: RE2/J guarantees linear-time matching.
 *
 * Usage:
 * ```kotlin
 * val policy = OutboundAuthorizationPolicy(initialRules)
 * val decision = policy.evaluate(command.destination)
 * when (decision) {
 *     is OutboundDecision.Allowed -> { /* proceed */ }
 *     is OutboundDecision.Denied -> { /* reject, record audit */ }
 * }
 * policy.reload(newRules) // atomic, fail-closed
 * ```
 */
class OutboundAuthorizationPolicy(
    initialConfig: OutboundAllowlistConfig = OutboundAllowlistConfig.missing(),
    private val clock: Clock = Clock.systemUTC(),
) {
    // Policy version increments on every state change (valid or invalid).
    private val versionCounter = AtomicLong(0)
    private val state = AtomicReference<PolicyState>(buildInitialState(initialConfig))

    // ------------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------------

    /** Current policy version (monotonically increasing). */
    fun currentVersion(): Long = state.get().version

    /** True only when the current snapshot is valid and contains at least one usable rule. */
    fun hasValidConfiguredRules(): Boolean =
        (state.get() as? PolicyState.Valid)?.let { it.rules.isNotEmpty() || it.slackNameRules.isNotEmpty() } == true

    /**
     * Evaluate a destination against the current policy snapshot.
     *
     * This is the single shared authorization gate. It uses RE2/J full-match
     * on the canonical address and is ReDoS-safe.
     */
    fun evaluate(destination: MessagingDestination): OutboundDecision =
        evaluate(destination.toOutboundAddress(), destination)

    /**
     * Evaluate a complete send command against the current policy snapshot.
     *
     * The destination is resolved to its canonical address; the body is not
     * part of the authorization decision but is validated so that a blank
     * body cannot be authorized for send.
     */
    fun evaluate(command: SendMessageCommand): OutboundDecision {
        require(command.body.isNotBlank()) { "SendMessageCommand body must not be blank" }
        return evaluate(command.destination)
    }

    /**
     * True when an allow decision depends on a Slack name rule rather than a
     * canonical-ID rule. Callers use this to require live UI name confirmation.
     */
    fun requiresSlackNameRevalidation(destination: MessagingDestination): Boolean {
        val snapshot = state.get() as? PolicyState.Valid ?: return false
        val address = destination.toOutboundAddress().value
        if (snapshot.rules.any { it.pattern.matcher(address).matches() }) return false
        return slackNameMatchIndex(destination, snapshot) >= 0
    }

    private fun slackNameMatchIndex(
        destination: MessagingDestination,
        snapshot: PolicyState.Valid,
    ): Int {
        val names = when (destination) {
            is MessagingDestination.User -> listOfNotNull(destination.username, destination.displayName)
            is MessagingDestination.Channel -> listOfNotNull(destination.channelName, destination.displayName)
            // A group conversation is its own destination. Never authorize it using a member's name.
            is MessagingDestination.GroupDirectMessage -> listOfNotNull(destination.displayName)
        }.map(String::trim).filter(String::isNotEmpty).distinct()
        if (names.isEmpty() || destination.workspace.provider.id.value != "slack") return -1
        val kind = when (destination) {
            is MessagingDestination.User -> SlackNameDestinationKind.USER
            is MessagingDestination.Channel -> SlackNameDestinationKind.CHANNEL
            is MessagingDestination.GroupDirectMessage -> SlackNameDestinationKind.GROUP_DIRECT_MESSAGE
        }
        val workspaceId = destination.workspace.id.value
        return snapshot.slackNameRules.indexOfFirst { rule ->
            rule.workspaceId == workspaceId &&
                rule.destinationKind == kind &&
                names.any { name -> rule.pattern.matcher(name).matches() }
        }
    }

    /**
     * Whether a reaction must resolve provider identity before policy evaluation.
     *
     * A Slack 1:1 DM send is authorized against the peer's canonical user ID (U…),
     * while a reaction target is represented by its conversation ID (D…). Resolve
     * the exact peer for every configured DM policy so reactions use the same
     * canonical destination as message sends. Channels already share the same C…
     * identity and require a lookup only when a configured name rule may authorize
     * an otherwise unmatched destination. Group DMs may resolve their exact conversation
     * display name; their participant names never become individual-user identities.
     */
    fun requiresReactionAuthorizationDestinationResolution(command: EmojiReactionCommand): Boolean {
        val conversation = command.message.conversation
        if (conversation.workspace.provider.id.value != "slack") return false
        val snapshot = state.get() as? PolicyState.Valid ?: return false
        if (snapshot.rules.isEmpty() && snapshot.slackNameRules.isEmpty()) return false

        return when (conversation.kind) {
            dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE -> true
            dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL,
            dev.mariusz.sphinx.domain.ConversationKind.PRIVATE_CHANNEL,
            dev.mariusz.sphinx.domain.ConversationKind.GROUP_DIRECT_MESSAGE -> requiresSlackNameResolution(command)
        }
    }

    /**
     * Whether an exact active Slack channel name must be resolved before evaluating
     * a reaction. Canonical-ID allows and deny-all/invalid policies need no lookup.
     */
    fun requiresSlackNameResolution(command: EmojiReactionCommand): Boolean {
        val canonicalDecision = evaluate(command)
        if (canonicalDecision !is OutboundDecision.Denied ||
            canonicalDecision.reason != DenialReason.NO_MATCH
        ) return false

        val conversation = command.message.conversation
        if (conversation.workspace.provider.id.value != "slack") return false
        val requiredNameKind = when (conversation.kind) {
            dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL,
            dev.mariusz.sphinx.domain.ConversationKind.PRIVATE_CHANNEL -> SlackNameDestinationKind.CHANNEL
            dev.mariusz.sphinx.domain.ConversationKind.GROUP_DIRECT_MESSAGE -> SlackNameDestinationKind.GROUP_DIRECT_MESSAGE
            dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE -> return false
        }

        val snapshot = state.get() as? PolicyState.Valid ?: return false
        return snapshot.slackNameRules.any { rule ->
            rule.workspaceId == conversation.workspace.id.value &&
                rule.destinationKind == requiredNameKind
        }
    }

    /**
     * Evaluate an emoji reaction command against the current policy snapshot.
     *
     * The destination is resolved from the message reference's conversation;
     * the emoji name is NOT part of the authorization decision.
     */
    fun evaluate(command: EmojiReactionCommand): OutboundDecision =
        evaluate(command, authorizationDestination = null)

    /**
     * Evaluate a reaction using provider-resolved identity from the currently active UI,
     * when available. The metadata is only eligible for a Slack name rule when its typed
     * destination kind and stable IDs agree with the exact reaction conversation. A
     * group DM is deliberately never interpreted as an individual user.
     *
     * The canonical audit/authorization address always remains the conversation ID.
     */
    fun evaluate(
        command: EmojiReactionCommand,
        authorizationDestination: MessagingDestination?,
    ): OutboundDecision {
        require(command.emoji.isNotBlank()) { "EmojiReactionCommand emoji must not be blank" }
        val conversation = command.message.conversation
        val destination = authorizationDestination?.takeIf {
            it.isValidReactionAuthorizationDestination(command)
        }

        // Slack 1:1 DMs are sent to a peer USER destination, not to the D… conversation.
        // Never let an allowlist rule for the D… conversation ID stand in for the
        // actual user destination. Missing or mismatched peer evidence must fail closed.
        if (conversation.workspace.provider.id.value == "slack" &&
            conversation.kind == dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE
        ) {
            val peer = destination as? MessagingDestination.User
                ?: return denyUnresolvedReactionDestination(conversation.toOutboundAddress())
            return evaluate(peer.toOutboundAddress(), peer)
        }

        return evaluate(conversation.toOutboundAddress(), destination)
    }

    private fun denyUnresolvedReactionDestination(canonical: OutboundAddress): OutboundDecision.Denied {
        val snapshot = state.get()
        val reason = when (snapshot) {
            is PolicyState.Invalid -> DenialReason.POLICY_INVALID
            is PolicyState.Valid -> if (snapshot.rules.isEmpty() && snapshot.slackNameRules.isEmpty()) {
                DenialReason.NO_RULES_CONFIGURED
            } else {
                DenialReason.NO_MATCH
            }
        }
        return OutboundDecision.Denied(canonical.value, snapshot.version, reason)
    }

    private fun MessagingDestination.isValidReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): Boolean {
        val conversation = command.message.conversation
        if (workspace != conversation.workspace || workspace.provider.id.value != "slack") return false
        return when (conversation.kind) {
            dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL,
            dev.mariusz.sphinx.domain.ConversationKind.PRIVATE_CHANNEL -> {
                this is MessagingDestination.Channel &&
                    conversationId.value == conversation.id.value &&
                    conversationId.value.matches(Regex("^C[A-Z0-9]{4,30}$")) &&
                    !channelName.isNullOrBlank()
            }
            dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE -> {
                this is MessagingDestination.User &&
                    userId.value.matches(Regex("^U[A-Z0-9]{4,30}$")) &&
                    conversation.id.value.matches(Regex("^D[A-Z0-9]{4,30}$"))
            }
            dev.mariusz.sphinx.domain.ConversationKind.GROUP_DIRECT_MESSAGE ->
                this is MessagingDestination.GroupDirectMessage &&
                    conversationId.value == conversation.id.value &&
                    conversationId.value.matches(Regex("^[CG][A-Z0-9]{4,30}$"))
        }
    }

    private fun evaluate(canonical: OutboundAddress): OutboundDecision =
        evaluate(canonical, destination = null)

    private fun evaluate(
        canonical: OutboundAddress,
        destination: MessagingDestination?,
    ): OutboundDecision {
        val address = canonical.value
        val snapshot = state.get()
        return when (snapshot) {
            is PolicyState.Invalid ->
                OutboundDecision.Denied(address, snapshot.version, DenialReason.POLICY_INVALID)
            is PolicyState.Valid -> {
                if (snapshot.rules.isEmpty() && snapshot.slackNameRules.isEmpty()) {
                    OutboundDecision.Denied(address, snapshot.version, DenialReason.NO_RULES_CONFIGURED)
                } else {
                    val canonicalMatch = snapshot.rules.indexOfFirst { it.pattern.matcher(address).matches() }
                    if (canonicalMatch >= 0) {
                        OutboundDecision.Allowed(address, snapshot.version, canonicalMatch)
                    } else {
                        val nameMatch = destination?.let { slackNameMatchIndex(it, snapshot) } ?: -1
                        if (nameMatch >= 0) {
                            OutboundDecision.Allowed(address, snapshot.version, snapshot.rules.size + nameMatch)
                        } else {
                            OutboundDecision.Denied(address, snapshot.version, DenialReason.NO_MATCH)
                        }
                    }
                }
            }
        }
    }

    /**
     * Atomically reload the policy with new rules.
     *
     * - Validates ALL rules first (fail-closed).
     * - If any rule is invalid, the entire reload is rejected and the policy
     *   transitions to an Invalid (deny-all) state with a diagnostic that
     *   identifies the offending rule index. The previous valid rules are
     *   discarded — no outbound send is allowed until a fully valid config is
     *   reloaded (REQ-SEC-002 "No outbound send until corrected config is
     *   atomically reloaded").
     * - If all rules are valid, the new snapshot is swapped in atomically.
     * - Callers always see either the previous valid policy or the new valid
     *   policy; never a partially loaded or mixed ruleset.
     *
     * @return ReloadResult.Applied(version, ruleCount) on success,
     *         ReloadResult.Rejected(version, reason, invalidRuleIndex) on failure.
     */
    @Synchronized
    fun reload(config: OutboundAllowlistConfig): ReloadResult {
        val newVersion = versionCounter.incrementAndGet()
        val candidate = compileRules(config, newVersion)
        state.set(candidate)
        return when (candidate) {
            is PolicyState.Valid -> ReloadResult.Applied(
                candidate.version,
                candidate.rules.size + candidate.slackNameRules.size,
            )
            is PolicyState.Invalid -> {
                // Note: on invalid reload we transition to deny-all (Invalid) rather
                // than keeping the previous valid snapshot. This enforces
                // "No outbound send until corrected config is atomically reloaded"
                // (REQ-SEC-002) — while config is broken, no sends are allowed.
                ReloadResult.Rejected(
                    candidate.version,
                    candidate.diagnostic,
                    candidate.invalidRuleIndex,
                )
            }
        }
    }

    // ------------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------------

    private sealed interface PolicyState {
        val version: Long

        data class Valid(
            override val version: Long,
            val rules: List<CompiledRule>,
            val slackNameRules: List<CompiledSlackNameRule>,
        ) : PolicyState

        data class Invalid(
            override val version: Long,
            val diagnostic: String,
            val invalidRuleIndex: Int?,
        ) : PolicyState
    }

    private data class CompiledRule(
        val pattern: Pattern,
        val source: String,
    )

    private data class CompiledSlackNameRule(
        val workspaceId: String,
        val destinationKind: SlackNameDestinationKind,
        val pattern: Pattern,
        val source: String,
    )

    private fun buildInitialState(config: OutboundAllowlistConfig): PolicyState {
        val version = versionCounter.incrementAndGet()
        return compileRules(config, version)
    }

    private fun compileRules(config: OutboundAllowlistConfig, version: Long): PolicyState {
        if (config.rules.isEmpty() && config.slackNameRules.isEmpty()) {
            return PolicyState.Valid(version, emptyList(), emptyList())
        }
        val compiledCanonical = mutableListOf<CompiledRule>()
        for ((index, raw) in config.rules.withIndex()) {
            if (raw.isBlank()) {
                return PolicyState.Invalid(version, "Allowlist rule at index $index is blank", index)
            }
            val pattern = try {
                Pattern.compile(raw)
            } catch (e: PatternSyntaxException) {
                return PolicyState.Invalid(version, "Allowlist rule at index $index is invalid: ${e.message}", index)
            }
            compiledCanonical += CompiledRule(pattern, raw)
        }
        val compiledNames = mutableListOf<CompiledSlackNameRule>()
        for ((nameIndex, rule) in config.slackNameRules.withIndex()) {
            val index = config.rules.size + nameIndex
            if (rule.regex.isBlank()) {
                return PolicyState.Invalid(version, "Slack name allowlist rule at index $index is blank", index)
            }
            val pattern = try {
                Pattern.compile(rule.regex)
            } catch (e: PatternSyntaxException) {
                return PolicyState.Invalid(version, "Slack name allowlist rule at index $index is invalid: ${e.message}", index)
            }
            compiledNames += CompiledSlackNameRule(
                workspaceId = rule.workspaceId,
                destinationKind = rule.destinationKind,
                pattern = pattern,
                source = rule.regex,
            )
        }
        return PolicyState.Valid(version, compiledCanonical, compiledNames)
    }
}

/** Stable non-informational placeholder retained for the legacy SQLite schema. */
const val REDACTED_BODY_DIGEST = "0000000000000000"

/**
 * Audit record for outbound decisions (both allowed and denied).
 *
 * Message bodies are not fingerprinted: even a truncated unkeyed digest and
 * length allow offline guessing of predictable or low-entropy message text.
 * The legacy metadata fields remain for source/schema compatibility, but are
 * always populated with a constant placeholder and zero length.
 */
data class OutboundAuditRecord(
    val occurredAt: Instant,
    val correlationId: String,
    val provider: String,
    val workspaceId: String,
    val destinationKind: String,
    val destinationId: String,
    val operationType: OutboundOperationType,
    val policyVersion: Long,
    val outcome: OutboundOutcome,
    val reason: DenialReason? = null,
    val matchedRuleIndex: Int? = null,
    val bodyDigest: String = REDACTED_BODY_DIGEST,
    val bodyLength: Int = 0,
    /** Provider message associated with the operation; for reactions this is the target message ID. */
    val providerMessageId: String? = null,
    val providerPermalink: String? = null,
    /** Stable safe category only; never a provider exception/detail string. */
    val error: String? = null,
    /** Retryability is retained only when the domain error defines it. */
    val errorRetryable: Boolean? = null,
    /** Trigger/rule that caused this automation (for automated messaging only). */
    val triggerRuleId: String? = null,
    /** Version of the trigger/rule that caused this automation. */
    val triggerRuleVersion: String? = null,
    /** Stable automation-specific denial code; never contains provider text or message content. */
    val automationDenialReason: String? = null,
    /** Exact Slack thread root for a reply operation; never contains message content. */
    val threadRootMessageId: String? = null,
) {
    companion object {
        fun build(
            command: SendMessageCommand,
            decision: OutboundDecision,
            operationType: OutboundOperationType = OutboundOperationType.MANUAL,
            providerMessageId: String? = null,
            providerPermalink: String? = null,
            error: String? = null,
        ): OutboundAuditRecord {
            val canonical = command.destination.toOutboundAddress(provider = command.destination.workspace.provider.id.value)
            val (provider, workspace, kind, id) = parseCanonical(canonical.value)
            return OutboundAuditRecord(
                occurredAt = Instant.now(),
                correlationId = command.requestId,
                provider = provider,
                workspaceId = workspace,
                destinationKind = kind,
                destinationId = id,
                operationType = operationType,
                policyVersion = decision.policyVersion,
                outcome = when (decision) {
                    is OutboundDecision.Allowed -> OutboundOutcome.ALLOWED
                    is OutboundDecision.Denied -> OutboundOutcome.DENIED
                },
                reason = if (decision is OutboundDecision.Denied) decision.reason else null,
                matchedRuleIndex = when (decision) {
                    is OutboundDecision.Allowed -> decision.matchedRuleIndex
                    else -> null
                },
                bodyDigest = REDACTED_BODY_DIGEST,
                bodyLength = 0,
                providerMessageId = providerMessageId,
                providerPermalink = providerPermalink,
                threadRootMessageId = command.thread?.rootMessage?.id?.value,
                error = error,
            )
        }

        fun build(
            command: EmojiReactionCommand,
            decision: OutboundDecision,
            operationType: OutboundOperationType,
            error: String? = null,
        ): OutboundAuditRecord {
            val canonical = command.message.conversation.toOutboundAddress(
                provider = command.message.conversation.workspace.provider.id.value,
            )
            val (provider, workspace, kind, id) = parseCanonical(canonical.value)
            return OutboundAuditRecord(
                occurredAt = Instant.now(),
                correlationId = command.requestId,
                provider = provider,
                workspaceId = workspace,
                destinationKind = kind,
                destinationId = id,
                operationType = operationType,
                policyVersion = decision.policyVersion,
                outcome = when (decision) {
                    is OutboundDecision.Allowed -> OutboundOutcome.ALLOWED
                    is OutboundDecision.Denied -> OutboundOutcome.DENIED
                },
                reason = if (decision is OutboundDecision.Denied) decision.reason else null,
                matchedRuleIndex = when (decision) {
                    is OutboundDecision.Allowed -> decision.matchedRuleIndex
                    else -> null
                },
                bodyDigest = REDACTED_BODY_DIGEST,
                bodyLength = 0,
                providerMessageId = command.message.id.value,
                providerPermalink = null,
                threadRootMessageId = command.threadRootMessageId,
                error = error,
            )
        }

        private fun parseCanonical(addr: String): CanonicalParts {
            // <provider>://<workspace-id>/<kind>/<destination-id>
            val provider = addr.substringBefore("://")
            val afterScheme = addr.substringAfter("://")
            val workspace = afterScheme.substringBefore("/")
            val afterWorkspace = afterScheme.substringAfter("/")
            val kind = afterWorkspace.substringBefore("/")
            val id = afterWorkspace.substringAfter("/")
            return CanonicalParts(provider, workspace, kind, id)
        }

        private data class CanonicalParts(
            val provider: String,
            val workspace: String,
            val kind: String,
            val id: String,
        )
    }
}

/** Type of outbound operation for audit. */
enum class OutboundOperationType {
    MANUAL,
    MANUAL_OPERATOR_APPROVAL,
    AUTOMATIC_MESSAGE,
    AUTOMATIC_REPLY,
    EMOJI_REACTION_ADD,
    EMOJI_REACTION_REMOVE,
}

/** Outcome of an outbound authorization attempt. */
enum class OutboundOutcome {
    ALLOWED,
    DENIED,
    SENT,
    FAILURE,
}

/**
 * Port for recording outbound audit records.
 *
 * Implementations must be durable and ReDoS-safe. The policy records audit
 * immediately after each decision; logging failure must NOT make an
 * unauthorized send proceed (denials stand regardless of audit success).
 */
fun interface OutboundAuditRecorder {
    suspend fun record(record: OutboundAuditRecord)
    companion object {
        val NoOp = OutboundAuditRecorder { }
    }
}

/**
 * Port for operator-visible denial notifications.
 *
 * When an outbound send is denied, this sink is invoked to produce a durable,
 * operator-visible notification (e.g., in the Sphinx Inbox or a local JSONL).
 * Logging failure must not cause an unauthorized send to proceed.
 */
fun interface OutboundDenialNotifier {
    suspend fun notify(record: OutboundAuditRecord)
    companion object {
        val NoOp = OutboundDenialNotifier { }
    }
}

/** A durable, operator-visible notification created for an outbound denial. */
data class OutboundDenialNotification(
    val id: String,
    val record: OutboundAuditRecord,
    val createdAt: Instant,
    val readAt: Instant? = null,
)

/**
 * Durable denial notification store. Implementations also act as the sender's
 * notifier and expose persisted notifications to the operator Inbox UI.
 */
interface OutboundDenialNotificationStore : OutboundDenialNotifier {
    suspend fun listNotifications(unreadOnly: Boolean = true, limit: Int = 50): List<OutboundDenialNotification>
    suspend fun markNotificationRead(id: String): Boolean
}
