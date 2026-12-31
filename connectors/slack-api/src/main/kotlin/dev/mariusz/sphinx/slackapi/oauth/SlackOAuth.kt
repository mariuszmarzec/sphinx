package dev.mariusz.sphinx.slackapi.oauth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.credentials.CredentialStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.Desktop
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class SlackOAuthSettings(
    val clientId: String,
    val userScopes: Set<String>,
    val redirectHost: String = "localhost",
    val redirectPort: Int = 8765,
    val callbackPath: String = "/slack/oauth/callback",
    val callbackTimeout: Duration = Duration.ofMinutes(3),
) {
    init {
        require(clientId.isNotBlank()) { "Slack OAuth client ID is required." }
        require(userScopes.isNotEmpty()) { "At least one Slack user scope is required." }
        require(userScopes.all { SCOPE.matches(it) }) { "Slack OAuth scopes must be valid scope identifiers." }
        require(redirectHost == "localhost") { "Slack desktop OAuth callback must bind to localhost." }
        require(redirectPort in 0..65535) { "Slack OAuth callback port must be between 0 and 65535." }
        require(callbackPath.startsWith("/") && !callbackPath.contains("..")) {
            "Slack OAuth callback path must be an absolute local path."
        }
        require(!callbackTimeout.isNegative && !callbackTimeout.isZero) {
            "Slack OAuth callback timeout must be positive."
        }
    }

    private companion object {
        val SCOPE = Regex("^[a-z][a-z0-9:_-]{0,80}$")
    }
}

data class SlackOAuthEndpoints(
    val authorize: URI = URI("https://slack.com/oauth/v2_user/authorize"),
    val exchangeUserCode: URI = URI("https://slack.com/api/oauth.v2.user.access"),
    val refreshToken: URI = URI("https://slack.com/api/oauth.v2.access"),
    val revokeToken: URI = URI("https://slack.com/api/auth.revoke"),
)

data class SlackOAuthCredentials(
    val accountKey: String,
    val workspaceId: String,
    val workspaceName: String?,
    val userId: String,
    val appId: String?,
    val accessToken: String,
    val tokenType: String,
    val scopes: Set<String>,
    val expiresAt: Instant?,
    val refreshToken: String?,
) {
    fun isExpired(now: Instant, skew: Duration = Duration.ofSeconds(60)): Boolean =
        expiresAt?.let { !it.isAfter(now.plus(skew)) } ?: false
}

class SlackOAuthException(
    message: String,
    val errorCode: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

fun interface SlackBrowserLauncher {
    fun open(uri: URI)
}

object DesktopSlackBrowserLauncher : SlackBrowserLauncher {
    override fun open(uri: URI) {
        try {
            if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                throw SlackOAuthException("A desktop browser is not available. Open the Slack authorization URL manually.")
            }
            Desktop.getDesktop().browse(uri)
        } catch (error: SlackOAuthException) {
            throw error
        } catch (error: Exception) {
            throw SlackOAuthException("Could not open the system browser for Slack authorization.", cause = error)
        }
    }
}

/**
 * Stores an account index and OAuth records inside the native OS credential store.
 * No token, refresh token or OAuth response is written to application configuration.
 */
class SlackOAuthCredentialVault(
    private val credentialStore: CredentialStore,
) {
    @Synchronized
    fun save(credentials: SlackOAuthCredentials) {
        require(credentials.accountKey.isNotBlank())
        val record = buildJsonObject {
            put("account_key", credentials.accountKey)
            put("workspace_id", credentials.workspaceId)
            credentials.workspaceName?.let { put("workspace_name", it) }
            put("user_id", credentials.userId)
            credentials.appId?.let { put("app_id", it) }
            put("access_token", credentials.accessToken)
            put("token_type", credentials.tokenType)
            put("scopes", credentials.scopes.sorted().joinToString(" "))
            credentials.expiresAt?.let { put("expires_at", it.toString()) }
            credentials.refreshToken?.let { put("refresh_token", it) }
        }.toString()
        credentialStore.put(recordKey(credentials.accountKey), record)
        val accounts = accountKeys().toMutableSet()
        accounts += credentials.accountKey
        credentialStore.put(INDEX_KEY, JsonArray(accounts.sorted().map(::JsonPrimitive)).toString())
    }

    @Synchronized
    fun load(accountKey: String): SlackOAuthCredentials? {
        val raw = credentialStore.get(recordKey(accountKey)) ?: return null
        return try {
            val obj = Json.parseToJsonElement(raw).jsonObject
            val credentials = SlackOAuthCredentials(
                accountKey = required(obj, "account_key"),
                workspaceId = required(obj, "workspace_id"),
                workspaceName = optional(obj, "workspace_name"),
                userId = required(obj, "user_id"),
                appId = optional(obj, "app_id"),
                accessToken = required(obj, "access_token"),
                tokenType = optional(obj, "token_type") ?: "Bearer",
                scopes = optional(obj, "scopes").orEmpty().split(' ').filter(String::isNotBlank).toSet(),
                expiresAt = optional(obj, "expires_at")?.let(Instant::parse),
                refreshToken = optional(obj, "refresh_token"),
            )
            require(credentials.accountKey == accountKey) { "Credential record identity does not match its lookup key." }
            credentials
        } catch (error: Exception) {
            throw SlackOAuthException(
                "Stored Slack credentials are invalid. Reconnect this Slack account.",
                errorCode = "CREDENTIAL_STORE_CORRUPT",
                cause = error,
            )
        }
    }

    @Synchronized
    fun remove(accountKey: String) {
        credentialStore.delete(recordKey(accountKey))
        val accounts = accountKeys().toMutableSet()
        accounts.remove(accountKey)
        if (accounts.isEmpty()) credentialStore.delete(INDEX_KEY)
        else credentialStore.put(INDEX_KEY, JsonArray(accounts.sorted().map(::JsonPrimitive)).toString())
    }

    @Synchronized
    fun accountKeys(): List<String> {
        val raw = credentialStore.get(INDEX_KEY) ?: return emptyList()
        return try {
            Json.parseToJsonElement(raw).jsonArray.map { it.jsonPrimitive.content }
        } catch (error: Exception) {
            throw SlackOAuthException(
                "Stored Slack account index is invalid. Reconnect the affected accounts.",
                errorCode = "CREDENTIAL_STORE_CORRUPT",
                cause = error,
            )
        }
    }

    private fun recordKey(accountKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(accountKey.toByteArray(StandardCharsets.UTF_8))
        val suffix = digest.joinToString("") { "%02x".format(it) }
        return "slack.oauth.account.$suffix"
    }

    private fun required(obj: JsonObject, key: String): String =
        optional(obj, key)?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Required credential field is missing.")

    private fun optional(obj: JsonObject, key: String): String? =
        obj[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        const val INDEX_KEY = "slack.oauth.account-index"
    }
}

class SlackOAuthClient(
    private val settings: SlackOAuthSettings,
    private val vault: SlackOAuthCredentialVault,
    private val browserLauncher: SlackBrowserLauncher = DesktopSlackBrowserLauncher,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val endpoints: SlackOAuthEndpoints = SlackOAuthEndpoints(),
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
    private val refreshSkew: Duration = Duration.ofSeconds(60),
) {
    /**
     * Starts the local callback before launching the browser. OAuth state and the PKCE
     * verifier live only in memory and are discarded when the flow completes.
     */
    fun login(): SlackOAuthCredentials {
        val state = randomToken(32)
        val verifier = randomToken(32)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)),
        )

        LocalOAuthCallbackServer(
            host = settings.redirectHost,
            port = settings.redirectPort,
            path = settings.callbackPath,
            expectedState = state,
        ).use { callback ->
            callback.start()
            val redirectUri = callback.redirectUri
            val authorizeUrl = buildUrl(
                endpoints.authorize,
                linkedMapOf(
                    "client_id" to settings.clientId,
                    "scope" to settings.userScopes.sorted().joinToString(","),
                    "redirect_uri" to redirectUri.toString(),
                    "state" to state,
                    "code_challenge" to challenge,
                    "code_challenge_method" to "S256",
                ),
            )
            browserLauncher.open(authorizeUrl)
            val authorizationCode = callback.await(settings.callbackTimeout)
            val credentials = exchangeCode(authorizationCode, verifier, redirectUri)
            vault.save(credentials)
            return credentials
        }
    }

    fun loadAccounts(): List<SlackOAuthCredentials> =
        vault.accountKeys().mapNotNull(vault::load)

    fun loadAccount(accountKey: String): SlackOAuthCredentials? = vault.load(accountKey)

    /**
     * Refreshes only when the current access token is near expiry. The refresh token is
     * single-use; an ambiguous network failure is surfaced and is never automatically retried.
     */
    @Synchronized
    fun accessToken(accountKey: String): String {
        val current = vault.load(accountKey)
            ?: throw SlackOAuthException("Slack account is not connected. Run Slack OAuth login again.", "AUTHENTICATION_REQUIRED")
        if (!current.isExpired(clock.instant(), refreshSkew)) return current.accessToken
        val refresh = current.refreshToken
            ?: throw SlackOAuthException("Slack access token expired. Reconnect this account.", "REAUTHENTICATION_REQUIRED")
        val refreshed = refresh(current, refresh)
        vault.save(refreshed)
        return refreshed.accessToken
    }

    @Synchronized
    fun refreshNow(accountKey: String): SlackOAuthCredentials {
        val current = vault.load(accountKey)
            ?: throw SlackOAuthException("Slack account is not connected. Run Slack OAuth login again.", "AUTHENTICATION_REQUIRED")
        val refresh = current.refreshToken
            ?: throw SlackOAuthException("This Slack account has no refresh token. Reconnect it.", "REAUTHENTICATION_REQUIRED")
        val refreshed = refresh(current, refresh)
        vault.save(refreshed)
        return refreshed
    }

    @Synchronized
    fun logout(accountKey: String) {
        val current = vault.load(accountKey) ?: return
        val response = postForm(
            endpoints.revokeToken,
            linkedMapOf("token" to current.accessToken),
        )
        requireSlackOk(response, "Slack token revocation")
        vault.remove(accountKey)
    }

    private fun exchangeCode(
        code: String,
        verifier: String,
        redirectUri: URI,
    ): SlackOAuthCredentials {
        val response = postForm(
            endpoints.exchangeUserCode,
            linkedMapOf(
                "client_id" to settings.clientId,
                "code" to code,
                "code_verifier" to verifier,
                "redirect_uri" to redirectUri.toString(),
                "grant_type" to "authorization_code",
            ),
        )
        requireSlackOk(response, "Slack OAuth code exchange")
        val accessToken = response.string("access_token")
            ?: throw SlackOAuthException("Slack OAuth response did not contain a user access token.", "INVALID_TOKEN_RESPONSE")
        val userId = response.string("user_id")
            ?: throw SlackOAuthException("Slack OAuth response did not contain a user ID.", "INVALID_TOKEN_RESPONSE")
        val workspace = response.obj("team")
        val workspaceId = workspace?.string("id")
            ?: throw SlackOAuthException("Slack OAuth response did not contain a workspace ID.", "INVALID_TOKEN_RESPONSE")
        val workspaceName = workspace.string("name")
        val scope = response.string("scope").orEmpty()
        val accountKey = "$workspaceId:$userId"
        return SlackOAuthCredentials(
            accountKey = accountKey,
            workspaceId = workspaceId,
            workspaceName = workspaceName,
            userId = userId,
            appId = response.string("app_id"),
            accessToken = accessToken,
            tokenType = response.string("token_type") ?: "Bearer",
            scopes = scope.split(',').map(String::trim).filter(String::isNotBlank).toSet(),
            expiresAt = response.long("expires_in")?.let { clock.instant().plusSeconds(it) },
            refreshToken = response.string("refresh_token"),
        )
    }

    private fun refresh(
        current: SlackOAuthCredentials,
        refreshToken: String,
    ): SlackOAuthCredentials {
        val response = try {
            postForm(
                endpoints.refreshToken,
                linkedMapOf(
                    "client_id" to settings.clientId,
                    "grant_type" to "refresh_token",
                    "refresh_token" to refreshToken,
                ),
            )
        } catch (error: SlackOAuthException) {
            // A transport failure may happen after Slack consumed the single-use refresh token.
            // Definite Slack rejections and 429 responses are preserved as their original errors.
            val outcomeMayBeUnknown = error.errorCode in setOf(
                "NETWORK_ERROR",
                "REQUEST_INTERRUPTED",
                "INVALID_RESPONSE",
            ) || error.errorCode?.startsWith("HTTP_5") == true
            if (!outcomeMayBeUnknown) throw error
            throw SlackOAuthException(
                "Slack token refresh could not be confirmed. Reconnect the account; the refresh token was not retried.",
                errorCode = "REFRESH_OUTCOME_UNKNOWN",
                cause = error,
            )
        }
        requireSlackOk(response, "Slack token refresh")
        val accessToken = response.string("access_token")
            ?: throw SlackOAuthException("Slack token refresh returned no access token.", "INVALID_TOKEN_RESPONSE")
        return current.copy(
            accessToken = accessToken,
            tokenType = response.string("token_type") ?: current.tokenType,
            scopes = response.string("scope")?.split(',')?.map(String::trim)?.filter(String::isNotBlank)?.toSet()
                ?: current.scopes,
            expiresAt = response.long("expires_in")?.let { clock.instant().plusSeconds(it) }
                ?: current.expiresAt,
            refreshToken = response.string("refresh_token") ?: current.refreshToken,
        )
    }

    private fun postForm(uri: URI, values: Map<String, String>): JsonObject {
        val body = values.entries.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build()
        val response = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SlackOAuthException("Slack OAuth request was interrupted.", "REQUEST_INTERRUPTED", error)
        } catch (error: Exception) {
            throw SlackOAuthException("Slack OAuth request failed. Check the network and reconnect if needed.", "NETWORK_ERROR", error)
        }
        if (response.statusCode() !in 200..299) {
            val retryAfter = response.headers().firstValue("Retry-After").orElse(null)
            val code = if (response.statusCode() == 429) "RATE_LIMITED" else "HTTP_${response.statusCode()}"
            throw SlackOAuthException(
                if (retryAfter != null) "Slack OAuth request was rate limited. Retry after the indicated delay."
                else "Slack OAuth endpoint returned HTTP ${response.statusCode()}.",
                errorCode = code,
            )
        }
        return try {
            Json.parseToJsonElement(response.body()).jsonObject
        } catch (error: Exception) {
            throw SlackOAuthException("Slack OAuth endpoint returned invalid JSON.", "INVALID_RESPONSE", error)
        }
    }

    private fun requireSlackOk(response: JsonObject, operation: String) {
        if (response["ok"]?.jsonPrimitive?.contentOrNull == "false") {
            val code = response.string("error")?.takeIf { it.matches(Regex("^[a-z0-9_]{1,60}$")) }
            throw SlackOAuthException(
                "$operation was rejected by Slack${code?.let { " ($it)" } ?: ""}.",
                errorCode = code ?: "SLACK_OAUTH_REJECTED",
            )
        }
    }

    private fun randomToken(bytes: Int): String {
        val raw = ByteArray(bytes)
        random.nextBytes(raw)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    private fun buildUrl(base: URI, parameters: Map<String, String>): URI {
        val query = parameters.entries.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }
        return URI(base.toString() + if (base.rawQuery == null) "?$query" else "&$query")
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.long(key: String): Long? =
        this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()

    private fun JsonObject.obj(key: String): JsonObject? =
        this[key]?.let { runCatching { it.jsonObject }.getOrNull() }
}

/**
 * A minimal loopback-only callback server. It validates state in constant time, rejects
 * duplicate parameters, and returns a fixed response without reflecting attacker input.
 */
internal class LocalOAuthCallbackServer(
    private val host: String,
    private val port: Int,
    private val path: String,
    private val expectedState: String,
) : AutoCloseable {
    private val result = CompletableFuture<String>()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sphinx-slack-oauth-callback").apply { isDaemon = true }
    }
    private var server: HttpServer? = null

    lateinit var redirectUri: URI
        private set

    fun start() {
        check(server == null) { "OAuth callback server has already started." }
        val created = try {
            HttpServer.create(InetSocketAddress(host, port), 0)
        } catch (error: Exception) {
            throw SlackOAuthException(
                "Could not bind the local Slack OAuth callback port. Close the conflicting application and retry.",
                "CALLBACK_BIND_FAILED",
                error,
            )
        }
        if (!created.address.address.isLoopbackAddress) {
            created.stop(0)
            throw SlackOAuthException("Slack OAuth callback must bind to a loopback interface.", "CALLBACK_NOT_LOOPBACK")
        }
        created.executor = executor
        created.createContext(path) { exchange -> handle(exchange) }
        created.start()
        server = created
        redirectUri = URI("http://$host:${created.address.port}$path")
    }

    fun await(timeout: Duration): String {
        return try {
            result.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            throw SlackOAuthException("Slack authorization timed out. Start the login flow again.", "CALLBACK_TIMEOUT", error)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SlackOAuthException("Slack authorization was interrupted.", "CALLBACK_INTERRUPTED", error)
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is SlackOAuthException) throw cause
            throw SlackOAuthException("Slack authorization callback failed.", "CALLBACK_FAILED", cause)
        }
    }

    private fun handle(exchange: HttpExchange) {
        try {
            if (!exchange.remoteAddress.address.isLoopbackAddress) {
                respond(exchange, 403, "This callback is only available to the local computer.")
                return
            }
            if (exchange.requestMethod != "GET" || exchange.requestURI.path != path) {
                respond(exchange, 404, "Not found.")
                return
            }
            val params = parseQuery(exchange.requestURI.rawQuery.orEmpty())
            val state = params["state"]
            if (state == null || !MessageDigest.isEqual(
                    state.toByteArray(StandardCharsets.UTF_8),
                    expectedState.toByteArray(StandardCharsets.UTF_8),
                )
            ) {
                result.completeExceptionally(
                    SlackOAuthException("Slack OAuth state validation failed. Start login again.", "INVALID_STATE"),
                )
                respond(exchange, 400, "Authorization could not be verified. Return to Sphinx and try again.")
                return
            }
            val providerError = params["error"]
            if (providerError != null) {
                val safeError = providerError.takeIf { it.matches(Regex("^[a-z0-9_]{1,60}$")) }
                result.completeExceptionally(
                    SlackOAuthException(
                        "Slack authorization was not completed${safeError?.let { " ($it)" } ?: ""}.",
                        errorCode = safeError ?: "AUTHORIZATION_DENIED",
                    ),
                )
                respond(exchange, 400, "Slack authorization was not completed. You can close this tab.")
                return
            }
            val code = params["code"]?.takeIf(String::isNotBlank)
            if (code == null) {
                result.completeExceptionally(
                    SlackOAuthException("Slack callback did not contain an authorization code.", "MISSING_CODE"),
                )
                respond(exchange, 400, "The authorization response was incomplete. Return to Sphinx and try again.")
                return
            }
            result.complete(code)
            respond(exchange, 200, "Slack authorization received. You can close this tab and return to Sphinx.")
        } catch (error: SlackOAuthException) {
            result.completeExceptionally(error)
            runCatching { respond(exchange, 400, "Authorization could not be completed. Return to Sphinx and try again.") }
        } catch (error: Exception) {
            result.completeExceptionally(
                SlackOAuthException("Slack OAuth callback could not be processed.", "CALLBACK_FAILED", error),
            )
            runCatching { respond(exchange, 400, "Authorization could not be completed.") }
        } finally {
            exchange.close()
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.length > 16_384) throw SlackOAuthException("OAuth callback query was too large.", "INVALID_CALLBACK")
        val entries = query.split('&').filter(String::isNotEmpty).map { pair ->
            val separator = pair.indexOf('=')
            val key = decode(if (separator < 0) pair else pair.substring(0, separator))
            val value = decode(if (separator < 0) "" else pair.substring(separator + 1))
            key to value
        }
        if (entries.map { it.first }.toSet().size != entries.size) {
            throw SlackOAuthException("OAuth callback contained duplicate parameters.", "INVALID_CALLBACK")
        }
        return entries.toMap()
    }

    private fun decode(value: String): String = URLDecoder.decode(value, StandardCharsets.UTF_8)

    private fun respond(exchange: HttpExchange, status: Int, message: String) {
        val body = """<!doctype html><html><head><meta charset="utf-8"><title>Sphinx Slack login</title></head><body><h2>Sphinx</h2><p>$message</p></body></html>"""
            .toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    override fun close() {
        server?.stop(0)
        executor.shutdownNow()
        server = null
    }
}
