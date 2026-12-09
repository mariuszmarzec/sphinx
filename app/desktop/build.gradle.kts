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
    implementation(project(":infrastructure:sqlite"))
    implementation(project(":infrastructure:manul"))
    implementation(project(":infrastructure:logging"))
    implementation(project(":infrastructure:mcp"))
    implementation(libs.serialization.json)
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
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

tasks.withType<org.gradle.api.tasks.JavaExec>().configureEach {
    jvmArgs("-XX:ErrorFile=${sphinxJvmErrorLogDirectory.resolve("hs_err_pid%p.log").absolutePath}")
    doFirst {
        sphinxJvmErrorLogDirectory.mkdirs()
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("sphinx.test.runtimeClasspath", desktopTestRuntimeClasspath.get().asPath)
}

compose.desktop {
    application {
        mainClass = "dev.mariusz.sphinx.desktop.MainKt"
    }
}
