package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.WorkspaceId
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Runs deterministic scenario assertions against Sphinx's in-process application API.
 *
 * This entry point intentionally does not call SphinxDesktopRuntime.start(): no MCP host,
 * background watcher or Manul intake is started. The real Playwright connector is still used.
 * Mutating scenarios require an explicit per-invocation authorization flag, exact target and
 * exact content; connector allowlists, read-state gates and durable audit remain authoritative.
 */
object SlackLiveE2ERunner {
    private data class Outcome(
        val scenario: String,
        val status: String,
        val detail: String,
    )

    private class ScenarioBlocked(message: String) : RuntimeException(message)

    private val supportedScenarios = setOf(
        "resolve-user",
        "resolve",
        "resolve-invalid",
        "recent",
        "history",
        "message-permalink",
        "thread-permalink",
        "threads-view",
        "read-state",
        "navigate-threads",
        "send-user",
        "send",
        "send-and-thread-reply",
        "thread-reply",
        "reaction",
    )

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val suppliedOptions = parseArguments(args)
        val workspaceConfigFile = Path.of(suppliedOptions.required("config")).toAbsolutePath().normalize()
        val defaults = SlackLiveE2EDefaults.fromConfig(workspaceConfigFile, suppliedOptions)
        val options = defaults.options
        val expectedWorkspaceId = defaults.workspaceId
        val scenarios = options.required("scenario").split(',').map(String::trim).filter(String::isNotEmpty)
            .flatMap { requested ->
                if (requested != "all") {
                    listOf(requested)
                } else {
                    buildList {
                        // These scenarios are always read-only. User lookup is included when the
                        // config provides a currentUserId (or an explicit --user-query was supplied).
                        add("recent")
                        add("threads-view")
                        add("read-state")
                        if (!options["user-query"].isNullOrBlank()) add("resolve-user")
                        if (!options["query"].isNullOrBlank() && !options["destination-kind"].isNullOrBlank()) {
                            add("resolve")
                        }
                        if (!options["conversation-id"].isNullOrBlank() &&
                            !options["conversation-kind"].isNullOrBlank()
                        ) add("history")
                        if (!options["permalink"].isNullOrBlank()) {
                            add("message-permalink")
                            add("thread-permalink")
                        }
                    }
                }
            }.distinct()
        require(expectedWorkspaceId.matches(Regex("^T[A-Z0-9]{6,30}$"))) {
            "--workspace-id must be the exact Slack workspace/team ID"
        }
        require(scenarios.isNotEmpty()) { "At least one --scenario is required" }
        val unknown = scenarios.filterNot { it in supportedScenarios }
        require(unknown.isEmpty()) { "Unknown scenario(s): ${unknown.joinToString()}" }

        val appDirectory = Files.createTempDirectory("sphinx-live-e2e-")
        var runtime: SphinxDesktopRuntime? = null
        val outcomes = mutableListOf<Outcome>()
        try {
            runtime = SphinxDesktopRuntime.createForE2E(appDirectory, workspaceConfigFile)
            val api = runtime.applicationApi
                ?: throw IllegalStateException("Slack application API was not initialized; inspect the local Sphinx workspace config.")
            require(api.workspace.id.value == expectedWorkspaceId) {
                "Configured workspace does not match --workspace-id; refusing to run against another workspace."
            }

            for (scenario in scenarios) {
                val outcome = try {
                    executeScenario(scenario, options, api)
                } catch (blocked: ScenarioBlocked) {
                    Outcome(scenario, "BLOCKED", blocked.message ?: "Required precondition was not met.")
                } catch (error: Exception) {
                    Outcome(scenario, "FAIL", error::class.simpleName ?: "Unexpected error")
                }
                outcomes += outcome
                println("${outcome.status.padEnd(7)} ${outcome.scenario}: ${outcome.detail}")
            }
        } catch (error: Exception) {
            scenarios.forEach { scenario ->
                outcomes += Outcome(scenario, "BLOCKED", error.message ?: error::class.simpleName.orEmpty())
            }
            outcomes.forEach { println("${it.status.padEnd(7)} ${it.scenario}: ${it.detail}") }
        } finally {
            runCatching { runtime?.close() }
            deleteTree(appDirectory)
        }

        val report = Path.of(options["report"] ?: "build/reports/slack-live-e2e/TEST-sphinx-live-e2e.xml")
            .toAbsolutePath().normalize()
        writeJUnitReport(report, outcomes)
        val failures = outcomes.count { it.status == "FAIL" }
        val blocked = outcomes.count { it.status == "BLOCKED" }
        println("Live E2E report: $report")
        println("Scenarios: ${outcomes.size}; PASS=${outcomes.count { it.status == "PASS" }}; FAIL=$failures; BLOCKED=$blocked")
        if (failures > 0 || blocked > 0) exitProcess(1)
    }

    private suspend fun executeScenario(
        scenario: String,
        options: Map<String, String>,
        api: SlackApplicationApi,
    ): Outcome {
        val workspace = api.workspace
        return when (scenario) {
            "resolve-user" -> {
                val query = options.required("user-query")
                val queryWorkspace = options.workspaceOverride(workspace)
                val result = api.resolveDestination(
                    DestinationQuery(queryWorkspace, DestinationKind.USER, query, limit = options.int("limit", 20), refresh = true),
                )
                when (result) {
                    is ConnectorResult.Success -> {
                        val directoryMatches = api.searchUserDirectory(query, options.int("limit", 20))
                        val users = result.value.candidates.filterIsInstance<MessagingDestination.User>()
                        val candidateIds = users.map { it.userId.value }.toSet()
                        val directoryIds = directoryMatches.map { it.user.userId }.toSet()
                        val count = result.value.candidates.size
                        val expected = options.intOrNull("expect-count") ?: 1
                        val expectedUserId = options["expect-user-id"]
                        val matchedFields = directoryMatches.flatMap { it.matchedFields }.map { it.name }.toSet()
                        val accountFlags = directoryMatches.flatMap { match ->
                            listOfNotNull(
                                match.user.isBot?.let { "bot=$it" },
                                match.user.isDeleted?.let { "deleted=$it" },
                                match.user.isRestricted?.let { "restricted=$it" },
                            )
                        }.distinct().sorted()
                        val matchTypes = directoryMatches.map { it.matchType }.toSet()
                        when {
                            users.size != count -> Outcome(scenario, "FAIL", "USER search returned a non-USER destination candidate.")
                            candidateIds != directoryIds -> Outcome(
                                scenario,
                                "FAIL",
                                "User directory results and resolved USER IDs disagree (directory=${directoryIds.size}, resolved=${candidateIds.size}).",
                            )
                            count != expected -> Outcome(scenario, "FAIL", "Expected $expected candidate(s), received $count.")
                            expectedUserId != null && (candidateIds.singleOrNull() != expectedUserId || expectedUserId !in directoryIds) ->
                                Outcome(scenario, "FAIL", "Expected canonical user ID $expectedUserId; received ${candidateIds.singleOrNull() ?: "no unique USER"}.")
                            else -> {
                                val variantChecks = mutableListOf<String>()
                                var variantFailure: String? = null
                                for (user in users) {
                                    val id = user.userId.value
                                    val exactIdMatch = api.searchUserDirectory(id, options.int("limit", 20))
                                        .firstOrNull { it.user.userId == id && it.matchType == "EXACT_ID" }
                                    if (exactIdMatch == null || dev.mariusz.sphinx.connectors.slack.SlackUserMatchField.USER_ID !in exactIdMatch.matchedFields) {
                                        variantFailure = "Exact User ID search did not return canonical USER ID $id as EXACT_ID."
                                        break
                                    }
                                    variantChecks += "exactUserId=PASS"
                                    val displayName = directoryMatches.firstOrNull { it.user.userId == id }?.user?.displayName
                                    if (!displayName.isNullOrBlank()) {
                                        val swapped = displayName.swapCase()
                                        val caseMatches = api.searchUserDirectory(swapped, options.int("limit", 20))
                                        val caseIds = caseMatches.map { it.user.userId }.toSet()
                                        if (id !in caseIds || !caseMatches.any { it.user.userId == id && dev.mariusz.sphinx.connectors.slack.SlackUserMatchField.DISPLAY_NAME in it.matchedFields }) {
                                            variantFailure = "Case-insensitive display-name search did not preserve canonical USER ID $id."
                                            break
                                        }
                                        variantChecks += "displayNameCase=PASS"
                                        if (displayName.length > 4) {
                                            val prefix = displayName.take(3)
                                            val substring = displayName.substring(1, 4)
                                            val prefixMatch = api.searchUserDirectory(prefix, options.int("limit", 20))
                                                .firstOrNull { it.user.userId == id }
                                            val substringMatch = api.searchUserDirectory(substring, options.int("limit", 20))
                                                .firstOrNull { it.user.userId == id }
                                            if (prefixMatch == null || substringMatch == null) {
                                                variantFailure = "Prefix/substring directory search failed for canonical USER ID $id."
                                                break
                                            }
                                            variantChecks += "prefix=${prefixMatch.matchType};substring=${substringMatch.matchType}"
                                        }
                                    }
                                    val entry = directoryMatches.firstOrNull { it.user.userId == id }?.user
                                    for ((fieldName, fieldValue, matchField) in listOf(
                                        Triple("realName", entry?.realName, dev.mariusz.sphinx.connectors.slack.SlackUserMatchField.REAL_NAME),
                                        Triple("username", entry?.username, dev.mariusz.sphinx.connectors.slack.SlackUserMatchField.USERNAME),
                                    )) {
                                        if (!fieldValue.isNullOrBlank()) {
                                            val fieldMatches = api.searchUserDirectory(fieldValue, options.int("limit", 20))
                                            val fieldMatch = fieldMatches.firstOrNull { it.user.userId == id }
                                            val resolvedIds = resolveCachedUserIds(api, fieldValue, options.int("limit", 20))
                                            if (fieldMatch == null || matchField !in fieldMatch.matchedFields || resolvedIds?.contains(id) != true) {
                                                variantFailure = "$fieldName search did not resolve canonical USER ID $id."
                                                break
                                            }
                                            variantChecks += "$fieldName=PASS"
                                        } else {
                                            variantChecks += "$fieldName=NOT_EXPOSED"
                                        }
                                    }
                                    if (variantFailure != null) break
                                }
                                val noResultQuery = "__sphinx_e2e_no_such_user_6d72a9__"
                                val noResultMatches = api.searchUserDirectory(noResultQuery, options.int("limit", 20))
                                val noResultIds = resolveCachedUserIds(api, noResultQuery, options.int("limit", 20))
                                val groupDmAsUserMatches = api.searchUserDirectory("C0D14PH3BG8", options.int("limit", 20))
                                val groupDmAsUserIds = resolveCachedUserIds(api, "C0D14PH3BG8", options.int("limit", 20))
                                when {
                                    variantFailure != null -> Outcome(scenario, "FAIL", variantFailure)
                                    noResultMatches.isNotEmpty() || !noResultIds.isNullOrEmpty() ->
                                        Outcome(scenario, "FAIL", "Non-existent user query unexpectedly returned a candidate.")
                                    groupDmAsUserMatches.isNotEmpty() || !groupDmAsUserIds.isNullOrEmpty() ->
                                        Outcome(scenario, "FAIL", "Group DM C0D14PH3BG8 was incorrectly returned as an individual USER.")
                                    else -> Outcome(
                                        scenario,
                                        "PASS",
                                        "Verified $count canonical USER candidate(s); matchedFields=${matchedFields.sorted().joinToString().ifBlank { "none" }}; matchTypes=${matchTypes.sorted().joinToString().ifBlank { "none" }}; accountFlags=${accountFlags.joinToString().ifBlank { "not exposed" }}; variants=${variantChecks.distinct().joinToString()}; noResults=PASS; groupDMNotUser=PASS; liveSearchAvailable=${api.supportsLiveUserSearch}.",
                                    )
                                }
                            }
                        }
                    }
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "resolve" -> {
                val kind = options.enum<DestinationKind>("destination-kind")
                val query = options.required("query")
                val queryWorkspace = options.workspaceOverride(workspace)
                val result = api.resolveDestination(
                    DestinationQuery(queryWorkspace, kind, query, limit = options.int("limit", 20), refresh = true),
                )
                when (result) {
                    is ConnectorResult.Success -> {
                        val candidates = result.value.candidates
                        val count = candidates.size
                        val expected = options.intOrNull("expect-count")
                        val allKindsMatch = candidates.all { candidate ->
                            when (kind) {
                                DestinationKind.USER -> candidate is MessagingDestination.User
                                DestinationKind.CHANNEL -> candidate is MessagingDestination.Channel
                                DestinationKind.GROUP_DIRECT_MESSAGE -> candidate is MessagingDestination.GroupDirectMessage
                            }
                        }
                        val candidateIds = candidates.mapNotNull { candidate ->
                            when (candidate) {
                                is MessagingDestination.User -> candidate.userId.value
                                is MessagingDestination.Channel -> candidate.conversationId.value
                                is MessagingDestination.GroupDirectMessage -> candidate.conversationId.value
                            }
                        }
                        val expectedId = options["expect-destination-id"]
                        when {
                            !allKindsMatch -> Outcome(scenario, "FAIL", "A result was returned with a destination kind different from $kind.")
                            expected != null && count != expected -> Outcome(scenario, "FAIL", "Expected $expected candidate(s), received $count.")
                            expectedId != null && candidateIds != listOf(expectedId) -> Outcome(scenario, "FAIL", "Expected exact canonical destination ID $expectedId; received ${candidateIds.joinToString().ifBlank { "none" }}.")
                            else -> Outcome(scenario, "PASS", "Resolved $count candidate(s) for $kind; canonicalIds=${candidateIds.joinToString().ifBlank { "none" }}.")
                        }
                    }
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "resolve-invalid" -> {
                val invalidCase = options.required("invalid-case")
                val kind = options.enumOr("destination-kind", DestinationKind.USER)
                val term = when (invalidCase) {
                    "blank-query" -> ""
                    "workspace-mismatch" -> options.required("query")
                    "invalid-limit" -> options.required("query")
                    else -> throw ScenarioBlocked("Unsupported --invalid-case. Use blank-query, workspace-mismatch or invalid-limit.")
                }
                if (invalidCase == "invalid-limit") {
                    val rejected = runCatching {
                        DestinationQuery(workspace, kind, term, limit = 0, refresh = false)
                    }.exceptionOrNull()
                    if (rejected is IllegalArgumentException) {
                        Outcome(scenario, "PASS", "Domain validation rejected limit=0 before provider execution.")
                    } else {
                        Outcome(scenario, "FAIL", "Invalid limit was not rejected by the typed query.")
                    }
                } else {
                    val queryWorkspace = if (invalidCase == "workspace-mismatch") {
                        options.workspaceOverride(workspace).also {
                            if (it.id == workspace.id) throw ScenarioBlocked("--query-workspace-id must differ from the configured workspace.")
                        }
                    } else {
                        workspace
                    }
                    val result = api.resolveDestination(
                        DestinationQuery(queryWorkspace, kind, term, limit = options.int("limit", 20), refresh = false),
                    )
                    val expectedCode = if (invalidCase == "blank-query") "EMPTY_SEARCH_TERM" else "WORKSPACE_MISMATCH"
                    when (result) {
                        is ConnectorResult.Success -> Outcome(scenario, "FAIL", "Expected typed error $expectedCode but the connector returned success.")
                        is ConnectorResult.Failure -> {
                            val actualCode = safeErrorCode(result.error)
                            if (actualCode == expectedCode) Outcome(scenario, "PASS", "Received expected typed validation error $actualCode.")
                            else Outcome(scenario, "FAIL", "Expected $expectedCode but received $actualCode.")
                        }
                    }
                }
            }
            "recent" -> {
                val result = api.getRecentMessages(
                    RecentMessagesQuery(
                        workspace = workspace,
                        operatorUser = api.currentUser,
                        page = MessagePageRequest(options.int("limit", 20)),
                        refresh = true,
                    ),
                )
                when (result) {
                    is ConnectorResult.Success -> Outcome(
                        scenario,
                        "PASS",
                        "Read ${result.value.messages.size} message(s); nextPage=${result.value.nextCursor != null}; sourceState=${result.value.freshness?.sourceState ?: "not exposed"}; metadataKeys=${result.value.metadata.keys.sorted().joinToString().ifBlank { "none" }}.",
                    )
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "history" -> {
                val conversationId = options.required("conversation-id")
                val kind = options.enum<ConversationKind>("conversation-kind")
                val result = api.getConversationHistory(
                    ConversationHistoryQuery(
                        conversation = ScopedConversationReference(workspace, ConversationId(conversationId), kind),
                        page = MessagePageRequest(options.int("limit", 50)),
                        direction = options.enumOr("direction", PageDirection.OLDER),
                        refresh = true,
                        includeThreadContext = true,
                    ),
                )
                when (result) {
                    is ConnectorResult.Success -> {
                        val messages = result.value.messages
                        val expectedMessageId = options["expect-message-id"]
                        val expectedRootId = options["expect-thread-root"]
                        val messageMatch = expectedMessageId?.let { expected ->
                            messages.singleOrNull { it.reference.id.value == expected }
                        }
                        val rootMatches = expectedRootId?.let { expected ->
                            messages.filter { it.thread?.rootMessage?.id?.value == expected }
                        }.orEmpty()
                        val threadCompleteness = messages.mapNotNull { it.threadContext?.completeness?.name }.distinct().sorted()
                        when {
                            expectedMessageId != null && messageMatch == null ->
                                Outcome(scenario, "FAIL", "Exact message ID $expectedMessageId was not present in the returned page.")
                            expectedRootId != null && rootMatches.isEmpty() ->
                                Outcome(scenario, "FAIL", "No returned message was correlated to thread root $expectedRootId.")
                            else -> Outcome(
                                scenario,
                                "PASS",
                                "Read ${messages.size} message(s); nextPage=${result.value.nextCursor != null}; exactMessage=${messageMatch != null}; rootReplies=${rootMatches.size}; threadCompleteness=${threadCompleteness.joinToString().ifBlank { "not exposed" }}.",
                            )
                        }
                    }
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "message-permalink" -> {
                val result = api.readMessageByPermalink(options.required("permalink"), refresh = true)
                when (result) {
                    is ConnectorResult.Success -> Outcome(scenario, "PASS", "Resolved one workspace-scoped message permalink.")
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "thread-permalink" -> {
                val result = api.readThreadByPermalink(options.required("permalink"))
                when (result) {
                    is ConnectorResult.Success -> Outcome(scenario, "PASS", "Resolved cached thread root and requested message.")
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "threads-view" -> {
                val result = api.inspectGlobalThreadsViewNow()
                val snapshot = result.snapshot
                if (snapshot == null) {
                    Outcome(scenario, "BLOCKED", "Global Threads view is not passively readable: ${result.status.name}.")
                } else {
                    val entries = snapshot.distinctEntries()
                    val expectedConversationId = options["conversation-id"]
                    val expectedRootTimestamp = options["thread-root"]
                    val exactEntries = if (expectedConversationId != null && expectedRootTimestamp != null) {
                        entries.filter { it.conversationId == expectedConversationId && it.rootMessageTs == expectedRootTimestamp }
                    } else emptyList()
                    when {
                        (expectedConversationId == null) != (expectedRootTimestamp == null) ->
                            Outcome(scenario, "BLOCKED", "Exact Threads assertion requires both --conversation-id and --thread-root.")
                        expectedConversationId != null && exactEntries.size != 1 ->
                            Outcome(scenario, "FAIL", "Expected exactly one Threads root for $expectedConversationId/$expectedRootTimestamp; found ${exactEntries.size}.")
                        expectedConversationId != null -> {
                            val entry = exactEntries.single()
                            Outcome(
                                scenario,
                                "PASS",
                                "Exact root confirmed for ${entry.conversationId}/${entry.rootMessageTs}; replyCount=${entry.replyCount ?: "not exposed"}; latestReplyPresent=${entry.latestReply != null}; unreadState=${entry.unreadState.name}.",
                            )
                        }
                        else -> Outcome(scenario, "PASS", "Read ${entries.size} distinct visible Threads root(s) without navigation; navigationUnreadState=${snapshot.navigationUnreadState.name}.")
                    }
                }
            }
            "read-state" -> {
                when (val result = api.readConversationReadStatesNow()) {
                    is ConnectorResult.Success -> {
                        val states = result.value
                        val targetId = options["conversation-id"]
                        val expectedState = options["expect-read-state"]
                        val target = targetId?.let { id -> states.singleOrNull { it.conversationId == id } }
                        when {
                            targetId != null && target == null ->
                                Outcome(scenario, "BLOCKED", "Conversation $targetId is not present in the already-visible sidebar state snapshot.")
                            expectedState != null && !expectedState.equals(target?.readState?.name, ignoreCase = true) ->
                                Outcome(scenario, "FAIL", "Expected read-state $expectedState for $targetId; received ${target?.readState?.name}.")
                            target != null ->
                                Outcome(scenario, "PASS", "Exact conversation $targetId has read-state ${target.readState.name} (machine-verifiable sidebar evidence).")
                            else ->
                                Outcome(
                                    scenario,
                                    "PASS",
                                    "Read ${states.size} sidebar state(s): READ=${states.count { it.readState.name == "READ" }}, UNREAD=${states.count { it.readState.name == "UNREAD" }}, UNKNOWN=${states.count { it.readState.name == "UNKNOWN" }}.",
                                )
                        }
                    }
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "navigate-threads" -> {
                if (!options.boolean("authorize-navigation")) {
                    throw ScenarioBlocked("Pass --authorize-navigation true to permit this navigation/read-state side effect.")
                }
                val result = api.navigateGlobalThreadsViewNow()
                    ?: throw ScenarioBlocked("Global Threads navigation is not supported by the configured source.")
                if (result.status.name in setOf("NAVIGATED", "ALREADY_OPEN")) {
                    Outcome(scenario, "PASS", "Navigation completed and provider reported ${result.status.name}.")
                } else {
                    Outcome(scenario, "FAIL", "Navigation returned ${result.status.name}.")
                }
            }
            "send-user" -> {
                requireSendAuthorization(options)
                val query = options.required("user-query")
                val body = options.required("message")
                val requestId = options.required("request-id")
                val resolution = api.resolveDestination(
                    DestinationQuery(workspace, DestinationKind.USER, query, limit = 100, refresh = true),
                )
                val user = when (resolution) {
                    is ConnectorResult.Success -> {
                        if (resolution.value.candidates.size != 1) {
                            throw ScenarioBlocked("User query must resolve to exactly one candidate; received ${resolution.value.candidates.size}. No message was sent.")
                        }
                        (resolution.value.candidates.single() as? MessagingDestination.User)
                            ?.also { user ->
                                val expectedUserId = options["expect-user-id"]
                                if (expectedUserId != null && user.userId.value != expectedUserId) {
                                    throw ScenarioBlocked("Resolved USER ID did not match --expect-user-id; no message was sent.")
                                }
                            }
                            ?: throw ScenarioBlocked("Resolved candidate is not an individual USER destination.")
                    }
                    is ConnectorResult.Failure -> throw ScenarioBlocked("Destination resolution failed: ${safeErrorCode(resolution.error)}. No message was sent.")
                }
                sendResult(scenario, api.sendMessage(SendMessageCommand(user, body, requestId = requestId)))
            }
            "send" -> {
                requireSendAuthorization(options)
                val kind = options.enum<DestinationKind>("destination-kind")
                val destinationId = options.required("destination-id")
                val query = api.resolveDestination(
                    DestinationQuery(workspace, kind, destinationId, limit = 100, refresh = true),
                )
                val destination = when (query) {
                    is ConnectorResult.Success -> query.value.candidates.singleOrNull { candidate ->
                        when {
                            kind == DestinationKind.USER && candidate is MessagingDestination.User -> candidate.userId.value == destinationId
                            kind == DestinationKind.CHANNEL && candidate is MessagingDestination.Channel -> candidate.conversationId.value == destinationId
                            kind == DestinationKind.GROUP_DIRECT_MESSAGE && candidate is MessagingDestination.GroupDirectMessage -> candidate.conversationId.value == destinationId
                            else -> false
                        }
                    } ?: throw ScenarioBlocked("Destination did not resolve to exactly one canonical match; no message was sent.")
                    is ConnectorResult.Failure -> throw ScenarioBlocked("Destination resolution failed: ${safeErrorCode(query.error)}. No message was sent.")
                }
                val body = options.required("message")
                val requestId = options.required("request-id")
                sendResult(scenario, api.sendMessage(SendMessageCommand(destination, body, requestId = requestId)))
            }
            "send-and-thread-reply" -> {
                // Both writes have independent, explicit one-shot authorizations.
                // Obtain both approvals before resolving or mutating the destination.
                requireSendAuthorization(options)
                if (!options.boolean("authorize-thread-reply")) {
                    throw ScenarioBlocked(
                        "Pass --authorize-thread-reply true with the exact reply body and request ID to authorize the second, thread-reply write.",
                    )
                }
                val kind = options.enum<DestinationKind>("destination-kind")
                val destinationId = options.required("destination-id")
                val rootBody = options.required("message")
                val replyBody = options.required("thread-reply-message")
                val rootRequestId = options.required("request-id")
                val replyRequestId = options.required("thread-request-id")
                if (rootRequestId == replyRequestId) {
                    throw ScenarioBlocked("The root send and thread reply must use different request IDs; no message was sent.")
                }
                if (!api.supportsThreadSend()) {
                    throw ScenarioBlocked("Thread replies are not available in the active runtime profile; no root message was sent.")
                }

                val resolution = api.resolveDestination(
                    DestinationQuery(workspace, kind, destinationId, limit = 100, refresh = true),
                )
                val destination = when (resolution) {
                    is ConnectorResult.Success -> resolution.value.candidates.singleOrNull()?.takeIf { candidate ->
                        when {
                            kind == DestinationKind.USER && candidate is MessagingDestination.User ->
                                candidate.userId.value == destinationId
                            kind == DestinationKind.CHANNEL && candidate is MessagingDestination.Channel ->
                                candidate.conversationId.value == destinationId
                            kind == DestinationKind.GROUP_DIRECT_MESSAGE && candidate is MessagingDestination.GroupDirectMessage ->
                                candidate.conversationId.value == destinationId
                            else -> false
                        }
                    } ?: throw ScenarioBlocked(
                        "Destination did not resolve to exactly one canonical " + kind.name + " match; no message was sent.",
                    )
                    is ConnectorResult.Failure -> throw ScenarioBlocked(
                        "Destination resolution failed: " + safeErrorCode(resolution.error) + ". No message was sent.",
                    )
                }
                // The resolver may not know Group DM members from message history.
                // The Playwright sender obtains the complete set from the live group header
                // and fails closed before sending when that provider evidence is unavailable.

                when (val rootResult = api.sendMessage(
                    SendMessageCommand(destination = destination, body = rootBody, requestId = rootRequestId),
                )) {
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, rootResult.error)
                    is ConnectorResult.Success -> {
                        val sentRoot = rootResult.value
                        val rootReference = sentRoot.message.reference
                        val replyCommand = runCatching {
                            buildSlackLiveE2EThreadReplyCommand(
                                destination = destination,
                                sentRoot = sentRoot,
                                body = replyBody,
                                requestId = replyRequestId,
                            )
                        }.getOrNull()

                        val rootAuthorMatches = sentRoot.message.author.id == api.currentUser.id &&
                            sentRoot.message.author.workspace.provider.id == workspace.provider.id &&
                            sentRoot.message.author.workspace.id == workspace.id
                        if (sentRoot.message.body != rootBody || !rootAuthorMatches || replyCommand == null) {
                            Outcome(
                                scenario,
                                "FAIL",
                                "Root message " + rootReference.id.value + " was sent, but its returned identity/body could not be safely bound to the approved destination. No thread reply was attempted; do not retry the root send.",
                            )
                        } else {
                            when (val replyResult = api.sendMessage(replyCommand)) {
                                is ConnectorResult.Failure -> {
                                    val failure = fromConnectorFailure(scenario, replyResult.error)
                                    Outcome(
                                        scenario,
                                        failure.status,
                                        "Root message " + rootReference.id.value + " is already confirmed; its thread reply was not confirmed (" + failure.detail + "). No retry was attempted.",
                                    )
                                }
                                is ConnectorResult.Success -> {
                                    val sentReply = replyResult.value.message
                                    val exactRoot = sentReply.thread?.rootMessage == rootReference
                                    val exactConversation =
                                        sentReply.reference.conversation.workspace.provider.id ==
                                            rootReference.conversation.workspace.provider.id &&
                                            sentReply.reference.conversation.workspace.id ==
                                            rootReference.conversation.workspace.id &&
                                            sentReply.reference.conversation.id == rootReference.conversation.id &&
                                            sentReply.reference.conversation.kind == rootReference.conversation.kind
                                    val replyAuthorMatches = sentReply.author.id == api.currentUser.id &&
                                        sentReply.author.workspace.provider.id == workspace.provider.id &&
                                        sentReply.author.workspace.id == workspace.id
                                    val verified = sentReply.body == replyBody &&
                                        sentReply.reference.id.value.isNotBlank() &&
                                        sentReply.reference.id != rootReference.id &&
                                        replyAuthorMatches && exactConversation && exactRoot
                                    if (verified) {
                                        Outcome(
                                            scenario,
                                            "PASS",
                                            "Root message " + rootReference.id.value + " was sent once and reply " + sentReply.reference.id.value + " was confirmed under that exact root. Distinct request IDs were used; no retries.",
                                        )
                                    } else {
                                        Outcome(
                                            scenario,
                                            "FAIL",
                                            "The thread-reply send returned a message, but its exact body/root/conversation could not be verified against root " + rootReference.id.value + ". No retry was attempted.",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            "thread-reply" -> {
                requireSendAuthorization(options)
                // Keep the legacy CHANNEL flags working, but make USER/DM and GROUP DM
                // explicit. A 1:1 DM's peer USER ID and conversation D... ID are distinct.
                val kind = options.enumOr("destination-kind", DestinationKind.CHANNEL)
                val legacyConversationId = options["conversation-id"]
                val destinationId = options["destination-id"] ?: legacyConversationId
                    ?: throw ScenarioBlocked("Missing --destination-id (or legacy --conversation-id).")
                val conversationId = options["thread-conversation-id"] ?: legacyConversationId ?: destinationId
                val conversationKind = options["thread-conversation-kind"]
                    ?.let { raw ->
                        enumValues<ConversationKind>().firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    } ?: options["conversation-kind"]?.let { raw ->
                        enumValues<ConversationKind>().firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    } ?: throw ScenarioBlocked("Missing --thread-conversation-kind (or legacy --conversation-kind).")
                val rootTimestamp = options.required("thread-root")
                val validTarget = when (kind) {
                    DestinationKind.USER ->
                        destinationId.matches(Regex("^U[A-Z0-9]{4,30}$")) &&
                            conversationId.matches(Regex("^D[A-Z0-9]{4,30}$")) &&
                            conversationKind == ConversationKind.DIRECT_MESSAGE
                    DestinationKind.CHANNEL ->
                        destinationId.matches(Regex("^C[A-Z0-9]{4,30}$")) &&
                            conversationId == destinationId &&
                            conversationKind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
                    DestinationKind.GROUP_DIRECT_MESSAGE ->
                        destinationId.matches(Regex("^G[A-Z0-9]{4,30}$")) &&
                            conversationId == destinationId &&
                            conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE
                }
                if (!validTarget || !rootTimestamp.matches(Regex("^\\d{10}\\.\\d{6}$"))) {
                    throw ScenarioBlocked("The destination kind/ID and exact thread conversation ID/root do not match.")
                }
                val conversation = ScopedConversationReference(
                    workspace = workspace,
                    id = ConversationId(conversationId),
                    kind = conversationKind,
                )
                val destination = when (kind) {
                    DestinationKind.USER -> MessagingDestination.User(workspace, dev.mariusz.sphinx.domain.UserId(destinationId))
                    DestinationKind.CHANNEL -> MessagingDestination.Channel(workspace, ConversationId(destinationId))
                    DestinationKind.GROUP_DIRECT_MESSAGE -> MessagingDestination.GroupDirectMessage(workspace, ConversationId(destinationId))
                }
                val command = SendMessageCommand(
                    destination = destination,
                    body = options.required("message"),
                    thread = ThreadReference(MessageReference(conversation, MessageId(rootTimestamp))),
                    requestId = options.required("request-id"),
                )
                sendResult(scenario, api.sendMessage(command))
            }
            "reaction" -> {
                if (!options.boolean("authorize-reaction")) {
                    throw ScenarioBlocked("Pass --authorize-reaction true with the exact message and emoji to permit one reaction operation.")
                }
                val conversationId = options.required("conversation-id")
                val kind = options.enum<ConversationKind>("conversation-kind")
                val messageId = options.required("message-id")
                val emoji = options.required("emoji")
                val action = options.enum<EmojiReactionAction>("action")
                val command = EmojiReactionCommand(
                    message = MessageReference(
                        ScopedConversationReference(workspace, ConversationId(conversationId), kind),
                        MessageId(messageId),
                    ),
                    emoji = emoji,
                    action = action,
                    requestId = options.required("request-id"),
                )
                val proposal = api.modifyReaction(command)
                when (proposal.status) {
                    dev.mariusz.sphinx.application.EmojiReactionProposalStatus.CONSUMED ->
                        if (proposal.outcome != null) {
                            Outcome(scenario, "PASS", "${action.name} confirmed for the exact target; durable request identity consumed.")
                        } else {
                            Outcome(scenario, "FAIL", proposal.failureCode ?: "Reaction outcome was not confirmed; request is non-retryable.")
                        }
                    dev.mariusz.sphinx.application.EmojiReactionProposalStatus.DENIED ->
                        Outcome(scenario, "BLOCKED", proposal.denialReason ?: "Reaction was denied by outbound authorization.")
                    dev.mariusz.sphinx.application.EmojiReactionProposalStatus.EXPIRED ->
                        Outcome(scenario, "BLOCKED", "Reaction request expired before execution.")
                    dev.mariusz.sphinx.application.EmojiReactionProposalStatus.CONFIRMING ->
                        Outcome(scenario, "BLOCKED", "Reaction request is already in flight; do not retry.")
                    dev.mariusz.sphinx.application.EmojiReactionProposalStatus.PENDING_REVIEW ->
                        Outcome(scenario, "BLOCKED", "Reaction was not executed; no durable execution claim was obtained.")
                }
            }
            else -> Outcome(scenario, "BLOCKED", "Scenario is not supported by this runner.")
        }
    }

    private suspend fun resolveCachedUserIds(
        api: SlackApplicationApi,
        query: String,
        limit: Int,
    ): Set<String>? = when (
        val result = api.resolveDestination(
            DestinationQuery(api.workspace, DestinationKind.USER, query, limit = limit, refresh = false),
        )
    ) {
        is ConnectorResult.Success -> result.value.candidates.mapNotNull { (it as? MessagingDestination.User)?.userId?.value }.toSet()
            .takeIf { it.size == result.value.candidates.size }
        is ConnectorResult.Failure -> null
    }

    private fun String.swapCase(): String = map { char ->
        when {
            char.isLowerCase() -> char.uppercaseChar()
            char.isUpperCase() -> char.lowercaseChar()
            else -> char
        }
    }.joinToString("")

    private fun sendResult(
        scenario: String,
        result: ConnectorResult<dev.mariusz.sphinx.domain.SentMessage>,
    ): Outcome = when (result) {
        is ConnectorResult.Success -> Outcome(scenario, "PASS", "One message send was confirmed; request was not retried.")
        is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
    }

    private fun fromConnectorFailure(scenario: String, error: ConnectorError): Outcome =
        when (error) {
            is ConnectorError.UnsupportedCapability,
            is ConnectorError.AuthenticationRequired,
            is ConnectorError.OutboundDenied,
            is ConnectorError.SlackReactionTargetNotConfirmed -> Outcome(scenario, "BLOCKED", safeErrorCode(error))
            is ConnectorError.ProviderUnavailable -> Outcome(scenario, if (error.retryable) "BLOCKED" else "FAIL", safeErrorCode(error))
            is ConnectorError.Failed,
            is ConnectorError.SlackReactionOutcomeUnknown -> Outcome(scenario, "FAIL", safeErrorCode(error))
        }

    private fun safeErrorCode(error: ConnectorError): String = when (error) {
        is ConnectorError.UnsupportedCapability -> "UNSUPPORTED_${error.capability.name}"
        is ConnectorError.AuthenticationRequired -> "AUTHENTICATION_REQUIRED"
        is ConnectorError.ProviderUnavailable -> error.detail ?: "PROVIDER_UNAVAILABLE"
        is ConnectorError.Failed -> error.code
        is ConnectorError.OutboundDenied -> "OUTBOUND_DENIED_${error.reason}"
        is ConnectorError.SlackReactionTargetNotConfirmed -> "REACTION_TARGET_NOT_CONFIRMED_${error.reason}"
        is ConnectorError.SlackReactionOutcomeUnknown -> "REACTION_OUTCOME_UNKNOWN_${error.reason}"
    }

    private fun requireSendAuthorization(options: Map<String, String>) {
        if (!options.boolean("authorize-send")) {
            throw ScenarioBlocked(
                "Pass --authorize-send true plus exact workspace, destination and message. The connector allowlist/audit/READ gates still apply.",
            )
        }
    }

    private fun parseArguments(args: Array<String>): Map<String, String> {
        require(args.size % 2 == 0) { "Arguments must be --name value pairs." }
        val parsed = linkedMapOf<String, String>()
        args.toList().chunked(2).forEach { pair ->
            val key = pair[0]
            require(key.startsWith("--") && key.length > 2) { "Invalid argument name: $key" }
            require(parsed.put(key.drop(2), pair[1]) == null) { "Duplicate argument: $key" }
        }
        return parsed
    }

    private fun Map<String, String>.workspaceOverride(workspace: dev.mariusz.sphinx.domain.WorkspaceReference): dev.mariusz.sphinx.domain.WorkspaceReference =
        this["query-workspace-id"]?.let { raw ->
            if (!raw.matches(Regex("^T[A-Z0-9]{6,30}$"))) {
                throw ScenarioBlocked("--query-workspace-id must be a real Slack workspace ID.")
            }
            workspace.copy(id = WorkspaceId(raw))
        } ?: workspace

    private fun Map<String, String>.required(key: String): String =
        this[key]?.takeIf(String::isNotBlank) ?: throw ScenarioBlocked("Missing --$key.")

    private fun Map<String, String>.int(key: String, default: Int): Int {
        val raw = this[key] ?: return default
        val parsed = raw.toIntOrNull() ?: throw ScenarioBlocked("--$key must be an integer.")
        if (parsed !in 1..100) throw ScenarioBlocked("--$key must be between 1 and 100.")
        return parsed
    }

    private fun Map<String, String>.intOrNull(key: String): Int? {
        val raw = this[key] ?: return null
        val parsed = raw.toIntOrNull() ?: throw ScenarioBlocked("--$key must be an integer.")
        if (parsed !in 0..100) throw ScenarioBlocked("--$key must be between 0 and 100.")
        return parsed
    }

    private inline fun <reified T : Enum<T>> Map<String, String>.enum(key: String): T =
        this[key]?.let { raw -> enumValues<T>().firstOrNull { it.name.equals(raw, ignoreCase = true) } }
            ?: throw ScenarioBlocked("Missing or invalid --$key; expected ${enumValues<T>().joinToString()}.")
    
    private inline fun <reified T : Enum<T>> Map<String, String>.enumOr(key: String, default: T): T =
        this[key]?.let { raw ->
            enumValues<T>().firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: throw ScenarioBlocked("Invalid --$key; expected ${enumValues<T>().joinToString()}.")
        } ?: default

    private fun Map<String, String>.boolean(key: String): Boolean {
        val raw = this[key] ?: return false
        return raw.toBooleanStrictOrNull()
            ?: throw ScenarioBlocked("--$key must be true or false.")
    }

    private fun writeJUnitReport(path: Path, outcomes: List<Outcome>) {
        Files.createDirectories(path.parent)
        val failures = outcomes.count { it.status == "FAIL" }
        val skipped = outcomes.count { it.status == "BLOCKED" || it.status == "NOT_RUN" }
        val content = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append("""<testsuite name="sphinx-live-e2e" tests="${outcomes.size}" failures="$failures" skipped="$skipped">""").append('\n')
            outcomes.forEach { outcome ->
                append("""  <testcase classname="sphinx.live.e2e" name="${xml(outcome.scenario)}">""").append('\n')
                when (outcome.status) {
                    "FAIL" -> append("""    <failure message="${xml(outcome.detail)}"/>""").append('\n')
                    "BLOCKED", "NOT_RUN" -> append("""    <skipped message="${xml(outcome.detail)}"/>""").append('\n')
                }
                append("  </testcase>\n")
            }
            append("</testsuite>\n")
        }
        Files.writeString(path, content)
    }

    private fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}

/**
 * Builds the second half of a send-then-reply E2E scenario from the provider-confirmed
 * result of its first send. Never guesses a root timestamp or substitutes a conversation.
 */
internal fun buildSlackLiveE2EThreadReplyCommand(
    destination: MessagingDestination,
    sentRoot: SentMessage,
    body: String,
    requestId: String,
): SendMessageCommand {
    require(body.isNotBlank()) { "Thread-reply body must not be blank" }
    require(requestId.isNotBlank()) { "Thread-reply request ID must not be blank" }

    val root = sentRoot.message
    val rootReference = root.reference
    val conversation = rootReference.conversation
    require(root.thread == null) { "The first send must return a top-level message, not an existing thread reply" }
    require(
        conversation.workspace.provider.id == destination.workspace.provider.id &&
            conversation.workspace.id == destination.workspace.id,
    ) { "The returned root belongs to a different provider workspace" }

    val destinationMatches = when (destination) {
        is MessagingDestination.User ->
            conversation.kind == ConversationKind.DIRECT_MESSAGE
        is MessagingDestination.Channel ->
            conversation.id == destination.conversationId &&
                conversation.kind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
        is MessagingDestination.GroupDirectMessage ->
            conversation.id == destination.conversationId &&
                conversation.kind == ConversationKind.GROUP_DIRECT_MESSAGE
    }
    require(destinationMatches) { "The returned root does not belong to the exact approved destination" }

    return SendMessageCommand(
        destination = destination,
        body = body,
        thread = ThreadReference(rootReference),
        requestId = requestId,
    )
}
