package dev.mariusz.sphinx.automation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutomationConfigTest {
    @Test
    fun `missing automation section returns disabled defaults`() {
        val root = buildJsonObject {
            put("slack", buildJsonObject {
                put("workspaceName", "Sphinx Lab")
                put("workspaceUrl", "https://sphinx-lab.slack.com")
            })
        }

        val config = AutomationConfig.load(root)

        assertEquals(false, config.automaticMessages.enabled)
        assertEquals(false, config.automaticReplies.enabled)
        assertEquals(5, config.rateLimitPerDestination.maxRequests)
        assertEquals(60_000, config.rateLimitPerDestination.windowMillis)
        assertEquals(3, config.rateLimitPerConversation.maxRequests)
        assertEquals(60_000, config.rateLimitPerConversation.windowMillis)
        assertFalse(config.emergencyDisable)
    }

    @Test
    fun `malformed automation section returns disabled defaults`() {
        val root = buildJsonObject {
            put("outbound", buildJsonObject {
                put("automation", "not an object")
            })
        }

        val config = AutomationConfig.load(root)

        assertEquals(false, config.automaticMessages.enabled)
        assertEquals(false, config.automaticReplies.enabled)
    }

    @Test
    fun `explicit enabled toggles are parsed correctly`() {
        val root = buildJsonObject {
            put("outbound", buildJsonObject {
                put("automation", buildJsonObject {
                    put("automaticMessages", buildJsonObject {
                        put("enabled", true)
                    })
                    put("automaticReplies", buildJsonObject {
                        put("enabled", true)
                    })
                })
            })
        }

        val config = AutomationConfig.load(root)

        assertTrue(config.automaticMessages.enabled)
        assertTrue(config.automaticReplies.enabled)
    }

    @Test
    fun `explicit disabled toggles override enabled defaults`() {
        val root = buildJsonObject {
            put("outbound", buildJsonObject {
                put("automation", buildJsonObject {
                    put("automaticMessages", buildJsonObject {
                        put("enabled", false)
                    })
                    put("automaticReplies", buildJsonObject {
                        put("enabled", true)
                    })
                })
            })
        }

        val config = AutomationConfig.load(root)

        assertFalse(config.automaticMessages.enabled)
        assertTrue(config.automaticReplies.enabled)
    }

    @Test
    fun `custom rate limits are parsed correctly`() {
        val root = buildJsonObject {
            put("outbound", buildJsonObject {
                put("automation", buildJsonObject {
                    put("rateLimitPerDestination", buildJsonObject {
                        put("maxRequests", 10)
                        put("windowMillis", 30_000)
                    })
                    put("rateLimitPerConversation", buildJsonObject {
                        put("maxRequests", 5)
                        put("windowMillis", 60_000)
                    })
                })
            })
        }

        val config = AutomationConfig.load(root)

        assertEquals(10, config.rateLimitPerDestination.maxRequests)
        assertEquals(30_000, config.rateLimitPerDestination.windowMillis)
        assertEquals(5, config.rateLimitPerConversation.maxRequests)
        assertEquals(60_000, config.rateLimitPerConversation.windowMillis)
    }

    @Test
    fun `emergency disable is parsed correctly`() {
        val root = buildJsonObject {
            put("outbound", buildJsonObject {
                put("automation", buildJsonObject {
                    put("emergencyDisable", true)
                })
            })
        }

        val config = AutomationConfig.load(root)

        assertTrue(config.emergencyDisable)
    }

    @Test
    fun `partial config uses defaults for missing fields`() {
        val root = buildJsonObject {
            put("outbound", buildJsonObject {
                put("automation", buildJsonObject {
                    put("automaticMessages", buildJsonObject {
                        put("enabled", true)
                    })
                })
            })
        }

        val config = AutomationConfig.load(root)

        assertTrue(config.automaticMessages.enabled)
        assertEquals(false, config.automaticReplies.enabled) // default
    }

    @Test
    fun `feature toggle creates immutable instances`() {
        val enabled = AutomationConfig.FeatureToggle.ENABLED
        val disabled = AutomationConfig.FeatureToggle.DISABLED

        assertTrue(enabled.enabled)
        assertFalse(disabled.enabled)
    }
}