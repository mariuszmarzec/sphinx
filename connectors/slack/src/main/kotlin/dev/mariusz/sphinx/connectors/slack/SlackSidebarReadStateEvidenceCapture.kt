package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.WaitUntilState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Passive, privacy-filtered reconnaissance for the Slack conversation-sidebar READ gate.
 *
 * It records only visible conversation IDs/kinds, DOM attribute names, and tightly
 * classified READ/UNREAD-like attribute values. It never records conversation names,
 * labels, message text, screenshots, storage, cookies, or network traffic.
 *
 * This utility does not classify an absent marker as READ. Its output is evidence
 * for an operator to review before configuring an exact attribute/value pair.
 */
object SlackSidebarReadStateEvidenceCapture {
    private const val DEFAULT_WORKSPACE_URL = "https://app.slack.com/client/T0CJ373PAR1"
    private const val DEFAULT_WORKSPACE_ID = "T0CJ373PAR1"
    private val json = Json { prettyPrint = true }

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseArgs(args)
        if (options.help) {
            println(
                "Usage: captureSlackSidebarReadStateEvidence " +
                    "[--workspace-url URL] [--workspace-id T...] " +
                    "[--profile-dir PATH] [--output-dir PATH] [--target-conversation-id C|D|G...]"
            )
            return
        }
        run(options)
    }

    private fun run(options: Options) {
        validate(options)
        Files.createDirectories(options.profileDirectory)
        Files.createDirectories(options.outputDirectory)

        println("Sphinx Slack sidebar READ-state evidence capture")
        println("Workspace: " + options.workspaceUrl + " (" + options.workspaceId + ")")
        println("Persistent browser profile: " + options.profileDirectory)
        println("Output directory: " + options.outputDirectory)
        options.targetConversationId?.let { println("Target conversation: " + it) }
        println()
        println("This capture reads visible sidebar structure only.")
        println("It does not inspect conversation names, message bodies, or visible text.")
        println("Do not share passwords, one-time codes, browser profiles, cookies, or tokens.")

        val playwright = Playwright.create()
        try {
            val context = playwright.chromium().launchPersistentContext(
                options.profileDirectory,
                BrowserType.LaunchPersistentContextOptions()
                    .setHeadless(false)
                    .setViewportSize(1440, 1000)
                    .setAcceptDownloads(false)
                    .setArgs(listOf("--no-first-run", "--disable-session-crashed-bubble")),
            )
            try {
                val page = context.pages().firstOrNull() ?: context.newPage()
                page.setDefaultTimeout(8_000.0)
                page.navigate(
                    options.workspaceUrl,
                    Page.NavigateOptions()
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                        .setTimeout(90_000.0),
                )
                page.waitForTimeout(2_000.0)

                println()
                println("Reusing the configured persistent browser profile; no new profile is created.")
                println("Slack may restore the last selected conversation after opening the workspace URL.")
                println("A restored conversation is recorded in the evidence; its read state may have changed on page load.")
                val initialRoute = workspaceRoute(page.url(), options.workspaceId, URI(options.workspaceUrl).host)
                    ?: error(
                        "Capture requires the configured Slack workspace root or one conversation route. " +
                            "Current location: " + safeLocation(page.url()) + ". No evidence was saved."
                    )
                initialRoute.selectedConversationId?.let {
                    println("Slack restored selected conversation: " + it)
                    println("Do not use this selected row as evidence of its pre-capture READ state.")
                }
                if (!confirm("When the workspace shell and sidebar are visible", "READY")) {
                    println("Capture cancelled.")
                    return
                }

                val evidence = captureVisibleSidebar(
                    page = page,
                    workspaceUrl = options.workspaceUrl,
                    workspaceId = options.workspaceId,
                    targetConversationId = options.targetConversationId,
                )
                val output = options.outputDirectory.resolve("sidebar-read-state-evidence.json")
                Files.writeString(output, json.encodeToString(evidence))

                val rowCount = (evidence["rows"] as? JsonArray)?.size ?: 0
                println()
                println("Captured " + rowCount + " visible sidebar conversation row(s).")
                println("Evidence saved: " + output)
                println("No READ/UNREAD classification was inferred. Review candidate attributes before configuring Sphinx.")
            } finally {
                context.close()
            }
        } finally {
            playwright.close()
        }
    }

    /**
     * Captures only already-rendered sidebar rows. The target conversation is optional:
     * if supplied, it is highlighted in metadata. This method never opens or selects it;
     * Slack may already have restored it as the current route before capture begins.
     */
    internal fun captureVisibleSidebar(
        page: Page,
        workspaceUrl: String,
        workspaceId: String,
        targetConversationId: String? = null,
        currentPageUrl: String = page.url(),
    ): JsonObject {
        require(workspaceId.matches(Regex("^T[A-Z0-9]{6,20}$"))) { "Invalid workspace ID" }
        require(targetConversationId == null || targetConversationId.matches(Regex("^[CDG][A-Z0-9]{4,30}$"))) {
            "Invalid target conversation ID"
        }
        val expectedHost = URI(workspaceUrl).host
        val route = workspaceRoute(currentPageUrl, workspaceId, expectedHost)
            ?: throw IllegalArgumentException("Sidebar capture requires the configured Slack workspace route.")
        val workspaceHost = URI(workspaceUrl).host.orEmpty()
        val raw = page.evaluate(
            CAPTURE_SCRIPT,
            mapOf(
                "workspaceId" to workspaceId,
                "workspaceHost" to workspaceHost,
                "targetConversationId" to targetConversationId,
            ),
        ) as? String ?: error("Slack sidebar capture did not return JSON.")
        val result = json.parseToJsonElement(raw).jsonObject
        val rows = (result["rows"] as? JsonArray).orEmpty()
        require(rows.isNotEmpty()) {
            "No visible Slack conversation sidebar rows were found. No evidence was saved."
        }
        val targetFound = targetConversationId == null || rows.any { row ->
            row.jsonObject["conversationId"]?.jsonPrimitive?.content == targetConversationId
        }
        require(targetFound) {
            "The requested target conversation is not visible in the sidebar. No evidence was saved."
        }
        val routeMetadata = mapOf(
            "currentRoute" to JsonPrimitive(route.kind),
            "selectedConversationId" to (route.selectedConversationId?.let(::JsonPrimitive) ?: JsonNull),
            "targetConversationIsSelected" to JsonPrimitive(
                route.selectedConversationId != null && route.selectedConversationId == targetConversationId
            ),
            "selectedConversationMayHaveBeenMarkedReadOnPageLoad" to JsonPrimitive(
                route.selectedConversationId != null
            ),
            "conversationsOpened" to JsonPrimitive(route.selectedConversationId != null),
            "readStateMutated" to (if (route.selectedConversationId == null) JsonPrimitive(false) else JsonNull),
            "readStateMutationAssessment" to JsonPrimitive(
                if (route.selectedConversationId == null) {
                    "NO_CONVERSATION_ROUTE_SELECTED"
                } else {
                    "POSSIBLE_SLACK_SIDE_EFFECT_ON_SELECTED_ROUTE"
                }
            ),
        )
        return JsonObject(result + routeMetadata)
    }

    internal data class WorkspaceRoute(
        val kind: String,
        val selectedConversationId: String?,
    )

    /**
     * Slack may restore the last selected conversation when the workspace root is opened.
     * Accept only the exact configured workspace root or one exact conversation route on
     * the same HTTPS Slack host. A selected route is flagged because Slack may mark it read
     * as a page-load side effect; it must not be used as evidence of its prior state.
     */
    internal fun workspaceRoute(
        url: String,
        workspaceId: String,
        expectedHost: String? = null,
    ): WorkspaceRoute? = runCatching {
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase()
        val isSlackHost = host == "slack.com" || host.endsWith(".slack.com")
        if (uri.scheme != "https" || !isSlackHost ||
            (expectedHost != null && !host.equals(expectedHost, ignoreCase = true)) || uri.userInfo != null ||
            (uri.port != -1 && uri.port != 443) || uri.rawQuery != null || uri.rawFragment != null
        ) {
            return@runCatching null
        }
        val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        when {
            segments == listOf("client", workspaceId) -> WorkspaceRoute("workspace-root", null)
            segments.size == 3 && segments[0] == "client" && segments[1] == workspaceId &&
                segments[2].matches(Regex("^[CDG][A-Z0-9]{4,30}$")) ->
                WorkspaceRoute("conversation-selected", segments[2])
            else -> null
        }
    }.getOrNull()

    private fun validate(options: Options) {
        require(options.workspaceId.matches(Regex("^T[A-Z0-9]{6,20}$"))) {
            "Workspace ID must look like a Slack team ID (T...)."
        }
        require(
            workspaceRoute(options.workspaceUrl, options.workspaceId, URI(options.workspaceUrl).host)?.kind ==
                "workspace-root"
        ) {
            "Workspace URL must be an HTTPS Slack workspace root."
        }
        require(options.targetConversationId == null ||
            options.targetConversationId.matches(Regex("^[CDG][A-Z0-9]{4,30}$"))
        ) {
            "Target conversation ID must be a Slack channel/DM/group-DM ID."
        }
    }

    private fun confirm(prompt: String, expected: String): Boolean {
        print(prompt + " (type " + expected + "): ")
        return readlnOrNull()?.trim() == expected
    }

    private fun safeLocation(url: String): String = runCatching {
        val uri = URI(url)
        val host = uri.host.orEmpty().take(120)
        val path = uri.path.orEmpty().take(160)
        host + path
    }.getOrDefault("unavailable")

    private fun parseArgs(args: Array<String>): Options {
        var workspaceUrl = DEFAULT_WORKSPACE_URL
        var workspaceId = DEFAULT_WORKSPACE_ID
        var profileDirectory = Path.of(
            System.getProperty("user.home"), ".local", "share", "sphinx", "slack-browser-profile",
        )
        var outputDirectory = Path.of(
            System.getProperty("user.home"), ".local", "share", "sphinx", "slack-sidebar-readstate-evidence",
        )
        var targetConversationId: String? = null
        var help = false
        var index = 0
        while (index < args.size) {
            when (val argument = args[index]) {
                "--help", "-h" -> help = true
                "--workspace-url" -> workspaceUrl = args.valueAfter(index++, argument)
                "--workspace-id" -> workspaceId = args.valueAfter(index++, argument)
                "--profile-dir" -> profileDirectory = Path.of(args.valueAfter(index++, argument))
                "--output-dir" -> outputDirectory = Path.of(args.valueAfter(index++, argument))
                "--target-conversation-id" -> targetConversationId = args.valueAfter(index++, argument)
                else -> error("Unknown argument: " + argument)
            }
            index++
        }
        return Options(
            workspaceUrl = workspaceUrl,
            workspaceId = workspaceId,
            profileDirectory = profileDirectory,
            outputDirectory = outputDirectory,
            targetConversationId = targetConversationId,
            help = help,
        )
    }

    private fun Array<String>.valueAfter(index: Int, argument: String): String =
        getOrNull(index + 1)?.takeIf(String::isNotBlank)
            ?: error("Missing value after " + argument)

    private data class Options(
        val workspaceUrl: String,
        val workspaceId: String,
        val profileDirectory: Path,
        val outputDirectory: Path,
        val targetConversationId: String?,
        val help: Boolean,
    )

    private val CAPTURE_SCRIPT = """
        (options) => {
          const visible = (element) => {
            const rect = element.getBoundingClientRect();
            const style = window.getComputedStyle(element);
            return rect.width > 0 && rect.height > 0 &&
              style.visibility !== 'hidden' && style.display !== 'none';
          };
          const validId = value => /^[CDG][A-Z0-9]{4,30}$/.test(value || '');
          const validKind = value => [
            'channel','public_channel','private_channel','im','mpim','direct_message','group_dm'
          ].includes(value || '');
          const semanticToken = value => {
            const normalized = (value || '').trim().toLowerCase();
            if (/(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/.test(normalized)) {
              return 'CONTAINS_UNREAD';
            }
            if (/(^|[\s_-])read([\s_-]|$)/.test(normalized)) return 'CONTAINS_READ';
            return null;
          };
          const safeToken = value => {
            if (!value || value.length > 64 || !/^[A-Za-z][A-Za-z0-9_-]*$/.test(value)) return null;
            return value;
          };
          const stateKindFor = name => {
            if (/unread/i.test(name)) return 'UNREAD';
            if (/read/i.test(name)) return 'READ';
            if (/selected/i.test(name)) return 'SELECTION';
            if (/muted/i.test(name)) return 'MUTED';
            if (/badge/i.test(name)) return 'BADGE';
            return 'ACTIVITY';
          };
          const candidateFor = (name, value) => {
            const lower = (value || '').trim().toLowerCase();
            const stateName = /(read|unread|selected|muted|badge|notification|mention|alert|activity)/i.test(name);
            const valueCategory = semanticToken(value);
            const exactEnum = ['read','unread','true','false','1','0','yes','no'].includes(lower);
            const labelField = ['aria-label','title','data-qa','data-testid','class'].includes(name);
            if (!stateName && !(labelField && valueCategory)) return null;
            const stateKind = stateKindFor(name);
            const candidate = {
              attributeName: name,
              valueCategory: valueCategory || (
                exactEnum && stateName ? stateKind + '_FLAG_' + lower.toUpperCase() : stateKind + '_VALUE_REDACTED'
              ),
              exactValue: (stateName || labelField) && exactEnum ? lower : null
            };
            if (['data-qa','data-testid','class'].includes(name)) {
              candidate.safeStructuralToken = safeToken(value);
            }
            return candidate;
          };
          const visible = element => {
            const rect = element.getBoundingClientRect();
            const style = window.getComputedStyle(element);
            return rect.width > 0 && rect.height > 0 &&
              style.visibility !== 'hidden' && style.display !== 'none';
          };
          const nodeCandidates = (element, depth, isRow) => {
            const candidates = [];
            for (const attribute of Array.from(element.attributes)) {
              const candidate = candidateFor(attribute.name.toLowerCase(), attribute.value);
              if (candidate) candidates.push(candidate);
            }
            if (!candidates.length) return null;
            const dataQa = safeToken(element.getAttribute('data-qa'));
            return {
              depth,
              rowRoot: isRow,
              tag: element.tagName.toLowerCase(),
              role: safeToken(element.getAttribute('role')),
              dataQa,
              candidates
            };
          };
          const structuralNode = (element, depth, isRow) => {
            const classTokens = typeof element.className === 'string'
              ? element.className.split(/\s+/).map(safeToken).filter(Boolean).slice(0, 20)
              : [];
            const dataQa = safeToken(element.getAttribute('data-qa'));
            const dataTestId = safeToken(element.getAttribute('data-testid'));
            const role = safeToken(element.getAttribute('role'));
            const attributeNames = Array.from(element.attributes)
              .map(attribute => attribute.name.toLowerCase())
              .filter(name => /^[a-z][a-z0-9_-]{0,63}$/.test(name))
              .sort()
              .slice(0, 40);
            if (!dataQa && !dataTestId && !role && classTokens.length === 0 && attributeNames.length === 0) return null;
            return {
              depth,
              rowRoot: isRow,
              tag: element.tagName.toLowerCase(),
              role,
              dataQa,
              dataTestId,
              classTokens,
              attributeNames
            };
          };
          const markerMatches = (element, pattern) => {
            const marker = [
              element.getAttribute('aria-label') || '',
              element.getAttribute('data-qa') || '',
              element.getAttribute('data-testid') || '',
              typeof element.className === 'string' ? element.className : ''
            ].join(' ').toLowerCase();
            return pattern.test(marker);
          };
          const markerEvidence = element => {
            const unreadPattern = /(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/;
            const badgePattern = /(^|[\s_-])badge([\s_-]|$)|badge[_-](count|indicator)/;
            const scope = element.closest('[data-qa="virtual-list-item"]') || element;
            let unreadMarkerDetected = false;
            for (let current = element, depth = 0; current && depth < 6; current = current.parentElement, depth += 1) {
              if (markerMatches(current, unreadPattern)) unreadMarkerDetected = true;
            }
            let badgeMarkerDetected = false;
            const descendants = [scope, ...Array.from(scope.querySelectorAll('*'))].slice(0, 250);
            for (const node of descendants) {
              if (node !== scope && !visible(node)) continue;
              if (markerMatches(node, unreadPattern)) unreadMarkerDetected = true;
              if (markerMatches(node, badgePattern)) badgeMarkerDetected = true;
            }
            return { unreadMarkerDetected, badgeMarkerDetected };
          };
          const allRows = Array.from(document.querySelectorAll("[data-qa='channel-sidebar-channel']"));
          const visibleRows = allRows.filter(visible);
          const rows = visibleRows.slice(0, 100).map((row, index) => {
            const conversationId = row.getAttribute('data-qa-channel-sidebar-channel-id');
            const conversationKind = row.getAttribute('data-qa-channel-sidebar-channel-type');
            const nodes = [row, ...Array.from(row.querySelectorAll('*')).slice(0, 200)];
            const candidates = nodes
              .map((node, depth) => nodeCandidates(node, depth, depth === 0))
              .filter(Boolean)
              .slice(0, 50);
            const structuralMarkers = nodes
              .map((node, depth) => structuralNode(node, depth, depth === 0))
              .filter(Boolean)
              .slice(0, 100);
            const markers = markerEvidence(row);
            return {
              visibleIndex: index + 1,
              conversationId: validId(conversationId) ? conversationId : null,
              conversationKind: validKind(conversationKind) ? conversationKind : null,
              isTarget: conversationId === options.targetConversationId,
              rowAttributeNames: Array.from(row.attributes)
                .map(attribute => attribute.name.toLowerCase())
                .filter(name => /^[a-z][a-z0-9_-]{0,63}$/.test(name))
                .sort(),
              descendantCount: Math.max(0, row.querySelectorAll('*').length),
              unreadMarkerDetected: markers.unreadMarkerDetected,
              badgeMarkerDetected: markers.badgeMarkerDetected,
              stateAttributeCandidates: candidates,
              structuralMarkers
            };
          }).filter(row => row.conversationId && row.conversationKind);
          return JSON.stringify({
            schemaVersion: 1,
            workspaceId: options.workspaceId,
            workspaceHost: options.workspaceHost,
            capturedAt: new Date().toISOString(),
            captureMode: 'passive-visible-sidebar-structure',
            messageTextExported: false,
            conversationNamesExported: false,
            labelsOrVisibleTextExported: false,
            cookiesOrBrowserStorageExported: false,
            networkRequestsInspected: false,
            screenshotsCaptured: false,
            slackActionsPerformed: false,
            clicked: false,
            hovered: false,
            scrolled: false,
            totalSidebarRowCount: allRows.length,
            visibleSidebarRowCount: visibleRows.length,
            validConversationRowCount: rows.length,
            targetConversationId: options.targetConversationId || null,
            targetVisible: options.targetConversationId
              ? rows.some(row => row.conversationId === options.targetConversationId)
              : null,
            rows
          });
        }
    """.trimIndent()
}
