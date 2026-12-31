plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    implementation(libs.jna.platform)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test { useJUnitPlatform() }
