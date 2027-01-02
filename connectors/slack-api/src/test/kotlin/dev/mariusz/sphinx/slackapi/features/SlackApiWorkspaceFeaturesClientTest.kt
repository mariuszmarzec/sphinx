package dev.mariusz.sphinx.slackapi.features

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SlackApiWorkspaceFeaturesClientTest {
    @Test
    fun todosListIncludesSavedItemsAndUsesSlackCursorPagination() {
        val requests = mutableListOf<Map<String, String>>()
        FakeApi { exchange ->
            val params = exchange.parameters()
            requests += params
            when (params["cursor"]) {
                null -> exchange.respond(
                    """{"ok":true,"todos":[{"id":"message:one","title":"Review spec","status":"pending","date_created":1700000000,"date_due":1700001000,"source_type":"message","channel_id":"C123456","message_ts":"1700000000.000001","permalink":"https://team.slack.com/archives/C123456/p1700000000000001"}],"response_metadata":{"next_cursor":"page-two"}}"""
                )
                "page-two" -> exchange.respond(
                    """{"ok":true,"todos":[{"id":"file:two","title":"Review design","status":"completed","date_created":1700000001,"date_completed":1700002000,"source_type":"file","file_id":"F123456"}],"response_metadata":{"next_cursor":""}}"""
                )
                else -> error("Unexpected todos cursor")
            }
        }.use { fake ->
            val page = fake.client().listTodos(
                status = SlackApiTodoStatus.ALL,
                sortBy = SlackApiTodoSort.DATE_CREATED,
                sortDirection = SlackApiSortDirection.DESC,
            )
            assertTrue(page.isComplete)
            assertEquals(2, page.pagesFetched)
            assertEquals(2, page.todos.size)
            assertEquals("message:one", page.todos[0].id)
            assertEquals("C123456", page.todos[0].channelId)
            assertEquals("1700000000.000001", page.todos[0].messageTimestamp)
            assertEquals("file:two", page.todos[1].id)
            assertEquals("F123456", page.todos[1].fileId)
            assertEquals("all", requests.first()["status"])
            assertEquals("date_created", requests.first()["sort_by"])
            assertEquals("desc", requests.first()["sort_direction"])
            assertEquals("50", requests.first()["limit"])
            assertEquals("page-two", requests.last()["cursor"])
        }
    }

    @Test
    fun todosListResumesFromAnOpaqueInitialCursor() {
        val requests = mutableListOf<Map<String, String>>()
        FakeApi { exchange ->
            requests += exchange.parameters()
            exchange.respond(
                """{"ok":true,"todos":[{"id":"manual:page-two","title":"Second page","status":"pending","date_created":1700000001}],"response_metadata":{"next_cursor":""}}""",
            )
        }.use { fake ->
            val page = fake.client().listTodos(cursor = "opaque-resume-token")
            assertEquals(1, page.todos.size)
            assertEquals("manual:page-two", page.todos.single().id)
            assertTrue(page.isComplete)
            assertEquals(1, page.pagesFetched)
            assertEquals("opaque-resume-token", requests.single()["cursor"])
            assertEquals("50", requests.single()["limit"])
        }
    }

    @Test
    fun createsManualAndMessageSourcedTodosUsingDocumentedArguments() {
        val requests = mutableListOf<Map<String, String>>()
        FakeApi { exchange ->
            val params = exchange.parameters()
            requests += params
            val id = if (params.containsKey("channel_id")) "message:abc" else "manual:abc"
            exchange.respond(
                """{"ok":true,"todo":{"id":"$id","title":"Review docs","status":"pending","date_created":1700000000,"date_due":1700001000,"source_type":"${if (params.containsKey("channel_id")) "message" else "manual"}"}}"""
            )
        }.use { fake ->
            val client = fake.client()
            val manual = client.createTodo(title = "Review docs", dateDueEpochSeconds = 1700001000)
            val savedMessage = client.createTodo(channelId = "C123456", messageTimestamp = "1700000000.000001")
            assertEquals("manual:abc", manual.id)
            assertEquals("message:abc", savedMessage.id)
            assertEquals("Review docs", requests[0]["title"])
            assertEquals("1700001000", requests[0]["date_due"])
            assertEquals("C123456", requests[1]["channel_id"])
            assertEquals("1700000000.000001", requests[1]["message_ts"])
            assertFalse("title" in requests[1])
        }
    }
    @Test
    fun todoUpdateCanCompleteAndClearDueDateWithUnixZero() {
        var requestMethod: String? = null
        var requestParameters = emptyMap<String, String>()
        FakeApi { exchange ->
            requestMethod = exchange.requestMethod
            requestParameters = exchange.parameters()
            exchange.respond(
                """{"ok":true,"todo":{"id":"manual:123","title":"Book travel","status":"completed","date_created":1700000000,"date_due":1700000000,"date_completed":1700000100,"source_type":"manual"}}"""
            )
        }.use { fake ->
            val result = fake.client().updateTodo(
                todoId = "manual:123",
                status = SlackApiTodoStatus.COMPLETED,
                dateDueEpochSeconds = 0,
            )
            assertEquals("POST", requestMethod)
            assertEquals("manual:123", requestParameters["todo_id"])
            assertEquals("completed", requestParameters["status"])
            assertEquals("0", requestParameters["date_due"])
            assertEquals("completed", result.status)
            assertEquals(1700000100L, result.dateCompleted)
        }
    }

    @Test
    fun ambiguousTodoMutationIsNeverRetried() {
        var requestCount = 0
        FakeApi { exchange ->
            requestCount += 1
            exchange.respond(500, """{"ok":false,"error":"internal_error"}""")
        }.use { fake ->
            assertFailsWith<SlackApiException> {
                fake.client().updateTodo(
                    todoId = "manual:123",
                    status = SlackApiTodoStatus.COMPLETED,
                )
            }
            assertEquals(1, requestCount)
        }
    }

    @Test
    fun userGroupListReadsInlineMembersWithoutInventingPaginationArguments() {
        var requestMethod: String? = null
        var requestParameters = emptyMap<String, String>()
        FakeApi { exchange ->
            requestMethod = exchange.requestMethod
            requestParameters = exchange.parameters()
            exchange.respond(
                """{"ok":true,"usergroups":[{"id":"S123456","team_id":"T123456","name":"Developers","description":"Engineering","handle":"devs","date_delete":0,"is_external":false,"user_count":"2","users":["U123456","U234567"],"date_create":1700000000,"date_update":1700000100}]}"""
            )
        }.use { fake ->
            val result = fake.client().listUserGroups(
                includeDisabled = true,
                includeUsers = true,
                includeCount = true,
            )
            assertEquals("GET", requestMethod)
            assertEquals("true", requestParameters["include_disabled"])
            assertEquals("true", requestParameters["include_users"])
            assertEquals("true", requestParameters["include_count"])
            assertFalse("limit" in requestParameters)
            assertFalse("cursor" in requestParameters)
            assertTrue(result.isComplete)
            assertEquals(1, result.pagesFetched)
            val group = result.groups.single()
            assertEquals("S123456", group.id)
            assertEquals("Developers", group.name)
            assertEquals(setOf("U123456", "U234567"), group.memberIds)
            assertEquals(2, group.userCount)
            assertFalse(group.isDisabled)
        }
    }

    @Test
    fun userGroupCreateAndMetadataUpdateUseNonRetryableWrites() {
        val methods = mutableListOf<String>()
        val parameters = mutableListOf<Map<String, String>>()
        FakeApi { exchange ->
            val method = exchange.requestURI.path.substringAfterLast("/")
            methods += method
            parameters += exchange.parameters()
            val name = if (method == "usergroups.create") "Developers" else "Platform"
            exchange.respond(
                """{"ok":true,"usergroup":{"id":"S123456","team_id":"T123456","name":"$name","description":"Engineering","handle":"devs","date_delete":0,"user_count":"2"}}"""
            )
        }.use { fake ->
            val client = fake.client()
            val created = client.createUserGroup(
                name = "Developers",
                handle = "devs",
                description = "Engineering",
                defaultChannelIds = setOf("C123456", "C234567"),
            )
            val updated = client.updateUserGroup(
                userGroupId = "S123456",
                name = "Platform",
                description = "Engineering",
            )
            assertEquals(listOf("usergroups.create", "usergroups.update"), methods)
            assertEquals("C123456,C234567", parameters.first()["channels"])
            assertEquals("S123456", parameters.last()["usergroup"])
            assertEquals("Platform", parameters.last()["name"])
            assertEquals("Developers", created.name)
            assertEquals("Platform", updated.name)
        }
    }

    @Test
    fun currentUserMembershipIsDerivedFromTheOfficialGroupMembersEndpoint() {
        var calls = 0
        FakeApi { exchange ->
            calls += 1
            exchange.respond("""{"ok":true,"users":["U123456","U234567"]}""")
        }.use { fake ->
            val client = fake.client()
            assertTrue(client.isCurrentUserMember("S123456", "U123456"))
            assertFalse(client.isCurrentUserMember("S123456", "U345678"))
            assertEquals(2, calls)
        }
    }

    @Test
    fun replacingUserGroupMembersRequiresExactConfirmationAndFreshSnapshot() {
        val calls = mutableListOf<String>()
        var members = setOf("U123456")
        FakeApi { exchange ->
            val method = exchange.requestURI.path.substringAfterLast("/")
            calls += method
            when (method) {
                "usergroups.users.list" -> {
                    val usersJson = members.sorted().joinToString(",") { "\"$it\"" }
                    exchange.respond("""{"ok":true,"users":[$usersJson]}""")
                }
                "usergroups.users.update" -> {
                    members = exchange.parameters()["users"].orEmpty().split(",").filter(String::isNotBlank).toSet()
                    exchange.respond("""{"ok":true}""")
                }
                else -> error("Unexpected Slack API method $method")
            }
        }.use { fake ->
            val client = fake.client()
            assertFailsWith<IllegalArgumentException> {
                client.replaceUserGroupMembers(
                    userGroupId = "S123456",
                    expectedCurrentMemberIds = setOf("U123456"),
                    newMemberIds = setOf("U234567"),
                    confirmationPhrase = "yes",
                )
            }
            assertTrue(calls.isEmpty())

            val result = client.replaceUserGroupMembers(
                userGroupId = "S123456",
                expectedCurrentMemberIds = setOf("U123456"),
                newMemberIds = setOf("U234567"),
                confirmationPhrase = "REPLACE_MEMBERS:S123456",
            )
            assertEquals(setOf("U123456"), result.previousMemberIds)
            assertEquals(setOf("U234567"), result.memberIds)
            assertEquals(listOf("usergroups.users.list", "usergroups.users.update", "usergroups.users.list"), calls)
        }
    }

    @Test
    fun staleMembershipSnapshotPreventsBulkReplacement() {
        var mutationCalls = 0
        FakeApi { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "usergroups.users.list" -> exchange.respond("""{"ok":true,"users":["U234567"]}""")
                "usergroups.users.update" -> {
                    mutationCalls += 1
                    exchange.respond("""{"ok":true}""")
                }
                else -> error("Unexpected Slack API method")
            }
        }.use { fake ->
            assertFailsWith<IllegalArgumentException> {
                fake.client().replaceUserGroupMembers(
                    userGroupId = "S123456",
                    expectedCurrentMemberIds = setOf("U123456"),
                    newMemberIds = setOf("U345678"),
                    confirmationPhrase = "REPLACE_MEMBERS:S123456",
                )
            }
            assertEquals(0, mutationCalls)
        }
    }

    @Test
    fun missingScopeRemainsATypedSlackApiError() {
        FakeApi { exchange ->
            exchange.respond(
                """{"ok":false,"error":"missing_scope","needed":"usergroups:read","provided":"users:read"}"""
            )
        }.use { fake ->
            val error = assertFailsWith<SlackApiException> {
                fake.client().listUserGroups()
            }
            assertEquals(SlackApiErrorCode.MISSING_SCOPE, error.code)
            assertEquals(setOf("usergroups:read"), error.missingScopes)
        }
    }

    private class FakeApi(private val handler: (HttpExchange) -> Unit) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeApi.executor
            createContext("/api/") { exchange -> handler(exchange) }
            start()
        }

        fun client(): SlackApiWorkspaceFeaturesClient {
            val api = SlackWebApiClient(
                workspaceId = "T123456",
                tokenProvider = SlackAccessTokenProvider { "xoxp-test-token" },
                endpoints = SlackApiEndpoints(URI("http://127.0.0.1:${server.address.port}/api/")),
                retryPolicy = SlackApiRetryPolicy(
                    maxAttempts = 3,
                    initialBackoff = Duration.ZERO,
                    maxBackoff = Duration.ZERO,
                    maxServerRetryDelay = Duration.ZERO,
                ),
                requestTimeout = Duration.ofSeconds(2),
            )
            return SlackApiWorkspaceFeaturesClient(
                workspaceId = "T123456",
                api = api,
                paginator = SlackApiPaginator(maxPages = 10),
            )
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpExchange.parameters(): Map<String, String> {
        if (requestMethod == "GET") {
            return requestURI.rawQuery.orEmpty().split("&")
                .filter(String::isNotBlank)
                .associate { item ->
                    URLDecoder.decode(item.substringBefore("="), StandardCharsets.UTF_8) to
                        URLDecoder.decode(item.substringAfter("=", ""), StandardCharsets.UTF_8)
                }
        }
        val body = requestBody.use { String(it.readBytes(), StandardCharsets.UTF_8) }
        val json = kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject
        return json.mapValues { (_, value) -> value.jsonPrimitive.content }
    }

    private fun HttpExchange.respond(body: String) = respond(200, body)

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
