package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MacOsBackgroundChromiumLauncherTest {
    @Test
    fun `DevToolsActivePort parser requires a valid port and browser websocket path`() {
        assertEquals(
            9222,
            MacOsBackgroundChromiumLauncher.parseDevToolsActivePort(
                "9222\n/devtools/browser/abc123\n",
            ),
        )
        assertEquals(null, MacOsBackgroundChromiumLauncher.parseDevToolsActivePort(""))
        assertEquals(null, MacOsBackgroundChromiumLauncher.parseDevToolsActivePort("0\n/devtools/browser/id"))
        assertEquals(null, MacOsBackgroundChromiumLauncher.parseDevToolsActivePort("65536\n/devtools/browser/id"))
        assertEquals(null, MacOsBackgroundChromiumLauncher.parseDevToolsActivePort("9222\n/devtools/page/id"))
    }

    @Test
    fun `singleton lock validation refuses live and foreign profile owners`() {
        assertEquals(
            MacOsBackgroundChromiumLauncher.SingletonLockState.LIVE_LOCAL_PROCESS,
            MacOsBackgroundChromiumLauncher.classifySingletonLock("mac-host-321", "mac-host") { it == 321L },
        )
        assertEquals(
            MacOsBackgroundChromiumLauncher.SingletonLockState.STALE_LOCAL_PROCESS,
            MacOsBackgroundChromiumLauncher.classifySingletonLock("mac-host-321", "mac-host") { false },
        )
        assertEquals(
            MacOsBackgroundChromiumLauncher.SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS,
            MacOsBackgroundChromiumLauncher.classifySingletonLock("other-host-321", "mac-host") { false },
        )
        assertEquals(
            MacOsBackgroundChromiumLauncher.SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS,
            MacOsBackgroundChromiumLauncher.classifySingletonLock("malformed", "mac-host") { false },
        )
    }

    @Test
    fun `Chromium executable path resolves to its enclosing macOS app bundle`() {
        val executable = Path.of(
            "/Users/test/Library/Caches/ms-playwright/chromium-1234/chrome-mac/Chromium.app/Contents/MacOS/Chromium",
        )
        assertEquals(
            Path.of("/Users/test/Library/Caches/ms-playwright/chromium-1234/chrome-mac/Chromium.app"),
            MacOsBackgroundChromiumLauncher.findAppBundle(executable),
        )
        assertEquals(null, MacOsBackgroundChromiumLauncher.findAppBundle(Path.of("/usr/bin/chromium")))
    }

    @Test
    fun `macOS Launch Services command requests background launch without hiding app`() {
        val command = MacOsBackgroundChromiumLauncher.buildOpenCommand(
            Path.of("/Applications/Chromium.app"),
            Path.of("/tmp/sphinx-profile"),
        )
        assertEquals("/usr/bin/open", command.first())
        assertTrue(command.contains("-n"), "Use a dedicated Chromium app instance rather than forwarding args to another one")
        assertTrue(command.contains("-g"), "Launch Services must not activate Chromium")
        assertFalse(command.contains("-j"), "Chromium remains visible rather than hidden")
        assertTrue(command.contains("--remote-debugging-address=127.0.0.1"))
        assertTrue(command.contains("--remote-debugging-port=0"))
        assertTrue(command.any { it.startsWith("--user-data-dir=") })
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun `Launch Services starts a dedicated visible Chromium and exposes its persistent CDP context`() {
        val directory = Files.createTempDirectory("sphinx-macos-open-background-test")
        val profile = directory.resolve("profile")
        Files.createDirectories(profile)
        val playwright = Playwright.create()
        var session: MacOsBackgroundChromiumLauncher.Session? = null

        try {
            session = MacOsBackgroundChromiumLauncher.launch(
                playwright = playwright,
                profileDirectory = profile,
                timeoutMillis = 30_000,
            )
            val context = session.context
            val page = context.pages().firstOrNull() ?: context.newPage()
            assertEquals(2, page.evaluate("1 + 1"))
            assertTrue(Files.isRegularFile(profile.resolve("DevToolsActivePort")))
            assertTrue(context.pages().isNotEmpty())
        } finally {
            runCatching { session?.closeBrowser() }
            runCatching { terminateChromiumForProfile(profile) }
            runCatching { playwright.close() }
            directory.toFile().deleteRecursively()
        }
    }

    private fun terminateChromiumForProfile(profile: Path) {
        val argument = "--user-data-dir=${profile.toAbsolutePath().normalize()}"
        val owned = ProcessHandle.allProcesses().filter { process ->
            process.info().commandLine().orElse("").contains(argument)
        }.toList()
        owned.forEach { process -> runCatching { process.destroy() } }
        owned.forEach { process ->
            runCatching {
                if (!process.onExit().get(2, TimeUnit.SECONDS).isAlive) return@runCatching
                process.destroyForcibly()
            }
        }
    }

    @Test
    fun `CDP attachment supports persistent page and popup lifecycle`() {
        val directory = Files.createTempDirectory("sphinx-chromium-cdp-test")
        val profile = directory.resolve("profile")
        Files.createDirectories(profile)
        val activePortFile = profile.resolve("DevToolsActivePort")
        val playwright = Playwright.create()
        var process: Process? = null
        var session: MacOsBackgroundChromiumLauncher.Session? = null

        try {
            val command = mutableListOf(
                playwright.chromium().executablePath(),
                "--user-data-dir=$profile",
                "--remote-debugging-address=127.0.0.1",
                "--remote-debugging-port=0",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-dev-shm-usage",
                "--headless=new",
            )
            if (System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)) {
                command += "--no-sandbox"
            }
            command += "about:blank"
            process = ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var lastError: Throwable? = null
            while (session == null && System.nanoTime() < deadline) {
                try {
                    session = MacOsBackgroundChromiumLauncher.connectToActivePort(
                        playwright = playwright,
                        activePortFile = activePortFile,
                        timeoutMillis = 1_000,
                    )
                } catch (error: Exception) {
                    lastError = error
                }
                if (session == null) Thread.sleep(100)
            }
            val connectedSession = assertNotNull(
                session,
                "Chromium did not expose a usable CDP endpoint: $lastError",
            )

            val context = connectedSession.context
            val page = context.pages().firstOrNull() ?: context.newPage()
            assertEquals(2, page.evaluate("1 + 1"))

            val popupRef = AtomicReference<com.microsoft.playwright.Page?>()
            page.onPopup { popup -> popupRef.set(popup) }
            page.setContent(
                """<button id="open" onclick="window.open('about:blank', '_blank')">Open popup</button>""",
            )
            page.locator("#open").click()

            val popupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (popupRef.get() == null && System.nanoTime() < popupDeadline) Thread.sleep(50)
            val popup = assertNotNull(popupRef.get(), "Page.onPopup must remain functional over CDP")
            assertEquals(2, context.pages().size)
            popup.close()
            assertEquals(1, context.pages().size)
        } finally {
            runCatching { session?.closeBrowser() }
            runCatching {
                if (process != null && !process.isAlive) {
                    process.waitFor(1, TimeUnit.SECONDS)
                } else if (process != null) {
                    process.waitFor(5, TimeUnit.SECONDS)
                }
            }
            if (process?.isAlive == true) process?.destroyForcibly()
            runCatching { playwright.close() }
            directory.toFile().deleteRecursively()
        }
    }
}
