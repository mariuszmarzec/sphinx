package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.CDPSession
import com.microsoft.playwright.Playwright
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Starts the bundled Chromium through macOS Launch Services without activating it,
 * then attaches Playwright to the dedicated persistent profile over loopback CDP.
 *
 * This is opt-in because Playwright documents CDP as lower-fidelity than its native
 * browser protocol. The caller must keep the profile dedicated to Sphinx.
 */
internal object MacOsBackgroundChromiumLauncher {
    internal data class Session(
        val browser: Browser,
        val context: BrowserContext,
        val browserCdpSession: CDPSession,
    ) {
        /** Close the browser process we launched, not merely the Playwright connection. */
        fun closeBrowser() {
            runCatching { browserCdpSession.send("Browser.close") }
            runCatching { browserCdpSession.detach() }
            runCatching { browser.close() }
        }
    }

    fun launch(
        playwright: Playwright,
        profileDirectory: Path,
        timeoutMillis: Long,
    ): Session {
        check(isMacOs()) {
            "macOsBackgroundLaunch is supported only on macOS"
        }
        require(timeoutMillis > 0) { "Browser launch timeout must be positive" }

        val userDataDirectory = profileDirectory.toAbsolutePath().normalize()
        Files.createDirectories(userDataDirectory)
        val activePortFile = userDataDirectory.resolve(DEVTOOLS_ACTIVE_PORT_FILE)
        val executablePath = Path.of(playwright.chromium().executablePath())
        val appBundle = findAppBundle(executablePath)
            ?: throw IllegalStateException(
                "Playwright Chromium executable is not inside a macOS .app bundle: $executablePath",
            )

        if (Files.exists(activePortFile)) {
            val existingConnection = runCatching {
                connectToActivePort(
                    playwright = playwright,
                    activePortFile = activePortFile,
                    timeoutMillis = minOf(timeoutMillis, EXISTING_BROWSER_CONNECT_TIMEOUT_MILLIS),
                )
            }
            existingConnection.getOrNull()?.let { return it }
        }

        // Chromium leaves Singleton* metadata after an unclean exit. Remove only
        // demonstrably stale locks; never launch against a profile owned by a live or
        // foreign-host process. Cookies, storage and all other profile data are retained.
        clearStaleProfileArtifacts(userDataDirectory)
        launchInBackground(appBundle, userDataDirectory)
        return awaitNewBrowser(
            playwright = playwright,
            activePortFile = activePortFile,
            timeoutMillis = timeoutMillis,
        )
    }

    internal fun isMacOs(osName: String = System.getProperty("os.name").orEmpty()): Boolean =
        osName.startsWith("Mac", ignoreCase = true)

    internal fun findAppBundle(executablePath: Path): Path? =
        generateSequence(executablePath.toAbsolutePath().normalize()) { it.parent }
            .firstOrNull { it.fileName?.toString()?.endsWith(".app", ignoreCase = true) == true }

    internal fun isSingletonLockOwnedByLiveProcess(
        lockTarget: String,
        currentHostName: String,
        isProcessAlive: (Long) -> Boolean,
    ): Boolean {
        val separator = lockTarget.lastIndexOf('-')
        if (separator <= 0 || separator == lockTarget.lastIndex) return true
        val ownerHost = lockTarget.substring(0, separator)
        val ownerPid = lockTarget.substring(separator + 1).toLongOrNull() ?: return true
        if (ownerPid <= 0 || ownerHost != currentHostName) return true
        return isProcessAlive(ownerPid)
    }

    private fun clearStaleProfileArtifacts(userDataDirectory: Path) {
        val lockFile = userDataDirectory.resolve(SINGLETON_LOCK_FILE)
        if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSymbolicLink(lockFile)) {
                throw IllegalStateException(
                    "Chromium profile has a non-symlink SingletonLock; refusing to alter a possibly active profile: $userDataDirectory",
                )
            }
            val lockTarget = runCatching { Files.readSymbolicLink(lockFile).toString() }.getOrNull()
                ?: throw IllegalStateException("Could not read Chromium SingletonLock: $lockFile")
            val currentHost = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
                ?: throw IllegalStateException("Could not determine this Mac's hostname to validate Chromium profile ownership")
            val live = isSingletonLockOwnedByLiveProcess(lockTarget, currentHost) { pid ->
                ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
            }
            if (live) {
                throw IllegalStateException(
                    "The Sphinx Chromium profile is still owned by a live or foreign-host process; refusing to launch a second browser: $userDataDirectory",
                )
            }
        }

        listOf(SINGLETON_LOCK_FILE, SINGLETON_SOCKET_FILE, SINGLETON_COOKIE_FILE, DEVTOOLS_ACTIVE_PORT_FILE)
            .forEach { name -> Files.deleteIfExists(userDataDirectory.resolve(name)) }
    }

    internal fun parseDevToolsActivePort(content: String): Int? {
        val lines = content.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.size < 2) return null
        val port = lines.first().toIntOrNull() ?: return null
        if (port !in 1..65_535) return null
        if (!lines[1].startsWith("/devtools/browser/")) return null
        return port
    }

    internal fun buildOpenCommand(appBundle: Path, userDataDirectory: Path): List<String> = listOf(
        OPEN_COMMAND,
        "-g",
        "-a",
        appBundle.toAbsolutePath().normalize().toString(),
        "--args",
        "--user-data-dir=${userDataDirectory.toAbsolutePath().normalize()}",
        "--remote-debugging-address=127.0.0.1",
        "--remote-debugging-port=0",
        "--no-first-run",
        "--no-default-browser-check",
    )

    private fun launchInBackground(appBundle: Path, userDataDirectory: Path) {
        val process = ProcessBuilder(buildOpenCommand(appBundle, userDataDirectory))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val exited = process.waitFor(OPEN_COMMAND_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        if (!exited) {
            process.destroyForcibly()
            throw IllegalStateException("macOS 'open -g' did not return after launching Chromium")
        }
        check(process.exitValue() == 0) {
            "macOS 'open -g' failed to launch Playwright Chromium (exit ${process.exitValue()})"
        }
    }

    internal fun connectToActivePort(
        playwright: Playwright,
        activePortFile: Path,
        timeoutMillis: Long,
    ): Session? {
        val port = runCatching {
            parseDevToolsActivePort(Files.readString(activePortFile))
        }.getOrNull() ?: return null
        return connect(playwright, port, timeoutMillis)
    }

    private fun awaitNewBrowser(
        playwright: Playwright,
        activePortFile: Path,
        timeoutMillis: Long,
    ): Session {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var lastFailure: Throwable? = null
        while (System.nanoTime() < deadline) {
            val port = runCatching {
                if (Files.isRegularFile(activePortFile)) {
                    parseDevToolsActivePort(Files.readString(activePortFile))
                } else {
                    null
                }
            }.getOrNull()
            if (port != null) {
                val session = runCatching {
                    connect(playwright, port, CONNECT_ATTEMPT_TIMEOUT_MILLIS)
                }.onFailure { lastFailure = it }.getOrNull()
                if (session != null) return session
            }
            Thread.sleep(100)
        }
        throw IllegalStateException(
            "Timed out waiting for macOS background Chromium to publish a usable DevToolsActivePort " +
                "in $activePortFile",
            lastFailure,
        )
    }

    private fun connect(playwright: Playwright, port: Int, timeoutMillis: Long): Session {
        val browser = playwright.chromium().connectOverCDP(
            "http://127.0.0.1:$port/",
            BrowserType.ConnectOverCDPOptions()
                .setIsLocal(true)
                .setTimeout(timeoutMillis.toDouble()),
        )
        try {
            val context = browser.contexts().firstOrNull()
                ?: throw IllegalStateException("Connected Chromium has no persistent default BrowserContext")
            val cdpSession = browser.newBrowserCDPSession()
            return Session(browser, context, cdpSession)
        } catch (error: Exception) {
            runCatching { browser.close() }
            throw error
        }
    }

    private const val OPEN_COMMAND = "/usr/bin/open"
    private const val DEVTOOLS_ACTIVE_PORT_FILE = "DevToolsActivePort"
    private const val SINGLETON_LOCK_FILE = "SingletonLock"
    private const val SINGLETON_SOCKET_FILE = "SingletonSocket"
    private const val SINGLETON_COOKIE_FILE = "SingletonCookie"
    private const val OPEN_COMMAND_TIMEOUT_MILLIS = 5_000L
    private const val CONNECT_ATTEMPT_TIMEOUT_MILLIS = 1_000L
    private const val EXISTING_BROWSER_CONNECT_TIMEOUT_MILLIS = 3_000L
}
