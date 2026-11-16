plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:application"))
    implementation(libs.coroutines.core)
    implementation(libs.playwright)
    implementation(libs.serialization.json)
}

tasks.register<JavaExec>("installSlackBrowser") {
    group = "playwright"
    description = "Install the Chromium browser used by the Slack UI connector."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.microsoft.playwright.CLI")
    args("install", "chromium")
}
