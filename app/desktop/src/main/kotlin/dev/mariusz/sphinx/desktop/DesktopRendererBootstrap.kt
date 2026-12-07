package dev.mariusz.sphinx.desktop

/**
 * Selects a stable renderer in WSL before Compose creates its first Skia layer.
 *
 * WSLg may not expose a Linux OpenGL context to Skiko on every host/driver setup.
 * Software rendering is a safe default there; explicit environment/JVM settings
 * always take precedence.
 */
internal object DesktopRendererBootstrap {
    fun rendererOverride(
        osName: String,
        environment: Map<String, String>,
        configuredRenderer: String?,
    ): String? {
        val isLinux = osName.startsWith("Linux", ignoreCase = true)
        val isWsl = !environment["WSL_DISTRO_NAME"].isNullOrBlank() ||
            !environment["WSL_INTEROP"].isNullOrBlank()
        if (!isLinux || !isWsl) return null
        if (!environment["SKIKO_RENDER_API"].isNullOrBlank() || !configuredRenderer.isNullOrBlank()) return null
        return "SOFTWARE"
    }

    fun applyWslDefault() {
        val renderer = rendererOverride(
            osName = System.getProperty("os.name").orEmpty(),
            environment = System.getenv(),
            configuredRenderer = System.getProperty("skiko.renderApi"),
        ) ?: return
        System.setProperty("skiko.renderApi", renderer)
    }
}
