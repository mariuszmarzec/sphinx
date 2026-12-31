package dev.mariusz.sphinx.slackapi.oauth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.credentials.CredentialStore
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackOAuthClientTest {
    @Test
    fun userLoginUsesStatePkceAndStoresUserTokenInCredentialVault() {
        FakeSlackOAuthServer().use { slack ->
            val store = MemoryCredentialStore()
            val vault = SlackOAuthCredentialVault(store)
            var authorizeUri: URI? = null
            val client = slack.client(vault) { uri ->
                authorizeUri = uri
                completeAuthorization(uri, code = "temporary-code")
            }

            val credentials = client.login()

            val authorization = assertNotNull(authorizeUri)
            val query = parseQuery(authorization.rawQuery.orEmpty())
            assertEquals("client-id-123", query["client_id"])
            assertEquals("users:read,search:read", query["scope"])
            assertNull(query["user_scope"])
            assertEquals("S256", query["code_challenge_method"])
            assertEquals(43, query["code_challenge"]?.length)
            assertTrue(query["state"].orEmpty().length >= 40)
            assertEquals("http://localhost", URI(query.getValue("redirect_uri")).toString().substringBeforeLast(":"))

            val exchange = slack.lastExchangeForm
            val verifier = assertNotNull(exchange["code_verifier"])
            val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)),
            )
            assertEquals(query["code_challenge"], expectedChallenge)
            assertEquals("temporary-code", exchange["code"])
            assertEquals("authorization_code", exchange["grant_type"])
            assertEquals(query["redirect_uri"], exchange["redirect_uri"])
            assertNull(exchange["client_secret"])

            assertEquals("T123:U456", credentials.accountKey)
            assertEquals("T123", credentials.workspaceId)
            assertEquals("U456", credentials.userId)
            assertEquals("xoxp-user-access-token", credentials.accessToken)
            assertEquals(setOf("users:read", "search:read"), credentials.scopes)
            assertEquals(listOf("T123:U456"), vault.accountKeys())
            assertEquals(credentials, vault.load("T123:U456"))
            assertTrue(store.values.values.none { it.contains("client_secret") })
        }
    }

    @Test
    fun callbackWithInvalidStateNeverExchangesTheAuthorizationCode() {
        FakeSlackOAuthServer().use { slack ->
            val client = slack.client(SlackOAuthCredentialVault(MemoryCredentialStore())) { uri ->
                completeAuthorization(uri, code = "attacker-code", overrideState = "forged-state")
            }

            val error = assertFailsWith<SlackOAuthException> { client.login() }
            assertEquals("INVALID_STATE", error.errorCode)
            assertEquals(0, slack.exchangeCalls.get())
        }
    }

    @Test
    fun slackDenialIsSurfacedWithoutPersistingCredentials() {
        FakeSlackOAuthServer().use { slack ->
            val store = MemoryCredentialStore()
            val client = slack.client(SlackOAuthCredentialVault(store)) { uri ->
                completeAuthorization(uri, code = null, providerError = "access_denied")
            }

            val error = assertFailsWith<SlackOAuthException> { client.login() }
            assertEquals("access_denied", error.errorCode)
            assertTrue(store.values.isEmpty())
            assertEquals(0, slack.exchangeCalls.get())
        }
    }

    @Test
    fun expiredAccessTokenRefreshesOnceAndPersistsRotatedRefreshToken() {
        FakeSlackOAuthServer().use { slack ->
            val vault = SlackOAuthCredentialVault(MemoryCredentialStore())
            val account = SlackOAuthCredentials(
                accountKey = "T123:U456",
                workspaceId = "T123",
                workspaceName = "Test Workspace",
                userId = "U456",
                appId = "A123",
                accessToken = "old-access",
                tokenType = "Bearer",
                scopes = setOf("users:read"),
                expiresAt = Instant.now().minusSeconds(1),
                refreshToken = "single-use-refresh",
            )
            vault.save(account)
            val client = slack.client(vault) {}

            assertEquals("rotated-access", client.accessToken(account.accountKey))
            assertEquals("rotated-access", client.accessToken(account.accountKey))
            val saved = assertNotNull(vault.load(account.accountKey))
            assertEquals("rotated-refresh", saved.refreshToken)
            assertEquals(setOf("users:read", "search:read"), saved.scopes)
            assertEquals(1, slack.refreshCalls.get())
            assertEquals("single-use-refresh", slack.lastRefreshForm["refresh_token"])
            assertNull(slack.lastRefreshForm["client_secret"])
        }
    }

    @Test
    fun expiredTokenWithoutRefreshTokenRequiresExplicitReauthentication() {
        FakeSlackOAuthServer().use { slack ->
            val vault = SlackOAuthCredentialVault(MemoryCredentialStore())
            val account = SlackOAuthCredentials(
                accountKey = "T123:U456",
                workspaceId = "T123",
                workspaceName = null,
                userId = "U456",
                appId = null,
                accessToken = "expired-access",
                tokenType = "Bearer",
                scopes = setOf("users:read"),
                expiresAt = Instant.now().minusSeconds(2),
                refreshToken = null,
            )
            vault.save(account)
            val error = assertFailsWith<SlackOAuthException> {
                slack.client(vault) {}.accessToken(account.accountKey)
            }
            assertEquals("REAUTHENTICATION_REQUIRED", error.errorCode)
            assertEquals(0, slack.refreshCalls.get())
        }
    }

    @Test
    fun logoutRevokesAccessTokenBeforeDeletingAccountCredential() {
        FakeSlackOAuthServer().use { slack ->
            val vault = SlackOAuthCredentialVault(MemoryCredentialStore())
            val account = credentials()
            vault.save(account)
            val client = slack.client(vault) {}

            client.logout(account.accountKey)

            assertEquals(1, slack.revokeCalls.get())
            assertEquals("xoxp-user-access-token", slack.lastRevokeForm["token"])
            assertNull(vault.load(account.accountKey))
            assertTrue(vault.accountKeys().isEmpty())
        }
    }

    @Test
    fun vaultSupportsMultipleAccountSelectionsWithoutStoringTokensInIndex() {
        val store = MemoryCredentialStore()
        val vault = SlackOAuthCredentialVault(store)
        vault.save(credentials())
        vault.save(credentials().copy(
            accountKey = "T999:U888",
            workspaceId = "T999",
            userId = "U888",
            accessToken = "other-access",
        ))

        assertEquals(listOf("T123:U456", "T999:U888"), vault.accountKeys().sorted())
        assertEquals("other-access", vault.load("T999:U888")?.accessToken)
        val indexValue = store.values["slack.oauth.account-index"].orEmpty()
        assertTrue("xoxp-user-access-token" !in indexValue)
        assertTrue("other-access" !in indexValue)
    }

    private fun credentials() = SlackOAuthCredentials(
        accountKey = "T123:U456",
        workspaceId = "T123",
        workspaceName = "Test Workspace",
        userId = "U456",
        appId = "A123",
        accessToken = "xoxp-user-access-token",
        tokenType = "Bearer",
        scopes = setOf("users:read"),
        expiresAt = null,
        refreshToken = null,
    )

    private class MemoryCredentialStore : CredentialStore {
        val values = mutableMapOf<String, String>()
        override fun put(key: String, value: String) { values[key] = value }
        override fun get(key: String): String? = values[key]
        override fun delete(key: String) { values.remove(key) }
    }

    private class FakeSlackOAuthServer : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeSlackOAuthServer.executor
            createContext("/api/oauth.v2.user.access") { exchange -> handleExchange(exchange) }
            createContext("/api/oauth.v2.access") { exchange -> handleRefresh(exchange) }
            createContext("/api/auth.revoke") { exchange -> handleRevoke(exchange) }
            start()
        }
        val exchangeCalls = AtomicInteger()
        val refreshCalls = AtomicInteger()
        val revokeCalls = AtomicInteger()
        var lastExchangeForm: Map<String, String> = emptyMap()
        var lastRefreshForm: Map<String, String> = emptyMap()
        var lastRevokeForm: Map<String, String> = emptyMap()

        fun client(
            vault: SlackOAuthCredentialVault,
            launcher: SlackBrowserLauncher,
        ): SlackOAuthClient {
            val root = "http://127.0.0.1:${server.address.port}"
            return SlackOAuthClient(
                settings = SlackOAuthSettings(
                    clientId = "client-id-123",
                    userScopes = setOf("users:read", "search:read"),
                    redirectPort = 0,
                    callbackTimeout = Duration.ofSeconds(3),
                ),
                vault = vault,
                browserLauncher = launcher,
                endpoints = SlackOAuthEndpoints(
                    authorize = URI("https://slack.test/oauth/v2_user/authorize"),
                    exchangeUserCode = URI("$root/api/oauth.v2.user.access"),
                    refreshToken = URI("$root/api/oauth.v2.access"),
                    revokeToken = URI("$root/api/auth.revoke"),
                ),
                refreshSkew = Duration.ZERO,
            )
        }

        private fun handleExchange(exchange: HttpExchange) {
            exchangeCalls.incrementAndGet()
            lastExchangeForm = readForm(exchange)
            respond(
                exchange,
                """{"ok":true,"access_token":"xoxp-user-access-token","token_type":"Bearer","scope":"users:read,search:read","user_id":"U456","app_id":"A123","team":{"id":"T123","name":"Test Workspace"}}""",
            )
        }

        private fun handleRefresh(exchange: HttpExchange) {
            refreshCalls.incrementAndGet()
            lastRefreshForm = readForm(exchange)
            respond(
                exchange,
                """{"ok":true,"access_token":"rotated-access","token_type":"Bearer","scope":"users:read,search:read","expires_in":3600,"refresh_token":"rotated-refresh"}""",
            )
        }

        private fun handleRevoke(exchange: HttpExchange) {
            revokeCalls.incrementAndGet()
            lastRevokeForm = readForm(exchange)
            respond(exchange, """{"ok":true,"revoked":true}""")
        }

        private fun readForm(exchange: HttpExchange): Map<String, String> {
            val raw = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return parseQuery(raw)
        }

        private fun respond(exchange: HttpExchange, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun completeAuthorization(
        authorizeUri: URI,
        code: String?,
        overrideState: String? = null,
        providerError: String? = null,
    ) {
        val query = parseQuery(authorizeUri.rawQuery.orEmpty())
        val redirectUri = query.getValue("redirect_uri")
        val params = mutableListOf("state" to (overrideState ?: query.getValue("state")))
        code?.let { params += "code" to it }
        providerError?.let { params += "error" to it }
        val queryString = params.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, StandardCharsets.UTF_8)}=${URLEncoder.encode(value, StandardCharsets.UTF_8)}"
        }
        val request = HttpRequest.newBuilder(URI("$redirectUri?$queryString"))
            .timeout(Duration.ofSeconds(2))
            .GET()
            .build()
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun parseQuery(query: String): Map<String, String> =
        query.split('&').filter(String::isNotEmpty).associate { pair ->
            val separator = pair.indexOf('=')
            val key = URLDecoder.decode(if (separator < 0) pair else pair.substring(0, separator), StandardCharsets.UTF_8)
            val value = URLDecoder.decode(if (separator < 0) "" else pair.substring(separator + 1), StandardCharsets.UTF_8)
            key to value
        }
}
