plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:application"))
    implementation(libs.coroutines.core)
    implementation(libs.playwright)
    implementation(libs.serialization.json)
    testImplementation(kotlin("test-junit5"))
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
    // Chromium is not supported on the agent host (ubuntu20.04). The DOM fixture
    // test requires a real browser; exclude it on that platform so the polling and
    // config tests can run deterministically here. It still runs on ubuntu-latest
    // in CI, where Playwright Chromium is installable.
    val isAgentHost = System.getProperty("os.name").equals("Linux", ignoreCase = true) &&
        System.getProperty("os.version").contains("20.04")
    if (isAgentHost) {
        filter {
            excludePatterns += listOf(
                "dev.mariusz.sphinx.connectors.slack.PlaywrightSlackDomFixtureTest",
            )
        }
    }
}
