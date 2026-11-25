package dev.mariusz.sphinx.automation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Configuration for autonomous messaging automation.
 *
 * All features are disabled by default (fail-closed). Missing or malformed
 * configuration under `outbound.automation` results in disabled defaults.
 */
data class AutomationConfig(
    val automaticMessages: FeatureToggle = FeatureToggle.DISABLED,
    val automaticReplies: FeatureToggle = FeatureToggle.DISABLED,
    val rateLimitPerDestination: RateLimitConfig = RateLimitConfig(5, 60_000), // 5/min default
    val rateLimitPerConversation: RateLimitConfig = RateLimitConfig(3, 60_000), // 3/min default
    val idempotencyWindowMillis: Long = 5 * 60 * 1000, // 5 min
    val loopDetectionWindowMillis: Long = 10 * 60 * 1000, // 10 min
    val emergencyDisable: Boolean = false,
) {
    /**
     * Feature toggle that prevents accidental mutation.
     * Use the companion object constants for enabled/disabled states.
     */
    @JvmInline
    value class FeatureToggle(val enabled: Boolean) {
        companion object {
            val DISABLED = FeatureToggle(false)
            val ENABLED = FeatureToggle(true)
        }
    }

    data class RateLimitConfig(
        val maxRequests: Int,
        val windowMillis: Long,
    ) {
        init {
            require(maxRequests > 0) { "maxRequests must be positive" }
            require(windowMillis > 0) { "windowMillis must be positive" }
        }
    }

    companion object {
        /**
         * Parses automation configuration from the root JSON config object.
         * Fail-closed: any missing, malformed, or invalid config results in
         * disabled defaults.
         */
        fun load(root: JsonObject): AutomationConfig {
            val outboundObj = root["outbound"]?.jsonObject ?: return AutomationConfig()
            val automationElement = outboundObj["automation"]
                ?: return AutomationConfig() // missing section = disabled defaults

            // Fail-closed: if automation is not an object, return disabled defaults
            val automationObj = automationElement as? JsonObject ?: return AutomationConfig()

            return try {
                AutomationConfig(
                    automaticMessages = parseFeatureToggle(automationObj, "automaticMessages"),
                    automaticReplies = parseFeatureToggle(automationObj, "automaticReplies"),
                    rateLimitPerDestination = parseRateLimit(automationObj, "rateLimitPerDestination"),
                    rateLimitPerConversation = parseRateLimit(automationObj, "rateLimitPerConversation"),
                    idempotencyWindowMillis = parsePositiveLong(automationObj, "idempotencyWindowMillis", 5 * 60 * 1000),
                    loopDetectionWindowMillis = parsePositiveLong(automationObj, "loopDetectionWindowMillis", 10 * 60 * 1000),
                    emergencyDisable = automationObj["emergencyDisable"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            } catch (_: Exception) {
                // Fail-closed: any parse error → disabled defaults
                AutomationConfig()
            }
        }

        private fun parseFeatureToggle(obj: JsonObject, key: String): FeatureToggle {
            val enabled = obj[key]?.jsonObject?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: false
            return if (enabled) FeatureToggle.ENABLED else FeatureToggle.DISABLED
        }

        private fun parseRateLimit(obj: JsonObject, key: String): RateLimitConfig {
            val rateLimitObj = obj[key]?.jsonObject
                ?: return when (key) {
                    "rateLimitPerDestination" -> RateLimitConfig(5, 60_000)
                    "rateLimitPerConversation" -> RateLimitConfig(3, 60_000)
                    else -> RateLimitConfig(5, 60_000)
                }
            val maxRequests = rateLimitObj["maxRequests"]?.jsonPrimitive?.intOrNull ?: 5
            val windowMillis = rateLimitObj["windowMillis"]?.jsonPrimitive?.longOrNull ?: 60_000
            return RateLimitConfig(maxRequests, windowMillis)
        }

        private fun parsePositiveLong(obj: JsonObject, key: String, default: Long): Long {
            return obj[key]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 } ?: default
        }
    }
}

/**
 * Loads automation configuration from the root JSON config object.
 * Fail-closed: any missing, malformed, or invalid config results in disabled defaults.
 */
fun loadAutomationConfig(root: JsonObject): AutomationConfig = AutomationConfig.load(root)