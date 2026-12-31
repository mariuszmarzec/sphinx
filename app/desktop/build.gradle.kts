plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:application"))
    implementation(project(":core:security"))
    implementation(project(":core:automation"))
    implementation(project(":connectors:slack"))
    implementation(project(":connectors:slack-api"))
    implementation(project(":infrastructure:credentials"))
    implementation(project(":infrastructure:sqlite"))
    implementation(project(":infrastructure:manul"))
    implementation(project(":infrastructure:logging"))
    implementation(project(":infrastructure:mcp"))
    implementation(libs.serialization.json)
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.12.0-alpha03")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.jetbrains.compose.ui:ui-test:1.12.2")
    testImplementation(platform(libs.ktor.bom))
    testImplementation(libs.mcp.kotlin.client)
    testImplementation(libs.ktor.client.cio)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

val desktopTestRuntimeClasspath = sourceSets.named("test").map { it.runtimeClasspath }

val sphinxJvmErrorLogDirectory = run {
    val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    val localAppData = System.getenv("LOCALAPPDATA")
    if (isWindows && !localAppData.isNullOrBlank()) {
        file(localAppData).resolve("Sphinx").resolve("logs")
    } else {
        file(System.getProperty("user.home")).resolve(".local/share/sphinx/logs")
    }
}
val sphinxJvmHeapDumpDirectory = sphinxJvmErrorLogDirectory.resolve("heap-dumps")
val sphinxJvmDiagnosticArgs = listOf(
    "-XX:ErrorFile=${sphinxJvmErrorLogDirectory.resolve("hs_err_pid%p.log").absolutePath}",
    "-XX:+HeapDumpOnOutOfMemoryError",
    "-XX:HeapDumpPath=${sphinxJvmHeapDumpDirectory.absolutePath}",
)

tasks.withType<org.gradle.api.tasks.JavaExec>().configureEach {
    jvmArgs(sphinxJvmDiagnosticArgs)
    doFirst {
        sphinxJvmErrorLogDirectory.mkdirs()
        sphinxJvmHeapDumpDirectory.mkdirs()
        // Retain at most two prior heap dumps; a new OOM dump may be large.
        sphinxJvmHeapDumpDirectory.listFiles { candidate ->
            candidate.isFile && candidate.name.matches(Regex("^java_pid\\d+\\.hprof$"))
        }?.sortedByDescending { it.lastModified() }
            ?.drop(2)
            ?.forEach { stale -> runCatching { stale.delete() } }
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("sphinx.test.runtimeClasspath", desktopTestRuntimeClasspath.get().asPath)
}

val sphinxPackagedJvmDiagnosticArgs = listOf(
    // ErrorFile is a VM-creation option: use a relative path because a native
    // distribution is built on a different machine/home than the runtime user.
    // HotSpot falls back to the OS temp directory if the working directory is not writable.
    "-XX:ErrorFile=hs_err_pid%p.log",
    "-XX:+HeapDumpOnOutOfMemoryError",
)

compose.desktop {
    application {
        mainClass = "dev.mariusz.sphinx.desktop.MainKt"
        jvmArgs += sphinxPackagedJvmDiagnosticArgs
        nativeDistributions {
            // Runtime configures HeapDumpPath through HotSpotDiagnosticMXBean.
            // The desktop runtime persists Inbox and audit state through JDBC/SQLite.
            modules("java.sql", "jdk.management", "jdk.httpserver")
        }
    }
}


/**
 * Local live Slack E2E runner. It creates the normal Slack connector and the in-process
 * application API, but deliberately does not start MCP, the watcher or the Manul intake.
 *
 * Example:
 * ./gradlew :app:desktop:liveSlackE2E \
 *   -PslackLiveE2EConfig="$HOME/.config/sphinx/workspace.json"
 *
 * Workspace and safe read-only scenario defaults are inferred from the config.
 * Optional -PslackLiveE2EWorkspaceId / -PslackLiveE2EScenario properties override them.
 */
tasks.register<JavaExec>("liveSlackE2E") {
    group = "verification"
    description = "Run local live Slack scenarios through the application API, without MCP or an LLM."
    dependsOn(tasks.named("classes"))
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.mariusz.sphinx.desktop.SlackLiveE2ERunner")

    doFirst {
        fun requiredProperty(name: String): String =
            project.providers.gradleProperty(name).orNull
                ?.takeIf(String::isNotBlank)
                ?: error("Set -P$name=...")

        val cliArgs = mutableListOf(
            "--config", requiredProperty("slackLiveE2EConfig"),
        )
        val optionalProperties = mapOf(
            "slackLiveE2EWorkspaceId" to "workspace-id",
            "slackLiveE2EScenario" to "scenario",
            "slackLiveE2EUserQuery" to "user-query",
            "slackLiveE2EExpectedUserId" to "expect-user-id",
            "slackLiveE2EExpectedDestinationId" to "expect-destination-id",
            "slackLiveE2EQueryWorkspaceId" to "query-workspace-id",
            "slackLiveE2EInvalidCase" to "invalid-case",
            "slackLiveE2EExpectMessageId" to "expect-message-id",
            "slackLiveE2EExpectThreadRoot" to "expect-thread-root",
            "slackLiveE2EExpectReadState" to "expect-read-state",
            "slackLiveE2EQuery" to "query",
            "slackLiveE2EDestinationKind" to "destination-kind",
            "slackLiveE2EDestinationId" to "destination-id",
            "slackLiveE2EConversationId" to "conversation-id",
            "slackLiveE2EConversationKind" to "conversation-kind",
            "slackLiveE2EThreadConversationId" to "thread-conversation-id",
            "slackLiveE2EThreadConversationKind" to "thread-conversation-kind",
            "slackLiveE2EMessagePermalink" to "permalink",
            "slackLiveE2EMessageId" to "message-id",
            "slackLiveE2EEmoji" to "emoji",
            "slackLiveE2EAction" to "action",
            "slackLiveE2EMessage" to "message",
            "slackLiveE2ERequestId" to "request-id",
            "slackLiveE2EThreadReplyMessage" to "thread-reply-message",
            "slackLiveE2EThreadRequestId" to "thread-request-id",
            "slackLiveE2EThreadRoot" to "thread-root",
            "slackLiveE2ELimit" to "limit",
            "slackLiveE2EExpectCount" to "expect-count",
            "slackLiveE2EDirection" to "direction",
            "slackLiveE2EReport" to "report",
        )
        optionalProperties.forEach { (property, argument) ->
            project.providers.gradleProperty(property).orNull
                ?.takeIf(String::isNotBlank)
                ?.let { cliArgs += listOf("--$argument", it) }
        }
        val authorizationProperties = mapOf(
            "slackLiveE2EAuthorizeSend" to "authorize-send",
            "slackLiveE2EAuthorizeThreadReply" to "authorize-thread-reply",
            "slackLiveE2EAuthorizeReaction" to "authorize-reaction",
            "slackLiveE2EAuthorizeNavigation" to "authorize-navigation",
        )
        authorizationProperties.forEach { (property, argument) ->
            project.providers.gradleProperty(property).orNull
                ?.takeIf(String::isNotBlank)
                ?.let { cliArgs += listOf("--$argument", it) }
        }
        setArgs(cliArgs)
    }
}
