plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(libs.playwright)
    implementation(libs.serialization.json)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test {
    useJUnitPlatform()
}
