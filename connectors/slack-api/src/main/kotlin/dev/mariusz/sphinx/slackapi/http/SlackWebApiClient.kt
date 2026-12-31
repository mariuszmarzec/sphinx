package dev.mariusz.sphinx.slackapi.http

import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthClient
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Supplies an access token without exposing credential storage to the HTTP layer. */
fun interface SlackAccessTokenProvider {
    fun accessToken(): String
}

/** Bridges the already-authenticated account vault to the Web API transport. */
class OAuthSlackAccessTokenProvider(
    private val oauthClient: SlackOAuthClient,
    private val accountKey: String,
) : SlackAccessTokenProvider {
    init {
        require(accountKey.isNotBlank()) { "A Slack OAuth account key is required." }
    }

    override fun accessToken(): String = oauthClient.accessToken(accountKey)
}

data class SlackApiEndpoints(
    val baseUri: URI = URI("https://slack.com/api/"),
) {
    init {
        require(baseUri.isAbsolute && baseUri.host != null && baseUri.path.endsWith("/")) {
            "Slack Web API base URI must be an absolute URI ending in '/'."
        }
        val officialSlackEndpoint = baseUri.scheme.equals("https", ignoreCase = true) &&
            baseUri.host.equals("slack.com", ignoreCase = true) &&
            baseUri.port in setOf(-1, 443) &&
            baseUri.path == "/api/"
        val localTestEndpoint = baseUri.scheme.equals("http", ignoreCase = true) &&
            baseUri.host == "127.0.0.1" &&
            baseUri.port in 1..65_535
        require(officialSlackEndpoint || localTestEndpoint) {
            "Slack Web API requests must use https://slack.com/api/. HTTP is allowed only for 127.0.0.1 tests."
        }
        require(baseUri.rawUserInfo == null && baseUri.rawQuery == null && baseUri.rawFragment == null) {
            "Slack Web API base URI cannot contain credentials, query parameters or fragments."
        }
    }

    fun methodUri(method: String): URI {
        require(METHOD_NAME.matches(method)) { "Invalid Slack Web API method name." }
        return URI.create(baseUri.toString() + method)
    }

    private companion object {
        val METHOD_NAME = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$")
    }
}

enum class SlackApiHttpMethod { GET, POST }

enum class SlackRequestSafety {
    /** Read-only requests may be retried after rate limits and transient transport failures. */
    READ_ONLY,

    /** Mutations are never automatically retried because their outcome may be ambiguous. */
    MUTATING,
}

enum class SlackApiErrorCode {
    AUTHENTICATION_REQUIRED,
    AUTHENTICATION_FAILED,
    MISSING_SCOPE,
    RATE_LIMITED,
    SLACK_API_ERROR,
    HTTP_ERROR,
    TIMEOUT,
    NETWORK_ERROR,
    REQUEST_INTERRUPTED,
    INVALID_RESPONSE,
    WORKSPACE_MISMATCH,
    INVALID_PAGINATION,
}

class SlackApiException(
    val code: SlackApiErrorCode,
    message: String,
    val httpStatus: Int? = null,
    val slackError: String? = null,
    val requestId: String? = null,
    val retryAfter: Duration? = null,
    val missingScopes: Set<String> = emptySet(),
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class SlackApiRetryPolicy(
    val maxAttempts: Int = 3,
    val initialBackoff: Duration = Duration.ofMillis(250),
    val maxBackoff: Duration = Duration.ofSeconds(2),
    val maxServerRetryDelay: Duration = Duration.ofSeconds(30),
) {
    init {
        require(maxAttempts in 1..8) { "Slack API retry attempts must be between 1 and 8." }
        require(!initialBackoff.isNegative && !maxBackoff.isNegative && !maxServerRetryDelay.isNegative) {
            "Slack API retry delays cannot be negative."
        }
        require(maxBackoff >= initialBackoff) { "Maximum Slack API backoff cannot be below the initial delay." }
    }

    fun backoffForAttempt(attempt: Int): Duration {
        require(attempt >= 1)
        val multiplier = 1L shl (attempt - 1).coerceAtMost(20)
        val initial = initialBackoff.toMillis()
        val maximum = maxBackoff.toMillis()
        val millis = if (initial == 0L) 0L else minOf(maximum, initial * multiplier.coerceAtMost(Long.MAX_VALUE / initial))
        return Duration.ofMillis(millis)
    }
}

data class SlackApiResponse(
    val payload: JsonObject,
    val httpStatus: Int,
    val requestId: String? = null,
    val grantedScopes: Set<String> = emptySet(),
    val acceptedScopes: Set<String> = emptySet(),
)

/**
 * Workspace-and-method scoped server-hint coordinator. A 429 blocks only the affected
 * method for this workspace; independent workspaces and methods continue independently.
 */
class SlackRateLimitCoordinator {
    private val blockedUntilNanos = ConcurrentHashMap<String, Long>()

    fun awaitPermit(key: String) {
        while (true) {
            val blockedUntil = blockedUntilNanos[key] ?: return
            val remaining = blockedUntil - System.nanoTime()
            if (remaining <= 0L) {
                blockedUntilNanos.remove(key, blockedUntil)
                continue
            }
            try {
                val millis = remaining / 1_000_000L
                val nanos = (remaining % 1_000_000L).toInt()
                Thread.sleep(millis, nanos)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw SlackApiException(
                    SlackApiErrorCode.REQUEST_INTERRUPTED,
                    "Waiting for Slack rate-limit permission was interrupted.",
                    cause = error,
                )
            }
        }
    }

    fun defer(key: String, duration: Duration) {
        if (duration.isNegative || duration.isZero) return
        val nanos = try {
            duration.toNanos()
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE / 2
        }
        val target = System.nanoTime() + nanos
        blockedUntilNanos.compute(key) { _, current ->
            if (current == null || target - current > 0L) target else current
        }
    }
}

/**
 * Small synchronous Slack Web API client. It uses only documented HTTPS Web API methods,
 * authenticates with the selected user's OAuth token, and never logs request or response
 * payloads. Retry behavior is opt-in per operation: callers must explicitly mark reads
 * READ_ONLY; mutations default to MUTATING and are never retried.
 */
class SlackWebApiClient(
    private val workspaceId: String,
    private val tokenProvider: SlackAccessTokenProvider,
    private val endpoints: SlackApiEndpoints = SlackApiEndpoints(),
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val retryPolicy: SlackApiRetryPolicy = SlackApiRetryPolicy(),
    private val rateLimits: SlackRateLimitCoordinator = SlackRateLimitCoordinator(),
    private val requestTimeout: Duration = Duration.ofSeconds(30),
    private val maxResponseCharacters: Int = 5 * 1024 * 1024,
) {
    init {
        require(workspaceId.isNotBlank()) { "Slack workspace ID is required." }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "Slack request timeout must be positive." }
        require(maxResponseCharacters in 1_024..20 * 1024 * 1024) { "Slack response size limit is invalid." }
    }

    fun call(
        method: String,
        parameters: Map<String, String> = emptyMap(),
        httpMethod: SlackApiHttpMethod = SlackApiHttpMethod.POST,
        safety: SlackRequestSafety = SlackRequestSafety.MUTATING,
    ): SlackApiResponse {
        require(parameters.keys.all { PARAMETER_NAME.matches(it) }) { "Slack API parameter name is invalid." }
        require(parameters.values.all { it.length <= 1_000_000 }) { "Slack API parameter value is too large." }

        val token = accessToken()
        val methodUri = endpoints.methodUri(method)
        val limiterKey = "$workspaceId:$method"
        val attempts = if (safety == SlackRequestSafety.READ_ONLY) retryPolicy.maxAttempts else 1

        for (attempt in 1..attempts) {
            rateLimits.awaitPermit(limiterKey)
            val request = buildRequest(methodUri, token, parameters, httpMethod)
            val response = try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw SlackApiException(
                    SlackApiErrorCode.REQUEST_INTERRUPTED,
                    "Slack Web API request was interrupted.",
                    cause = error,
                )
            } catch (error: HttpTimeoutException) {
                if (safety == SlackRequestSafety.READ_ONLY && attempt < attempts) {
                    sleep(retryPolicy.backoffForAttempt(attempt))
                    continue
                }
                throw SlackApiException(
                    SlackApiErrorCode.TIMEOUT,
                    "Slack Web API request timed out.",
                    cause = error,
                )
            } catch (error: IOException) {
                if (safety == SlackRequestSafety.READ_ONLY && attempt < attempts) {
                    sleep(retryPolicy.backoffForAttempt(attempt))
                    continue
                }
                throw SlackApiException(
                    SlackApiErrorCode.NETWORK_ERROR,
                    "Slack Web API request failed because of a network error.",
                    cause = error,
                )
            }

            val requestId = response.headers().firstValue("x-slack-req-id").orElse(null)
                ?: response.headers().firstValue("x-slack-unique-id").orElse(null)
            val retryAfter = response.headers().firstValue("Retry-After").orElse(null)?.let(::parseRetryAfter)

            if (response.statusCode() == 429) {
                val delay = retryAfter ?: retryPolicy.backoffForAttempt(attempt)
                rateLimits.defer(limiterKey, delay)
                if (safety == SlackRequestSafety.READ_ONLY && attempt < attempts &&
                    delay <= retryPolicy.maxServerRetryDelay
                ) {
                    sleep(delay)
                    continue
                }
                throw SlackApiException(
                    SlackApiErrorCode.RATE_LIMITED,
                    "Slack rate-limited this API method.",
                    httpStatus = response.statusCode(),
                    requestId = requestId,
                    retryAfter = retryAfter ?: delay,
                )
            }

            if (response.statusCode() !in 200..299) {
                if (response.statusCode() >= 500 && safety == SlackRequestSafety.READ_ONLY && attempt < attempts) {
                    sleep(retryPolicy.backoffForAttempt(attempt))
                    continue
                }
                val code = if (response.statusCode() == 401) {
                    SlackApiErrorCode.AUTHENTICATION_FAILED
                } else {
                    SlackApiErrorCode.HTTP_ERROR
                }
                throw SlackApiException(
                    code,
                    "Slack Web API returned HTTP ${response.statusCode()}.",
                    httpStatus = response.statusCode(),
                    requestId = requestId,
                    retryAfter = retryAfter,
                )
            }

            val body = response.body()
            if (body.length > maxResponseCharacters) {
                throw SlackApiException(
                    SlackApiErrorCode.INVALID_RESPONSE,
                    "Slack Web API response exceeded the configured size limit.",
                    httpStatus = response.statusCode(),
                    requestId = requestId,
                )
            }
            val payload = try {
                Json.parseToJsonElement(body).jsonObject
            } catch (error: Exception) {
                throw SlackApiException(
                    SlackApiErrorCode.INVALID_RESPONSE,
                    "Slack Web API returned invalid JSON.",
                    httpStatus = response.statusCode(),
                    requestId = requestId,
                    cause = error,
                )
            }

            val grantedScopes = parseScopes(response.headers().firstValue("x-oauth-scopes").orElse(null))
            val acceptedScopes = parseScopes(response.headers().firstValue("x-accepted-oauth-scopes").orElse(null))
            val ok = payload["ok"]?.jsonPrimitive?.booleanOrNull
                ?: throw SlackApiException(
                    SlackApiErrorCode.INVALID_RESPONSE,
                    "Slack Web API response did not contain a boolean 'ok' field.",
                    httpStatus = response.statusCode(),
                    requestId = requestId,
                )

            if (!ok) {
                val slackError = payload["error"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { ERROR_NAME.matches(it) }
                if (slackError == "ratelimited") {
                    val delay = retryAfter ?: retryPolicy.backoffForAttempt(attempt)
                    rateLimits.defer(limiterKey, delay)
                    if (safety == SlackRequestSafety.READ_ONLY && attempt < attempts &&
                        delay <= retryPolicy.maxServerRetryDelay
                    ) {
                        sleep(delay)
                        continue
                    }
                    throw SlackApiException(
                        SlackApiErrorCode.RATE_LIMITED,
                        "Slack rate-limited this API method.",
                        httpStatus = response.statusCode(),
                        slackError = slackError,
                        requestId = requestId,
                        retryAfter = retryAfter ?: delay,
                    )
                }
                val needed = payload["needed"]?.jsonPrimitive?.contentOrNull
                val missingScopes = parseScopes(needed)
                val code = when {
                    slackError == "missing_scope" -> SlackApiErrorCode.MISSING_SCOPE
                    slackError in AUTH_ERRORS -> SlackApiErrorCode.AUTHENTICATION_FAILED
                    else -> SlackApiErrorCode.SLACK_API_ERROR
                }
                throw SlackApiException(
                    code,
                    when (code) {
                        SlackApiErrorCode.MISSING_SCOPE -> "Slack OAuth is missing one or more scopes."
                        SlackApiErrorCode.AUTHENTICATION_FAILED -> "Slack rejected the OAuth access token."
                        else -> "Slack rejected the Web API operation (${slackError ?: "unknown_error"})."
                    },
                    httpStatus = response.statusCode(),
                    slackError = slackError,
                    requestId = requestId,
                    retryAfter = retryAfter,
                    missingScopes = missingScopes,
                )
            }

            val returnedWorkspaceId = payload["team_id"]?.jsonPrimitive?.contentOrNull
                ?: payload["team"]?.let { team ->
                    runCatching { team.jsonObject["id"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                }
            if (returnedWorkspaceId != null && returnedWorkspaceId != workspaceId) {
                throw SlackApiException(
                    SlackApiErrorCode.WORKSPACE_MISMATCH,
                    "Slack API response belongs to a different workspace than the selected account.",
                    httpStatus = response.statusCode(),
                    requestId = requestId,
                )
            }

            return SlackApiResponse(
                payload = payload,
                httpStatus = response.statusCode(),
                requestId = requestId,
                grantedScopes = grantedScopes,
                acceptedScopes = acceptedScopes,
            )
        }

        throw SlackApiException(
            SlackApiErrorCode.NETWORK_ERROR,
            "Slack Web API request did not complete after the configured attempts.",
        )
    }

    private fun accessToken(): String = try {
        tokenProvider.accessToken().takeIf(String::isNotBlank)
            ?: throw SlackApiException(
                SlackApiErrorCode.AUTHENTICATION_REQUIRED,
                "No Slack OAuth access token is available. Run 'sphinx api login'.",
            )
    } catch (error: SlackApiException) {
        throw error
    } catch (error: SlackOAuthException) {
        val code = when (error.errorCode) {
            "AUTHENTICATION_REQUIRED" -> SlackApiErrorCode.AUTHENTICATION_REQUIRED
            else -> SlackApiErrorCode.AUTHENTICATION_FAILED
        }
        throw SlackApiException(
            code,
            "Slack OAuth credentials are unavailable or require reconnection.",
            cause = error,
        )
    } catch (error: Exception) {
        throw SlackApiException(
            SlackApiErrorCode.AUTHENTICATION_REQUIRED,
            "Slack OAuth credentials are unavailable. Run 'sphinx api login'.",
            cause = error,
        )
    }

    private fun buildRequest(
        uri: URI,
        token: String,
        parameters: Map<String, String>,
        httpMethod: SlackApiHttpMethod,
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(uri)
            .timeout(requestTimeout)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("User-Agent", "Sphinx-Slack-Web-API")
        return when (httpMethod) {
            SlackApiHttpMethod.GET -> {
                val query = parameters.entries.joinToString("&") { (key, value) ->
                    "${encode(key)}=${encode(value)}"
                }
                val target = if (query.isEmpty()) uri else URI.create(uri.toString() + "?" + query)
                HttpRequest.newBuilder(target)
                    .timeout(requestTimeout)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .header("User-Agent", "Sphinx-Slack-Web-API")
                    .GET()
                    .build()
            }
            SlackApiHttpMethod.POST -> {
                val json = buildJsonObject {
                    parameters.forEach { (key, value) -> put(key, JsonPrimitive(value)) }
                }
                builder.header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json.toString(), StandardCharsets.UTF_8))
                    .build()
            }
        }
    }

    private fun sleep(duration: Duration) {
        if (duration.isZero || duration.isNegative) return
        try {
            val millis = duration.toMillis()
            val nanos = (duration.minusMillis(millis).toNanos()).toInt()
            Thread.sleep(millis, nanos)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SlackApiException(
                SlackApiErrorCode.REQUEST_INTERRUPTED,
                "Waiting before retrying a Slack API request was interrupted.",
                cause = error,
            )
        }
    }

    private fun parseRetryAfter(raw: String): Duration? =
        raw.trim().toLongOrNull()?.takeIf { it >= 0L && it <= 86_400L }?.let(Duration::ofSeconds)

    private fun parseScopes(raw: String?): Set<String> =
        raw.orEmpty().split(',', ' ', ';').map(String::trim)
            .filter { it.isNotEmpty() && SCOPE_NAME.matches(it) }.toSet()

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private companion object {
        val PARAMETER_NAME = Regex("^[a-z][a-z0-9_]{0,80}$")
        val ERROR_NAME = Regex("^[a-z0-9_]{1,80}$")
        val SCOPE_NAME = Regex("^[a-z][a-z0-9:._-]{0,100}$")
        val AUTH_ERRORS = setOf("not_authed", "invalid_auth", "token_revoked", "account_inactive")
    }
}
