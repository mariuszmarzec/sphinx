package dev.mariusz.sphinx.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves the minimal live E2E command from the user's existing workspace config.
 *
 * The defaults are intentionally read-only. User lookup targets the configured current user by
 * canonical ID, avoiding hardcoded workspace/member IDs while still exercising exact-ID search.
 */
internal data class SlackLiveE2EDefaults(
    val workspaceId: String,
    val options: Map<String, String>,
) {
    companion object {
        private const val DEFAULT_SCENARIOS =
            "resolve-user,recent,threads-view,read-state"
        private const val DEFAULT_SCENARIOS_WITHOUT_USER =
            "recent,threads-view,read-state"

        fun fromConfig(
            configFile: Path,
            suppliedOptions: Map<String, String>,
        ): SlackLiveE2EDefaults {
            require(Files.isRegularFile(configFile)) { "Config file does not exist: $configFile" }

            val root = Json.parseToJsonElement(Files.readString(configFile)).jsonObject
            val workspace = root["workspace"]?.jsonObject
                ?: error("Workspace config must contain a 'workspace' object.")

            val configuredWorkspaceId = workspace["id"]?.jsonPrimitive?.contentOrNull
                ?.takeIf(String::isNotBlank)
                ?: error("Workspace config must define workspace.id.")
            require(configuredWorkspaceId.matches(Regex("^T[A-Z0-9]{6,30}$"))) {
                "Workspace config workspace.id must be a Slack workspace/team ID."
            }

            val currentUserId = workspace["currentUserId"]?.jsonPrimitive?.contentOrNull
                ?.takeIf(String::isNotBlank)
            require(currentUserId == null || currentUserId.matches(Regex("^U[A-Z0-9]{6,30}$"))) {
                "Workspace config workspace.currentUserId must be a Slack member ID."
            }

            val resolved = suppliedOptions.toMutableMap()
            val expectedWorkspaceId = resolved["workspace-id"]?.takeIf(String::isNotBlank)
                ?: configuredWorkspaceId
            resolved["workspace-id"] = expectedWorkspaceId

            val userQueryWasSupplied = !resolved["user-query"].isNullOrBlank()
            if (resolved["scenario"].isNullOrBlank()) {
                resolved["scenario"] = if (currentUserId != null || userQueryWasSupplied) {
                    DEFAULT_SCENARIOS
                } else {
                    DEFAULT_SCENARIOS_WITHOUT_USER
                }
            }

            if (!userQueryWasSupplied && currentUserId != null) {
                resolved["user-query"] = currentUserId
                if (resolved["expect-user-id"].isNullOrBlank()) {
                    resolved["expect-user-id"] = currentUserId
                }
            }

            return SlackLiveE2EDefaults(
                workspaceId = expectedWorkspaceId,
                options = resolved.toMap(),
            )
        }
    }
}
