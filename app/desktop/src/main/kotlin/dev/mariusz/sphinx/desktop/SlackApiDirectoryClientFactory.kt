package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryClient
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import dev.mariusz.sphinx.slackapi.http.OAuthSlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthClient
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException
import dev.mariusz.sphinx.slackapi.unread.SlackApiUnreadClient
import dev.mariusz.sphinx.slackapi.features.SlackApiWorkspaceFeaturesClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves the selected Slack OAuth account using the workspace's explicit
 * workspace.id/currentUserId pair. It never picks an arbitrary connected account.
 */
internal data class SlackApiDirectoryContext(
    val workspaceId: String,
    val currentUserId: String,
    val accountKey: String,
    val directory: SlackApiDirectoryClient,
    val unread: SlackApiUnreadClient,
    val features: SlackApiWorkspaceFeaturesClient,
    val api: SlackWebApiClient,
)

internal object SlackApiDirectoryClientFactory {
    fun create(
        oauthClient: SlackOAuthClient,
        workspaceConfigFile: Path = SphinxDesktopRuntime.defaultWorkspaceConfigFile(),
    ): SlackApiDirectoryContext {
        require(Files.isRegularFile(workspaceConfigFile)) {
            "Missing Sphinx workspace config: $workspaceConfigFile. Configure workspace.json first."
        }
        val root = Json.parseToJsonElement(workspaceConfigFile.toFile().readText()).jsonObject
        val workspace = root["workspace"]?.jsonObject
            ?: throw IllegalArgumentException("workspace.json is missing the workspace object")
        require(workspace["provider"]?.jsonPrimitive?.contentOrNull == "slack") {
            "sphinx api requires workspace.provider=slack"
        }
        val workspaceId = workspace["id"]?.jsonPrimitive?.contentOrNull
            ?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("workspace.id is required for Slack API mode")
        val currentUserId = workspace["currentUserId"]?.jsonPrimitive?.contentOrNull
            ?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("workspace.currentUserId is required for Slack API mode")
        val accountKey = "$workspaceId:$currentUserId"
        val account = oauthClient.loadAccount(accountKey)
            ?.takeIf { it.workspaceId == workspaceId && it.userId == currentUserId }
            ?: throw SlackOAuthException(
                "No Slack OAuth account matches workspace.id and workspace.currentUserId. Run 'sphinx api login'.",
                errorCode = "AUTHENTICATION_REQUIRED",
            )
        val client = SlackWebApiClient(
            workspaceId = workspaceId,
            tokenProvider = OAuthSlackAccessTokenProvider(oauthClient, account.accountKey),
        )
        return SlackApiDirectoryContext(
            workspaceId = workspaceId,
            currentUserId = currentUserId,
            accountKey = accountKey,
            directory = SlackApiDirectoryClient(workspaceId, client),
            unread = SlackApiUnreadClient(workspaceId, client),
            features = SlackApiWorkspaceFeaturesClient(workspaceId, client),
            api = client,
        )
    }
}
