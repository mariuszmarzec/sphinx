package dev.mariusz.sphinx.recorder

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BrowserWorkspaceRecorderConfigTest {
    private val policy = WorkspaceUrlPolicy(
        allowedHosts = setOf("app.slack.com"),
        allowedPathPrefixes = setOf("/client/T1234567"),
    )

    @Test
    fun `rejects profile and capture paths inside the current Git repository`() {
        val repositoryPath = Path.of("").toAbsolutePath().normalize()
        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = policy,
            profileDirectory = repositoryPath.resolve("build/test-recorder-profile"),
            outputDirectory = Path.of(System.getProperty("java.io.tmpdir"))
                .resolve("sphinx-recorder-output"),
        )

        val error = assertFailsWith<IllegalArgumentException> { config.validate() }

        assertTrue(error.message.orEmpty().contains("outside Git repositories"))
    }

    @Test
    fun `rejects capture output nested inside browser profile`() {
        val root = Path.of(System.getProperty("java.io.tmpdir")).resolve("sphinx-recorder-test")
        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = policy,
            profileDirectory = root.resolve("profile"),
            outputDirectory = root.resolve("profile/captures"),
        )

        val error = assertFailsWith<IllegalArgumentException> { config.validate() }

        assertTrue(error.message.orEmpty().contains("separate directories"))
    }

    @Test
    fun `rejects invalid viewport dimensions before launching Chromium`() {
        val root = Path.of(System.getProperty("java.io.tmpdir")).resolve("sphinx-recorder-test")
        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = policy,
            profileDirectory = root.resolve("profile"),
            outputDirectory = root.resolve("output"),
            viewportWidth = 320,
        )

        assertFailsWith<IllegalArgumentException> { config.validate() }
    }
}
