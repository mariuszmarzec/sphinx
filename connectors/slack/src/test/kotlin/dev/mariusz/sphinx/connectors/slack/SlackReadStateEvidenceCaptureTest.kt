package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackReadStateEvidenceCaptureTest {
    @Test
    fun `capture returns structural metadata without message content labels urls or identifiers`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="/archives/C1234567/p1794935736924989"
                               aria-label="Unread cat thread with private title">Private cat title</a>
                            <div data-qa="message_container" data-msg-ts="1794935736.924989">
                              <div data-qa="message_content">Private message body must not be exported</div>
                              <button data-qa="message_sender_name">Private sender name</button>
                              <div data-qa="PrivateSenderName"
                                   data-testid="ConfidentialProjectAlpha"
                                   class="PrivatePersonName"
                                   role="PrivateRole">Additional private value</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(page)
                assertEquals(1, capture.threadsMarkerCount)
                assertEquals(1, capture.candidateListCount)
                assertEquals(1, capture.rows.size)

                val row = capture.rows.single().jsonObject
                assertEquals(1, row["visibleIndex"]?.jsonPrimitive?.content?.toInt())
                assertEquals(1, row["messageContainerCount"]?.jsonPrimitive?.content?.toInt())
                assertEquals(1, row["archiveLinkCount"]?.jsonPrimitive?.content?.toInt())

                val serialized = capture.rows.toString()
                assertTrue(serialized.contains("contains-unread"))
                assertFalse(serialized.contains("Private cat title"))
                assertFalse(serialized.contains("Private message body"))
                assertFalse(serialized.contains("Private sender name"))
                assertFalse(serialized.contains("PrivateSenderName"))
                assertFalse(serialized.contains("ConfidentialProjectAlpha"))
                assertFalse(serialized.contains("PrivatePersonName"))
                assertFalse(serialized.contains("PrivateRole"))
                assertFalse(serialized.contains("Additional private value"))

                val structuralNode = row["structuralNodes"]?.jsonArray
                    ?.first { node ->
                        val names = node.jsonObject["attributeNames"]?.jsonArray
                            ?.map { it.jsonPrimitive.content }.orEmpty()
                        "data-qa" in names && "data-testid" in names
                    }?.jsonObject
                    ?: error("Expected the sanitized structural node")
                assertEquals("null", structuralNode["dataQa"].toString())
                assertEquals("null", structuralNode["dataTestId"].toString())
                assertEquals("null", structuralNode["role"].toString())
                assertEquals(0, structuralNode["classFingerprints"]?.jsonArray?.size ?: -1)
                assertFalse(serialized.contains("C1234567"))
                assertFalse(serialized.contains("1794935736.924989"))
                assertFalse(serialized.contains("/archives/"))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture fails closed when the global Threads marker is missing or ambiguous`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="display:none"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924989">row</a>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page)
                }

                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924989">row</a>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page)
                }
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture fails closed when multiple candidate Threads lists are visible`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924989">first</a>
                          </div>
                        </div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924990">second</a>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page)
                }
            } finally {
                browser.close()
            }
        }
    }
}
