package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class MacOsBackgroundLaunchFocusTest {
    @Test
    @EnabledOnOs(OS.MAC)
    @EnabledIfEnvironmentVariable(named = "SPHINX_INTERACTIVE_MACOS", matches = "true")
    fun `background Chromium launch preserves the frontmost application`() {
        val testDirectory = Files.createTempDirectory("sphinx-macos-background-focus")
        val profile = testDirectory.resolve("profile")
        Files.createDirectories(profile)
        val frontmostProbe = compileFrontmostProbe(testDirectory)
        val playwright = Playwright.create()
        var session: MacOsBackgroundChromiumLauncher.Session? = null

        try {
            val frontmostBefore = frontmostBundleIdentifier(frontmostProbe)
            check(frontmostBefore.isNotBlank()) {
                "This macOS runner has no frontmost GUI application; the focus test requires an interactive session"
            }

            session = MacOsBackgroundChromiumLauncher.launch(
                playwright = playwright,
                profileDirectory = profile,
                timeoutMillis = 30_000,
            )
            Thread.sleep(750)

            val frontmostAfter = frontmostBundleIdentifier(frontmostProbe)
            check(frontmostAfter.isNotBlank()) {
                "NSWorkspace stopped reporting a frontmost application after launching Chromium"
            }
            assertEquals(
                frontmostBefore,
                frontmostAfter,
                "Launching Chromium with 'open -n -g' must not activate it over the previously frontmost app",
            )
        } finally {
            runCatching { session?.closeBrowser() }
            runCatching { playwright.close() }
            testDirectory.toFile().deleteRecursively()
        }
    }

    private fun compileFrontmostProbe(directory: Path): Path {
        val source = directory.resolve("frontmost-app.m")
        val executable = directory.resolve("frontmost-app")
        Files.writeString(
            source,
            """
                #import <AppKit/AppKit.h>
                #include <stdio.h>

                int main(void) {
                    @autoreleasepool {
                        NSRunningApplication *application =
                            [[NSWorkspace sharedWorkspace] frontmostApplication];
                        NSString *bundleIdentifier = application.bundleIdentifier ?: @"";
                        puts(bundleIdentifier.UTF8String);
                    }
                    return 0;
                }
            """.trimIndent(),
        )
        val compile = ProcessBuilder(
            "/usr/bin/clang",
            "-fobjc-arc",
            "-framework",
            "AppKit",
            source.toString(),
            "-o",
            executable.toString(),
        )
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!compile.waitFor(30, TimeUnit.SECONDS)) {
            compile.destroyForcibly()
            error("Timed out compiling the AppKit frontmost-application probe")
        }
        check(compile.exitValue() == 0) { "Could not compile the AppKit frontmost-application probe" }
        return executable
    }

    private fun frontmostBundleIdentifier(probe: Path): String {
        val process = ProcessBuilder(probe.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Timed out reading the macOS frontmost application")
        }
        check(process.exitValue() == 0) { "Could not query NSWorkspace.frontmostApplication" }
        return process.inputStream.bufferedReader().use { it.readText().trim() }
    }
}
