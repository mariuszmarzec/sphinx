package dev.mariusz.sphinx.recorder

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith

class BrowserWorkspaceRecorderConfigTest {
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
