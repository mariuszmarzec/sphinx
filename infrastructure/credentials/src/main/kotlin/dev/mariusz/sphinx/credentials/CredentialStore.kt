package dev.mariusz.sphinx.credentials

/**
 * Stores a secret under an opaque key. Implementations must use the current OS user's
 * secure credential store and must never persist values in application JSON or logs.
 */
interface CredentialStore {
    fun put(key: String, value: String)
    fun get(key: String): String?
    fun delete(key: String)
}

class CredentialStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

object CredentialStoreKeys {
    private val allowed = Regex("^[A-Za-z0-9._:-]{1,240}$")

    fun validate(key: String) {
        require(allowed.matches(key)) { "Credential key must be an opaque ASCII identifier." }
    }
}

/** Factory for the native per-user store. There is deliberately no plaintext-file fallback. */
object SystemCredentialStoreFactory {
    fun create(osName: String = System.getProperty("os.name").orEmpty()): CredentialStore =
        create(osName, SystemCredentialProcessRunner())

    internal fun create(
        osName: String,
        processRunner: CredentialProcessRunner,
    ): CredentialStore {
        val normalized = osName.lowercase()
        return when {
            normalized.contains("mac") || normalized.contains("darwin") ->
                MacOsKeychainCredentialStore(processRunner)
            normalized.contains("windows") ->
                WindowsCredentialStore()
            normalized.contains("linux") || normalized.contains("unix") ->
                LinuxSecretServiceCredentialStore(processRunner)
            else -> throw CredentialStoreException(
                "No supported OS credential store is available for this platform. Tokens were not written.",
            )
        }
    }
}
