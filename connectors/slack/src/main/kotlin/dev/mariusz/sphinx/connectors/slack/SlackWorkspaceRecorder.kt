package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.recorder.BrowserWorkspaceRecorder
import dev.mariusz.sphinx.recorder.BrowserWorkspaceRecorderConfig
import dev.mariusz.sphinx.recorder.WorkspaceUrlPolicy
import java.nio.file.Path

/**
 * Interactive Slack-first adapter for the provider-neutral workspace recorder.
 *
 * The operator signs in manually in a dedicated persistent Chromium profile,
 * then navigates the UI and asks the recorder to capture named states.
 */
object SlackWorkspaceRecorder {
    private const val DEFAULT_WORKSPACE_ID = "T0CJ373PAR1"
    private const val DEFAULT_WORKSPACE_URL = "https://app.slack.com/client/$DEFAULT_WORKSPACE_ID"

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseArgs(args)
        if (options.help) {
            printUsage()
            return
        }

        val profileDirectory = options.profileDirectory
        val outputDirectory = options.outputDirectory
        val configuredWorkspaceHost = requireNotNull(java.net.URI(options.workspaceUrl).host)
        val allowedHosts = setOf("app.slack.com", configuredWorkspaceHost)
        val policy = WorkspaceUrlPolicy(
            allowedHosts = allowedHosts,
            allowedPathPrefixes = setOf("/client/" + options.workspaceId),
            allowedAuthenticationHosts = options.allowedAuthenticationHosts,
        )
        val adapter = SlackWorkspaceRecorderAdapter(
            workspaceId = options.workspaceId,
            allowedHosts = allowedHosts,
        )
        val recorder = BrowserWorkspaceRecorder.open(
            BrowserWorkspaceRecorderConfig(
                urlPolicy = policy,
                profileDirectory = profileDirectory,
                outputDirectory = outputDirectory,
                initialUrl = options.workspaceUrl,
                headless = false,
            ),
        )

        recorder.use { session ->
            println("Sphinx Slack Workspace Recorder")
            println("Workspace: " + options.workspaceUrl)
            println("Dedicated Chromium profile: " + profileDirectory)
            println("Local capture output: " + outputDirectory)
            println()
            println("Sign in manually in the browser if needed. Complete any SSO or MFA there.")
            println("Do not paste passwords or one-time codes into this terminal.")
            println()
            if (!confirm("When the target workspace is loaded in the browser", "READY")) {
                println("Capture cancelled.")
                return
            }
            checkAuthenticatedWorkspace(session, policy)
            val progress = SlackWorkspaceCaptureProgress(outputDirectory)
            progress.start("workspace-shell")
            session.captureCurrentState("workspace-shell")
            progress.complete("workspace-shell")
            println("Captured workspace shell. Navigate in Slack to a state you want to preserve.")
            var activeScenario: String? = null
            println("Commands: scenarios | scenario start <id> | scenario finish | scenario skip <id> <reason> | scenario report | capture <label> | begin <scenario-id> | finish | url | quit")
            println("Recorder permits only adapter-classified READ_ONLY actions; unknown, mutating and read-state-sensitive actions are refused.")

            while (true) {
                print("recorder> ")
                val command = readlnOrNull()?.trim() ?: break
                when {
                    command.equals("quit", ignoreCase = true) ||
                        command.equals("q", ignoreCase = true) -> break
                    command.equals("url", ignoreCase = true) -> {
                        println(policy.safeUrl(session.currentUrl) ?: "<outside configured workspace scope>")
                    }
                    command.equals("scenarios", ignoreCase = true) -> {
                        println(SlackWorkspaceScenarioCatalog.render())
                    }
                    command.equals("scenario report", ignoreCase = true) -> {
                        println(progress.renderReport())
                    }
                    command.startsWith("scenario start ", ignoreCase = true) -> {
                        check(activeScenario == null) { "Finish the active scenario first: " + activeScenario }
                        val id = command.substringAfter("scenario start ").trim()
                        require(SlackWorkspaceScenarioCatalog.find(id) != null) {
                            "Unknown scenario '$id'. Type scenarios to list valid IDs."
                        }
                        checkAuthenticatedWorkspace(session, policy)
                        val classification = adapter.classifyAction(id)
                        if (classification != dev.mariusz.sphinx.recorder.WorkspaceActionClassification.READ_ONLY) {
                            println(
                                "Refused to start '$id': classification is $classification. " +
                                    "Use scenario skip <id> <reason> if it cannot be captured safely.",
                            )
                        } else {
                            session.beginManualAction(adapter, actionId = id)
                            progress.start(id)
                            activeScenario = id
                            println("Started scenario '$id'. Perform exactly one read-only UI interaction, then type scenario finish.")
                        }
                    }
                    command.equals("scenario finish", ignoreCase = true) -> {
                        val id = checkNotNull(activeScenario) { "No scenario is active. Use scenario start <id>." }
                        checkAuthenticatedWorkspace(session, policy)
                        session.finishManualAction(adapter)
                        progress.complete(id)
                        activeScenario = null
                        println("Scenario '$id' captured. Type scenario report to inspect remaining gaps.")
                    }
                    command.startsWith("scenario skip ", ignoreCase = true) -> {
                        check(activeScenario == null) { "Finish the active scenario before skipping another one." }
                        val payload = command.substringAfter("scenario skip ").trim()
                        val id = payload.substringBefore(' ').trim()
                        val reason = payload.substringAfter(' ', "").trim()
                        require(id.isNotBlank() && reason.isNotBlank()) {
                            "Use: scenario skip <id> <reason>"
                        }
                        progress.skip(id, reason)
                        println("Scenario '$id' marked skipped: $reason")
                    }
                    command.startsWith("capture ", ignoreCase = true) -> {
                        checkAuthenticatedWorkspace(session, policy)
                        val label = command.substringAfter(' ').trim()
                        require(label.isNotBlank()) { "Provide a state label, e.g. capture emoji-picker-open." }
                        val state = session.captureCurrentState(label)
                        println("Captured " + state.htmlFile + " and " + state.screenshotFile)
                    }
                    command.startsWith("begin ", ignoreCase = true) -> {
                        checkAuthenticatedWorkspace(session, policy)
                        val label = command.substringAfter(' ').trim()
                        require(label.isNotBlank()) { "Provide an action label, e.g. begin emoji-picker-open." }
                        val classification = adapter.classifyAction(label)
                        if (classification != dev.mariusz.sphinx.recorder.WorkspaceActionClassification.READ_ONLY) {
                            println(
                                "Refused to start '$label': classification is $classification. " +
                                    "Use a catalog scenario with a READ_ONLY classification.",
                            )
                        } else {
                            val state = session.beginManualAction(adapter, actionId = label)
                            println("Started " + label + "; now perform exactly one read-only UI interaction in Chromium.")
                            println("Before state: " + state.htmlFile)
                        }
                    }
                    command.equals("finish", ignoreCase = true) -> {
                        checkAuthenticatedWorkspace(session, policy)
                        val action = session.finishManualAction(adapter)
                        println("Finished " + action.label + "; after state recorded.")
                    }
                    command.isBlank() -> Unit
                    else -> println("Unknown command. Use: scenarios | scenario start <id> | scenario finish | scenario skip <id> <reason> | scenario report | capture <label> | begin <scenario-id> | finish | url | quit")
                }
            }
        }
        println("Recorder closed. Review the local manifest before sanitizing fixtures.")
    }

    private fun checkAuthenticatedWorkspace(
        recorder: BrowserWorkspaceRecorder,
        policy: WorkspaceUrlPolicy,
    ) {
        val currentUrl = recorder.currentUrl
        check(policy.isAllowedWorkspaceUrl(currentUrl)) {
            "The current page is not the configured workspace. Current location: " +
                (policy.safeUrl(currentUrl) ?: "<outside configured host scope>")
        }
        val path = java.net.URI(currentUrl).path.orEmpty().lowercase()
        val title = recorder.currentTitle.lowercase()
        val loginRoute = path.contains("signin") || path.contains("sign_in") || path.contains("login")
        val loginTitle = title.contains("sign in") || title.contains("log in")
        check(!loginRoute && !loginTitle && !recorder.hasPasswordField) {
            "Slack appears to be signed out. Complete login/SSO/MFA in the recorder browser, then try again."
        }
    }

    private fun confirm(prompt: String, expected: String): Boolean {
        print(prompt + " (type " + expected + "): ")
        return readlnOrNull()?.trim() == expected
    }

    private fun parseArgs(args: Array<String>): Options {
        var workspaceId = DEFAULT_WORKSPACE_ID
        var workspaceUrl = DEFAULT_WORKSPACE_URL
        val dataDirectory = defaultDataDirectory()
        var profileDirectory = dataDirectory.resolve("slack-workspace-recorder-profile")
        var outputDirectory = dataDirectory.resolve("slack-workspace-recorder")
        var allowedAuthenticationHosts = emptySet<String>()
        var help = false
        var index = 0
        while (index < args.size) {
            when (val argument = args[index]) {
                "--help", "-h" -> help = true
                "--workspace-id" -> workspaceId = args.getOrNull(++index)
                    ?: error("Missing value for --workspace-id")
                "--workspace-url" -> workspaceUrl = args.getOrNull(++index)
                    ?: error("Missing value for --workspace-url")
                "--profile-dir" -> profileDirectory = Path.of(args.getOrNull(++index)
                    ?: error("Missing value for --profile-dir"))
                "--output-dir" -> outputDirectory = Path.of(args.getOrNull(++index)
                    ?: error("Missing value for --output-dir"))
                "--auth-hosts" -> {
                    val rawHosts = args.getOrNull(++index) ?: error("Missing value for --auth-hosts")
                    allowedAuthenticationHosts = rawHosts.split(',')
                        .map { it.trim() }
                        .filter(String::isNotBlank)
                        .toSet()
                }
                else -> error("Unknown argument: " + argument)
            }
            index++
        }
        require(workspaceId.matches(Regex("T[A-Z0-9]{6,20}"))) {
            "Workspace ID must look like a Slack workspace ID (T...)."
        }
        val expectedPath = "/client/" + workspaceId
        val uri = java.net.URI(workspaceUrl)
        require(
            uri.scheme == "https" &&
                uri.host?.lowercase()?.endsWith(".slack.com") == true &&
                uri.userInfo == null &&
                (uri.port == -1 || uri.port == 443) &&
                (uri.path == expectedPath || uri.path.orEmpty().startsWith(expectedPath + "/")) &&
                uri.rawQuery == null &&
                uri.rawFragment == null,
        ) {
            "--workspace-url must be an HTTPS Slack workspace URL for the configured workspace ID."
        }
        return Options(
            workspaceId = workspaceId,
            workspaceUrl = workspaceUrl,
            profileDirectory = profileDirectory.toAbsolutePath().normalize(),
            outputDirectory = outputDirectory.toAbsolutePath().normalize(),
            allowedAuthenticationHosts = allowedAuthenticationHosts,
            help = help,
        )
    }

    private fun defaultDataDirectory(): Path {
        val windows = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
        return if (windows != null) {
            Path.of(windows).resolve("Sphinx")
        } else {
            Path.of(System.getProperty("user.home"), ".local", "share", "sphinx")
        }
    }

    private fun printUsage() {
        println(
            """
            Usage:
              gradle :connectors:slack:captureSlackWorkspace
                [-PslackRecorderWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1]
                [-PslackRecorderWorkspaceId=T0CJ373PAR1]
                [-PslackRecorderProfile=/path/to/dedicated-profile]
                [-PslackRecorderOutput=/path/to/local-capture]
                [-PslackRecorderAuthHosts=accounts.example.com,login.identity.example.com]

            Sign in once in the dedicated Chromium profile. On later runs, the
            persistent profile reuses the Slack session until Slack expires it.
            Authentication redirects are blocked unless their exact hosts are
            explicitly provided with slackRecorderAuthHosts. Workspace capture
            still requires returning to the configured Slack workspace.
            Navigate manually to the desired UI state and type:
              capture <label>  - save the current state
              scenarios        - list the Slack-first read-only capture checklist
              scenario start <id> - start a tracked, resumable scenario capture
              scenario finish  - complete the active scenario after its after-state is saved
              scenario skip <id> <reason> - record a skipped scenario and why
              scenario report  - print captured coverage and remaining gaps
              begin <scenario-id> - save before-state only for a catalogued READ_ONLY action
              finish           - save after-state and close the action record
              url
              quit

            Raw HTML and screenshots may contain private workspace content.
            Keep the profile and capture output outside Git and do not share them
            before sanitization. The recorder exposes no API that clicks controls,
            submits messages, adds reactions, changes read state or performs mutations.
            The operator controls the visible UI and must follow READ_ONLY scenario steps.
            """.trimIndent(),
        )
    }

    private data class Options(
        val workspaceId: String,
        val workspaceUrl: String,
        val profileDirectory: Path,
        val outputDirectory: Path,
        val allowedAuthenticationHosts: Set<String>,
        val help: Boolean,
    )
}
