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
import dev.mariusz.sphinx.domain.ThreadReference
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
        "recent",
        "history",
        "message-permalink",
        "thread-permalink",
        "threads-view",
        "read-state",
        "navigate-threads",
        "send-user",
        "send",
        "thread-reply",
        "reaction",
    )

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val options = parseArguments(args)
        val configFile = Path.of(options.required("config")).toAbsolutePath().normalize()
        val expectedWorkspaceId = options.required("workspace-id")
        val scenarios = options.required("scenario").split(',').map(String::trim).filter(String::isNotEmpty)
            .flatMap { requested ->
                if (requested != "all") {
                    listOf(requested)
                } else {
                    buildList {
                        // These three scenarios need no target-specific input and are always read-only.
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

        require(Files.isRegularFile(configFile)) { "Config file does not exist: $configFile" }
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
            runtime = SphinxDesktopRuntime.createForE2E(appDirectory, configFile)
            val api = runtime.applicationApi
                ?: throw IllegalStateException("Slack application API was not initialized; inspect the local Sphinx config.")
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
                val result = api.resolveDestination(
                    DestinationQuery(workspace, DestinationKind.USER, query, limit = options.int("limit", 20), refresh = true),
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
                        val matchTypes = directoryMatches.flatMap { it.matchedFields }.map { it.name }.toSet()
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
                            else -> Outcome(
                                scenario,
                                "PASS",
                                "Verified $count canonical USER candidate(s) against ${directoryMatches.size} directory match(es); matchedFields=${matchTypes.sorted().joinToString().ifBlank { "none" }}; liveSearchAvailable=${api.supportsLiveUserSearch}.",
                            )
                        }
                    }
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
                }
            }
            "resolve" -> {
                val kind = options.enum<DestinationKind>("destination-kind")
                val query = options.required("query")
                val result = api.resolveDestination(
                    DestinationQuery(workspace, kind, query, limit = options.int("limit", 20), refresh = true),
                )
                when (result) {
                    is ConnectorResult.Success -> {
                        val count = result.value.candidates.size
                        val expected = options.intOrNull("expect-count")
                        if (expected != null && count != expected) Outcome(scenario, "FAIL", "Expected $expected candidate(s), received $count.")
                        else Outcome(scenario, "PASS", "Resolved $count candidate(s) for $kind.")
                    }
                    is ConnectorResult.Failure -> fromConnectorFailure(scenario, result.error)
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
                    is ConnectorResult.Success -> Outcome(scenario, "PASS", "Read ${result.value.messages.size} message(s); nextPage=${result.value.nextCursor != null}.")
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
                    is ConnectorResult.Success -> Outcome(
                        scenario,
                        "PASS",
                        "Read ${result.value.messages.size} message(s); nextPage=${result.value.nextCursor != null}.",
                    )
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
                    Outcome(scenario, "PASS", "Read ${snapshot.entries.size} visible Threads root(s) without navigation.")
                }
            }
            "read-state" -> {
                when (val result = api.readConversationReadStatesNow()) {
                    is ConnectorResult.Success -> {
                        val states = result.value
                        Outcome(
                            scenario,
                            "PASS",
                            "Read ${states.size} sidebar state(s): READ=${states.count { it.readState.name == "READ" }}, UNREAD=${states.count { it.readState.name == "UNREAD" }}, UNKNOWN=${states.count { it.readState.name == "UNKNOWN" }}.",
                        )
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
            "thread-reply" -> {
                requireSendAuthorization(options)
                val channelId = options.required("conversation-id")
                val conversationKind = options.enum<ConversationKind>("conversation-kind")
                if (conversationKind != ConversationKind.PUBLIC_CHANNEL && conversationKind != ConversationKind.PRIVATE_CHANNEL) {
                    throw ScenarioBlocked("Thread replies require a public or private channel.")
                }
                val rootTimestamp = options.required("thread-root")
                val conversation = ScopedConversationReference(workspace, ConversationId(channelId), conversationKind)
                val destination = MessagingDestination.Channel(workspace, ConversationId(channelId), channelName = null)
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
