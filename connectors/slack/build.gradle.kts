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
