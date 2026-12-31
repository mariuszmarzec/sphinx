package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.credentials.CredentialStore
import dev.mariusz.sphinx.credentials.SystemCredentialStoreFactory
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthClient
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthCredentialVault
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthScopeMatrix
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/** One configuration path and one exact account vault shared by CLI and API runtime. */
internal object SlackApiOAuthClientFactory {
    fun create(
        configFile: Path = SphinxDesktopRuntime.defaultConfigFile(),
        credentialStore: CredentialStore = SystemCredentialStoreFactory.create(),
    ): SlackOAuthClient {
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
        return SlackOAuthClient(
            settings = SlackOAuthSettings(
                clientId = clientId,
                userScopes = SlackOAuthScopeMatrix.USER_MESSAGING,
                redirectPort = port,
            ),
            vault = SlackOAuthCredentialVault(credentialStore),
        )
    }
}
