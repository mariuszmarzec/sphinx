package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tukaani.xz.XZInputStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaywrightSlackCapturedWorkspaceArchiveTest {
    @Test
    fun validatesEveryCapturedStateAsSanitizedOfflineDom() {
        val archive = requireNotNull(
            javaClass.getResourceAsStream("/slack/captured-workspace-fixtures.tar.xz"),
        ) { "Captured Slack workspace fixture archive is missing" }
        val tarBytes = XZInputStream(archive).use { it.readBytes() }
        val files = readTarFiles(tarBytes)

        val manifestBytes = assertNotNull(files["manifest.json"], "Fixture manifest is missing")
        val manifest = Json.parseToJsonElement(
            String(manifestBytes, StandardCharsets.UTF_8),
        ).jsonObject
        assertEquals(2, manifest.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals(
            "sanitized-slack-dom-with-capture-map",
            manifest.getValue("fixtureKind").jsonPrimitive.content,
        )
        assertEquals(53, manifest.getValue("stateCount").jsonPrimitive.int)
        assertFalse(manifest.getValue("textContentPreserved").jsonPrimitive.boolean)
        assertFalse(manifest.getValue("dynamicAttributeValuesPreserved").jsonPrimitive.boolean)
        assertTrue(manifest.getValue("structuralSelectorsPreserved").jsonPrimitive.boolean)
        listOf(
            "scriptsIncluded",
            "stylesIncluded",
            "tracesIncluded",
            "networkEventsIncluded",
            "browserProfileIncluded",
        ).forEach { key -> assertFalse(manifest.getValue(key).jsonPrimitive.boolean, "$key must be false") }

        val states = manifest.getValue("states").jsonArray
        assertEquals(53, states.size)
        assertEquals(55, files.size, "Expected 53 HTML states, manifest and index")
        val index = String(assertNotNull(files["index.html"]), StandardCharsets.UTF_8)
        assertTrue(index.contains("53 anonymized static DOM snapshots"))

        val expectedFiles = states.mapIndexed { index, element ->
            val state = element.jsonObject
            val file = state.getValue("file").jsonPrimitive.content
            assertEquals("state-%03d".format(index + 1), state.getValue("id").jsonPrimitive.content)
            assertEquals(index + 1, state.getValue("sequence").jsonPrimitive.int)
            assertTrue(Regex("state-\\d{3}-scenario-\\d{3}\\.html").matches(file), file)
            assertTrue(state.getValue("surface").jsonPrimitive.content.isNotBlank())
            val route = state.getValue("normalizedRoute").jsonPrimitive.content
            assertTrue(route == "/client/{workspace}" || route.startsWith("/client/{workspace}/"), route)
            file
        }.toSet()
        assertEquals(53, expectedFiles.size)
        assertEquals(expectedFiles + setOf("manifest.json", "index.html"), files.keys)

        val forbidden = listOf(
            Regex("\\b(?:T|C|D|G|U|W)[A-Z0-9]{8,}\\b"),
            Regex("(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}"),
            Regex("(?i)(?:xox[baprs]-[a-z0-9-]{8,}|bearer\\s+[a-z0-9._-]{8,})"),
            Regex("\\b\\d{10}(?:\\.\\d{1,9})?\\b"),
            Regex("(?i)<\\s*(?:script|style|noscript|template|iframe|object|embed|meta|link)\\b"),
            Regex("(?i)\\son[a-z]+\\s*="),
        )

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val requests = mutableListOf<String>()
                page.onRequest { request -> requests += request.url() }

                states.forEach { element ->
                    val file = element.jsonObject.getValue("file").jsonPrimitive.content
                    val html = String(
                        assertNotNull(files[file], "Manifest references missing fixture $file"),
                        StandardCharsets.UTF_8,
                    )
                    forbidden.forEachIndexed { index, pattern ->
                        assertFalse(pattern.containsMatchIn(html), "Privacy/safety rule $index failed for $file")
                    }

                    page.setContent(html)
                    assertEquals("Sphinx fixture", page.title(), "Unexpected title in $file")
                    assertEquals(1, page.locator("body").count(), "Fixture body did not load for $file")
                    assertTrue(
                        page.locator("[data-qa], [data-testid], [role]").count() > 0,
                        "No structural DOM hooks survived in $file",
                    )
                }
                assertTrue(requests.isEmpty(), "Static snapshots must not issue network requests: $requests")
            } finally {
                browser.close()
            }
        }
    }

    private fun readTarFiles(bytes: ByteArray): Map<String, ByteArray> {
        val files = linkedMapOf<String, ByteArray>()
        var offset = 0
        while (offset + TAR_BLOCK_SIZE <= bytes.size) {
            val header = bytes.copyOfRange(offset, offset + TAR_BLOCK_SIZE)
            if (header.all { it == 0.toByte() }) break

            val name = header.tarString(0, 100)
            val prefix = header.tarString(345, 155)
            val path = if (prefix.isBlank()) name else "$prefix/$name"
            val size = header.tarOctal(124, 12)
            val dataStart = offset + TAR_BLOCK_SIZE
            val dataEnd = dataStart + size
            require(
                path.isNotBlank() && !path.startsWith('/') &&
                    path.split('/').none { it == ".." } && size >= 0,
            ) { "Unsafe tar entry: $path" }
            require(dataEnd <= bytes.size) { "Truncated tar entry: $path" }

            val type = header[156].toInt().toChar()
            require(type == '\u0000' || type == '0') { "Unsupported tar entry type '$type': $path" }
            require(files.put(path, bytes.copyOfRange(dataStart, dataEnd)) == null) {
                "Duplicate tar path: $path"
            }
            offset = dataStart + ((size + TAR_BLOCK_SIZE - 1) / TAR_BLOCK_SIZE) * TAR_BLOCK_SIZE
        }
        return files
    }

    private fun ByteArray.tarString(start: Int, length: Int): String =
        String(copyOfRange(start, start + length), StandardCharsets.US_ASCII)
            .substringBefore('\u0000')
            .trim()

    private fun ByteArray.tarOctal(start: Int, length: Int): Int {
        val value = tarString(start, length)
        return if (value.isBlank()) 0 else value.toInt(8)
    }

    private companion object {
        const val TAR_BLOCK_SIZE = 512
    }
}
