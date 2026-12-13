plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(libs.playwright)
    implementation(libs.serialization.json)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.jupiter.engine)
    // No additional secrets in dependencies needed for core recorder tests
}

tasks.test {
    useJUnitPlatform()
}
