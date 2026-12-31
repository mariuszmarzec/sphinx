package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthClient
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException

/**
 * Explicit CLI entry points for managing Slack user credentials. Tokens are never printed.
 */
internal object SlackApiOAuthCommand {
    fun execute(arguments: List<String>): Int {
        return try {
            when (arguments.firstOrNull()) {
                "login" -> {
                    require(arguments.size == 1) { "Usage: sphinx api login" }
                    val account = client().login()
                    println("Slack user authorization completed.")
                    println("Workspace: ${account.workspaceName ?: account.workspaceId} (${account.workspaceId})")
                    println("User ID: ${account.userId}")
                    println("Scopes: ${account.scopes.sorted().joinToString(", ")}")
                    println("Credential stored in the OS credential manager.")
                    0
                }
                "accounts" -> {
                    require(arguments.size == 1) { "Usage: sphinx api accounts" }
                    val accounts = client().loadAccounts()
                    if (accounts.isEmpty()) {
                        println("No Slack API accounts are connected. Run: sphinx api login")
                    } else {
                        println("Connected Slack API accounts:")
                        accounts.sortedWith(compareBy({ it.workspaceName ?: it.workspaceId }, { it.userId })).forEach { account ->
                            println(
                                "- ${account.workspaceName ?: account.workspaceId} " +
                                    "(${account.workspaceId}) / ${account.userId} " +
                                    "[${account.scopes.size} scopes]",
                            )
                        }
                    }
                    0
                }
                "logout" -> {
                    require(arguments.size == 2) {
                        "Usage: sphinx api logout <workspace-id:user-id> (see 'sphinx api accounts')"
                    }
                    require(ACCOUNT_KEY.matches(arguments[1])) {
                        "Account key must have the form WORKSPACE_ID:USER_ID. See 'sphinx api accounts'."
                    }
                    client().logout(arguments[1])
                    println("Slack API account disconnected and its local credential removed.")
                    0
                }
                else -> {
                    System.err.println(
                        "Usage: sphinx api login | sphinx api accounts | sphinx api logout <workspace-id:user-id>",
                    )
                    2
                }
            }
        } catch (error: Exception) {
            val safeMessage = when (error) {
                is SlackOAuthException -> error.message
                else -> error.message?.takeIf { it.length <= 240 && !it.contains(Regex("xox[pboa]-|xoxe-")) }
                    ?: "Slack OAuth command failed. No credential value was printed."
            }
            System.err.println("Sphinx Slack OAuth: ${safeMessage ?: "operation failed"}")
            1
        }
    }

    private fun client(): SlackOAuthClient = SlackApiOAuthClientFactory.create()

    private val ACCOUNT_KEY = Regex("^T[A-Z0-9]{6,30}:[UW][A-Z0-9]{4,30}$")
}
