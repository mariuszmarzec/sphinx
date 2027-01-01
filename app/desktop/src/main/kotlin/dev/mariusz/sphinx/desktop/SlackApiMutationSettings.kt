package dev.mariusz.sphinx.desktop

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Explicit opt-in switches for Slack Web API mutations.
 *
 * Read and directory capabilities may be available immediately after OAuth login, but
 * sending and reactions remain off until the operator explicitly enables each operation.
 * The shared outbound allowlist and durable audit are still mandatory after opt-in.
 */
internal data class SlackApiMutationSettings(
    val sendEnabled: Boolean = false,
    val reactionsEnabled: Boolean = false,
) {
    companion object {
        fun from(root: JsonObject): SlackApiMutationSettings {
            val mutations = root["slackApi"]?.let { runCatching { it.jsonObject["mutations"]?.jsonObject }.getOrNull() }
                ?: return SlackApiMutationSettings()

            fun flag(name: String): Boolean {
                val value = mutations[name] ?: return false
                val primitive = value as? JsonPrimitive
                    ?: throw IllegalArgumentException("slackApi.mutations.$name must be a JSON boolean")
                require(!primitive.isString) {
                    "slackApi.mutations.$name must be a JSON boolean, not a string"
                }
                return primitive.booleanOrNull
                    ?: throw IllegalArgumentException("slackApi.mutations.$name must be a JSON boolean")
            }

            return SlackApiMutationSettings(
                sendEnabled = flag("sendEnabled"),
                reactionsEnabled = flag("reactionsEnabled"),
            )
        }
    }
}
