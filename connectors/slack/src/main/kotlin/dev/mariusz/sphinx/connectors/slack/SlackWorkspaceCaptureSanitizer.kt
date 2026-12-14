package dev.mariusz.sphinx.connectors.slack

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Converts a sensitive raw browser-recorder bundle into structure-preserving,
 * deterministic offline fixtures. Traces, screenshots, profiles and network
 * metadata are intentionally excluded from the generated output.
 */
object SlackWorkspaceCaptureSanitizer {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val structuralWords = setOf(
        "workspace", "sidebar", "channel", "conversation", "message", "thread", "search",
        "notification", "list", "item", "button", "input", "composer", "header", "panel",
        "dialog", "modal", "toolbar", "menu", "nav", "content", "scroll", "container",
        "member", "user", "mention", "attachment", "reaction", "unread", "history", "row",
        "section", "tab", "link", "icon", "avatar", "virtual", "view", "listbox", "badge",
        "pane", "root", "reply", "replies", "group", "direct", "dm", "field", "sender",
        "author", "name", "timestamp", "date", "time", "permalink", "file", "emoji",
        "broadcast", "count", "download", "metadata", "send", "submit", "picker", "option",
        "text", "status", "popover", "profile", "overflow", "editor", "formatting", "tooltip",
        "messagebox", "textbox", "primary", "secondary", "scrollbar", "navigation", "searchbar",
    )

    private val safeAriaLabels = setOf(
        "search", "close", "close menu", "open menu", "more actions", "reply in thread",
        "add reaction", "message composer", "send", "send message", "channels",
        "direct messages", "threads", "notifications", "search messages",
    )

    private val safeSingleSelectorTokens = setOf(
        "apps", "bold", "bolt", "buildings", "call", "channel", "channels", "check", "clear", "clock", "close", "coachmark", "code", "comment", "compose", "copy", "dialog", "divider", "edit", "email", "emoji", "eraser", "eyes", "files", "false", "folder", "formatting", "gif", "headphones", "help", "history", "home", "hourglass", "info", "italic", "keyboard", "link", "lists", "mentions", "menu", "notifications", "paragraph", "plus", "quote", "reactji", "refine", "search", "send", "settings", "sparkles", "star", "stars", "strikethrough", "table", "threads", "underline", "user"
    )

    private val dynamicSelectorPrefixes = listOf(
        Regex("""(?i)^(channel_sidebar_name_)(.+)$"""),
        Regex("""(?i)^(channel_sidebar__section_heading_label__)(.+)$"""),
        Regex("""(?i)^(section_heading_toggle_and_label__)(.+)$"""),
        Regex("""(?i)^(section_heading_button_(?:plus|ellipsis|hidden_channels)__)(.+)$"""),
    )

    private val slackIdPattern = Regex("""(?i)\b(?:T|C|D|G|U|W)[A-Z0-9]{8,}\b""")
    private val timestampPattern = Regex("""\b\d{10}(?:\.\d{1,9})?\b""")

    private val sensitivePatterns = listOf(
        Regex("""(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}"""),
        Regex("""(?i)xox[baprs]-[a-z0-9-]{8,}"""),
        Regex("""(?i)bearer\s+[a-z0-9._-]{8,}"""),
        Regex("""(?i)(?:password|passwd|secret|token)\s*[:=]\s*[^\s"']{6,}"""),
        Regex("""https?://[^\s"'<>]+\?[^\s"'<>]+"""),
        slackIdPattern,
        timestampPattern,
    )

    data class Result(val stateCount: Int, val outputDirectory: Path, val files: List<String>)

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) {
            "Usage: sanitizeSlackWorkspaceCapture <raw-capture-directory> <sanitized-output-directory>"
        }
        val result = sanitize(Path.of(args[0]), Path.of(args[1]))
        println("Sanitized " + result.stateCount + " Slack states into " + result.outputDirectory)
        println("Generated: " + result.files.joinToString())
        println("Screenshots, traces, browser profiles, network events and raw manifest were not copied.")
    }

    fun sanitize(inputDirectory: Path, outputDirectory: Path): Result {
        val input = inputDirectory.toAbsolutePath().normalize()
        val output = outputDirectory.toAbsolutePath().normalize()
        require(input != output && !output.startsWith(input) && !input.startsWith(output)) {
            "Raw input and sanitized output directories must be separate and must not contain one another."
        }
        require(Files.isDirectory(input)) { "Raw capture directory does not exist: " + input }
        require(!Files.isSymbolicLink(input)) { "Raw capture directory must not be a symbolic link." }
        val inputReal = input.toRealPath()
        val parent = output.parent ?: error("Output directory must have a parent.")
        require(Files.isDirectory(parent)) {
            "Output parent directory must already exist: " + parent
        }
        val realParent = parent.toRealPath()
        val realOutput = realParent.resolve(output.fileName).normalize()
        require(realOutput != inputReal && !realOutput.startsWith(inputReal) && !inputReal.startsWith(realOutput)) {
            "Raw input and sanitized output directories must be separate, including after resolving symlinks."
        }
        require(!Files.exists(realOutput, LinkOption.NOFOLLOW_LINKS)) {
            "Refusing to overwrite an existing output directory: " + realOutput
        }

        val rawManifestPath = inputReal.resolve("manifest.json")
        require(Files.isRegularFile(rawManifestPath) && !Files.isSymbolicLink(rawManifestPath)) {
            "Raw capture manifest.json is missing or is not a regular file."
        }
        val rawManifest = runCatching {
            json.parseToJsonElement(Files.readString(rawManifestPath)).jsonObject
        }.getOrElse { throw IllegalArgumentException("Raw capture manifest.json is invalid.", it) }
        val states = rawManifest["states"] as? JsonArray
            ?: throw IllegalArgumentException("Raw capture manifest has no states array.")
        require(states.isNotEmpty()) { "Raw capture manifest contains no captured states." }

        val staging = Files.createTempDirectory(realParent, "." + output.fileName + "-staging-")
        try {
            val refAliases = linkedMapOf<String, String>()
            val classAliases = linkedMapOf<String, String>()
            val outputStates = mutableListOf<SanitizedState>()

            states.forEachIndexed { index, stateElement ->
                val state = stateElement.jsonObject
                val rawFile = state["html"]?.jsonPrimitive?.content
                    ?: throw IllegalArgumentException("State " + (index + 1) + " has no HTML filename.")
                require(
                    rawFile == Path.of(rawFile).fileName.toString() &&
                        !rawFile.contains('/') &&
                        !rawFile.contains('\\') &&
                        rawFile.endsWith(".html", true),
                ) {
                    "State " + (index + 1) + " contains an unsafe HTML filename."
                }
                val sourceFile = inputReal.resolve(rawFile).normalize()
                require(sourceFile.parent == inputReal && Files.isRegularFile(sourceFile) &&
                    !Files.isSymbolicLink(sourceFile)
                ) {
                    "State " + (index + 1) + " references a missing or unsafe HTML file."
                }

                val rawLabel = state["label"]?.jsonPrimitive?.content.orEmpty()
                val safeLabel = safeScenarioLabel(rawLabel, index + 1)
                val outputName = "state-%03d-%s.html".format(index + 1, safeLabel)
                val sanitizedHtml = sanitizeHtml(Files.readString(sourceFile), refAliases, classAliases)
                assertNoSensitiveContent(sanitizedHtml, outputName)
                Files.writeString(staging.resolve(outputName), sanitizedHtml, StandardCharsets.UTF_8)
                outputStates += SanitizedState(safeLabel, outputName)
            }

            val manifest = buildJsonObject {
                put("schemaVersion", 1)
                put("fixtureKind", "sanitized-slack-dom")
                put("stateCount", outputStates.size)
                put("textContentPreserved", false)
                put("dynamicAttributeValuesPreserved", false)
                put("structuralSelectorsPreserved", true)
                put("screenshotsIncluded", false)
                put("tracesIncluded", false)
                put("networkEventsIncluded", false)
                put("browserProfileIncluded", false)
                put("states", buildJsonArray {
                    outputStates.forEachIndexed { index, state ->
                        add(buildJsonObject {
                            put("id", state.id)
                            put("file", state.file)
                            put("sequence", index + 1)
                        })
                    }
                })
                put("notes", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(
                        "All visible text and free-form attributes were replaced with fixture placeholders.",
                    ))
                    add(kotlinx.serialization.json.JsonPrimitive(
                        "Dynamic identifiers were replaced with deterministic aliases scoped to this sanitized bundle.",
                    ))
                })
            }
            val manifestText = json.encodeToString(manifest)
            assertNoSensitiveContent(manifestText, "manifest.json")
            Files.writeString(staging.resolve("manifest.json"), manifestText, StandardCharsets.UTF_8)
            Files.writeString(staging.resolve("index.html"), renderIndex(outputStates), StandardCharsets.UTF_8)

            try {
                Files.move(staging, realOutput, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(staging, realOutput)
            }
            return Result(
                stateCount = outputStates.size,
                outputDirectory = realOutput,
                files = outputStates.map { it.file } + listOf("manifest.json", "index.html"),
            )
        } catch (failure: Throwable) {
            deleteTree(staging)
            throw failure
        }
    }

    private fun sanitizeHtml(
        rawHtml: String,
        refAliases: MutableMap<String, String>,
        classAliases: MutableMap<String, String>,
    ): String {
        val document = Jsoup.parse(rawHtml)
        document.outputSettings().charset(StandardCharsets.UTF_8).prettyPrint(false)
        // Jsoup keeps comments that are direct children of the Document outside getAllElements().
        document.childNodes().filterIsInstance<Comment>().forEach { it.remove() }
        document.select("script,style,noscript,template,iframe,object,embed,meta,link").remove()
        document.title("Sphinx fixture")

        document.getAllElements().forEach { element ->
            val attributes = element.attributes().asList()
                .associate { it.key.lowercase() to it.value }
            element.attributes().asList().forEach { attribute -> element.removeAttr(attribute.key) }
            attributes.forEach { (name, value) ->
                sanitizeAttribute(name, value, refAliases, classAliases)?.let { element.attr(name, it) }
            }
            element.childNodes().filterIsInstance<Comment>().forEach { it.remove() }
        }

        // Preserve the text-node positions and DOM shape, never source text or names.
        document.getAllElements().forEach { element ->
            element.textNodes().forEach { textNode ->
                if (textNode.text().isNotBlank()) textNode.text("Fixture text")
            }
        }
        document.title("Sphinx fixture")
        return document.outerHtml()
    }

    private fun sanitizeAttribute(
        name: String,
        value: String,
        refAliases: MutableMap<String, String>,
        classAliases: MutableMap<String, String>,
    ): String? {
        if (value.isEmpty()) return null
        return when {
            name.startsWith("on") -> null
            name in setOf("style", "value", "src", "srcset", "poster", "action", "formaction", "srcdoc") -> null
            name == "class" -> value.split(Regex("\\s+")).filter(String::isNotBlank).take(20)
                .joinToString(" ") { token ->
                    if (isSafeStructuralToken(token)) token.lowercase()
                    else classAliases.getOrPut(token) { "fixture-class-%03d".format(classAliases.size + 1) }
                }.ifBlank { null }
            name == "data-qa" || name == "data-testid" || name.startsWith("data-qa-") ->
                sanitizeSelectorValue(value, refAliases)
            name.startsWith("data-") ->
                when {
                    value.equals("true", true) || value.equals("false", true) -> value.lowercase()
                    isSafeStructuralToken(value) -> value.lowercase()
                    name.endsWith("-count") && value.matches(Regex("\\d{1,3}")) -> value
                    else -> alias(refAliases, value)
                }
            name == "id" || name == "for" || name == "name" ||
                name in setOf("aria-labelledby", "aria-describedby", "aria-controls", "aria-owns", "aria-activedescendant") ->
                value.split(Regex("\\s+")).joinToString(" ") { alias(refAliases, it) }
            name == "href" -> "#"
            name == "aria-label" -> {
                val normalized = value.trim().lowercase().replace(Regex("\\s+"), " ")
                if (normalized in safeAriaLabels) normalized else "Fixture control"
            }
            name == "placeholder" -> "Fixture placeholder"
            name == "title" -> "Fixture tooltip"
            name == "alt" -> "Fixture image"
            name == "role" -> value.takeIf {
                it in setOf(
                    "alert", "alertdialog", "application", "article", "banner", "button",
                    "cell", "checkbox", "combobox", "complementary", "dialog", "document",
                    "feed", "form", "grid", "gridcell", "group", "heading", "img", "link",
                    "list", "listbox", "listitem", "log", "main", "menu", "menubar",
                    "menuitem", "navigation", "option", "progressbar", "radio", "radiogroup",
                    "region", "row", "search", "searchbox", "separator", "status", "switch",
                    "tab", "tablist", "tabpanel", "textbox", "toolbar", "tooltip", "tree",
                    "treeitem",
                )
            }
            name == "type" -> value.takeIf {
                it in setOf("text", "search", "button", "submit", "reset", "checkbox", "radio", "file", "hidden")
            }
            name == "tabindex" -> value.takeIf { it.matches(Regex("-?\\d{1,2}")) }
            name == "contenteditable" -> value.takeIf { it in setOf("true", "false", "plaintext-only") }
            name == "dir" -> value.takeIf { it in setOf("ltr", "rtl", "auto") }
            name == "lang" -> value.takeIf { it.matches(Regex("[a-zA-Z]{2,3}(?:-[a-zA-Z0-9]{2,8})?")) }
            name == "disabled" || name == "checked" || name == "selected" ||
                name == "hidden" || name == "multiple" || name == "required" || name == "readonly" -> ""
            name.startsWith("aria-") -> sanitizeAriaAttribute(name, value, refAliases)
            else -> null
        }
    }

    private fun sanitizeSelectorValue(
        raw: String,
        aliases: MutableMap<String, String>,
    ): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.length > 128 || !value.matches(Regex("[A-Za-z][A-Za-z0-9_.-]*"))) {
            return alias(aliases, value)
        }

        // Slack embeds channel and section names in a few otherwise stable QA hooks.
        // Keep the selector prefix, but replace the workspace-specific suffix.
        dynamicSelectorPrefixes.forEach { pattern ->
            val match = pattern.matchEntire(value)
            if (match != null) {
                return match.groupValues[1] + alias(aliases, match.groupValues[2])
            }
        }

        val isSingleToken = !value.contains('-') && !value.contains('_') && !value.contains('.')
        if (isSingleToken && value.lowercase() !in safeSingleSelectorTokens &&
            !isSafeStructuralToken(value)
        ) {
            return alias(aliases, value)
        }

        // Preserve static selector scaffolding while anonymizing IDs and timestamps
        // that Slack sometimes appends to data-qa attributes.
        val withoutIds = slackIdPattern.replace(value) { alias(aliases, it.value) }
        return timestampPattern.replace(withoutIds) { alias(aliases, it.value) }
    }

    private fun sanitizeAriaAttribute(
        name: String,
        value: String,
        aliases: MutableMap<String, String>,
    ): String? = when (name) {
        "aria-expanded", "aria-selected", "aria-checked", "aria-pressed", "aria-hidden",
        "aria-disabled", "aria-required", "aria-invalid" ->
            value.takeIf { it in setOf("true", "false", "mixed", "grammar", "spelling") }
        "aria-haspopup" -> value.takeIf { it in setOf("true", "false", "menu", "listbox", "tree", "grid", "dialog") }
        "aria-live" -> value.takeIf { it in setOf("off", "polite", "assertive") }
        "aria-current" -> value.takeIf { it in setOf("true", "false", "page", "step", "location", "date", "time") }
        "aria-orientation" -> value.takeIf { it in setOf("horizontal", "vertical") }
        "aria-sort" -> value.takeIf { it in setOf("none", "ascending", "descending", "other") }
        "aria-labelledby", "aria-describedby", "aria-controls", "aria-owns", "aria-activedescendant" ->
            value.split(Regex("\\s+")).joinToString(" ") { alias(aliases, it) }
        "aria-valuemin", "aria-valuemax", "aria-valuenow" ->
            value.takeIf { it.matches(Regex("-?\\d{1,4}(?:\\.\\d{1,2})?")) }
        "aria-label" -> if (value.trim().lowercase() in safeAriaLabels) value.trim().lowercase() else "Fixture control"
        else -> "Fixture"
    }

    private fun isSafeStructuralToken(value: String): Boolean {
        if (value.length > 96 || !value.matches(Regex("[A-Za-z][A-Za-z0-9_-]*"))) return false
        val parts = value.lowercase().split(Regex("[-_]+")).filter(String::isNotBlank)
        return parts.isNotEmpty() && parts.all { it in structuralWords }
    }

    private fun alias(aliases: MutableMap<String, String>, raw: String): String =
        aliases.getOrPut(raw) { "fixture-ref-%04d".format(aliases.size + 1) }

    private fun safeScenarioLabel(raw: String, sequence: Int): String {
        val normalized = raw.lowercase().trim()
        val suffix = when {
            normalized.endsWith("-before") -> "-before"
            normalized.endsWith("-after") -> "-after"
            else -> ""
        }
        val base = normalized.removeSuffix(suffix)
        return if (SlackWorkspaceScenarioCatalog.find(base) != null) {
            base + suffix
        } else {
            "scenario-%03d".format(sequence)
        }
    }

    private fun renderIndex(states: List<SanitizedState>): String = buildString {
        append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
        append("<title>Sphinx sanitized Slack fixtures</title></head><body>")
        append("<main><h1>Sphinx sanitized Slack fixtures</h1><ol>")
        states.forEach { state ->
            append("<li><a href=\"")
            append(state.file)
            append("\">")
            append(state.id)
            append("</a></li>")
        }
        append("</ol></main></body></html>")
    }

    private fun assertNoSensitiveContent(content: String, location: String) {
        val match = sensitivePatterns.firstOrNull { it.containsMatchIn(content) }
        require(match == null) {
            "Sanitized output still matches a sensitive-data detector in " + location + "; output rejected."
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { paths ->
            paths.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
        }
    }

    private data class SanitizedState(val id: String, val file: String)
}
