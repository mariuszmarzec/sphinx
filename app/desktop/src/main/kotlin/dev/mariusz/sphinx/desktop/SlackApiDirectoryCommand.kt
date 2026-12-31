package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.slackapi.directory.SlackApiConversation
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversationKind
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversationSearchResult
import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryPage
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversationSearchResult
import dev.mariusz.sphinx.slackapi.directory.SlackApiResolutionStatus
import dev.mariusz.sphinx.slackapi.directory.SlackApiUserSearchResult
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException
import dev.mariusz.sphinx.slackapi.http.SlackApiException

/**
 * CLI commands use exactly the same SlackApiDirectoryClient and account-selection factory as
 * the API-mode MCP adapter. The configured workspace/user pair selects one credential.
 */
internal object SlackApiDirectoryCommand {
    fun execute(arguments: List<String>): Int = try {
        when (arguments.firstOrNull()) {
            "users" -> runUsers(arguments.drop(1))
            "resolve" -> runResolve(arguments.drop(1))
            "conversations" -> runConversations(arguments.drop(1))
            "open" -> runOpen(arguments.drop(1))
            else -> usage()
        }
    } catch (error: SlackApiException) {
        System.err.println("Sphinx Slack API: ${error.message ?: error.code.name}")
        1
    } catch (error: SlackOAuthException) {
        System.err.println("Sphinx Slack API: ${error.message ?: "OAuth is not configured"}")
        1
    } catch (error: IllegalArgumentException) {
        System.err.println("Sphinx Slack API: ${error.message ?: "invalid arguments"}")
        2
    } catch (error: Exception) {
        val safeMessage = error.message
            ?.takeIf { it.length <= 240 && !it.contains(Regex("xox[pboa]-|xoxe-")) }
            ?: "Slack API directory operation failed. No credential value was printed."
        System.err.println("Sphinx Slack API: $safeMessage")
        1
    }

    private fun runUsers(arguments: List<String>): Int {
        val query = arguments.firstOrNull()?.takeIf(String::isNotBlank)
            ?: return usage("Usage: sphinx api users <query> [--limit <1..100>]")
        val limit = parseLimit(arguments.drop(1))
        printUserResult(directory().searchUsers(query, limit))
        return 0
    }

    private fun runResolve(arguments: List<String>): Int {
        val kind = parseKind(arguments.firstOrNull())
            ?: return usage("Usage: sphinx api resolve <user|channel|im|mpim> <query> [--limit <1..100>]")
        val query = arguments.getOrNull(1)?.takeIf(String::isNotBlank)
            ?: return usage("Usage: sphinx api resolve <user|channel|im|mpim> <query> [--limit <1..100>]")
        val limit = parseLimit(arguments.drop(2))
        val directory = directory()
        when (kind) {
            ResolutionKind.USER -> printUserResult(directory.searchUsers(query, limit))
            ResolutionKind.CHANNEL -> printConversationResult(
                directory.searchConversations(query, SlackApiConversationKind.CHANNEL, limit),
            )
            ResolutionKind.DIRECT_MESSAGE -> printConversationResult(
                directory.searchConversations(query, SlackApiConversationKind.DIRECT_MESSAGE, limit),
            )
            ResolutionKind.GROUP_DIRECT_MESSAGE -> printConversationResult(
                directory.searchConversations(query, SlackApiConversationKind.GROUP_DIRECT_MESSAGE, limit),
            )
        }
        return 0
    }

    private fun runConversations(arguments: List<String>): Int {
        val type = arguments.firstOrNull()
        val kind = parseConversationKind(type)
            ?: return usage("Usage: sphinx api conversations <channel|im|mpim|all> [query] [--limit <1..100>]")
        val query = arguments.getOrNull(1)?.takeIf { !it.startsWith("--") }
        val limitArgs = if (query == null) arguments.drop(1) else arguments.drop(2)
        val limit = parseLimit(limitArgs)
        val directory = directory()
        val allKindsRequested = type.equals("all", ignoreCase = true)
        if (query != null && allKindsRequested) {
            val page = directory.listConversations(kinds = SlackApiConversationKind.entries.toSet())
            val normalized = query.removePrefix("#")
            val exactId = page.items.filter { it.id.equals(query, ignoreCase = true) }
            val exactName = if (exactId.isEmpty()) page.items.filter {
                it.name?.removePrefix("#")?.equals(normalized, ignoreCase = true) == true
            } else emptyList()
            val partial = if (exactId.isEmpty() && exactName.isEmpty()) page.items.filter {
                it.name?.contains(normalized, ignoreCase = true) == true
            } else emptyList()
            val matches = (exactId.ifEmpty { exactName.ifEmpty { partial } })
                .sortedWith(compareBy<SlackApiConversation> { it.name.orEmpty().lowercase() }.thenBy { it.id })
                .take(limit)
            val status = when {
                !page.isComplete -> SlackApiResolutionStatus.INCOMPLETE
                matches.isEmpty() -> SlackApiResolutionStatus.NOT_FOUND
                matches.size == 1 -> SlackApiResolutionStatus.UNIQUE
                else -> SlackApiResolutionStatus.AMBIGUOUS
            }
            printConversationResult(
                SlackApiConversationSearchResult(query, matches, status, page.isComplete, page.nextCursor),
            )
        } else if (query != null) {
            printConversationResult(directory.searchConversations(query, kind, limit))
        } else {
            val kinds = if (allKindsRequested) SlackApiConversationKind.entries.toSet() else setOf(kind)
            printConversationPage(directory.listConversations(kinds = kinds), limit)
        }
        return 0
    }

    private fun runOpen(arguments: List<String>): Int {
        val rawIds = arguments.firstOrNull()?.takeIf(String::isNotBlank)
            ?: return usage("Usage: sphinx api open <user-id[,user-id...]> [--allow-create]")
        val allowCreate = when (arguments.drop(1)) {
            emptyList<String>() -> false
            listOf("--allow-create") -> true
            else -> return usage("Usage: sphinx api open <user-id[,user-id...]> [--allow-create]")
        }
        val userIds = rawIds.split(',').map(String::trim).filter(String::isNotBlank)
        require(userIds.isNotEmpty()) { "At least one canonical Slack user ID is required." }
        val conversation = directory().openDirectConversation(
            userIds = userIds,
            preventCreation = !allowCreate,
        )
        println("status: OPENED")
        println("kind: ${conversation.kind}")
        println("conversationId: ${conversation.id}")
        conversation.name?.let { println("name: $it") }
        println("preventCreation: ${!allowCreate}")
        return 0
    }

    private fun directory() = SlackApiDirectoryClientFactory.create(
        oauthClient = SlackApiOAuthClientFactory.create(),
    ).directory

    private fun parseLimit(arguments: List<String>): Int {
        if (arguments.isEmpty()) return 20
        require(arguments.size == 2 && arguments[0] == "--limit") {
            "Only the optional --limit <1..100> argument is supported."
        }
        return arguments[1].toIntOrNull()?.takeIf { it in 1..100 }
            ?: throw IllegalArgumentException("--limit must be an integer between 1 and 100.")
    }

    private enum class ResolutionKind { USER, CHANNEL, DIRECT_MESSAGE, GROUP_DIRECT_MESSAGE }

    private fun parseKind(value: String?): ResolutionKind? = when (value?.lowercase()) {
        "user", "users" -> ResolutionKind.USER
        "channel", "channels" -> ResolutionKind.CHANNEL
        "im", "dm" -> ResolutionKind.DIRECT_MESSAGE
        "mpim", "group", "group-dm" -> ResolutionKind.GROUP_DIRECT_MESSAGE
        else -> null
    }

    private fun parseConversationKind(value: String?): SlackApiConversationKind? = when (value?.lowercase()) {
        "channel", "channels" -> SlackApiConversationKind.CHANNEL
        "im", "dm" -> SlackApiConversationKind.DIRECT_MESSAGE
        "mpim", "group", "group-dm" -> SlackApiConversationKind.GROUP_DIRECT_MESSAGE
        "all" -> SlackApiConversationKind.CHANNEL
        else -> null
    }

    private fun printUserResult(result: SlackApiUserSearchResult) {
        printHeader(result.status, result.isComplete, result.nextCursor)
        println("query: ${result.query}")
        println("matches: ${result.matches.size}")
        result.matches.forEach { match ->
            val user = match.user
            val label = user.displayName ?: user.realName ?: user.username
            println("- $label (${user.id}) username=${user.username} match=${match.matchType}")
        }
    }

    private fun printConversationResult(result: SlackApiConversationSearchResult) {
        printHeader(result.status, result.isComplete, result.nextCursor)
        println("query: ${result.query}")
        println("conversations: ${result.conversations.size}")
        result.conversations.forEach(::printConversation)
    }

    private fun printConversationPage(
        page: SlackApiDirectoryPage<SlackApiConversation>,
        limit: Int,
    ) {
        println("status: LISTED")
        println("complete: ${page.isComplete}")
        page.nextCursor?.let { println("nextCursor: $it") }
        println("conversations: ${page.items.size}")
        page.items.take(limit).forEach(::printConversation)
    }

    private fun printConversation(conversation: SlackApiConversation) {
        val label = conversation.name?.let { " name=$it" }.orEmpty()
        println("- ${conversation.kind} ${conversation.id}$label archived=${conversation.isArchived}")
    }

    private fun printHeader(
        status: SlackApiResolutionStatus,
        complete: Boolean,
        nextCursor: String?,
    ) {
        println("status: ${status}")
        println("complete: ${complete}")
        nextCursor?.let { println("nextCursor: $it") }
    }

    private fun usage(message: String = "Usage: sphinx api users|resolve|conversations|open ..."): Int {
        System.err.println(message)
        return 2
    }
}
