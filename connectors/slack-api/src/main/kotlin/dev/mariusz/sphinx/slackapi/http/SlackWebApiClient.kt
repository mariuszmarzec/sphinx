package dev.mariusz.sphinx.slackapi.http

import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthClient
import dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

fun interface SlackAccessTokenProvider {
    fun accessToken(): String
}

fun SlackOAuthClient.accessTokenProvider(accountKey: String): SlackAccessTokenProvider =
    SlackAccessTokenProvider { accessToken(accountKey) }

enum class SlackApiOperation { READ, WRITE }

enum class SlackApiErrorCode {
    AUTHENTICATION_REQUIRED,
    REAUTHENTICATION_REQUIRED,
    MISSING_SCOPE,
    RATE_LIMITED,
    TIMEOUT,
    NETWORK_ERROR,
    REQUEST_INTERRUPTED,
    HTTP_ERROR,
    SLACK_API_ERROR,
    INVALID_RESPONSE,
    AMBIGUOUS_WRITE_OUTCOME,
}

data class SlackApiError(
    val code: SlackApiErrorCode,
    val message: String,
    val httpStatus: Int? = null,
    val slackError: String? = null,
    val neededScopes: Set<String> = emptySet(),
    val providedScopes: Set<String> = emptySet(),
    val retryAfter: Duration? = null,
    val requestId: String? = null,
    val outcomeMayBeUnknown: Boolean = false,
)

sealed interface SlackApiResult {
    data class Success(
        val body: JsonObject,
        val httpStatus: Int,
        val requestId: String?,
        val attempts: Int,
        val fromCache: Boolean = false,
    ) : SlackApiResult

    data class Failure(val error: SlackApiError, val attempts: Int) : SlackApiResult
}

data class SlackApiRequest(
    val method: String,
    val workspaceKey: String,
    val parameters: JsonObject = JsonObject(emptyMap()),
    val operation: SlackApiOperation = SlackApiOperation.READ,
    val cacheTtl: Duration? = null,
) {
    init {
        require(METHOD_NAME.matches(method)) { "Slack API method name is invalid." }
        require(workspaceKey.isNotBlank()) { "A workspace/account key is required for every Slack API request." }
        require(cacheTtl == null || (!cacheTtl.isNegative && !cacheTtl.isZero)) {
            "Slack API cache TTL must be positive."
        }
        require(operation == SlackApiOperation.READ || cacheTtl == null) {
            "Slack API write requests cannot be cached."
        }
    }

    private companion object {
        val METHOD_NAME = Regex("^[a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*){1,4}$")
    }
}

data class SlackApiRetryPolicy(
    val maxReadRetries: Int = 2,
    val baseDelay: Duration = Duration.ofMillis(250),
    val maxDelay: Duration = Duration.ofSeconds(5),
) {
    init {
        require(maxReadRetries in 0..5)
        require(!baseDelay.isNegative && !baseDelay.isZero)
        require(!maxDelay.isNegative && !maxDelay.isZero && maxDelay >= baseDelay)
    }

    fun delayForRetry(retryNumber: Int): Duration {
        require(retryNumber > 0)
        val multiplier = 1L shl (retryNumber - 1).coerceAtMost(20)
        val millis = runCatching { Math.multiplyExact(baseDelay.toMillis(), multiplier) }
            .getOrDefault(Long.MAX_VALUE)
        return Duration.ofMillis(millis.coerceAtMost(maxDelay.toMillis()))
    }
}

fun interface SlackApiSleeper {
    @Throws(InterruptedException::class)
    fun sleep(duration: Duration)
}

object ThreadSlackApiSleeper : SlackApiSleeper {
    override fun sleep(duration: Duration) {
        if (!duration.isZero && !duration.isNegative) {
            val millis = duration.toMillis()
            val nanos = duration.minusMillis(millis).toNanos().toInt()
            Thread.sleep(millis, nanos)
        }
    }
}

data class SlackHttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val body: String,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()
}

fun interface SlackHttpTransport {
    @Throws(IOException::class, InterruptedException::class)
    fun send(request: HttpRequest): SlackHttpResponse
}

class JdkSlackHttpTransport(
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
) : SlackHttpTransport {
    override fun send(request: HttpRequest): SlackHttpResponse {
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        return SlackHttpResponse(response.statusCode(), response.headers().map(), response.body())
    }
}

/**
 * Official Slack Web API transport. It posts JSON and authenticates only with a user
 * bearer token from the supplied provider. Response bodies and authorization headers
 * are never included in diagnostic messages.
 */
class SlackWebApiClient(
    private val tokenProvider: SlackAccessTokenProvider,
    private val baseUri: URI = URI("https://slack.com/api/"),
    private val transport: SlackHttpTransport = JdkSlackHttpTransport(),
    private val retryPolicy: SlackApiRetryPolicy = SlackApiRetryPolicy(),
    private val sleeper: SlackApiSleeper = ThreadSlackApiSleeper,
    private val cache: SlackApiResponseCache? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val rateLimitNotBefore = ConcurrentHashMap<String, Instant>()
    init {
        require(baseUri.isAbsolute && baseUri.host != null) { "Slack Web API base URI must be absolute." }
        val host = baseUri.host.lowercase()
        val isLoopbackTestEndpoint = host in LOOPBACK_HOSTS && baseUri.scheme.equals("http", ignoreCase = true)
        val isOfficialSlackEndpoint = host == "slack.com" &&
            baseUri.scheme.equals("https", ignoreCase = true) &&
            (baseUri.port == -1 || baseUri.port == 443)
        require(isOfficialSlackEndpoint || isLoopbackTestEndpoint) {
            "Slack Web API must use https://slack.com/api/. HTTP is allowed only for loopback contract tests."
        }
        require(baseUri.rawUserInfo == null && baseUri.rawQuery == null && baseUri.rawFragment == null) {
            "Slack Web API base URI cannot contain user info, query or fragment."
        }
        require(baseUri.toString().endsWith("/")) { "Slack Web API base URI must end with '/'." }
    }

    fun execute(request: SlackApiRequest): SlackApiResult {
        if (request.operation == SlackApiOperation.READ && request.cacheTtl != null) {
            val cached = cache?.get(request.workspaceKey, request.method, request.parameters)
            if (cached != null) {
                return SlackApiResult.Success(cached, 200, null, 0, fromCache = true)
            }
        }
        if (!awaitRateLimit(request)) {
            return failure(
                SlackApiErrorCode.REQUEST_INTERRUPTED,
                "Waiting for the Slack rate limit window was interrupted.",
                attempts = 0,
            )
        }
        if (request.operation == SlackApiOperation.WRITE) {
            cache?.invalidateWorkspace(request.workspaceKey)
        }

        val token = try {
            tokenProvider.accessToken().takeIf(String::isNotBlank)
                ?: return failure(SlackApiErrorCode.AUTHENTICATION_REQUIRED, "No Slack access token is available. Connect a Slack user account.", attempts = 0)
        } catch (error: SlackOAuthException) {
            val code = when (error.errorCode) {
                "REAUTHENTICATION_REQUIRED", "REFRESH_OUTCOME_UNKNOWN" -> SlackApiErrorCode.REAUTHENTICATION_REQUIRED
                else -> SlackApiErrorCode.AUTHENTICATION_REQUIRED
            }
            return failure(code, safeOAuthMessage(code), attempts = 0)
        } catch (_: Exception) {
            return failure(SlackApiErrorCode.AUTHENTICATION_REQUIRED, "Slack authentication is unavailable. Reconnect the Slack account.", attempts = 0)
        }

        var attempts = 0
        while (true) {
            attempts += 1
            val response = try {
                transport.send(buildRequest(request, token))
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                val write = request.operation == SlackApiOperation.WRITE
                return failure(
                    if (write) SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME else SlackApiErrorCode.REQUEST_INTERRUPTED,
                    if (write) "Slack write outcome is unknown because the request was interrupted. Verify the operation before retrying."
                    else "Slack API request was interrupted.",
                    attempts = attempts,
                    outcomeMayBeUnknown = write,
                )
            } catch (_: HttpTimeoutException) {
                if (request.operation == SlackApiOperation.READ && attempts <= retryPolicy.maxReadRetries) {
                    if (waitBeforeRetry(retryPolicy.delayForRetry(attempts))) continue
                    return failure(SlackApiErrorCode.REQUEST_INTERRUPTED, "Slack API retry was interrupted.", attempts = attempts)
                }
                return transportFailure(request, SlackApiErrorCode.TIMEOUT, attempts)
            } catch (_: IOException) {
                if (request.operation == SlackApiOperation.READ && attempts <= retryPolicy.maxReadRetries) {
                    if (waitBeforeRetry(retryPolicy.delayForRetry(attempts))) continue
                    return failure(SlackApiErrorCode.REQUEST_INTERRUPTED, "Slack API retry was interrupted.", attempts = attempts)
                }
                return transportFailure(request, SlackApiErrorCode.NETWORK_ERROR, attempts)
            } catch (_: Exception) {
                return transportFailure(request, SlackApiErrorCode.NETWORK_ERROR, attempts)
            }

            val requestId = response.header(REQUEST_ID_HEADER)
            val retryAfter = parseRetryAfter(response.header(RETRY_AFTER_HEADER))
            if (response.statusCode == HTTP_TOO_MANY_REQUESTS) {
                scheduleRateLimit(request, retryAfter ?: retryPolicy.baseDelay)
                val retry = retryDelay(request, attempts, retryAfter)
                if (retry != null) {
                    // Retry-After starts when the response arrives; sleeping the parsed
                    // duration here avoids shortening it by local processing time.
                    if (!waitBeforeRetry(retry)) {
                        return failure(
                            SlackApiErrorCode.REQUEST_INTERRUPTED,
                            "Slack API retry was interrupted.",
                            httpStatus = response.statusCode,
                            retryAfter = retryAfter,
                            requestId = requestId,
                            attempts = attempts,
                        )
                    }
                    continue
                }
                return SlackApiResult.Failure(
                    SlackApiError(
                        SlackApiErrorCode.RATE_LIMITED,
                        "Slack rate limit reached. Retry after the supplied delay.",
                        httpStatus = response.statusCode,
                        retryAfter = retryAfter,
                        requestId = requestId,
                    ),
                    attempts,
                )
            }

            if (response.statusCode !in 200..299) {
                val errorBody = runCatching { Json.parseToJsonElement(response.body).jsonObject }.getOrNull()
                val httpSlackError = errorBody?.string("error")?.takeIf { SAFE_ERROR.matches(it) }
                if (response.statusCode in 500..599 && request.operation == SlackApiOperation.READ && attempts <= retryPolicy.maxReadRetries) {
                    val delay = retryPolicy.delayForRetry(attempts)
                    if (waitBeforeRetry(delay)) continue
                    return failure(
                        SlackApiErrorCode.REQUEST_INTERRUPTED,
                        "Slack API retry was interrupted.",
                        httpStatus = response.statusCode,
                        requestId = requestId,
                        attempts = attempts,
                    )
                }
                val uncertainWrite = request.operation == SlackApiOperation.WRITE && response.statusCode in 500..599
                val neededScopes = errorBody?.scopeSet("needed").orEmpty()
                val providedScopes = errorBody?.scopeSet("provided").orEmpty()
                val errorCode = when {
                    uncertainWrite -> SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME
                    httpSlackError == "missing_scope" -> SlackApiErrorCode.MISSING_SCOPE
                    response.statusCode == 401 || httpSlackError in AUTH_ERRORS -> SlackApiErrorCode.AUTHENTICATION_REQUIRED
                    else -> SlackApiErrorCode.HTTP_ERROR
                }
                return SlackApiResult.Failure(
                    SlackApiError(
                        code = errorCode,
                        message = when (errorCode) {
                            SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME -> "Slack write outcome is unknown after an HTTP server error. Verify the operation before retrying."
                            SlackApiErrorCode.MISSING_SCOPE -> "Slack authorization is missing one or more required scopes. Reconnect with the required permissions."
                            SlackApiErrorCode.AUTHENTICATION_REQUIRED -> "Slack rejected the access token. Reconnect the Slack account."
                            else -> "Slack Web API returned HTTP ${response.statusCode}."
                        },
                        httpStatus = response.statusCode,
                        slackError = httpSlackError,
                        neededScopes = neededScopes,
                        providedScopes = providedScopes,
                        retryAfter = retryAfter,
                        requestId = requestId,
                        outcomeMayBeUnknown = uncertainWrite,
                    ),
                    attempts,
                )
            }

            val body = try {
                Json.parseToJsonElement(response.body).jsonObject
            } catch (_: Exception) {
                val invalidResponseCode = if (request.operation == SlackApiOperation.WRITE) {
                    SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME
                } else {
                    SlackApiErrorCode.INVALID_RESPONSE
                }
                return failure(
                    invalidResponseCode,
                    if (request.operation == SlackApiOperation.WRITE) {
                        "Slack write outcome is unknown because the response was not valid JSON. Verify the operation before retrying."
                    } else {
                        "Slack Web API returned an invalid JSON object."
                    },
                    httpStatus = response.statusCode,
                    requestId = requestId,
                    attempts = attempts,
                    outcomeMayBeUnknown = request.operation == SlackApiOperation.WRITE,
                )
            }

            if (body.string("ok") != "true") {
                val slackError = body.string("error")?.takeIf { SAFE_ERROR.matches(it) }
                val needed = body.scopeSet("needed")
                val provided = body.scopeSet("provided")
                if (slackError == "ratelimited") {
                    scheduleRateLimit(request, retryAfter ?: retryPolicy.baseDelay)
                    val retry = retryDelay(request, attempts, retryAfter)
                    if (retry != null) {
                        if (waitBeforeRetry(retry)) continue
                        return failure(
                            SlackApiErrorCode.REQUEST_INTERRUPTED,
                            "Slack API retry was interrupted.",
                            httpStatus = response.statusCode,
                            retryAfter = retryAfter,
                            requestId = requestId,
                            attempts = attempts,
                        )
                    }
                    return SlackApiResult.Failure(
                        SlackApiError(
                            SlackApiErrorCode.RATE_LIMITED,
                            "Slack rate limit reached. Retry after the supplied delay.",
                            httpStatus = response.statusCode,
                            slackError = slackError,
                            retryAfter = retryAfter,
                            requestId = requestId,
                        ),
                        attempts,
                    )
                }
                val code = when {
                    slackError == "missing_scope" -> SlackApiErrorCode.MISSING_SCOPE
                    slackError in AUTH_ERRORS -> SlackApiErrorCode.AUTHENTICATION_REQUIRED
                    else -> SlackApiErrorCode.SLACK_API_ERROR
                }
                return SlackApiResult.Failure(
                    SlackApiError(
                        code = code,
                        message = when (code) {
                            SlackApiErrorCode.MISSING_SCOPE -> "Slack authorization is missing one or more required scopes. Reconnect with the required permissions."
                            SlackApiErrorCode.AUTHENTICATION_REQUIRED -> "Slack rejected the access token. Reconnect the Slack account."
                            else -> "Slack Web API rejected the request."
                        },
                        httpStatus = response.statusCode,
                        slackError = slackError,
                        neededScopes = needed,
                        providedScopes = provided,
                        retryAfter = retryAfter,
                        requestId = requestId,
                    ),
                    attempts,
                )
            }

            val success = SlackApiResult.Success(body, response.statusCode, requestId, attempts)
            if (request.operation == SlackApiOperation.READ && request.cacheTtl != null) {
                cache?.put(request.workspaceKey, request.method, request.parameters, body, request.cacheTtl)
            }
            return success
        }
    }

    private fun scheduleRateLimit(request: SlackApiRequest, delay: Duration?) {
        if (delay == null || delay.isNegative || delay.isZero || delay > retryPolicy.maxDelay) return
        val key = rateLimitKey(request)
        val candidate = clock.instant().plus(delay)
        rateLimitNotBefore.merge(key, candidate) { current, next ->
            if (current.isAfter(next)) current else next
        }
    }

    private fun awaitRateLimit(request: SlackApiRequest): Boolean {
        val now = clock.instant()
        rateLimitNotBefore.entries.removeIf { !it.value.isAfter(now) }
        val key = rateLimitKey(request)
        val until = rateLimitNotBefore[key] ?: return true
        val remaining = Duration.between(clock.instant(), until)
        if (remaining.isNegative || remaining.isZero) {
            rateLimitNotBefore.remove(key, until)
            return true
        }
        return try {
            sleeper.sleep(remaining)
            rateLimitNotBefore.remove(key, until)
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun rateLimitKey(request: SlackApiRequest): String =
        "${request.workspaceKey}\u0000${request.method}"

    private fun buildRequest(request: SlackApiRequest, token: String): HttpRequest =
        HttpRequest.newBuilder(baseUri.resolve(request.method))
            .timeout(DEFAULT_REQUEST_TIMEOUT)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(request.parameters.toString(), StandardCharsets.UTF_8))
            .build()

    private fun transportFailure(request: SlackApiRequest, readCode: SlackApiErrorCode, attempts: Int): SlackApiResult.Failure {
        val write = request.operation == SlackApiOperation.WRITE
        return failure(
            if (write) SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME else readCode,
            if (write) "Slack write outcome is unknown because the connection failed. Verify the operation before retrying."
            else if (readCode == SlackApiErrorCode.TIMEOUT) "Slack API request timed out."
            else "Slack API connection failed.",
            attempts = attempts,
            outcomeMayBeUnknown = write,
        )
    }

    private fun retryDelay(request: SlackApiRequest, attempts: Int, retryAfter: Duration?): Duration? {
        if (request.operation != SlackApiOperation.READ || attempts > retryPolicy.maxReadRetries) return null
        val delay = retryAfter ?: retryPolicy.delayForRetry(attempts)
        return delay.takeIf { !it.isNegative && it <= retryPolicy.maxDelay }
    }

    private fun waitBeforeRetry(delay: Duration): Boolean = try {
        sleeper.sleep(delay)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun failure(
        code: SlackApiErrorCode,
        message: String,
        httpStatus: Int? = null,
        retryAfter: Duration? = null,
        requestId: String? = null,
        attempts: Int,
        outcomeMayBeUnknown: Boolean = false,
    ) = SlackApiResult.Failure(
        SlackApiError(
            code = code,
            message = message,
            httpStatus = httpStatus,
            retryAfter = retryAfter,
            requestId = requestId,
            outcomeMayBeUnknown = outcomeMayBeUnknown,
        ),
        attempts,
    )

    private fun safeOAuthMessage(code: SlackApiErrorCode): String = when (code) {
        SlackApiErrorCode.REAUTHENTICATION_REQUIRED -> "Slack credentials must be refreshed or reconnected before making API requests."
        else -> "Connect a Slack user account before making API requests."
    }

    private fun parseRetryAfter(value: String?): Duration? {
        val seconds = value?.trim()?.toLongOrNull() ?: return null
        if (seconds < 0) return null
        return runCatching { Duration.ofSeconds(seconds) }.getOrNull()
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.scopeSet(key: String): Set<String> =
        string(key).orEmpty().split(',', ' ').map(String::trim)
            .filter { it.isNotBlank() && SAFE_SCOPE.matches(it) }.toSet()

    private companion object {
        const val REQUEST_ID_HEADER = "x-slack-req-id"
        const val RETRY_AFTER_HEADER = "Retry-After"
        const val HTTP_TOO_MANY_REQUESTS = 429
        val DEFAULT_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)
        val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")
        val AUTH_ERRORS = setOf("invalid_auth", "not_authed", "token_revoked", "account_inactive")
        val SAFE_ERROR = Regex("^[a-z0-9_]{1,80}$")
        val SAFE_SCOPE = Regex("^[a-z][a-z0-9:_-]{0,80}$")
    }
}
