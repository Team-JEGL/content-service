package com.github.teamjegl.content.category

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CategoryApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val reader = MockIssuer.user("content.catalog:read")
        private val admin = MockIssuer.user("content.catalog:read content.category:manage", mfa = true)
        private val sequence = AtomicInteger()
        private val run = System.nanoTime().toString(36).trimStart('-')

        @Test
        fun `seeded scope categories are listed as data`() {
            val response = call("GET", "/api/v1/categories?size=100", reader)
            assertThat(response.statusCode()).isEqualTo(200)
            assertThat(OpenApiContract.violations("CategoryPage", response.body())).isEmpty()
            val items = json.readTree(response.body()).path("items")
            val roots = items.filter { it.path("parentKey").isNull }.associateBy { it.path("key").asText() }
            assertThat(roots.keys).containsAll(SEEDED)
            val movie = roots.getValue("movie")
            assertThat(movie.path("names").path("ko-KR").asText()).isEqualTo("영화")
            assertThat(movie.path("names").path("en-US").asText()).isEqualTo("Movie")
            assertThat(movie.path("active").asBoolean()).isTrue()
        }

        @Test
        fun `an administrator adds a sub category without code changes`() {
            val key = uniqueKey("board")
            val created = create("""{"key":"$key","parentKey":"game","names":{"ko-KR":"보드게임"}}""")
            assertThat(created.statusCode()).isEqualTo(201)
            assertThat(created.headers().firstValue("Location")).hasValue("/api/v1/categories/$key")
            assertThat(OpenApiContract.violations("Category", created.body())).isEmpty()
            val body = json.readTree(created.body())
            assertThat(body.path("key").asText()).isEqualTo(key)
            assertThat(body.path("parentKey").asText()).isEqualTo("game")
            assertThat(body.path("active").asBoolean()).isTrue()
            assertThat(body.instant("createdAt")).isEqualTo(body.instant("updatedAt"))

            val children = call("GET", "/api/v1/categories?parentKey=game&size=100", reader)
            assertThat(keys(children)).contains(key)
            assertThat(keys(children)).allMatch { it != "game" }
            val grandChildren = call("GET", "/api/v1/categories?parentKey=$key", reader)
            assertThat(OpenApiContract.violations("CategoryPage", grandChildren.body())).isEmpty()
            assertThat(
                json
                    .readTree(grandChildren.body())
                    .path("page")
                    .path("totalElements")
                    .asLong(),
            ).isZero()
        }

        @Test
        fun `a root category can be created with an explicit null parent`() {
            val key = uniqueKey("podcast")
            val created =
                create("""{"key":"$key","parentKey":null,"names":{"ko":"팟캐스트","en":"Podcast"}}""")
            assertThat(created.statusCode()).isEqualTo(201)
            assertThat(json.readTree(created.body()).path("parentKey").isNull).isTrue()
        }

        @Test
        fun `duplicate keys conflict`() {
            val response = call("POST", "/api/v1/categories", admin, """{"key":"movie","names":{"ko-KR":"영화"}}""")
            assertProblem(response, 409, "CONTENT_CATEGORY_KEY_EXISTS")
        }

        @ParameterizedTest
        @MethodSource("invalidCreateBodies")
        fun `invalid create bodies name the rejected field`(
            body: String,
            pointer: String,
        ) {
            val response = call("POST", "/api/v1/categories", admin, body)
            assertProblem(response, 400, "VALIDATION_FAILED")
            val pointers = json.readTree(response.body()).path("errors").map { it.path("pointer").asText() }
            assertThat(pointers).contains(pointer)
        }

        @Test
        fun `malformed json and wrong media types are rejected`() {
            assertProblem(call("POST", "/api/v1/categories", admin, "{"), 400, "VALIDATION_FAILED")
            val text = call("POST", "/api/v1/categories", admin, "{}", "text/plain")
            assertThat(text.statusCode()).isEqualTo(415)
            assertThat(OpenApiContract.violations("Problem", text.body())).isEmpty()
        }

        @Test
        fun `merge patch changes names, activity and parent`() {
            val key = uniqueKey("indie")
            call("POST", "/api/v1/categories", admin, """{"key":"$key","parentKey":"game","names":{"ko-KR":"인디"}}""")

            val renamed = patch(key, """{"names":{"en-US":"Indie"},"active":false}""")
            assertThat(renamed.statusCode()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Category", renamed.body())).isEmpty()
            val body = json.readTree(renamed.body())
            assertThat(body.path("names").path("ko-KR").asText()).isEqualTo("인디")
            assertThat(body.path("names").path("en-US").asText()).isEqualTo("Indie")
            assertThat(body.path("active").asBoolean()).isFalse()
            assertThat(body.path("parentKey").asText()).isEqualTo("game")
            assertThat(body.instant("updatedAt")).isAfterOrEqualTo(body.instant("createdAt"))

            val moved = json.readTree(patch(key, """{"parentKey":null}""").body())
            assertThat(moved.path("parentKey").isNull).isTrue()
            assertThat(moved.path("active").asBoolean()).isFalse()

            val child =
                create("""{"key":"${uniqueKey("sub")}","parentKey":"$key","names":{"ko":"하위"}}""")
            assertProblem(child, 400, "VALIDATION_FAILED")
            assertThat(child.body()).contains("\"pointer\":\"/parentKey\"", "\"code\":\"INACTIVE\"")
        }

        @Test
        fun `patch rejects cycles, unknown categories and invalid documents`() {
            val parent = uniqueKey("parent")
            val child = uniqueKey("child")
            call("POST", "/api/v1/categories", admin, """{"key":"$parent","names":{"ko":"상위"}}""")
            call("POST", "/api/v1/categories", admin, """{"key":"$child","parentKey":"$parent","names":{"ko":"하위"}}""")

            assertProblem(patch(parent, """{"parentKey":"$child"}"""), 409, "CONTENT_PARENT_CYCLE")
            assertProblem(patch(parent, """{"parentKey":"$parent"}"""), 409, "CONTENT_PARENT_CYCLE")
            assertProblem(patch("no-such-category", """{"active":false}"""), 404, "RESOURCE_NOT_FOUND")
            assertProblem(patch("Bad_Key", """{"active":false}"""), 404, "RESOURCE_NOT_FOUND")
            assertProblem(patch(parent, """{"parentKey":"no-such-parent"}"""), 400, "VALIDATION_FAILED")
            assertProblem(patch(parent, "{}"), 400, "VALIDATION_FAILED")
            assertProblem(patch(parent, """{"key":"renamed"}"""), 400, "VALIDATION_FAILED")
            assertProblem(patch(parent, """{"active":null}"""), 400, "VALIDATION_FAILED")
            assertProblem(patch(parent, """{"names":{"ko":null}}"""), 400, "VALIDATION_FAILED")
            assertProblem(patch(parent, """{"names":{}}"""), 400, "VALIDATION_FAILED")
            val plainJson = call("PATCH", "/api/v1/categories/$parent", admin, """{"active":false}""")
            assertThat(plainJson.statusCode()).isEqualTo(415)
        }

        @Test
        fun `concurrent opposite moves cannot create a cycle`() {
            val left = uniqueKey("left")
            val right = uniqueKey("right")
            call("POST", "/api/v1/categories", admin, """{"key":"$left","names":{"ko":"왼쪽"}}""")
            call("POST", "/api/v1/categories", admin, """{"key":"$right","names":{"ko":"오른쪽"}}""")
            val start = CountDownLatch(1)
            val statuses =
                Executors.newFixedThreadPool(2).use { pool ->
                    val moves =
                        listOf(left to right, right to left).map { (moved, parent) ->
                            pool.submit<Int> {
                                start.await(5, TimeUnit.SECONDS)
                                patch(moved, """{"parentKey":"$parent"}""").statusCode()
                            }
                        }
                    start.countDown()
                    moves.map { it.get(15, TimeUnit.SECONDS) }
                }
            assertThat(statuses).containsExactlyInAnyOrder(200, 409)
        }

        @Test
        fun `list query parameters are validated`() {
            assertProblem(call("GET", "/api/v1/categories?size=0", reader), 400, "VALIDATION_FAILED")
            assertProblem(call("GET", "/api/v1/categories?size=101", reader), 400, "VALIDATION_FAILED")
            assertProblem(call("GET", "/api/v1/categories?page=-1", reader), 400, "VALIDATION_FAILED")
            val text = call("GET", "/api/v1/categories?page=first", reader)
            assertProblem(text, 400, "VALIDATION_FAILED")
            assertThat(text.body()).contains("#/query/page")
            assertProblem(call("GET", "/api/v1/categories?parentKey=Game", reader), 400, "VALIDATION_FAILED")

            val page = json.readTree(call("GET", "/api/v1/categories?page=1&size=5", reader).body())
            assertThat(page.path("items")).hasSize(5)
            assertThat(page.path("page").path("number").asInt()).isEqualTo(1)
            assertThat(page.path("page").path("size").asInt()).isEqualTo(5)
            val total = page.path("page").path("totalElements").asLong()
            assertThat(page.path("page").path("totalPages").asLong()).isEqualTo((total + 4) / 5)
            val beyond = json.readTree(call("GET", "/api/v1/categories?page=1000", reader).body())
            assertThat(beyond.path("items")).isEmpty()
        }

        @Test
        fun `management requires an MFA user token with the manage scope`() {
            val body = """{"key":"${uniqueKey("denied")}","names":{"ko":"거부"}}"""
            val anonymous = call("POST", "/api/v1/categories", null, body)
            assertProblem(anonymous, 401, "AUTH_UNAUTHENTICATED")
            assertThat(anonymous.headers().firstValue("WWW-Authenticate")).hasValue("Bearer")

            val readerOnly = call("POST", "/api/v1/categories", reader, body)
            assertProblem(readerOnly, 403, "AUTH_INSUFFICIENT_SCOPE")
            assertThat(readerOnly.headers().firstValue("WWW-Authenticate").orElse(""))
                .contains("insufficient_scope", "content.category:manage")

            val noMfa = MockIssuer.user("content.category:manage")
            assertProblem(call("POST", "/api/v1/categories", noMfa, body), 403, "AUTH_MFA_REQUIRED")
            assertProblem(patch("movie", """{"active":false}""", noMfa), 403, "AUTH_MFA_REQUIRED")

            val service = MockIssuer.service("svc-content-admin", "content.category:manage")
            assertProblem(call("POST", "/api/v1/categories", service, body), 403, "AUTH_FORBIDDEN")

            val managerWithoutRead = MockIssuer.user("content.category:manage", mfa = true)
            assertProblem(call("GET", "/api/v1/categories", managerWithoutRead), 403, "AUTH_INSUFFICIENT_SCOPE")
            val denied = db.sql("SELECT count(*) FROM category WHERE category_key LIKE 'denied-%'")
            assertThat(denied.query(Long::class.java).single())
                .isZero()
        }

        @Test
        fun `reads need a valid user token for this audience`() {
            assertProblem(call("GET", "/api/v1/categories", null), 401, "AUTH_UNAUTHENTICATED")
            val invalid = call("GET", "/api/v1/categories", "not-a-token")
            assertProblem(invalid, 401, "AUTH_UNAUTHENTICATED")
            assertThat(invalid.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"invalid_token\"")
            val otherAudience = MockIssuer.user(CATALOG_READ, overrides = mapOf("aud" to listOf("user-service")))
            assertProblem(call("GET", "/api/v1/categories", otherAudience), 401, "AUTH_UNAUTHENTICATED")
            val service = MockIssuer.service("svc-reader", "content.catalog:read")
            assertProblem(call("GET", "/api/v1/categories", service), 403, "AUTH_FORBIDDEN")
            assertProblem(call("DELETE", "/api/v1/categories/movie", admin), 403, "AUTH_FORBIDDEN")
        }

        @Test
        fun `category changes write no catalog events because the contract defines none`() {
            val before = outboxCount()
            val key = uniqueKey("quiet")
            call("POST", "/api/v1/categories", admin, """{"key":"$key","names":{"ko":"조용"}}""")
            patch(key, """{"active":false}""")
            assertThat(outboxCount()).isEqualTo(before)
        }

        @Test
        fun `cycles are found beyond a thousand ancestors`() {
            val prefix = uniqueKey("deep")
            val depth = 1_100
            db
                .sql(
                    """
                    INSERT INTO category (id, category_key, parent_key, names, active, created_at, updated_at)
                    SELECT gen_random_uuid(), :prefix || '-' || i,
                        CASE WHEN i = 0 THEN NULL ELSE :prefix || '-' || (i - 1) END,
                        '{"ko":"깊이"}'::jsonb, TRUE, now(), now()
                    FROM generate_series(0, :depth) AS i ORDER BY i
                    """.trimIndent(),
                ).param("prefix", prefix)
                .param("depth", depth)
                .update()
            val root = "$prefix-0"
            val bottom = "$prefix-$depth"

            assertProblem(patch(root, """{"parentKey":"$bottom"}"""), 409, "CONTENT_PARENT_CYCLE")
            assertProblem(patch("$prefix-1", """{"parentKey":"$bottom"}"""), 409, "CONTENT_PARENT_CYCLE")
            val leaf = uniqueKey("leaf")
            create("""{"key":"$leaf","names":{"ko":"잎"}}""")
            assertThat(patch(leaf, """{"parentKey":"$bottom"}""").statusCode()).isEqualTo(200)
            assertProblem(patch(root, """{"parentKey":"$leaf"}"""), 409, "CONTENT_PARENT_CYCLE")
            val rootParent = db.sql("SELECT parent_key FROM category WHERE category_key = ?").param(root)
            assertThat(rootParent.query(String::class.java).optional()).isEmpty()
        }

        @ParameterizedTest
        @MethodSource("malformedUserClaims")
        fun `tokens with malformed user claims are rejected before the MFA decision`(claims: Map<String, Any>) {
            val token = MockIssuer.user("$CATALOG_READ content.category:manage", mfa = true, overrides = claims)
            val response = create("""{"key":"${uniqueKey("malformed")}","names":{"ko":"형식"}}""", token)
            assertProblem(response, 401, "AUTH_UNAUTHENTICATED")
            assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"invalid_token\"")
            assertProblem(call("GET", "/api/v1/categories", token), 401, "AUTH_UNAUTHENTICATED")
        }

        @Test
        fun `names are measured in code points and must be storable`() {
            val emoji = "🎬"
            val key = uniqueKey("unicode")
            val fiftyOne = create("""{"key":"$key","names":{"ko":"${emoji.repeat(51)}"}}""")
            assertThat(fiftyOne.statusCode()).describedAs(fiftyOne.body()).isEqualTo(201)
            assertThat(
                json
                    .readTree(fiftyOne.body())
                    .path("names")
                    .path("ko")
                    .asText(),
            ).isEqualTo(emoji.repeat(51))
            assertThat(create(named(uniqueKey("hundred"), emoji.repeat(100))).statusCode())
                .isEqualTo(201)
            assertFieldError(create(named(uniqueKey("long"), emoji.repeat(101))), "LENGTH")
            assertFieldError(create("""{"key":"${uniqueKey("nul")}","names":{"ko":"a\u0000b"}}"""), "CHARACTER")

            assertThat(patch(key, """{"names":{"ko":"${emoji.repeat(100)}"}}""").statusCode()).isEqualTo(200)
            assertFieldError(patch(key, """{"names":{"ko":"${emoji.repeat(101)}"}}"""), "LENGTH")
            assertFieldError(patch(key, """{"names":{"ko":"\u0000"}}"""), "CHARACTER")
            val stored = db.sql("SELECT names->>'ko' FROM category WHERE category_key = ?").param(key)
            assertThat(stored.query(String::class.java).single()).isEqualTo(emoji.repeat(100))
        }

        @Test
        fun `deactivation and new children are serialized`() {
            repeat(8) { round ->
                val parent = uniqueKey("race")
                create("""{"key":"$parent","names":{"ko":"경합"}}""")
                val child = uniqueKey("race-child")
                val start = CountDownLatch(1)
                val (attach, deactivate) =
                    Executors.newFixedThreadPool(2).use { pool ->
                        val attach =
                            pool.submit<HttpResponse<String>> {
                                start.await(5, TimeUnit.SECONDS)
                                create("""{"key":"$child","parentKey":"$parent","names":{"ko":"하위"}}""")
                            }
                        val deactivate =
                            pool.submit<HttpResponse<String>> {
                                start.await(5, TimeUnit.SECONDS)
                                patch(parent, """{"active":false}""")
                            }
                        start.countDown()
                        attach.get(15, TimeUnit.SECONDS) to deactivate.get(15, TimeUnit.SECONDS)
                    }
                assertThat(deactivate.statusCode()).describedAs("round $round").isEqualTo(200)
                val deactivatedAt = json.readTree(deactivate.body()).instant("updatedAt")
                when (attach.statusCode()) {
                    201 -> {
                        val createdAt = json.readTree(attach.body()).instant("createdAt")
                        assertThat(createdAt).isBeforeOrEqualTo(deactivatedAt)
                    }

                    else -> {
                        assertFieldError(attach, "INACTIVE")
                    }
                }
            }
        }

        @Test
        fun `existing links under an inactive parent are kept`() {
            val parent = uniqueKey("dormant")
            val child = uniqueKey("dormant-child")
            val other = uniqueKey("dormant-other")
            create("""{"key":"$parent","names":{"ko":"휴면"}}""")
            create("""{"key":"$child","parentKey":"$parent","names":{"ko":"하위"}}""")
            create("""{"key":"$other","names":{"ko":"다른"}}""")
            patch(parent, """{"active":false}""")
            patch(other, """{"active":false}""")

            val renamed = patch(child, """{"names":{"en":"Child"}}""")
            assertThat(renamed.statusCode()).isEqualTo(200)
            assertThat(json.readTree(renamed.body()).path("parentKey").asText()).isEqualTo(parent)
            assertThat(json.readTree(renamed.body()).path("active").asBoolean()).isTrue()
            assertThat(patch(child, """{"parentKey":"$parent"}""").statusCode()).isEqualTo(200)
            assertFieldError(patch(child, """{"parentKey":"$other"}"""), "INACTIVE")
            val grandKey = uniqueKey("dormant-grand")
            val grandChild = create("""{"key":"$grandKey","parentKey":"$child","names":{"ko":"손자"}}""")
            assertThat(grandChild.statusCode()).describedAs("only the direct parent must be active").isEqualTo(201)
        }

        private fun named(
            key: String,
            korean: String,
        ) = """{"key":"$key","names":{"ko":"$korean"}}"""

        private fun assertFieldError(
            response: HttpResponse<String>,
            code: String,
        ) {
            assertProblem(response, 400, "VALIDATION_FAILED")
            assertThat(json.readTree(response.body()).path("errors").map { it.path("code").asText() }).contains(code)
        }

        private fun outboxCount() = db.sql("SELECT count(*) FROM outbox_event").query(Long::class.java).single()

        private fun keys(response: HttpResponse<String>): List<String> {
            val items = json.readTree(response.body()).path("items")
            return items.map { it.path("key").asText() }
        }

        private fun JsonNode.instant(name: String): Instant = Instant.parse(path(name).asText())

        private fun create(
            body: String,
            token: String = admin,
        ) = call("POST", "/api/v1/categories", token, body)

        private fun uniqueKey(prefix: String) = "$prefix-${sequence.incrementAndGet()}-$run"

        private fun patch(
            key: String,
            body: String,
            token: String = admin,
        ) = call("PATCH", "/api/v1/categories/${URLEncoder.encode(key, Charsets.UTF_8)}", token, body, MERGE_PATCH)

        private fun assertProblem(
            response: HttpResponse<String>,
            status: Int,
            code: String,
        ) {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json")
            assertThat(OpenApiContract.violations("Problem", response.body())).isEmpty()
            val problem: JsonNode = json.readTree(response.body())
            assertThat(problem.path("code").asText()).isEqualTo(code)
            assertThat(problem.path("status").asInt()).isEqualTo(status)
        }

        private fun call(
            method: String,
            path: String,
            token: String?,
            body: String? = null,
            contentType: String = "application/json",
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(10))
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
            if (body != null) request.header("Content-Type", contentType)
            if (token != null) request.header("Authorization", "Bearer $token")
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private const val CATALOG_READ = "content.catalog:read"
            private const val MERGE_PATCH = "application/merge-patch+json"

            val SEEDED =
                listOf(
                    "movie",
                    "animation",
                    "series",
                    "music",
                    "game",
                    "book",
                    "sport",
                    "exercise",
                    "education",
                    "travel",
                    "experience",
                    "custom",
                )

            private const val NAMES = """"names":{"ko":"이름"}"""

            @JvmStatic
            fun malformedUserClaims(): List<Map<String, Any>> =
                listOf(
                    mapOf("amr" to "mfa"),
                    mapOf("amr" to listOf("mfa", 1)),
                    mapOf("amr" to listOf("mfa", "")),
                    mapOf("roles" to "TEST_OPERATOR"),
                    mapOf("sid" to 5),
                    mapOf("sid" to ""),
                    mapOf("auth_time" to "1700000000"),
                    mapOf("auth_time" to 1.5),
                )

            @JvmStatic
            fun invalidCreateBodies(): List<Arguments> =
                listOf(
                    arguments("{$NAMES}", "/key"),
                    arguments("""{"key":"Bad",$NAMES}""", "/key"),
                    arguments("""{"key":7,$NAMES}""", "/key"),
                    arguments("""{"key":"valid-key"}""", "/names"),
                    arguments("""{"key":"valid-key","names":{}}""", "/names"),
                    arguments("""{"key":"valid-key","names":{"korean":"이름"}}""", "/names/korean"),
                    arguments("""{"key":"valid-key","names":{"ko":""}}""", "/names/ko"),
                    arguments("""{"key":"valid-key","names":{"ko":null}}""", "/names/ko"),
                    arguments("""{"key":"valid-key","names":[]}""", "/names"),
                    arguments("""{"key":"valid-key",$NAMES,"active":true}""", "/active"),
                    arguments("""{"key":"valid-key",$NAMES,"parentKey":"no-such-parent"}""", "/parentKey"),
                    arguments("""{"key":"valid-key",$NAMES,"parentKey":"BAD"}""", "/parentKey"),
                    arguments("""{"key":"valid-key",$NAMES,"parentKey":3}""", "/parentKey"),
                    arguments("[]", ""),
                )

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
