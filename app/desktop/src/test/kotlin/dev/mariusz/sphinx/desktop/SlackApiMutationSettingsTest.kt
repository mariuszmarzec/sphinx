package dev.mariusz.sphinx.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SlackApiMutationSettingsTest {
    @Test
    fun `API mutations default to disabled`() {
        val root = Json.parseToJsonElement("""{"slackApi":{"oauth":{"clientId":"client"}}}""").jsonObject
        assertEquals(SlackApiMutationSettings(), SlackApiMutationSettings.from(root))
    }

    @Test
    fun `send and reaction opt ins are independent`() {
        val root = Json.parseToJsonElement(
            """{"slackApi":{"mutations":{"sendEnabled":true,"reactionsEnabled":false}}}""",
        ).jsonObject
        assertEquals(
            SlackApiMutationSettings(sendEnabled = true, reactionsEnabled = false),
            SlackApiMutationSettings.from(root),
        )
    }

    @Test
    fun `invalid mutation opt in type is rejected`() {
        val root = Json.parseToJsonElement("""{"slackApi":{"mutations":{"sendEnabled":"true"}}}""").jsonObject
        assertFailsWith<IllegalArgumentException> { SlackApiMutationSettings.from(root) }
    }
}
