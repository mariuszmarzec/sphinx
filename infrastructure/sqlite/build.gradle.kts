plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:application"))
    implementation(project(":core:security"))
    implementation(project(":core:automation"))
    implementation(project(":connectors:slack"))
    implementation(libs.coroutines.core)
    implementation(libs.sqlite.jdbc)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test {
    useJUnitPlatform()
}
