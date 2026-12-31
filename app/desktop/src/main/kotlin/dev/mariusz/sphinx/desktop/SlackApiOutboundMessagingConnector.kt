package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.CapabilityAwareMessagingConnector
import dev.mariusz.sphinx.domain.AttachmentMetadata
import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReadState
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.MessageMutationState
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversation
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversationKind
import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryClient
import dev.mariusz.sphinx.slackapi.directory.SlackApiResolutionStatus
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.mutations.SlackApiMutationClient
import kotlinx.coroutines.CancellationException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * API-mode write adapter. It deliberately reuses CapabilityAwareMessagingConnector so
 * sends and reactions pass through the same fail-closed allowlist and durable audit path
 * as the Playwright connector. The Web API transport itself never retries MUTATING calls.
 */
internal class SlackApiOutboundMessagingConnector(
    private val workspace: WorkspaceReference,
    private val currentUser: UserReference,
    private val directory: SlackApiDirectoryClient,
    private val mutations: SlackApiMutationClient,
    outboundPolicy: OutboundAuthorizationPolicy,
    auditRecorder: OutboundAuditRecorder,
    denialNotifier: OutboundDenialNotifier,
    sendEnabled: Boolean,
    reactionsEnabled: Boolean,
) : CapabilityAwareMessagingConnector(
    descriptor = ConnectorDescriptor(
        provider = workspace.provider,
        capabilities = ConnectorCapabilities(
            supported = buildSet {
                if (sendEnabled) add(ConnectorCapability.SEND_MESSAGES)
                if (reactionsEnabled) add(ConnectorCapability.MODIFY_EMOJI_REACTIONS)
            },
        ),
    ),
    outboundPolicy = outboundPolicy,
    outboundAuditRecorder = auditRecorder,
    outboundDenialNotifier = denialNotifier,
) {
    override suspend fun send(command: SendMessageCommand): ConnectorResult<SentMessage> {
        return try {
            require(command.destination.workspace == workspace) { "SLACK_API_WRITE_WORKSPACE_MISMATCH" }
        require(command.body.isNotBlank()) { "SLACK_API_MESSAGE_BODY_EMPTY" }
        require(command.requestId.isNotBlank()) { "SLACK_API_REQUEST_ID_EMPTY" }

        val root = command.thread?.rootMessage
        val conversation = if (root == null) {
            resolveTopLevelDestination(command.destination)
        } else {
            require(root.conversation.workspace == workspace) { "SLACK_API_THREAD_WORKSPACE_MISMATCH" }
            require(root.id.value.matches(SLACK_TIMESTAMP)) { "SLACK_API_THREAD_ROOT_TIMESTAMP_INVALID" }
            val resolved = loadConversation(root.conversation.id.value, root.conversation.kind.toApiKind())
            require(resolved.toDomainConversation().kind == root.conversation.kind) {
                "SLACK_API_THREAD_CONVERSATION_KIND_MISMATCH"
            }
            validateDestinationAgainstConversation(command.destination, resolved)
            resolved
        }

        val rootTimestamp = root?.id?.value
        val clientMessageId = UUID.nameUUIDFromBytes(
            "${workspace.id.value}:${command.requestId}".toByteArray(StandardCharsets.UTF_8),
        ).toString()
        val posted = mutations.postMessage(
            channelId = conversation.id,
            text = command.body,
            threadRootTimestamp = rootTimestamp,
            clientMessageId = clientMessageId,
        )
        if (rootTimestamp != null && posted.threadRootTimestamp != rootTimestamp) {
            return failure(
                "SLACK_API_WRITE_OUTCOME_UNKNOWN",
                "Slack accepted a thread write but did not confirm the requested root timestamp. Do not retry automatically.",
                retryable = false,
            )
        }

        val conversationReference = conversation.toDomainConversation()
        val author = posted.userId
            ?.takeIf { it.matches(SLACK_USER_ID) }
            ?.let { UserReference(workspace, UserId(it)) }
            ?: currentUser
        val reference = MessageReference(
            conversation = conversationReference,
            id = MessageId(posted.messageTimestamp),
            threadRootMessageId = rootTimestamp?.let(::MessageId),
        )
        ConnectorResult.Success(
            SentMessage(
                NormalizedMessage(
                    reference = reference,
                    author = author,
                    sentAt = parseSlackTimestamp(posted.messageTimestamp),
                    body = posted.text.ifBlank { command.body },
                    thread = command.thread,
                    permalink = null,
                    attachments = emptyList<AttachmentMetadata>(),
                    readState = MessageReadState.UNKNOWN,
                    mutation = MessageMutationState(),
                    collectedAt = Instant.now(),
                ),
            ),
        )
        } catch (error: CancellationException) {
            throw error
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError(writeOperation = true))
        } catch (error: IllegalArgumentException) {
            failure(
                code = error.message?.takeIf { it.matches(SAFE_CODE) } ?: "SLACK_API_INVALID_WRITE_TARGET",
                detail = "The Slack message target or payload could not be validated. No message was sent.",
                retryable = false,
            )
        } catch (error: Exception) {
            failure(
                "SLACK_API_WRITE_OUTCOME_UNKNOWN",
                "The Slack message write could not be confirmed. Do not retry automatically with a new request ID.",
                retryable = false,
            )
        }
    }

    override suspend fun resolveProviderReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? = resolveReactionDestination(command)

    override suspend fun providerModifyReaction(
        command: EmojiReactionCommand,
        authorizationDestination: MessagingDestination?,
    ): ConnectorResult<EmojiReactionResult> {
        return try {
            val reference = command.message
        require(reference.conversation.workspace == workspace) { "SLACK_API_REACTION_WORKSPACE_MISMATCH" }
        require(reference.id.value.matches(SLACK_TIMESTAMP)) { "SLACK_API_REACTION_MESSAGE_TIMESTAMP_INVALID" }
        reference.threadRootMessageId?.let {
            require(it.value.matches(SLACK_TIMESTAMP)) { "SLACK_API_REACTION_THREAD_ROOT_INVALID" }
        }

        val currentDestination = resolveReactionDestination(command)
            ?: return failure(
                "SLACK_API_REACTION_TARGET_NOT_CONFIRMED",
                "Slack did not return exact conversation identity for this reaction target.",
                retryable = false,
            )
        if (authorizationDestination != null && !sameAuthorizationIdentity(authorizationDestination, currentDestination)) {
            return failure(
                "SLACK_API_REACTION_TARGET_CHANGED",
                "The conversation identity changed during reaction authorization. No reaction was applied.",
                retryable = false,
            )
        }

        val result = when (command.action) {
            EmojiReactionAction.ADD -> mutations.addReaction(
                reference.conversation.id.value,
                reference.id.value,
                command.emoji,
            )
            EmojiReactionAction.REMOVE -> mutations.removeReaction(
                reference.conversation.id.value,
                reference.id.value,
                command.emoji,
            )
        }
        ConnectorResult.Success(
            EmojiReactionResult(
                message = reference,
                emoji = result.emojiName,
                action = command.action,
                changed = true,
                postActionState = if (result.added) "added" else "removed",
            ),
        )
        } catch (error: CancellationException) {
            throw error
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError(writeOperation = true))
        } catch (error: IllegalArgumentException) {
            failure(
                code = error.message?.takeIf { it.matches(SAFE_CODE) } ?: "SLACK_API_INVALID_REACTION_TARGET",
                detail = "The Slack reaction target or emoji could not be validated. No reaction was applied.",
                retryable = false,
            )
        } catch (error: Exception) {
            failure(
                "SLACK_API_REACTION_OUTCOME_UNKNOWN",
                "The Slack reaction outcome could not be confirmed. Do not retry automatically.",
                retryable = false,
            )
        }
    }

    private fun resolveTopLevelDestination(destination: MessagingDestination): SlackApiConversation =
        when (destination) {
            is MessagingDestination.User -> {
                val resolvedUser = resolveUser(destination.userId.value)
                require(destination.username == null ||
                    destination.username.equals(resolvedUser.username, ignoreCase = true)
                ) { "SLACK_API_USER_IDENTITY_CHANGED" }
                val dm = directory.openDirectConversation(
                    userIds = listOf(destination.userId.value),
                    preventCreation = false,
                )
                require(dm.kind == SlackApiConversationKind.DIRECT_MESSAGE && dm.userId == destination.userId.value) {
                    "SLACK_API_DM_PEER_MISMATCH"
                }
                dm
            }
            is MessagingDestination.Channel -> {
                val channel = loadConversation(destination.conversationId.value, SlackApiConversationKind.CHANNEL)
                validateDestinationAgainstConversation(destination, channel)
                channel
            }
            is MessagingDestination.GroupDirectMessage -> {
                val group = loadConversation(
                    destination.conversationId.value,
                    SlackApiConversationKind.GROUP_DIRECT_MESSAGE,
                )
                validateDestinationAgainstConversation(destination, group)
                group
            }
        }

    private fun validateDestinationAgainstConversation(
        destination: MessagingDestination,
        conversation: SlackApiConversation,
    ) {
        require(destination.workspace == workspace) { "SLACK_API_WRITE_WORKSPACE_MISMATCH" }
        when (destination) {
            is MessagingDestination.User -> {
                require(conversation.kind == SlackApiConversationKind.DIRECT_MESSAGE &&
                    conversation.userId == destination.userId.value
                ) { "SLACK_API_DM_PEER_MISMATCH" }
                val user = resolveUser(destination.userId.value)
                require(destination.username == null ||
                    destination.username.equals(user.username, ignoreCase = true)
                ) { "SLACK_API_USER_IDENTITY_CHANGED" }
            }
            is MessagingDestination.Channel -> {
                require(conversation.kind == SlackApiConversationKind.CHANNEL &&
                    conversation.id == destination.conversationId.value
                ) { "SLACK_API_CHANNEL_ID_MISMATCH" }
                require(!conversation.isArchived && conversation.isMember == true) {
                    "SLACK_API_CHANNEL_NOT_JOINED_OR_ARCHIVED"
                }
                val requestedName = destination.channelName?.trim()?.removePrefix("#")?.trim()
                val actualName = conversation.name?.trim()?.removePrefix("#")?.trim()
                require(requestedName == null || requestedName.equals(actualName, ignoreCase = true)) {
                    "SLACK_API_CHANNEL_NAME_CHANGED"
                }
            }
            is MessagingDestination.GroupDirectMessage -> {
                require(conversation.kind == SlackApiConversationKind.GROUP_DIRECT_MESSAGE &&
                    conversation.id == destination.conversationId.value
                ) { "SLACK_API_GROUP_DM_ID_MISMATCH" }
                require(!conversation.isArchived && conversation.isMember == true) {
                    "SLACK_API_GROUP_DM_NOT_AVAILABLE"
                }
                val expectedMembers = destination.participants?.map { it.id.value }?.toSet()
                if (expectedMembers != null) {
                    val actualMembers = completeParticipantIds(conversation)
                        ?: throw IllegalArgumentException("SLACK_API_GROUP_DM_PARTICIPANTS_INCOMPLETE")
                    require(expectedMembers == actualMembers) { "SLACK_API_GROUP_DM_PARTICIPANTS_CHANGED" }
                }
            }
        }
    }

    private fun resolveReactionDestination(command: EmojiReactionCommand): MessagingDestination? {
        val conversation = command.message.conversation
        if (conversation.workspace != workspace) return null
        val kind = conversation.kind.toApiKind()
        val resolved = loadConversationOrNull(conversation.id.value, kind) ?: return null
        if (resolved.toDomainConversation().kind != conversation.kind) return null
        return when (kind) {
            SlackApiConversationKind.DIRECT_MESSAGE -> {
                val peerId = resolved.userId?.takeIf { it.matches(SLACK_USER_ID) } ?: return null
                val user = resolveUserOrNull(peerId) ?: return null
                MessagingDestination.User(
                    workspace = workspace,
                    userId = UserId(peerId),
                    displayName = user.displayName ?: user.realName,
                    username = user.username,
                )
            }
            SlackApiConversationKind.CHANNEL -> {
                if (resolved.isArchived || resolved.isMember != true) return null
                MessagingDestination.Channel(
                    workspace = workspace,
                    conversationId = ConversationId(resolved.id),
                    displayName = resolved.name,
                    channelName = resolved.name,
                )
            }
            SlackApiConversationKind.GROUP_DIRECT_MESSAGE -> {
                if (resolved.isArchived || resolved.isMember != true) return null
                MessagingDestination.GroupDirectMessage(
                    workspace = workspace,
                    conversationId = ConversationId(resolved.id),
                    displayName = resolved.name,
                    participants = completeParticipantIds(resolved)?.map { UserReference(workspace, UserId(it)) },
                )
            }
        }
    }

    private fun resolveUser(userId: String) =
        resolveUserOrNull(userId) ?: throw IllegalArgumentException("SLACK_API_USER_NOT_FOUND")

    private fun resolveUserOrNull(userId: String) = directory.searchUsers(userId, limit = 1, refresh = true)
        .takeIf { it.isComplete && it.status == SlackApiResolutionStatus.UNIQUE }
        ?.matches?.singleOrNull()?.user
        ?.takeIf { it.id == userId }

    private fun loadConversation(
        id: String,
        kind: SlackApiConversationKind,
    ): SlackApiConversation =
        loadConversationOrNull(id, kind) ?: throw IllegalArgumentException("SLACK_API_CONVERSATION_NOT_FOUND")

    private fun loadConversationOrNull(
        id: String,
        kind: SlackApiConversationKind,
    ): SlackApiConversation? {
        val page = directory.listConversations(refresh = true, kinds = setOf(kind))
        require(page.isComplete) { "SLACK_API_DIRECTORY_INCOMPLETE" }
        return page.items.singleOrNull { it.id == id }
    }

    private fun completeParticipantIds(conversation: SlackApiConversation): Set<String>? {
        val members = conversation.memberIds ?: return null
        if (conversation.memberCount == null || conversation.memberCount != members.size || members.size < 2) return null
        return members.toSet()
    }

    private fun SlackApiConversation.toDomainConversation(): ScopedConversationReference =
        ScopedConversationReference(
            workspace = workspace,
            id = ConversationId(id),
            kind = when (kind) {
                SlackApiConversationKind.CHANNEL -> if (isPrivate == true) {
                    ConversationKind.PRIVATE_CHANNEL
                } else {
                    ConversationKind.PUBLIC_CHANNEL
                }
                SlackApiConversationKind.DIRECT_MESSAGE -> ConversationKind.DIRECT_MESSAGE
                SlackApiConversationKind.GROUP_DIRECT_MESSAGE -> ConversationKind.GROUP_DIRECT_MESSAGE
            },
            displayName = name,
            participants = if (kind == SlackApiConversationKind.GROUP_DIRECT_MESSAGE) {
                completeParticipantIds(this)?.map { UserReference(workspace, UserId(it)) }
            } else {
                null
            },
        )

    private fun SlackApiConversationKind.toDomainKind(): ConversationKind = when (this) {
        SlackApiConversationKind.CHANNEL -> ConversationKind.PUBLIC_CHANNEL
        SlackApiConversationKind.DIRECT_MESSAGE -> ConversationKind.DIRECT_MESSAGE
        SlackApiConversationKind.GROUP_DIRECT_MESSAGE -> ConversationKind.GROUP_DIRECT_MESSAGE
    }

    private fun ConversationKind.toApiKind(): SlackApiConversationKind = when (this) {
        ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL -> SlackApiConversationKind.CHANNEL
        ConversationKind.DIRECT_MESSAGE -> SlackApiConversationKind.DIRECT_MESSAGE
        ConversationKind.GROUP_DIRECT_MESSAGE -> SlackApiConversationKind.GROUP_DIRECT_MESSAGE
    }

    private fun sameAuthorizationIdentity(
        first: MessagingDestination,
        second: MessagingDestination,
    ): Boolean = when {
        first.workspace != second.workspace -> false
        first is MessagingDestination.User && second is MessagingDestination.User ->
            first.userId == second.userId && first.username.equals(second.username, ignoreCase = true)
        first is MessagingDestination.Channel && second is MessagingDestination.Channel ->
            first.conversationId == second.conversationId &&
                first.channelName.equals(second.channelName, ignoreCase = true)
        first is MessagingDestination.GroupDirectMessage && second is MessagingDestination.GroupDirectMessage ->
            sameGroupAuthorizationIdentity(first, second)
        else -> false
    }

    private fun sameGroupAuthorizationIdentity(
        first: MessagingDestination.GroupDirectMessage,
        second: MessagingDestination.GroupDirectMessage,
    ): Boolean {
        val expectedParticipants = first.participants
        val currentParticipants = second.participants
        return first.conversationId == second.conversationId &&
            (expectedParticipants == null ||
                expectedParticipants.map { it.id }.toSet() == currentParticipants?.map { it.id }?.toSet())
    }

    private fun SlackApiException.toConnectorError(writeOperation: Boolean): ConnectorError = when (code) {
        SlackApiErrorCode.AUTHENTICATION_REQUIRED,
        SlackApiErrorCode.AUTHENTICATION_FAILED ->
            ConnectorError.AuthenticationRequired("Slack API authentication is required. Run 'sphinx api login'.")
        SlackApiErrorCode.MISSING_SCOPE -> ConnectorError.Failed(
            "SLACK_MISSING_SCOPE",
            "The selected Slack OAuth account is missing the scope required for this write operation. Run 'sphinx api login' after updating Slack app scopes.",
            false,
        )
        SlackApiErrorCode.RATE_LIMITED ->
            ConnectorError.ProviderUnavailable("Slack rate-limited the write operation. No automatic retry was performed.", true)
        SlackApiErrorCode.NETWORK_ERROR,
        SlackApiErrorCode.TIMEOUT,
        SlackApiErrorCode.REQUEST_INTERRUPTED -> ConnectorError.Failed(
            if (writeOperation) "SLACK_API_WRITE_OUTCOME_UNKNOWN" else "SLACK_API_REQUEST_FAILED",
            "The Slack write response could not be confirmed. Do not retry automatically.",
            false,
        )
        else -> ConnectorError.Failed(
            "SLACK_API_${code.name}",
            message ?: "Slack Web API operation failed.",
            false,
        )
    }

    private fun parseSlackTimestamp(value: String): Instant {
        require(value.matches(SLACK_TIMESTAMP)) { "SLACK_API_INVALID_MESSAGE_TIMESTAMP" }
        val seconds = value.substringBefore('.').toLong()
        val nanos = value.substringAfter('.').padEnd(9, '0').take(9).toLong()
        return Instant.ofEpochSecond(seconds, nanos)
    }

    private fun failure(
        code: String,
        detail: String,
        retryable: Boolean,
    ): ConnectorResult.Failure =
        ConnectorResult.Failure(ConnectorError.Failed(code = code, detail = detail, retryable = retryable))

    private companion object {
        val SLACK_TIMESTAMP = Regex("^\\d{10}\\.\\d{6}$")
        val SLACK_USER_ID = Regex("^[UW][A-Z0-9]{4,30}$")
        val SAFE_CODE = Regex("^[A-Z0-9_]{1,100}$")
    }
}
