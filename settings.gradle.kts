pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "sphinx"

include(
    ":core:domain",
    ":core:security",
    ":core:application",
    ":core:automation",
    ":connectors:slack",
    ":infrastructure:browser-recorder",
    ":infrastructure:sqlite",
    ":infrastructure:manul",
    ":infrastructure:logging",
    ":infrastructure:mcp",
    ":app:desktop",
)
