package dev.mariusz.sphinx.recorder

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith

class BrowserWorkspaceRecorderConfigTest {
    @Test
    fun rejectsAnInitialUrlThatPointsInsideAConversation() {
        val root = Files.createTempDirectory("recorder-initial-url")
        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = WorkspaceUrlPolicy(
                allowedHosts = setOf("app.example.test"),
                allowedPathPrefixes = setOf("/workspace/123"),
            ),
            profileDirectory = root.resolve("profile"),
            outputDirectory = root.resolve("capture"),
            initialUrl = "https://app.example.test/workspace/123/channel/C1",
        )

        assertFailsWith<IllegalArgumentException> { config.validate() }
    }

    @Test
    fun acceptsOnlyTheConfiguredWorkspaceEntryAsInitialUrl() {
        val root = Files.createTempDirectory("recorder-initial-url-root")
        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = WorkspaceUrlPolicy(
                allowedHosts = setOf("app.example.test"),
                allowedPathPrefixes = setOf("/workspace/123"),
            ),
            profileDirectory = root.resolve("profile"),
            outputDirectory = root.resolve("capture"),
            initialUrl = "https://app.example.test/workspace/123",
        )

        config.validate()
    }

    @Test
    fun rejectsProfileAndOutputThatOverlapAfterResolvingSymlinkedParents() {
        val root = Files.createTempDirectory("recorder-profile-output-symlink")
        val actual = Files.createDirectory(root.resolve("actual"))
        val alias = root.resolve("alias")
        try {
            Files.createSymbolicLink(alias, actual)
        } catch (_: Exception) {
            // Symlink creation may be unavailable on Windows without Developer Mode.
            return
        }

        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = WorkspaceUrlPolicy(setOf("app.example.test")),
            profileDirectory = alias.resolve("session"),
            outputDirectory = actual.resolve("session").resolve("capture"),
        )

        assertFailsWith<IllegalArgumentException> { config.validate() }
    }

    @Test
    fun rejectsProfilePathDisguisedInsideRepositoryBySymlinkedParent() {
        val root = Files.createTempDirectory("recorder-profile-git-symlink")
        val repository = Files.createDirectory(root.resolve("repository"))
        Files.createDirectory(repository.resolve(".git"))
        val alias = root.resolve("repository-alias")
        try {
            Files.createSymbolicLink(alias, repository)
        } catch (_: Exception) {
            // Symlink creation may be unavailable on Windows without Developer Mode.
            return
        }

        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = WorkspaceUrlPolicy(setOf("app.example.test")),
            profileDirectory = alias.resolve("browser-profile"),
            outputDirectory = root.resolve("safe-output"),
        )

        assertFailsWith<IllegalArgumentException> { config.validate() }
    }

    @Test
    fun rejectsProfileOrOutputDirectoryThatIsItselfASymbolicLink() {
        val root = Files.createTempDirectory("recorder-profile-final-symlink")
        val actual = Files.createDirectory(root.resolve("actual"))
        val alias = root.resolve("profile-link")
        try {
            Files.createSymbolicLink(alias, actual)
        } catch (_: Exception) {
            // Symlink creation may be unavailable on Windows without Developer Mode.
            return
        }

        val config = BrowserWorkspaceRecorderConfig(
            urlPolicy = WorkspaceUrlPolicy(setOf("app.example.test")),
            profileDirectory = alias,
            outputDirectory = root.resolve("capture"),
        )

        assertFailsWith<IllegalArgumentException> { config.validate() }
    }
}
