package dev.mariusz.sphinx.automation

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Configuration for autonomous messaging automation.
 *
 * Automatic messaging and replies are enabled by default and intentionally remain enabled
 * regardless of per-feature JSON toggles. The emergencyDisable kill switch remains authoritative.
 * Rate limits and the outbound allowlist continue to govern every attempted message.
 *
 * @see load for the single-source parser.
 */
data class AutomationConfig(
    val automaticMessages: FeatureToggle = FeatureToggle.ENABLED,
    val automaticReplies: FeatureToggle = FeatureToggle.ENABLED,
    val rateLimitPerDestination: RateLimitConfig = RateLimitConfig(5, 60_000), // 5/min default
    val rateLimitPerConversation: RateLimitConfig = RateLimitConfig(3, 60_000), // 3/min default
    val idempotencyWindowMillis: Long = 5 * 60 * 1000, // 5 min
    val loopDetectionWindowMillis: Long = 10 * 60 * 1000, // 10 min
    val emergencyDisable: Boolean = false,
) {
    /**
     * Explicit feature-toggle value. Repository defaults force both automation types on;
     * the emergencyDisable switch remains the supported global stop control.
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
         *
         * Automatic messages and replies are forced on regardless of their JSON
         * enabled values. Missing or malformed rate-limit values fall back to
         * defaults. emergencyDisable is parsed separately and remains authoritative.
         */
        fun load(root: JsonObject): AutomationConfig {
            return try {
                val outboundElement = root["outbound"]
                    ?: return AutomationConfig() // missing section = always-on feature defaults
                val outboundObj = outboundElement as? JsonObject ?: return AutomationConfig()
                val automationElement = outboundObj["automation"]
                    ?: return AutomationConfig() // missing section = always-on feature defaults
                val automationObj = automationElement as? JsonObject ?: return AutomationConfig()

                AutomationConfig(
                    automaticMessages = FeatureToggle.ENABLED,
                    automaticReplies = FeatureToggle.ENABLED,
                    rateLimitPerDestination = parseRateLimit(automationObj, "rateLimitPerDestination", defaultMax = 5),
                    rateLimitPerConversation = parseRateLimit(automationObj, "rateLimitPerConversation", defaultMax = 3),
                    idempotencyWindowMillis = parsePositiveLong(automationObj, "idempotencyWindowMillis", 5 * 60 * 1000),
                    loopDetectionWindowMillis = parsePositiveLong(automationObj, "loopDetectionWindowMillis", 10 * 60 * 1000),
                    emergencyDisable = parseEmergencyDisable(automationObj),
                )
            } catch (_: Exception) {
                // Keep the requested always-enabled feature defaults; malformed values cannot
                // silently change the emergency-disable kill switch from its default-off state.
                AutomationConfig()
            }
        }

        /**
         * Parses a rate limit section. Absent → key-specific defaults. Present
         * but malformed → throws so the outer caller returns safe defaults.
         */
        private fun parseRateLimit(obj: JsonObject, key: String, defaultMax: Int): RateLimitConfig {
            val element = obj[key]
            if (element == null) {
                return RateLimitConfig(defaultMax, 60_000)
            }
            val rateLimitObj = element as? JsonObject
                ?: throw IllegalArgumentException("$key must be an object, got ${element::class.simpleName}")
            val maxRequestsElement = rateLimitObj["maxRequests"]
            val windowMillisElement = rateLimitObj["windowMillis"]
            val maxRequests = when {
                maxRequestsElement == null -> defaultMax
                else -> (maxRequestsElement as? JsonPrimitive)?.intOrNull
                    ?: throw IllegalArgumentException("$key.maxRequests must be an integer, got ${maxRequestsElement::class.simpleName}")
            }
            val windowMillis = when {
                windowMillisElement == null -> 60_000L
                else -> (windowMillisElement as? JsonPrimitive)?.longOrNull
                    ?: throw IllegalArgumentException("$key.windowMillis must be a long integer, got ${windowMillisElement::class.simpleName}")
            }
            return RateLimitConfig(maxRequests, windowMillis)
        }

        /**
         * Parses a positive long value. Absent → default. Present but
         * non-positive or non-numeric → throws so the outer caller returns
         * safe default values.
         */
        private fun parsePositiveLong(obj: JsonObject, key: String, default: Long): Long {
            val element = obj[key] ?: return default
            val value = (element as? JsonPrimitive)?.longOrNull
                ?: throw IllegalArgumentException("$key must be a positive long integer, got ${element::class.simpleName}")
            if (value <= 0) {
                throw IllegalArgumentException("$key must be positive, got $value")
            }
            return value
        }

        /**
         * Parses the emergency-disable kill switch. Absent → false (no
         * emergency disable active). Present but not a boolean → throws; the
         * outer parser falls back to the default-off kill switch.
         */
        private fun parseEmergencyDisable(obj: JsonObject): Boolean {
            val element = obj["emergencyDisable"] ?: return false
            val value = (element as? JsonPrimitive)?.booleanOrNull
                ?: throw IllegalArgumentException("emergencyDisable must be a boolean, got ${element::class.simpleName}")
            return value
        }
    }
}

/**
 * Loads automation configuration from the root JSON config object.
 * Both automation types default to enabled; emergencyDisable remains the explicit kill switch.
 */
fun loadAutomationConfig(root: JsonObject): AutomationConfig = AutomationConfig.load(root)