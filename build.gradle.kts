plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.compose.compiler) apply false
}

allprojects {
    group = "dev.mariusz.sphinx"
    version = "1.0.0"
}

subprojects {
    // Preserve actionable JUnit details in CI logs so E2E failures can be
    // diagnosed from exact assertion messages and stack traces.
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        // Keep javac and kotlinc on the same JDK and bytecode target.
        // Kotlin is explicitly configured for JVM 21 below, so Java must use
        // the matching toolchain instead of Gradle's default JVM 17 target.
        extensions.configure<org.gradle.api.plugins.JavaPluginExtension> {
            toolchain {
                languageVersion.set(org.gradle.jvm.toolchain.JavaLanguageVersion.of(21))
            }
        }

        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
            compilerOptions {
                jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
            }
        }
    }
}


// Offline end-to-end acceptance harness for the Slack thread-reply flow.
// It drives the real acceptance runner through a local fake MCP server and SQLite;
// no live Slack workspace or credentials are required.
tasks.register<Exec>("e2e") {
    group = "verification"
    description = "Run the Slack thread-reply E2E acceptance harness against a local fake MCP server."
    workingDir = rootDir
    commandLine(
        providers.environmentVariable("PYTHON").orElse("python3").get(),
        "-m", "unittest", "discover",
        "-s", "scripts",
        "-p", "test_slack_thread_reply_acceptance.py",
        "-v",
    )
}
