package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class SlackUiInventorySnapshotTest {
    @Test
    fun `snapshot preserves structure and safe controls but excludes private content`() {
        val privateMessage = "PRIVATE_MESSAGE_BODY_7fdc"
        val privateUser = "Private Person Name"
        val privateEmail = "person@example.invalid"
        val privateFormValue = "FORM_SECRET_91ac"
        val sessionSecret = "SESSION_SECRET_12ab"

        val html = """
            <!doctype html>
            <html>
              <body>
                <nav aria-label="Channels">
                  <a href="https://app.slack.com/client/T0CJ373PAR1/C0CHU374G8P?query=$privateMessage"
                     data-qa="channel_link" aria-current="page">
                    <span>private channel name</span>
                  </a>
                  <a href="https://app.slack.com/client/T0CJ373PAR1/D1234567890"
                     aria-label="Unread conversation with $privateUser">
                    <span>$privateUser</span>
                  </a>
                </nav>
                <main role="main">
                  <article data-qa="message_container">
                    <button aria-label="More actions for $privateUser">⋯</button>
                    <div>$privateMessage</div>
                    <span>$privateEmail</span>
                  </article>
                  <input type="text" aria-label="Search" value="$privateFormValue" />
                </main>
                <div title="$sessionSecret">decorative</div>
              </body>
            </html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1")
                val serialized = snapshot.toString()

                assertContains(serialized, "\"role\":\"main\"")
                assertContains(serialized, "\"dataQa\":\"message_container\"")
                assertContains(serialized, "\"ariaLabelKind\":\"search\"")
                assertContains(serialized, "\"ariaLabelKind\":\"more-actions\"")
                assertContains(serialized, "\"unreadDetected\":true")
                assertContains(serialized, "/client/T0CJ373PAR1/C0CHU374G8P")

                assertFalse(serialized.contains(privateMessage))
                assertFalse(serialized.contains(privateUser))
                assertFalse(serialized.contains(privateEmail))
                assertFalse(serialized.contains(privateFormValue))
                assertFalse(serialized.contains(sessionSecret))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `snapshot strips query and only keeps links inside the selected workspace`() {
        val html = """
            <html><body>
              <a href="https://app.slack.com/client/T0CJ373PAR1/C0CHU374G8P/p1795000000?search=secret">channel</a>
              <a href="https://app.slack.com/client/TOTHER99/C1234567890">other workspace</a>
              <a href="https://evil.invalid/client/T0CJ373PAR1/C1234567890">external</a>
              <main role="main">
                <div style="height: 80px; width: 180px; overflow-y: auto">
                  <div style="height: 480px; width: 100px">synthetic history</div>
                </div>
              </main>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1")
                val serialized = snapshot.toString()

                assertContains(serialized, "/client/T0CJ373PAR1/C0CHU374G8P")
                assertContains(serialized, "\"routePath\":\"/client/T0CJ373PAR1\"")
                assertFalse(serialized.contains("search=secret"))
                assertFalse(serialized.contains("TOTHER99"))
                assertFalse(serialized.contains("p1795000000"))
                assertFalse(serialized.contains("evil.invalid"))
                assertContains(serialized, "\"scrollTop\":0")
                assertContains(serialized, "\"scrollTopMax\":400")
            } finally {
                browser.close()
            }
        }
    }
}
