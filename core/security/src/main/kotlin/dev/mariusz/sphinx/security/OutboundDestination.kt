package dev.mariusz.sphinx.security

import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceReference

/**
 * Canonical outbound address used by the shared authorization policy.
 *
 * Form: `<provider>://<workspace-id>/<destination-kind>/<destination-id>`
 *
 * Only stable provider/workspace/destination identifiers participate in the
 * canonical address. Optional workspace-scoped Slack name rules may authorize a
 * verified display name separately; that name never replaces the canonical ID.
 */
@JvmInline
value class OutboundAddress(val value: String) {
    init {
        require(value.matches(CANONICAL_ADDRESS_REGEX)) {
            "Canonical outbound address must match $CANONICAL_ADDRESS_PATTERN"
        }
    }

    companion object {
        // <provider>://<workspace-id>/<kind>/<destination-id>
        // provider and ids are non-empty; kind is user|channel|group.
        internal const val CANONICAL_ADDRESS_PATTERN =
            "^[a-z0-9-]+://[^/]+/(user|channel|group)/[^/]+$"
        private val CANONICAL_ADDRESS_REGEX = Regex(CANONICAL_ADDRESS_PATTERN)

        fun of(
            provider: String,
            workspace: WorkspaceReference,
            kind: DestinationKind,
            destinationId: String,
        ): OutboundAddress {
            require(provider.isNotBlank()) { "Provider must not be blank" }
            require(destinationId.isNotBlank()) { "Destination ID must not be blank" }
            return OutboundAddress(
                "${provider.lowercase()}://${workspace.id.value}/${kind.canonicalName()}/${destinationId}",
            )
        }

        /** Canonical identity for a group conversation; never masquerades as a user. */
        fun ofGroupConversation(
            provider: String,
            workspace: WorkspaceReference,
            conversationId: String,
        ): OutboundAddress {
            require(provider.isNotBlank()) { "Provider must not be blank" }
            require(conversationId.isNotBlank()) { "Group conversation ID must not be blank" }
            return OutboundAddress(
                "${provider.lowercase()}://${workspace.id.value}/group/$conversationId",
            )
        }

        fun parse(value: String): OutboundAddress = OutboundAddress(value)
    }
}

/**
 * Resolve a [MessagingDestination] to its canonical [OutboundAddress].
 *
 * Display names are intentionally ignored here. Typed, workspace-scoped name rules
 * are evaluated separately and still produce this same stable canonical address.
 */
/** Resolve using the destination's own provider ID (the usual case). */
fun MessagingDestination.toOutboundAddress(): OutboundAddress =
    toOutboundAddress(provider = workspace.provider.id.value)

fun MessagingDestination.toOutboundAddress(provider: String): OutboundAddress =
    when (this) {
        is MessagingDestination.User -> OutboundAddress.of(
            provider = provider, workspace = workspace,
            kind = DestinationKind.USER, destinationId = userId.value,
        )
        is MessagingDestination.Channel -> OutboundAddress.of(
            provider = provider, workspace = workspace,
            kind = DestinationKind.CHANNEL, destinationId = conversationId.value,
        )
        is MessagingDestination.GroupDirectMessage -> OutboundAddress.of(
            provider = provider,
            workspace = workspace,
            kind = DestinationKind.GROUP_DIRECT_MESSAGE,
            destinationId = conversationId.value,
        )
    }

/**
 * Resolve a [ScopedConversationReference] to its canonical [OutboundAddress].
 *
 * Used for emoji reactions which are scoped to a conversation rather than
 * a destination kind. Maps conversation kinds to destination kinds:
 * DIRECT_MESSAGE -> user; GROUP_DIRECT_MESSAGE -> group; PUBLIC_CHANNEL, PRIVATE_CHANNEL -> channel.
 */
fun ScopedConversationReference.toOutboundAddress(): OutboundAddress =
    toOutboundAddress(provider = workspace.provider.id.value)

fun ScopedConversationReference.toOutboundAddress(provider: String): OutboundAddress =
    when (kind) {
        ConversationKind.GROUP_DIRECT_MESSAGE -> OutboundAddress.ofGroupConversation(
            provider = provider,
            workspace = workspace,
            conversationId = id.value,
        )
        ConversationKind.DIRECT_MESSAGE -> OutboundAddress.of(
            provider = provider,
            workspace = workspace,
            kind = DestinationKind.USER,
            destinationId = id.value,
        )
        ConversationKind.PUBLIC_CHANNEL,
        ConversationKind.PRIVATE_CHANNEL -> OutboundAddress.of(
            provider = provider,
            workspace = workspace,
            kind = DestinationKind.CHANNEL,
            destinationId = id.value,
        )
    }

private fun DestinationKind.canonicalName(): String = when (this) {
    DestinationKind.USER -> "user"
    DestinationKind.CHANNEL -> "channel"
    DestinationKind.GROUP_DIRECT_MESSAGE -> "group"
}
