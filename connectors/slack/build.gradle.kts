plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:application"))
    implementation(project(":core:security"))
    implementation(project(":core:automation"))
    implementation(project(":infrastructure:browser-recorder"))
    implementation(libs.coroutines.core)
    implementation(libs.playwright)
    implementation(libs.serialization.json)
    implementation("org.jsoup:jsoup:1.19.1")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.tukaani:xz:1.10")
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.register<JavaExec>("installSlackBrowser") {
    group = "playwright"
    description = "Install the Chromium browser used by the Slack UI connector."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.microsoft.playwright.CLI")
    args("install", "chromium")
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("captureSlackWorkspace") {
    group = "playwright"
    description = "Automatically crawl a dedicated authenticated Slack workspace and capture discovered UI states."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.connectors.slack.SlackWorkspaceRecorder")
    standardInput = System.`in`

    doFirst {
        val cliArgs = mutableListOf<String>()
        project.providers.gradleProperty("slackRecorderWorkspaceUrl").orNull?.let {
            cliArgs += listOf("--workspace-url", it)
        }
        project.providers.gradleProperty("slackRecorderWorkspaceId").orNull?.let {
            cliArgs += listOf("--workspace-id", it)
        }
        project.providers.gradleProperty("slackRecorderProfile").orNull?.let {
            cliArgs += listOf("--profile-dir", it)
        }
        project.providers.gradleProperty("slackRecorderOutput").orNull?.let {
            cliArgs += listOf("--output-dir", it)
        }
        project.providers.gradleProperty("slackRecorderAuthHosts").orNull?.let {
            cliArgs += listOf("--auth-hosts", it)
        }
        setArgs(cliArgs)
    }
}


/** Preferred command name; it runs the same automatic crawler as the legacy capture task. */
tasks.register("crawlSlackWorkspace") {
    group = "playwright"
    description = "Automatically explore the authenticated Slack workspace and capture its rendered UI."
    dependsOn("captureSlackWorkspace")
}

tasks.register<JavaExec>("sanitizeSlackWorkspaceCapture") {
    group = "playwright"
    description = "Sanitize a raw authenticated Slack capture into deterministic offline DOM fixtures."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.connectors.slack.SlackWorkspaceCaptureSanitizer")

    doFirst {
        val input = project.providers.gradleProperty("slackCaptureInput").orNull
            ?: error("Set -PslackCaptureInput=/path/to/raw-capture")
        val output = project.providers.gradleProperty("slackCaptureOutput").orNull
            ?: error("Set -PslackCaptureOutput=/path/to/sanitized-fixtures")
        setArgs(listOf(input, output))
    }
}

tasks.register<JavaExec>("captureSlackUiInventory") {
    group = "playwright"
    description = "Open a dedicated Slack browser and save a sanitized structural UI inventory."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.connectors.slack.SlackUiInventoryCapture")

    // Keep the interactive READY/CAPTURE prompts connected to the user's terminal.
    standardInput = System.`in`

    doFirst {
        val cliArgs = mutableListOf<String>()
        project.providers.gradleProperty("slackWorkspaceUrl").orNull?.let {
            cliArgs += listOf("--workspace-url", it)
        }
        project.providers.gradleProperty("slackWorkspaceId").orNull?.let {
            cliArgs += listOf("--workspace-id", it)
        }
        project.providers.gradleProperty("slackInventoryOutput").orNull?.let {
            cliArgs += listOf("--output-dir", it)
        }
        project.providers.gradleProperty("slackInventoryProfile").orNull?.let {
            cliArgs += listOf("--profile-dir", it)
        }
        project.providers.gradleProperty("slackInventoryMaxConversations").orNull?.let {
            cliArgs += listOf("--max-conversations", it)
        }
        project.providers.gradleProperty("slackInventoryCapturePurpose").orNull?.let {
            cliArgs += listOf("--capture-purpose", it)
        }
        project.providers.gradleProperty("slackInventoryTargetConversationId").orNull?.let {
            cliArgs += listOf("--target-conversation-id", it)
        }
        project.providers.gradleProperty("slackInventoryTargetRootTimestamp").orNull?.let {
            cliArgs += listOf("--target-root-timestamp", it)
        }
        setArgs(cliArgs)
    }
}

tasks.register<JavaExec>("captureSlackReadStateEvidence") {
    group = "playwright"
    description = "Passively capture sanitized READ/UNREAD evidence from the already-open Slack Threads view."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.connectors.slack.SlackReadStateEvidenceCapture")
    standardInput = System.`in`

    doFirst {
        val cliArgs = mutableListOf<String>()
        project.providers.gradleProperty("slackWorkspaceUrl").orNull?.let {
            cliArgs += listOf("--workspace-url", it)
        }
        project.providers.gradleProperty("slackWorkspaceId").orNull?.let {
            cliArgs += listOf("--workspace-id", it)
        }
        project.providers.gradleProperty("slackReadStateEvidenceOutput").orNull?.let {
            cliArgs += listOf("--output-dir", it)
        }
        project.providers.gradleProperty("slackReadStateEvidenceProfile").orNull?.let {
            cliArgs += listOf("--profile-dir", it)
        }
        setArgs(cliArgs)
    }
}


tasks.register<JavaExec>("captureSlackSidebarReadStateEvidence") {
    group = "playwright"
    description = "Passively inspect visible Slack sidebar read-state attribute evidence without exporting conversation names or message content."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.connectors.slack.SlackSidebarReadStateEvidenceCapture")
    standardInput = System.`in`

    doFirst {
        val cliArgs = mutableListOf<String>()
        project.providers.gradleProperty("slackWorkspaceUrl").orNull?.let {
            cliArgs += listOf("--workspace-url", it)
        }
        project.providers.gradleProperty("slackWorkspaceId").orNull?.let {
            cliArgs += listOf("--workspace-id", it)
        }
        project.providers.gradleProperty("slackSidebarReadStateProfile").orNull?.let {
            cliArgs += listOf("--profile-dir", it)
        }
        project.providers.gradleProperty("slackSidebarReadStateOutput").orNull?.let {
            cliArgs += listOf("--output-dir", it)
        }
        project.providers.gradleProperty("slackSidebarReadStateTargetConversationId").orNull?.let {
            cliArgs += listOf("--target-conversation-id", it)
        }
        setArgs(cliArgs)
    }
}


/**
 * Interactive, read-only capture of the visible global people-search results.
 * Reuses Sphinx's persistent Slack browser profile and never clicks a result or sends a message.
 */
tasks.register<JavaExec>("captureSlackUserSearch") {
    group = "playwright"
    description = "Capture DOM evidence for Slack global people-search results."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.connectors.slack.SlackUserSearchCapture")
    standardInput = System.`in`

    doFirst {
        fun required(name: String) = project.providers.gradleProperty(name).orNull
            ?: error("Set -P$name=...")
        setArgs(listOf(
            "--workspace-url", project.providers.gradleProperty("slackUserSearchWorkspaceUrl")
                .orElse("https://app.slack.com/client/T0CJ373PAR1").get(),
            "--workspace-id", project.providers.gradleProperty("slackUserSearchWorkspaceId")
                .orElse("T0CJ373PAR1").get(),
            "--query", project.providers.gradleProperty("slackUserSearchQuery")
                .orElse("mmawsff02").get(),
            "--profile-dir", project.providers.gradleProperty("slackUserSearchProfile")
                .orElse("${System.getProperty("user.home")}/.local/share/sphinx/slack-browser-profile").get(),
            "--output", required("slackUserSearchOutput"),
        ))
    }
}
