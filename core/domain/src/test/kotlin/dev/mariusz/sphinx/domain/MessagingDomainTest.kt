package dev.mariusz.sphinx.domain

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagingDomainTest {
    @Test
    fun normalizedMessageKeepsProviderAndWorkspaceIdentityOpaque() {
        val slack = message(providerId = "slack", workspaceId = "T123", conversationId = "C456", userId = "U789")
        val secondProvider = message(providerId = "future-provider", workspaceId = "tenant-1", conversationId = "room-2", userId = "member-3")

        assertEquals("slack", slack.reference.conversation.workspace.provider.id.value)
        assertEquals("T123", slack.reference.conversation.workspace.id.value)
        assertEquals("C456", slack.reference.conversation.id.value)
        assertEquals("U789", slack.author.id.value)

        assertEquals("future-provider", secondProvider.reference.conversation.workspace.provider.id.value)
        assertEquals("tenant-1", secondProvider.reference.conversation.workspace.id.value)
        assertEquals("room-2", secondProvider.reference.conversation.id.value)
        assertEquals("member-3", secondProvider.author.id.value)
        assertEquals("hello", secondProvider.body)
    }

    @Test
    fun groupConversationParticipantSetRequiresUniqueWorkspaceScopedUsers() {
        val workspaceRef = workspace("slack", "T123")
        val participants = listOf(
            UserReference(workspaceRef, UserId("U001")),
            UserReference(workspaceRef, UserId("U002")),
            UserReference(workspaceRef, UserId("U003")),
        )
        val conversation = ScopedConversationReference(
            workspace = workspaceRef,
            id = ConversationId("G456"),
            kind = ConversationKind.GROUP_DIRECT_MESSAGE,
            participants = participants,
        )

        assertEquals(participants, conversation.participants)
        assertTrue(conversation.participants!!.all { it.workspace.id == workspaceRef.id })
    }

    @Test
    fun groupConversationParticipantSetRejectsDuplicateAndForeignWorkspaceUsers() {
        val workspaceRef = workspace("slack", "T123")
        val duplicateId = listOf(
            UserReference(workspaceRef, UserId("U001"), displayName = "First"),
            UserReference(workspaceRef, UserId("U001"), displayName = "Second"),
        )
        val foreignWorkspace = workspace("slack", "T999")

        kotlin.runCatching {
            ScopedConversationReference(
                workspace = workspaceRef,
                id = ConversationId("G456"),
                kind = ConversationKind.GROUP_DIRECT_MESSAGE,
                participants = duplicateId,
            )
        }.onSuccess { error("Duplicate participant IDs must be rejected") }

        kotlin.runCatching {
            ScopedConversationReference(
                workspace = workspaceRef,
                id = ConversationId("G456"),
                kind = ConversationKind.GROUP_DIRECT_MESSAGE,
                participants = listOf(
                    UserReference(workspaceRef, UserId("U001")),
                    UserReference(foreignWorkspace, UserId("U002")),
                ),
            )
        }.onSuccess { error("Foreign-workspace participants must be rejected") }
    }

    @Test
    fun participantSetCannotBeAttachedToNonGroupConversation() {
        val workspaceRef = workspace("slack", "T123")
        kotlin.runCatching {
            ScopedConversationReference(
                workspace = workspaceRef,
                id = ConversationId("C456"),
                kind = ConversationKind.PUBLIC_CHANNEL,
                participants = listOf(
                    UserReference(workspaceRef, UserId("U001")),
                    UserReference(workspaceRef, UserId("U002")),
                ),
            )
        }.onSuccess { error("Participant sets are only valid for group direct messages") }
    }

    @Test
    fun messageCarriesThreadMentionsAttachmentsReadStateAndMutations() {
        val workspace = workspace("slack", "T123")
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C456"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        val root = MessageReference(conversation, MessageId("1710000000.000001"))
        val author = UserReference(workspace, UserId("U789"), displayName = "Sender")
        val editedAt = Instant.parse("2026-11-16T10:01:00Z")
        val deletedAt = Instant.parse("2026-11-16T10:02:00Z")
        val message = NormalizedMessage(
            reference = MessageReference(conversation, MessageId("1710000000.000002")),
            author = author,
            sentAt = Instant.parse("2026-11-16T10:00:00Z"),
            body = "hello",
            thread = ThreadReference(root),
            mentions = listOf(MentionTarget(MentionKind.USER, user = author)),
            attachments = listOf(AttachmentMetadata(fileName = "brief.pdf", mediaType = "application/pdf", sizeBytes = 12)),
            readState = MessageReadState.UNREAD,
            mutation = MessageMutationState(editedAt = editedAt, deletedAt = deletedAt),
        )

        assertEquals(root, message.thread?.rootMessage)
        assertEquals(author, message.mentions.single().user)
        assertEquals("brief.pdf", message.attachments.single().fileName)
        assertEquals(MessageReadState.UNREAD, message.readState)
        assertTrue(message.mutation.isEdited)
        assertTrue(message.mutation.isDeleted)
    }

    @Test
    fun mutationAndReadStateDefaultsAreConservative() {
        val state = MessageMutationState()
        val message = message("future-provider", "tenant-1", "room-2", "member-3")
        assertFalse(state.isEdited)
        assertFalse(state.isDeleted)
        assertEquals(MessageReadState.UNKNOWN, message.readState)
    }

    @Test
    fun threadContextDefaultsToUnknownUntilCompleteEvidenceIsProvided() {
        val unknownEmpty = ThreadContext(emptyList())
        val partial = ThreadContext(
            replies = listOf(
                ThreadMessageContext(
                    messageId = MessageId("reply-1"),
                    author = null,
                    sentAt = null,
                    body = "visible reply",
                ),
            ),
            completeness = ThreadContextCompleteness.PARTIAL,
            nextCursor = "opaque-next-page",
        )
        val completeEmpty = ThreadContext(
            replies = emptyList(),
            completeness = ThreadContextCompleteness.COMPLETE,
        )

        assertEquals(ThreadContextCompleteness.UNKNOWN, unknownEmpty.completeness)
        assertEquals(emptyList(), unknownEmpty.replies)
        assertEquals(ThreadContextCompleteness.PARTIAL, partial.completeness)
        assertEquals("opaque-next-page", partial.nextCursor)
        assertEquals(ThreadContextCompleteness.COMPLETE, completeEmpty.completeness)
        assertEquals(emptyList(), completeEmpty.replies)
    }

    @Test
    fun threadContextRejectsContinuationCursorUnlessContextIsPartial() {
        val error = kotlin.runCatching {
            ThreadContext(
                replies = emptyList(),
                completeness = ThreadContextCompleteness.UNKNOWN,
                nextCursor = "opaque-next-page",
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
    }

    private fun message(
        providerId: String,
        workspaceId: String,
        conversationId: String,
        userId: String,
    ): NormalizedMessage {
        val workspace = workspace(providerId, workspaceId)
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId(conversationId),
            kind = ConversationKind.DIRECT_MESSAGE,
        )
        return NormalizedMessage(
            reference = MessageReference(conversation, MessageId("message-1")),
            author = UserReference(workspace, UserId(userId)),
            sentAt = Instant.parse("2026-11-16T10:00:00Z"),
            body = "hello",
        )
    }

    private fun workspace(providerId: String, workspaceId: String) = WorkspaceReference(
        provider = ProviderReference(ProviderId(providerId)),
        id = WorkspaceId(workspaceId),
    )
}
