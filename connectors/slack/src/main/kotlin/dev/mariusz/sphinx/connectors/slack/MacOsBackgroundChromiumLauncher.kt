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

        val lockFile = userDataDirectory.resolve(SINGLETON_LOCK_FILE)
        val lockState = readSingletonLockState(lockFile)
        when (lockState) {
            SingletonLockState.LIVE_LOCAL_PROCESS -> {
                return connectToActivePort(
                    playwright = playwright,
                    activePortFile = activePortFile,
                    timeoutMillis = minOf(timeoutMillis, EXISTING_BROWSER_CONNECT_TIMEOUT_MILLIS),
                ) ?: throw IllegalStateException(
                    "Chromium still owns the Sphinx profile but its DevTools endpoint is unavailable; " +
                        "refusing to start a second browser: $userDataDirectory",
                )
            }
            SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS -> throw IllegalStateException(
                "Chromium profile ownership cannot be verified; refusing to attach or launch against it: $userDataDirectory",
            )
            SingletonLockState.STALE_LOCAL_PROCESS,
            SingletonLockState.NO_LOCK -> Unit
        }

        // Chromium leaves Singleton* metadata after an unclean exit. Remove only
        // demonstrably stale locks; never launch against a profile owned by a live or
        // foreign-host process. Cookies, storage and all other profile data are retained.
        clearStaleProfileArtifacts(userDataDirectory, lockState);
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

    internal enum class SingletonLockState {
        NO_LOCK,
        LIVE_LOCAL_PROCESS,
        STALE_LOCAL_PROCESS,
        UNKNOWN_OR_FOREIGN_PROCESS,
    }

    internal fun classifySingletonLock(
        lockTarget: String,
        currentHostName: String,
        isProcessAlive: (Long) -> Boolean,
    ): SingletonLockState {
        val separator = lockTarget.lastIndexOf('-')
        if (separator <= 0 || separator == lockTarget.lastIndex) {
            return SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS
        }
        val ownerHost = lockTarget.substring(0, separator)
        val ownerPid = lockTarget.substring(separator + 1).toLongOrNull()
            ?: return SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS
        if (ownerPid <= 0 || ownerHost != currentHostName) {
            return SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS
        }
        return if (isProcessAlive(ownerPid)) {
            SingletonLockState.LIVE_LOCAL_PROCESS
        } else {
            SingletonLockState.STALE_LOCAL_PROCESS
        }
    }

    private fun readSingletonLockState(lockFile: Path): SingletonLockState {
        if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) return SingletonLockState.NO_LOCK
        if (!Files.isSymbolicLink(lockFile)) return SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS
        val lockTarget = runCatching { Files.readSymbolicLink(lockFile).toString() }.getOrNull()
            ?: return SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS
        val currentHost = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
            ?: return SingletonLockState.UNKNOWN_OR_FOREIGN_PROCESS
        return classifySingletonLock(lockTarget, currentHost) { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        }
    }

    private fun clearStaleProfileArtifacts(
        userDataDirectory: Path,
        lockState: SingletonLockState,
    ) {
        require(
            lockState == SingletonLockState.NO_LOCK || lockState == SingletonLockState.STALE_LOCAL_PROCESS,
        ) { "Only an unowned or demonstrably stale Chromium profile can be recovered" }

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
        "-n",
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
                // Preserve browser-owned settings and avoid Playwright's default
                // context overrides on the operator's persistent profile.
                .setNoDefaults(true)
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
