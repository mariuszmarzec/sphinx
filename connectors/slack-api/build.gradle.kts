plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(project(":infrastructure:credentials"))
    implementation(project(":core:domain"))
    implementation(libs.serialization.json)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test { useJUnitPlatform() }
