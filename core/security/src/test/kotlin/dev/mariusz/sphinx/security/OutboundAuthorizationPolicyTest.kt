package dev.mariusz.sphinx.security

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.OptIn
import kotlin.test.ExperimentalKotlinTestApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.measureTimedValue

/**
 * Comprehensive tests for the shared outbound authorization policy (REQ-SEC-001/002).
 *
 * Covers: allow/deny, full match semantics, user/channel/workspace isolation,
 * empty/malformed/mixed rules, atomic reload, ReDoS/pathological input resistance,
 * and audit record redaction.
 */
@ExperimentalTime
@OptIn(ExperimentalKotlinTestApi::class)
class OutboundAuthorizationPolicyTest {

    private val providerRef = ProviderReference(ProviderId("slack"))
    private val workspaceRef = WorkspaceReference(providerRef, WorkspaceId("T123456"))

    private fun userDest(
        userId: String = "U123456",
        displayName: String? = null,
        username: String? = null,
    ) = MessagingDestination.User(workspaceRef, UserId(userId), displayName, username)

    private fun channelDest(
        channelId: String = "C123456",
        displayName: String? = null,
        channelName: String? = null,
    ) = MessagingDestination.Channel(workspaceRef, ConversationId(channelId), displayName, channelName)

    private fun reactionCommand(kind: ConversationKind, conversationId: String) = EmojiReactionCommand(
        message = MessageReference(
            conversation = ScopedConversationReference(
                workspace = workspaceRef,
                id = ConversationId(conversationId),
                kind = kind,
            ),
            id = MessageId("1795560000.123456"),
        ),
        emoji = "thumbsup",
        action = EmojiReactionAction.ADD,
        requestId = "reaction-policy-test",
    )

    private fun sendCmd(dest: MessagingDestination = userDest(), body: String = "hi", requestId: String = "req-1") =
        SendMessageCommand(dest, body, null, requestId)

    @Test
    fun validConfiguredRulesIsFalseForMissingOrInvalidPolicyAndTrueForEitherRuleType() {
        assertTrue(!OutboundAuthorizationPolicy().hasValidConfiguredRules())

        val canonical = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf("^slack://T123456/user/U123456$")),
        )
        assertTrue(canonical.hasValidConfiguredRules())

        val named = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.USER, "^buildbot$"),
                ),
            ),
        )
        assertTrue(named.hasValidConfiguredRules())

        val invalid = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf("[")),
        )
        assertTrue(!invalid.hasValidConfiguredRules())
    }

    // ------------------------------------------------------------------------
    // Empty / missing rules
    // ------------------------------------------------------------------------

    @Test
    fun emptyRulesetDeniesEveryDestination() {
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())

        assertDenied(policy.evaluate(userDest()), DenialReason.NO_RULES_CONFIGURED)
        assertDenied(policy.evaluate(channelDest()), DenialReason.NO_RULES_CONFIGURED)
    }

    // ------------------------------------------------------------------------
    // Full-match semantics (canonical address)
    // ------------------------------------------------------------------------

    @Test
    fun validRuleAllowsExactCanonicalAddress() {
        // rule for exact user U123456 in workspace T123456
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )

        assertAllowed(policy.evaluate(userDest()))
    }

    @Test
    fun `group destination has its own canonical address and cannot match a participant user rule`() {
        val group = MessagingDestination.GroupDirectMessage(
            workspace = workspaceRef,
            conversationId = ConversationId("C0D14PH3BG8"),
            displayName = "Group",
        )
        val groupPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/group/C0D14PH3BG8$"),
            ),
        )
        val memberPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/user/U0CJD7XMS12$"),
            ),
        )

        assertEquals("slack://T123456/group/C0D14PH3BG8", group.toOutboundAddress().value)
        assertAllowed(groupPolicy.evaluate(group))
        assertDenied(groupPolicy.evaluate(userDest("U0CJD7XMS12")), DenialReason.NO_MATCH)
        assertDenied(memberPolicy.evaluate(group), DenialReason.NO_MATCH)

        val cShapedGroup = MessagingDestination.GroupDirectMessage(
            workspace = workspaceRef,
            conversationId = ConversationId("C0D14PH3BG8"),
        )
        val cGroupPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf("^slack://T123456/group/C0D14PH3BG8$")),
        )
        assertAllowed(cGroupPolicy.evaluate(cShapedGroup))
    }

    @Test
    fun channelRuleAllowsChannelDestination() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/channel/C123456")),
        )

        assertAllowed(policy.evaluate(channelDest()))
    }

    @Test
    fun matchIsFullAddressOnly_prefixDoesNotMatch() {
        // Rule covers exact ID; longer ID must NOT match
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )

        assertDenied(policy.evaluate(userDest("U1234567")), DenialReason.NO_MATCH)
    }

    @Test
    fun partialTextRuleDoesNotAllow() {
        // Rule "T123456" (partial) is not a full canonical address → compiles but never matches
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("T123456")),
        )

        assertDenied(policy.evaluate(userDest()), DenialReason.NO_MATCH)
    }

    // ------------------------------------------------------------------------
    // Isolation: workspace, kind, display name
    // ------------------------------------------------------------------------

    @Test
    fun workspaceIsolation_sameUserDifferentWorkspaceDenied() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )

        val otherWorkspace = WorkspaceReference(providerRef, WorkspaceId("T999999"))
        val otherDest = MessagingDestination.User(otherWorkspace, UserId("U123456"))

        assertDenied(policy.evaluate(otherDest), DenialReason.NO_MATCH)
    }

    @Test
    fun userAndChannelKindsAreIndependent() {
        // Allow user only
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )

        assertAllowed(policy.evaluate(userDest()))
        assertDenied(policy.evaluate(channelDest()), DenialReason.NO_MATCH)
    }

    @Test
    fun displayNameIsNeverUsedForAuthorization() {
        // Rule that equals a display name "Alice" must never match
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("Alice")),
        )

        // Destination with displayName="Alice" is still denied (display names never authorize)
        assertDenied(policy.evaluate(userDest(displayName = "Alice")), DenialReason.NO_MATCH)

        // Even if rule is a valid address pattern but destination has matching displayName,
        // the canonical address (stable IDs) must differ → denied
        val policy2 = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U999999")),
        )
        assertDenied(
            policy2.evaluate(userDest(userId = "U123456", displayName = "Bob")),
            DenialReason.NO_MATCH,
        )
    }

    @Test
    fun slackChannelNameRuleAllowsOnlyFullMatchInConfiguredWorkspaceAndKind() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^ventures-engineer-.*$"),
                ),
            ),
        )
        assertAllowed(policy.evaluate(channelDest(channelName = "ventures-engineer-android")))
        assertAllowed(policy.evaluate(channelDest(displayName = "ventures-engineer-android")))
        assertDenied(policy.evaluate(channelDest(channelName = "other-ventures-engineer-android")), DenialReason.NO_MATCH)
        assertDenied(policy.evaluate(userDest(username = "ventures-engineer-android")), DenialReason.NO_MATCH)

        val foreignWorkspace = WorkspaceReference(providerRef, WorkspaceId("T999999"))
        val foreignChannel = MessagingDestination.Channel(
            workspace = foreignWorkspace,
            conversationId = ConversationId("C999999"),
            channelName = "ventures-engineer-android",
        )
        assertDenied(policy.evaluate(foreignChannel), DenialReason.NO_MATCH)
    }

    @Test
    fun slackUserNameRuleMatchesUsernameOrDisplayNameButKeepsExactUserIdentity() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.USER, "(?i)^buildbot-.*$"),
                ),
            ),
        )
        assertAllowed(policy.evaluate(userDest(userId = "U123456", displayName = "CI Bot", username = "buildbot-release")))
        assertAllowed(policy.evaluate(userDest(userId = "U123456", displayName = "BuildBot-Release")))
        assertDenied(policy.evaluate(userDest(displayName = "CI Bot", username = "other-user")), DenialReason.NO_MATCH)
        assertDenied(policy.evaluate(channelDest(channelName = "buildbot-release")), DenialReason.NO_MATCH)

        val foreignWorkspace = WorkspaceReference(providerRef, WorkspaceId("T999999"))
        val foreignUser = MessagingDestination.User(foreignWorkspace, UserId("U123456"), displayName = "buildbot-release")
        assertDenied(policy.evaluate(foreignUser), DenialReason.NO_MATCH)
    }

    @Test
    fun groupDmDisplayNameRuleMatchesOnlyTheExactTypedGroupConversation() {
        val group = MessagingDestination.GroupDirectMessage(
            workspace = workspaceRef,
            conversationId = ConversationId("C0D14PH3BG8"),
            displayName = "MarcuTester, Mariusz",
        )
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule(
                        "T123456",
                        SlackNameDestinationKind.GROUP_DIRECT_MESSAGE,
                        "(?i)^marcutester, mariusz$",
                    ),
                ),
            ),
        )
        assertAllowed(policy.evaluate(group))
        assertDenied(
            policy.evaluate(group.copy(displayName = "MarcuTester, Someone Else")),
            DenialReason.NO_MATCH,
        )
        assertDenied(
            policy.evaluate(userDest(displayName = "MarcuTester")),
            DenialReason.NO_MATCH,
        )
        assertDenied(
            policy.evaluate(
                group.copy(workspace = WorkspaceReference(providerRef, WorkspaceId("T999999"))),
            ),
            DenialReason.NO_MATCH,
        )
    }

    @Test
    fun reactionNameLookupSupportsGroupDisplayNameWithoutUsingMemberIdentity() {
        val command = reactionCommand(ConversationKind.GROUP_DIRECT_MESSAGE, "C0D14PH3BG8")
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.GROUP_DIRECT_MESSAGE, "^MarcuTester, Mariusz$"),
                ),
            ),
        )
        assertTrue(policy.requiresReactionAuthorizationDestinationResolution(command))
        assertAllowed(
            policy.evaluate(
                command,
                MessagingDestination.GroupDirectMessage(
                    workspace = workspaceRef,
                    conversationId = ConversationId("C0D14PH3BG8"),
                    displayName = "MarcuTester, Mariusz",
                ),
            ),
        )
    }

    @Test
    fun reactionChannelNameRuleRequiresExactChannelConversationAndWorkspace() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^ventures-engineer-.*$"),
                ),
            ),
        )
        val command = reactionCommand(ConversationKind.PUBLIC_CHANNEL, "C123456")

        assertAllowed(
            policy.evaluate(
                command,
                channelDest(channelName = "ventures-engineer-android"),
            ),
        )
        assertDenied(
            policy.evaluate(
                command,
                channelDest(channelId = "C999999", channelName = "ventures-engineer-android"),
            ),
            DenialReason.NO_MATCH,
        )
        val foreignWorkspace = WorkspaceReference(providerRef, WorkspaceId("T999999"))
        assertDenied(
            policy.evaluate(
                command,
                MessagingDestination.Channel(
                    workspace = foreignWorkspace,
                    conversationId = ConversationId("C123456"),
                    channelName = "ventures-engineer-android",
                ),
            ),
            DenialReason.NO_MATCH,
        )
        assertDenied(
            policy.evaluate(
                reactionCommand(ConversationKind.PRIVATE_CHANNEL, "C123456"),
                MessagingDestination.User(
                    workspaceRef,
                    UserId("U123456"),
                    username = "ventures-engineer-android",
                ),
            ),
            DenialReason.NO_MATCH,
        )
    }

    @Test
    fun reactionUserNameRuleUsesVerifiedOneToOnePeerAndNeverDisplayNameOrGroupIdentity() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.USER, "^buildbot-.*$"),
                ),
            ),
        )
        val command = reactionCommand(ConversationKind.DIRECT_MESSAGE, "D123456")

        assertAllowed(policy.evaluate(command, userDest(username = "buildbot-release")))
        assertDenied(policy.evaluate(command, userDest()), DenialReason.NO_MATCH)
        assertDenied(
            policy.evaluate(command, userDest(displayName = "buildbot-release")),
            DenialReason.NO_MATCH,
        )
        assertDenied(
            policy.evaluate(
                reactionCommand(ConversationKind.GROUP_DIRECT_MESSAGE, "G123456"),
                userDest(username = "buildbot-release"),
            ),
            DenialReason.NO_MATCH,
        )
        val foreignWorkspace = WorkspaceReference(providerRef, WorkspaceId("T999999"))
        assertDenied(
            policy.evaluate(
                command,
                MessagingDestination.User(
                    workspace = foreignWorkspace,
                    userId = UserId("U123456"),
                    username = "buildbot-release",
                ),
            ),
            DenialReason.NO_MATCH,
        )
    }

    @Test
    fun reactionOneToOneCanonicalPolicyMatchesTheSendPeerAndNotConversationId() {
        val command = reactionCommand(ConversationKind.DIRECT_MESSAGE, "D123456")
        val verifiedPeer = userDest(username = "buildbot-release")
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/user/U123456$"),
            ),
        )

        assertTrue(policy.requiresReactionAuthorizationDestinationResolution(command))
        assertAllowed(policy.evaluate(sendCmd(verifiedPeer)))
        assertDenied(policy.evaluate(command), DenialReason.NO_MATCH)

        val reactionDecision = policy.evaluate(command, verifiedPeer)
        assertAllowed(reactionDecision)
        assertAllowed(
            policy.evaluate(command, userDest()),
        ) { "Canonical peer-ID rules do not require optional username metadata" }
        assertEquals(
            "slack://T123456/user/U123456",
            reactionDecision.canonicalAddress,
            "A DM reaction must use the same canonical peer ID as a message send",
        )

        assertDenied(
            policy.evaluate(
                command,
                userDest(userId = "U654321", username = "buildbot-release"),
            ),
            DenialReason.NO_MATCH,
        )

        // A D… conversation ID is not a user destination. It must not be possible
        // to authorize a DM reaction with a rule that could never authorize its send.
        val conversationOnlyPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/user/D123456$"),
            ),
        )
        assertTrue(conversationOnlyPolicy.requiresReactionAuthorizationDestinationResolution(command))
        assertDenied(conversationOnlyPolicy.evaluate(command, verifiedPeer), DenialReason.NO_MATCH)
    }

    @Test
    fun groupDmCanonicalIdentityUsesItsOwnKindAndCannotMatchUserRules() {
        val command = reactionCommand(ConversationKind.GROUP_DIRECT_MESSAGE, "G123456")
        val groupPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf("^slack://T123456/group/G123456$")),
        )
        val legacyUserPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf("^slack://T123456/user/G123456$")),
        )

        val groupDestination = dev.mariusz.sphinx.domain.MessagingDestination.GroupDirectMessage(
            workspace = workspaceRef,
            conversationId = ConversationId("G123456"),
        )
        assertEquals("slack://T123456/group/G123456", command.message.conversation.toOutboundAddress().value)
        assertAllowed(groupPolicy.evaluate(command))
        assertAllowed(groupPolicy.evaluate(command, groupDestination))
        assertDenied(legacyUserPolicy.evaluate(command), DenialReason.NO_MATCH)
        assertDenied(legacyUserPolicy.evaluate(command, groupDestination), DenialReason.NO_MATCH)
    }

    @Test
    fun reactionCanonicalIdRuleRemainsAvailableWithoutNameMetadata() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/channel/C123456$"),
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^other-channel$"),
                ),
            ),
        )

        val command = reactionCommand(ConversationKind.PUBLIC_CHANNEL, "C123456")
        assertAllowed(policy.evaluate(command))
        assertTrue(!policy.requiresReactionAuthorizationDestinationResolution(command))
    }

    @Test
    fun exactCanonicalRuleRemainsIndependentAndNameRulesRequireLiveRevalidation() {
        val namePolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^ventures-engineer-.*$"),
                ),
            ),
        )
        assertTrue(namePolicy.requiresSlackNameRevalidation(channelDest(channelName = "ventures-engineer-android")))

        val exactPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf("slack://T123456/channel/C123456")),
        )
        assertAllowed(exactPolicy.evaluate(channelDest()))
        assertTrue(!exactPolicy.requiresSlackNameRevalidation(channelDest()))
    }

    @Test
    fun invalidSlackNameRuleInvalidatesMixedRulesetIncludingValidIdRule() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("slack://T123456/user/U123456"),
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "["),
                ),
            ),
        )
        assertDenied(policy.evaluate(userDest()), DenialReason.POLICY_INVALID)
        assertDenied(
            policy.evaluate(channelDest(channelName = "ventures-engineer-android")),
            DenialReason.POLICY_INVALID,
        )
    }

    // ------------------------------------------------------------------------
    // Invalid / malformed / mixed rules — fail-closed
    // ------------------------------------------------------------------------

    @Test
    fun invalidRegexAtLoadFailsClosed() {
        // "([a-z]+)\1" is a backreference that RE2/J rejects at compile time
        // (RE2 does not support backreferences), so the policy must become Invalid.
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("([a-z]+)\\1")),
        )

        // Policy is in Invalid state → all evaluations are POLICY_INVALID
        assertDenied(policy.evaluate(userDest()), DenialReason.POLICY_INVALID)
        assertEquals(1, policy.currentVersion()) { "Version increments even on invalid load" }
    }

    @Test
    fun mixedValidAndInvalidRulesNeverPermissive() {
        // Rule 0 valid, rule 1 invalid (backreference) → entire policy becomes Invalid deny-all
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456", "([a-z]+)\\1")),
        )

        assertDenied(policy.evaluate(userDest()), DenialReason.POLICY_INVALID)
        // The valid rule is NOT partially applied
    }

    @Test
    fun blankRuleRejectedAtConstruction() {
        // OutboundAllowlistConfig.init requires non-blank rules
        try {
            OutboundAllowlistConfig(listOf("  ")).also { fail("Must throw for blank rule") }
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("blank")) { "Diagnostic mentions blank rule" }
        }
        // Empty list is valid (deny-all)
        OutboundAllowlistConfig.missing()
    }

    // ------------------------------------------------------------------------
    // Atomic reload semantics
    // ------------------------------------------------------------------------

    @Test
    fun concurrentReloadsPublishPoliciesInVersionOrder() {
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        val workers = 12
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workers)
        try {
            val futures = (1..workers).map { index ->
                executor.submit<Pair<Int, ReloadResult>> {
                    start.await()
                    index to policy.reload(
                        OutboundAllowlistConfig(listOf("slack://T123456/user/U$index")),
                    )
                }
            }
            start.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }

            assertTrue(results.all { it.second is ReloadResult.Applied }) {
                "Every valid concurrent reload should be applied"
            }
            assertEquals((2L..(workers + 1L)).toSet(), results.map { it.second.version }.toSet())
            assertEquals(workers + 1L, policy.currentVersion())

            val lastReload = results.maxBy { it.second.version }
            assertAllowed(policy.evaluate(userDest("U${lastReload.first}")))
            results.filter { it.first != lastReload.first }.forEach { (index, _) ->
                assertDenied(policy.evaluate(userDest("U$index")), DenialReason.NO_MATCH)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun reloadSwapsAtomically() {
        var policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )
        assertAllowed(policy.evaluate(userDest()))

        val reload = policy.reload(OutboundAllowlistConfig(listOf("slack://T123456/user/U999999")))

        assertTrue(reload is ReloadResult.Applied) { "Reload succeeded" }
        assertEquals(2, reload.version) { "Version increments" }
        assertDenied(policy.evaluate(userDest()), DenialReason.NO_MATCH) { "Old rule no longer applies" }
        assertAllowed(policy.evaluate(userDest("U999999"))) { "New rule applies" }
    }

    @Test
    fun invalidReloadDeniesAllUntilCorrected() {
        // Start with valid policy allowing U123456
        var policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )
        assertAllowed(policy.evaluate(userDest()))

        // Reload with mixed valid+invalid → Rejected, policy becomes Invalid deny-all
        val reload1 = policy.reload(OutboundAllowlistConfig(listOf("slack://T123456/user/U999999", "([a-z]+)\\1")))
        assertTrue(reload1 is ReloadResult.Rejected) { "Reload rejected" }
        assertEquals(2, reload1.version) { "Version increments on rejection" }
        assertNotNull(reload1.invalidRuleIndex) { "Diagnostic identifies bad rule index" }
        assertEquals(1, reload1.invalidRuleIndex) { "Index 1 is the invalid rule" }

        // Policy is now Invalid → no sends allowed (previous valid rules discarded)
        assertDenied(policy.evaluate(userDest()), DenialReason.POLICY_INVALID)

        // Corrected reload restores operation
        val reload2 = policy.reload(OutboundAllowlistConfig(listOf("slack://T123456/user/U999999")))
        assertTrue(reload2 is ReloadResult.Applied)
        assertAllowed(policy.evaluate(userDest("U999999")))
        assertDenied(policy.evaluate(userDest()), DenialReason.NO_MATCH)
    }

    @Test
    fun versionIncrementsOnEveryReloadIncludingRejected() {
        var policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        var v = policy.currentVersion()

        policy.reload(OutboundAllowlistConfig(listOf("slack://T123456/user/U1"))) // v+1 Applied
        assertEquals(v + 1, policy.currentVersion())

        policy.reload(OutboundAllowlistConfig(listOf("(a+)+$"))) // v+2 Applied (RE2 accepts it; linear-time)
        assertEquals(v + 2, policy.currentVersion())

        policy.reload(OutboundAllowlistConfig(listOf("slack://T123456/user/U2"))) // v+3 Applied
        assertEquals(v + 3, policy.currentVersion())
    }

    // ------------------------------------------------------------------------
    // ReDoS / pathological input resistance
    // ------------------------------------------------------------------------

    @Test
    fun redosPathologicalPatternFailsClosed() {
        // Nested quantifier pattern that backtracking engines would hang on.
        // RE2/J accepts it at compile time but guarantees linear-time matching,
        // so the evaluation must complete in bounded time and never hang the
        // caller (ReDoS resistance). A deny is still the correct outcome for a
        // non-matching destination.
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("(a+)+$")),
        )

        val timed = measureTimedValue { policy.evaluate(userDest()) }
        val decision = timed.value
        assertDenied(decision, DenialReason.NO_MATCH)
        assertTrue(timed.duration.inWholeSeconds < 2) {
            "RE2/J linear-time matching exceeded 2s on pathological input"
        }
    }

    @Test
    fun pathologicalInputMatchesInBoundedTime() {
        // Pattern (a|ab)*c is exponential for backtracking engines on "aaaa...ab"
        // RE2 matches it in linear time
        val rule = "slack://T123456/user/(a|ab)*c"
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig(listOf(rule)))

        // Destination with long "a" run ending in "b" (no 'c') → NO_MATCH but fast
        val longId = "a".repeat(20000) + "b"
        val dest = userDest(longId)

        val timed = measureTimedValue {
            policy.evaluate(dest)
        }
        val decision = timed.value
        assertDenied(decision, DenialReason.NO_MATCH)
        assertTrue(decision.canonicalAddress.contains(longId))

        // Must complete in < 2 seconds (linear RE2 vs exponential Java regex)
        assertTrue(timed.duration.inWholeSeconds < 2) { "RE2/J linear-time matching exceeded 2s" }
    }

    // ------------------------------------------------------------------------
    // Audit record redaction & required fields
    // ------------------------------------------------------------------------

    @Test
    fun auditRecordRedactsBodyContent() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )
        val cmd = sendCmd(userDest(), "secret-token-123")
        val decision = policy.evaluate(cmd)
        val record = OutboundAuditRecord.build(cmd, decision)

        // Audit records do not fingerprint message content or expose its length.
        assertEquals(REDACTED_BODY_DIGEST, record.bodyDigest)
        assertEquals(0, record.bodyLength)

        // The body text must not appear in the audit record
        assertNull(record.providerMessageId) { "No provider ID on denial" }
        assertNull(record.providerPermalink)
        assertNull(record.error)

        // A constant placeholder prevents offline guessing of predictable text.
        assertEquals(REDACTED_BODY_DIGEST, record.bodyDigest)
    }

    @Test
    fun auditRecordCarriesIdentityAndPolicyVersion() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )
        val decision = policy.evaluate(userDest())
        val record = OutboundAuditRecord.build(sendCmd(), decision)

        assertEquals("req-1", record.correlationId)
        assertEquals("slack", record.provider)
        assertEquals("T123456", record.workspaceId)
        assertEquals("user", record.destinationKind)
        assertEquals("U123456", record.destinationId)
        assertEquals(policy.currentVersion(), record.policyVersion)
        assertEquals(OutboundOutcome.ALLOWED, record.outcome)
        assertNull(record.reason)
    }

    @Test
    fun allowedAuditRecordsProviderMessage() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )
        val decision = policy.evaluate(userDest())
        val record = OutboundAuditRecord.build(
            sendCmd(),
            decision,
            providerMessageId = "TS123456.123456",
            providerPermalink = "https://slack.com/archives/C123/p123456",
        )

        assertEquals("TS123456.123456", record.providerMessageId)
        assertEquals("https://slack.com/archives/C123/p123456", record.providerPermalink)
    }

    // ------------------------------------------------------------------------
    // OutboundAddress canonical form validation
    // ------------------------------------------------------------------------

    @Test
    fun outboundAddressRejectsNonCanonical() {
        try {
            OutboundAddress.parse("Slack://T/c/C") // uppercase provider
            fail("Uppercase provider must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Canonical"))
        }

        try {
            OutboundAddress.parse("slack://T/user") // missing destination ID
            fail("Incomplete address must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Canonical"))
        }

        try {
            OutboundAddress.parse("slack:///user/U1") // empty workspace
            fail("Empty workspace must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Canonical"))
        }
    }

    @Test
    fun outboundAddressPreservesCaseSensitiveProviderIdentifiers() {
        val workspace = WorkspaceReference(providerRef, WorkspaceId("T-MixedCase"))
        val address = OutboundAddress.of(
            provider = "slack",
            workspace = workspace,
            kind = DestinationKind.USER,
            destinationId = "U-CaseSensitive",
        )

        assertEquals("slack://T-MixedCase/user/U-CaseSensitive", address.value)
        assertEquals(address, OutboundAddress.parse(address.value))
    }

    @Test
    fun toOutboundAddressIsStableIdOnly() {
        // Two destinations differing only in displayName → same canonical address
        val addr1 = userDest(displayName = "Alice").toOutboundAddress()
        val addr2 = userDest(displayName = "Bob").toOutboundAddress()

        assertEquals(addr1, addr2) { "Display name is excluded from canonical address" }

        // User and Channel produce different kind segments
        val userAddr = userDest().toOutboundAddress()
        val channelAddr = channelDest().toOutboundAddress()

        assertTrue(userAddr.value.contains("/user/"))
        assertTrue(channelAddr.value.contains("/channel/"))
    }

    @Test
    fun evaluateCommandRejectsBlankBody() {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )

        try {
            policy.evaluate(sendCmd(body = ""))
            fail("Blank body must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("blank")) { "Diagnostic mentions blank body" }
        }
    }

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    private fun assertAllowed(decision: OutboundDecision, message: () -> String = { "" }) {
        assertTrue(decision is OutboundDecision.Allowed, message)
    }

    private fun assertDenied(decision: OutboundDecision, expectedReason: DenialReason, message: () -> String = { "" }) {
        assertTrue(decision is OutboundDecision.Denied, message)
        assertEquals(expectedReason, (decision as OutboundDecision.Denied).reason)
    }
}