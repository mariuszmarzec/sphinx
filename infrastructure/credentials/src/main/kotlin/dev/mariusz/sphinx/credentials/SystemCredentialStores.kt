package dev.mariusz.sphinx.credentials

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal data class CredentialProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

internal fun interface CredentialProcessRunner {
    fun run(command: List<String>, stdin: String = ""): CredentialProcessResult
}

/**
 * Invokes native keyring utilities with secrets on stdin, never in process arguments.
 * Output is returned only for status handling and must not be logged by callers.
 */
internal class SystemCredentialProcessRunner(
    private val timeoutSeconds: Long = 15,
) : CredentialProcessRunner {
    override fun run(command: List<String>, stdin: String): CredentialProcessResult {
        require(command.isNotEmpty())
        val process = try {
            ProcessBuilder(command).start()
        } catch (error: Exception) {
            throw CredentialStoreException(
                "Could not start the OS credential-store utility.",
                error,
            )
        }

        val stdoutFuture = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }
        val stderrFuture = CompletableFuture.supplyAsync {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }

        try {
            process.outputStream.use { output ->
                if (stdin.isNotEmpty()) output.write(stdin.toByteArray(StandardCharsets.UTF_8))
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw CredentialStoreException("OS credential-store utility timed out.")
            }
            return CredentialProcessResult(
                exitCode = process.exitValue(),
                stdout = stdoutFuture.get(2, TimeUnit.SECONDS),
                stderr = stderrFuture.get(2, TimeUnit.SECONDS),
            )
        } catch (error: CredentialStoreException) {
            throw error
        } catch (error: Exception) {
            process.destroyForcibly()
            throw CredentialStoreException("OS credential-store utility failed.", error)
        }
    }
}

private object CredentialValueCodec {
    fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    fun decode(encoded: String): String = try {
        String(Base64.getUrlDecoder().decode(encoded.trim()), StandardCharsets.UTF_8)
    } catch (error: IllegalArgumentException) {
        throw CredentialStoreException("The OS credential store returned an invalid secret value.", error)
    }
}

class LinuxSecretServiceCredentialStore internal constructor(
    private val runner: CredentialProcessRunner = SystemCredentialProcessRunner(),
    private val executable: String = "secret-tool",
) : CredentialStore {
    override fun put(key: String, value: String) {
        CredentialStoreKeys.validate(key)
        val result = runner.run(
            command = listOf(
                executable,
                "store",
                "--label=Sphinx Slack OAuth",
                "service",
                SERVICE,
                "account",
                key,
            ),
            stdin = CredentialValueCodec.encode(value),
        )
        if (result.exitCode != 0) {
            throw CredentialStoreException(
                "Linux Secret Service could not save the Slack credential. Ensure a Secret Service keyring is installed and unlocked.",
            )
        }
    }

    override fun get(key: String): String? {
        CredentialStoreKeys.validate(key)
        val result = runner.run(listOf(executable, "lookup", "service", SERVICE, "account", key))
        if (result.exitCode == NOT_FOUND_EXIT && result.stdout.isBlank() && result.stderr.isBlank()) return null
        if (result.exitCode != 0) {
            throw CredentialStoreException(
                "Linux Secret Service could not read the Slack credential. Ensure the keyring is available and unlocked.",
            )
        }
        return result.stdout.takeIf(String::isNotBlank)?.let(CredentialValueCodec::decode)
    }

    override fun delete(key: String) {
        CredentialStoreKeys.validate(key)
        val result = runner.run(listOf(executable, "clear", "service", SERVICE, "account", key))
        if (result.exitCode != 0 && !(result.exitCode == NOT_FOUND_EXIT && result.stderr.isBlank())) {
            throw CredentialStoreException("Linux Secret Service could not delete the Slack credential.")
        }
    }

    private companion object {
        const val SERVICE = "sphinx-slack-oauth"
        const val NOT_FOUND_EXIT = 1
    }
}

class MacOsKeychainCredentialStore internal constructor(
    private val runner: CredentialProcessRunner = SystemCredentialProcessRunner(),
    private val executable: String = "security",
) : CredentialStore {
    override fun put(key: String, value: String) {
        CredentialStoreKeys.validate(key)
        val encoded = CredentialValueCodec.encode(value)
        // Interactive mode reads this command from stdin; the secret is not present in argv.
        val command = "add-generic-password -U -a $key -s $SERVICE -w $encoded\n"
        val result = runner.run(listOf(executable, "-i"), command)
        if (result.exitCode != 0) {
            throw CredentialStoreException("macOS Keychain could not save the Slack credential.")
        }
    }

    override fun get(key: String): String? {
        CredentialStoreKeys.validate(key)
        val result = runner.run(
            listOf(executable, "find-generic-password", "-a", key, "-s", SERVICE, "-w"),
        )
        if (result.exitCode in NOT_FOUND_EXITS && result.stdout.isBlank()) return null
        if (result.exitCode != 0) {
            throw CredentialStoreException("macOS Keychain could not read the Slack credential.")
        }
        return result.stdout.trim().takeIf(String::isNotBlank)?.let(CredentialValueCodec::decode)
    }

    override fun delete(key: String) {
        CredentialStoreKeys.validate(key)
        val result = runner.run(
            listOf(executable, "delete-generic-password", "-a", key, "-s", SERVICE),
        )
        if (result.exitCode != 0 && result.exitCode !in NOT_FOUND_EXITS) {
            throw CredentialStoreException("macOS Keychain could not delete the Slack credential.")
        }
    }

    private companion object {
        const val SERVICE = "SphinxSlackOAuth"
        val NOT_FOUND_EXITS = setOf(1, 44)
    }
}

class WindowsCredentialStore internal constructor(
    private val api: WindowsCredentialApi = JnaWindowsCredentialApi(),
) : CredentialStore {
    override fun put(key: String, value: String) {
        CredentialStoreKeys.validate(key)
        val encoded = CredentialValueCodec.encode(value).toByteArray(StandardCharsets.US_ASCII)
        require(encoded.size <= MAX_CREDENTIAL_BLOB_SIZE) {
            "The Slack credential exceeds the Windows Credential Manager size limit."
        }
        try {
            api.write(targetName(key), encoded)
        } finally {
            encoded.fill(0)
        }
    }

    override fun get(key: String): String? {
        CredentialStoreKeys.validate(key)
        val bytes = api.read(targetName(key)) ?: return null
        return try {
            CredentialValueCodec.decode(String(bytes, StandardCharsets.US_ASCII))
        } finally {
            bytes.fill(0)
        }
    }

    override fun delete(key: String) {
        CredentialStoreKeys.validate(key)
        api.delete(targetName(key))
    }

    private fun targetName(key: String) = "$TARGET_PREFIX/$key"

    private companion object {
        const val TARGET_PREFIX = "Sphinx/SlackOAuth"
        const val MAX_CREDENTIAL_BLOB_SIZE = 5_120
    }
}

internal interface WindowsCredentialApi {
    fun write(targetName: String, secretBytes: ByteArray)
    fun read(targetName: String): ByteArray?
    fun delete(targetName: String)
}

private class JnaWindowsCredentialApi : WindowsCredentialApi {
    override fun write(targetName: String, secretBytes: ByteArray) {
        val blob = Memory(secretBytes.size.toLong())
        try {
            blob.write(0, secretBytes, 0, secretBytes.size)
            val credential = NativeCredential().apply {
                Flags = 0
                Type = CRED_TYPE_GENERIC
                TargetName = WString(targetName)
                Comment = WString("Sphinx Slack OAuth credential")
                CredentialBlobSize = secretBytes.size
                CredentialBlob = blob
                Persist = CRED_PERSIST_LOCAL_MACHINE
                AttributeCount = 0
                Attributes = null
                TargetAlias = null
                UserName = WString("Sphinx")
            }
            if (!API.CredWriteW(credential, 0)) {
                throw CredentialStoreException("Windows Credential Manager could not save the Slack credential.")
            }
        } finally {
            blob.clear()
        }
    }

    override fun read(targetName: String): ByteArray? {
        val pointer = PointerByReference()
        if (!API.CredReadW(WString(targetName), CRED_TYPE_GENERIC, 0, pointer)) {
            val errorCode = Kernel32.INSTANCE.GetLastError()
            if (errorCode == ERROR_NOT_FOUND) return null
            throw CredentialStoreException("Windows Credential Manager could not read the Slack credential.")
        }
        val credentialPointer = pointer.value ?: return null
        try {
            val credential = NativeCredential(credentialPointer)
            val size = credential.CredentialBlobSize
            require(size in 0..MAX_CREDENTIAL_BLOB_SIZE) {
                "Windows Credential Manager returned an invalid Slack credential size."
            }
            return credential.CredentialBlob?.getByteArray(0, size) ?: ByteArray(0)
        } finally {
            API.CredFree(credentialPointer)
        }
    }

    override fun delete(targetName: String) {
        if (!API.CredDeleteW(WString(targetName), CRED_TYPE_GENERIC, 0)) {
            val errorCode = Kernel32.INSTANCE.GetLastError()
            if (errorCode != ERROR_NOT_FOUND) {
                throw CredentialStoreException("Windows Credential Manager could not delete the Slack credential.")
            }
        }
    }

    @Structure.FieldOrder(
        "Flags",
        "Type",
        "TargetName",
        "Comment",
        "LastWritten",
        "CredentialBlobSize",
        "CredentialBlob",
        "Persist",
        "AttributeCount",
        "Attributes",
        "TargetAlias",
        "UserName",
    )
    private class NativeCredential : Structure {
        @JvmField var Flags: Int = 0
        @JvmField var Type: Int = CRED_TYPE_GENERIC
        @JvmField var TargetName: WString? = null
        @JvmField var Comment: WString? = null
        @JvmField var LastWritten: WinBase.FILETIME = WinBase.FILETIME()
        @JvmField var CredentialBlobSize: Int = 0
        @JvmField var CredentialBlob: Pointer? = null
        @JvmField var Persist: Int = CRED_PERSIST_LOCAL_MACHINE
        @JvmField var AttributeCount: Int = 0
        @JvmField var Attributes: Pointer? = null
        @JvmField var TargetAlias: WString? = null
        @JvmField var UserName: WString? = null

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer) { read() }
    }

    private interface CredentialApi : StdCallLibrary {
        fun CredWriteW(credential: NativeCredential, flags: Int): Boolean
        fun CredReadW(targetName: WString, type: Int, flags: Int, credential: PointerByReference): Boolean
        fun CredDeleteW(targetName: WString, type: Int, flags: Int): Boolean
        fun CredFree(buffer: Pointer)
    }

    private companion object {
        val API: CredentialApi = Native.load(
            "Advapi32",
            CredentialApi::class.java,
            W32APIOptions.UNICODE_OPTIONS,
        )
        const val CRED_TYPE_GENERIC = 1
        const val CRED_PERSIST_LOCAL_MACHINE = 2
        const val ERROR_NOT_FOUND = 1168
        const val MAX_CREDENTIAL_BLOB_SIZE = 5_120
    }
}
