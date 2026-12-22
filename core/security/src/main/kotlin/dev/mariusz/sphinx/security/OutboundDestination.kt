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
 * Only stable provider/workspace/destination identifiers participate. Display
 * names never authorize a send, so they are deliberately excluded from this
 * type.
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
        // provider and ids are non-empty; kind is user|channel|group-dm.
        internal const val CANONICAL_ADDRESS_PATTERN =
            "^[a-z0-9-]+://[^/]+/(user|channel)/[^/]+$"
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

        fun parse(value: String): OutboundAddress = OutboundAddress(value)
    }
}

/**
 * Resolve a [MessagingDestination] to its canonical [OutboundAddress].
 *
 * Display names are intentionally ignored; only the stable workspace-scoped IDs
 * used by the provider are part of the authorization decision.
 */
/** Resolve using the destination's own provider ID (the usual case). */
fun MessagingDestination.toOutboundAddress(): OutboundAddress =
    toOutboundAddress(provider = workspace.provider.id.value)

fun MessagingDestination.toOutboundAddress(provider: String): OutboundAddress =
    OutboundAddress.of(
        provider = provider,
        workspace = workspace,
        kind = when (this) {
            is MessagingDestination.User -> DestinationKind.USER
            is MessagingDestination.Channel -> DestinationKind.CHANNEL
            is MessagingDestination.GroupDirectMessage -> DestinationKind.GROUP_DIRECT_MESSAGE
        },
        destinationId = when (this) {
            is MessagingDestination.User -> userId.value
            is MessagingDestination.Channel -> conversationId.value
            is MessagingDestination.GroupDirectMessage -> conversationId.value
        },
    )

/**
 * Resolve a [ScopedConversationReference] to its canonical [OutboundAddress].
 *
 * Used for emoji reactions which are scoped to a conversation rather than
 * a destination kind. Maps conversation kinds to destination kinds:
 * DIRECT_MESSAGE, GROUP_DIRECT_MESSAGE -> user; PUBLIC_CHANNEL, PRIVATE_CHANNEL -> channel.
 */
fun ScopedConversationReference.toOutboundAddress(): OutboundAddress =
    toOutboundAddress(provider = workspace.provider.id.value)

fun ScopedConversationReference.toOutboundAddress(provider: String): OutboundAddress =
    OutboundAddress.of(
        provider = provider,
        workspace = workspace,
        kind = when (kind) {
            ConversationKind.DIRECT_MESSAGE -> DestinationKind.USER
            ConversationKind.GROUP_DIRECT_MESSAGE -> DestinationKind.GROUP_DIRECT_MESSAGE
            ConversationKind.PUBLIC_CHANNEL,
            ConversationKind.PRIVATE_CHANNEL -> DestinationKind.CHANNEL
        },
        destinationId = id.value,
    )

private fun DestinationKind.canonicalName(): String = when (this) {
    DestinationKind.USER -> "user"
    DestinationKind.CHANNEL -> "channel"
    DestinationKind.GROUP_DIRECT_MESSAGE -> "group-dm"
}
