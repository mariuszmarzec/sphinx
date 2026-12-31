package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.credentials.SystemCredentialStoreFactory
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthClient
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthCredentialVault
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthScopeMatrix
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files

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

    private fun client(): SlackOAuthClient {
        val configFile = SphinxDesktopRuntime.defaultConfigFile()
        require(Files.isRegularFile(configFile)) {
            "Missing Sphinx app config: $configFile. Run the Sphinx installer first."
        }
        val root = Json.parseToJsonElement(configFile.toFile().readText()).jsonObject
        val oauth = root["slackApi"]?.jsonObject?.get("oauth")?.jsonObject
            ?: throw IllegalArgumentException(
                "Missing slackApi.oauth in sphinx.json. Set the Slack app clientId first.",
            )
        val clientId = oauth["clientId"]?.jsonPrimitive?.contentOrNull
            ?.takeIf(String::isNotBlank)
            ?.takeUnless { it.startsWith("YOUR_", ignoreCase = true) }
            ?: throw IllegalArgumentException(
                "Set slackApi.oauth.clientId in sphinx.json to the Slack app Client ID. Do not add a client secret.",
            )
        val port = oauth["redirectPort"]?.jsonPrimitive?.intOrNull ?: 8765
        val credentialStore = SystemCredentialStoreFactory.create()
        return SlackOAuthClient(
            settings = SlackOAuthSettings(
                clientId = clientId,
                userScopes = SlackOAuthScopeMatrix.USER_MESSAGING,
                redirectPort = port,
            ),
            vault = SlackOAuthCredentialVault(credentialStore),
        )
    }

    private val ACCOUNT_KEY = Regex("^T[A-Z0-9]{6,30}:U[A-Z0-9]{6,30}$")
}
