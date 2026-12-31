package dev.mariusz.sphinx.credentials

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.nio.charset.StandardCharsets

class SystemCredentialStoresTest {
    @Test
    fun `Linux Secret Service receives only an encoded secret on standard input`() {
        val runner = RecordingRunner(
            CredentialProcessResult(exitCode = 0, stdout = "", stderr = ""),
            CredentialProcessResult(exitCode = 0, stdout = "eG94ZS1yZWZyZXNoLXNlY3JldA", stderr = ""),
            CredentialProcessResult(exitCode = 0, stdout = "", stderr = ""),
        )
        val store = LinuxSecretServiceCredentialStore(runner)

        store.put("slack.oauth.team.user", "xoxe-refresh-secret")
        assertEquals("xoxe-refresh-secret", store.get("slack.oauth.team.user"))
        store.delete("slack.oauth.team.user")

        assertEquals(3, runner.calls.size)
        val put = runner.calls[0]
        assertEquals("secret-tool", put.command.first())
        assertTrue("xoxe-refresh-secret" !in put.command.joinToString(" "))
        assertEquals("eG94ZS1yZWZyZXNoLXNlY3JldA", put.stdin)
        assertTrue(put.command.containsAll(listOf("service", "sphinx-slack-oauth", "account", "slack.oauth.team.user")))
        assertTrue(runner.calls[1].command.contains("lookup"))
        assertTrue(runner.calls[2].command.contains("clear"))
    }

    @Test
    fun `fresh Linux keyring treats a missing secret as an empty vault`() {
        val runner = RecordingRunner(
            CredentialProcessResult(exitCode = 1, stdout = "", stderr = "No such secret"),
            CredentialProcessResult(exitCode = 1, stdout = "", stderr = "No such secret"),
        )
        val store = LinuxSecretServiceCredentialStore(runner)

        assertNull(store.get("slack.oauth.account-index"))
        store.delete("slack.oauth.account-index")
        assertEquals(2, runner.calls.size)
    }

    @Test
    fun `macOS Keychain receives secret inside interactive stdin and not process arguments`() {
        val runner = RecordingRunner(
            CredentialProcessResult(exitCode = 0, stdout = "", stderr = ""),
            CredentialProcessResult(exitCode = 0, stdout = "eG94ZS1hY2Nlc3M", stderr = ""),
            CredentialProcessResult(exitCode = 0, stdout = "", stderr = ""),
        )
        val store = MacOsKeychainCredentialStore(runner)

        store.put("slack.oauth.team.user", "xoxe-access")
        assertEquals("xoxe-access", store.get("slack.oauth.team.user"))
        store.delete("slack.oauth.team.user")

        val put = runner.calls.first()
        assertEquals(listOf("security", "-i"), put.command)
        assertTrue("xoxe-access" !in put.command.joinToString(" "))
        assertTrue(put.stdin.contains("add-generic-password"))
        assertTrue(put.stdin.contains("eG94ZS1hY2Nlc3M"))
    }

    @Test
    fun `Windows Credential Manager adapter stores and clears opaque byte blobs`() {
        val native = FakeWindowsCredentialApi()
        val store = WindowsCredentialStore(native)

        store.put("slack.oauth.T123.U456", "refresh-token")
        assertEquals("refresh-token", store.get("slack.oauth.T123.U456"))
        store.delete("slack.oauth.T123.U456")
        assertNull(store.get("slack.oauth.T123.U456"))

        assertEquals(listOf("write:Sphinx/SlackOAuth/slack.oauth.T123.U456", "read:Sphinx/SlackOAuth/slack.oauth.T123.U456", "delete:Sphinx/SlackOAuth/slack.oauth.T123.U456", "read:Sphinx/SlackOAuth/slack.oauth.T123.U456"), native.operations)
    }

    @Test
    fun `credential keys reject path separators and whitespace`() {
        assertFailsWith<IllegalArgumentException> { CredentialStoreKeys.validate("../slack-token") }
        assertFailsWith<IllegalArgumentException> { CredentialStoreKeys.validate("slack token") }
        assertFailsWith<IllegalArgumentException> { CredentialStoreKeys.validate("") }
    }

    @Test
    fun `Darwin platform name selects macOS Keychain rather than Windows Credential Manager`() {
        val store = SystemCredentialStoreFactory.create(
            osName = "Darwin",
            processRunner = RecordingRunner(),
        )
        assertIs<MacOsKeychainCredentialStore>(store)
    }

    @Test
    fun `unsupported operating systems never fall back to plaintext storage`() {
        val error = assertFailsWith<CredentialStoreException> {
            SystemCredentialStoreFactory.create(osName = "Plan 9")
        }
        assertTrue(error.message.orEmpty().contains("No supported OS credential store"))
    }

    private data class RecordedCall(
        val command: List<String>,
        val stdin: String,
    )

    private class RecordingRunner(
        vararg results: CredentialProcessResult,
    ) : CredentialProcessRunner {
        private val scripted = ArrayDeque(results.toList())
        val calls = mutableListOf<RecordedCall>()

        override fun run(command: List<String>, stdin: String): CredentialProcessResult {
            calls += RecordedCall(command, stdin)
            return scripted.removeFirst()
        }
    }

    private class FakeWindowsCredentialApi : WindowsCredentialApi {
        private val values = mutableMapOf<String, ByteArray>()
        val operations = mutableListOf<String>()

        override fun write(targetName: String, secretBytes: ByteArray) {
            operations += "write:$targetName"
            values[targetName] = secretBytes.copyOf()
        }

        override fun read(targetName: String): ByteArray? {
            operations += "read:$targetName"
            return values[targetName]?.copyOf()
        }

        override fun delete(targetName: String) {
            operations += "delete:$targetName"
            values.remove(targetName)?.fill(0)
        }
    }
}
