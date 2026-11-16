plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(project(":core:application"))
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
}
