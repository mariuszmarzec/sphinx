package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class MacOsBackgroundLaunchFocusTest {
    @Test
    @EnabledOnOs(OS.MAC)
    fun `background Chromium launch preserves the frontmost application`() {
        val profile = Files.createTempDirectory("sphinx-macos-background-focus").resolve("profile")
        Files.createDirectories(profile)
        val playwright = Playwright.create()
        var session: MacOsBackgroundChromiumLauncher.Session? = null

        try {
            val frontmostBefore = frontmostBundleIdentifier()
            assumeTrue(
                !frontmostBefore.isNullOrBlank(),
                "This test requires an interactive macOS Launch Services session",
            )

            session = MacOsBackgroundChromiumLauncher.launch(
                playwright = playwright,
                profileDirectory = profile,
                timeoutMillis = 30_000,
            )
            Thread.sleep(750)

            val frontmostAfter = frontmostBundleIdentifier()
            assertEquals(
                frontmostBefore,
                frontmostAfter,
                "Launching Chromium with 'open -g' must not activate it over the previously frontmost app",
            )
        } finally {
            runCatching { session?.closeBrowser() }
            runCatching { playwright.close() }
            profile.parent.toFile().deleteRecursively()
        }
    }

    private fun frontmostBundleIdentifier(): String? {
        val source = """
            import AppKit
            print(NSWorkspace.shared.frontmostApplication?.bundleIdentifier ?? "")
        """.trimIndent()
        val process = ProcessBuilder("/usr/bin/swift", "-e", source)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Timed out reading the macOS frontmost application")
        }
        check(process.exitValue() == 0) { "Could not query NSWorkspace.frontmostApplication" }
        return process.inputStream.bufferedReader().use { it.readText().trim() }.takeIf(String::isNotBlank)
    }
}
