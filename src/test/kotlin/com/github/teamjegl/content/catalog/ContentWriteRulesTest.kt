package com.github.teamjegl.content.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.event.ContentEventContract
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** Write rules found by the independent review of PR #2: lock order, replay, empty and oversized patches, races. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContentWriteRulesTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        private val dataSource: DataSource,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val owner = MockIssuer.user(RW)
        private val other = MockIssuer.user(RW)
        private val reviewer = MockIssuer.user("$RW content.review:manage", mfa = true)

        @Test
        fun `opposite parent moves queued together end in one success and one cycle conflict`() {
            val x = created("""{"categoryKey":"series","title":"x"}""")
            val y = created("""{"categoryKey":"series","title":"y"}""")
            val statuses =
                whileHierarchyIsHeld(
                    { patch(x, """{"parentId":"$y"}""") },
                    { patch(y, """{"parentId":"$x"}""") },
                )
            assertThat(statuses.map { it.statusCode() }.sorted()).containsExactly(200, 409)
            assertThat(statuses.first { it.statusCode() == 409 }.body()).contains("CONTENT_PARENT_CYCLE")
            assertThat(updates(x) + updates(y)).isEqualTo(1)
        }

        @Test
        fun `compatible parent moves queued together both commit`() {
            val parent = created("""{"categoryKey":"series","title":"공통 상위"}""")
            val x = created("""{"categoryKey":"series","title":"x"}""")
            val y = created("""{"categoryKey":"series","title":"y"}""")
            val statuses =
                whileHierarchyIsHeld(
                    { patch(x, """{"parentId":"$parent"}""") },
                    { patch(y, """{"parentId":"$parent"}""") },
                )
            assertThat(statuses.map { it.statusCode() }).containsOnly(200)
            assertThat(updates(x)).isOne()
            assertThat(updates(y)).isOne()
        }

        @Test
        fun `a retry after an edit reproduces the first 201 response`() {
            val key = newId().toString()
            val body = """{"categoryKey":"movie","title":"처음 제목","attributes":{"runtime":120}}"""
            val first = register(body, key)
            assertThat(first.statusCode()).isEqualTo(201)
            val id = json.readTree(first.body()).path("contentId").asText()
            assertThat(patch(id, """{"title":"바뀐 제목","visibility":"PRIVATE"}""").statusCode()).isEqualTo(200)

            val retry = register(body, key)
            assertThat(retry.statusCode()).isEqualTo(201)
            assertThat(retry.body()).isEqualTo(first.body())
            assertThat(retry.headers().firstValue("Location")).isEqualTo(first.headers().firstValue("Location"))
            assertThat(retry.headers().firstValue("ETag")).hasValue("\"1\"")
            assertThat(OpenApiContract.violations("Content", retry.body())).isEmpty()

            val current = json.readTree(call("GET", "/api/v1/contents/$id", owner).body())
            assertThat(current.path("title").asText()).isEqualTo("바뀐 제목")
            assertThat(current.path("version").asInt()).isEqualTo(2)
            assertThat(types(id)).containsExactly(REGISTERED, UPDATED)
            val rows =
                db
                    .sql("SELECT count(*) FROM content WHERE id = ?::uuid")
                    .param(id)
                    .query(Long::class.java)
                    .single()
            assertThat(rows).isOne()
        }

        @Test
        fun `concurrent registrations with one key and different bodies give one 201 and one 422`() {
            val key = newId().toString()
            val responses =
                concurrently(
                    { register("""{"categoryKey":"book","title":"갑"}""", key) },
                    { register("""{"categoryKey":"book","title":"을"}""", key) },
                )
            assertThat(responses.map { it.statusCode() }.sorted()).containsExactly(201, 422)
            assertThat(responses.first { it.statusCode() == 422 }.body()).contains("IDEMPOTENCY_KEY_MISMATCH")
        }

        @Test
        fun `concurrent registrations claiming one external id commit only one content and event`() {
            val externalId = newId()
            val body = """{"categoryKey":"book","title":"$externalId",
                "externalIds":[{"provider":"sample","id":"$externalId"}]}"""
            val responses = concurrently({ register(body, newId().toString()) }, { register(body, newId().toString()) })
            assertThat(responses.map { it.statusCode() }.sorted()).containsExactly(201, 409)
            assertThat(responses.single { it.statusCode() == 409 }.body()).contains("CONTENT_EXTERNAL_ID_EXISTS")
            val winner = json.readTree(responses.single { it.statusCode() == 201 }.body()).path("contentId").asText()
            assertThat(types(winner)).containsExactly(REGISTERED)
            val rows =
                db
                    .sql("SELECT count(*) FROM content WHERE title = ?")
                    .param(externalId.toString())
                    .query(Long::class.java)
                    .single()
            assertThat(rows).isOne()
        }

        @Test
        fun `patches carrying only empty tags or external ids change nothing`() {
            val id = created("""{"categoryKey":"book","title":"빈 배열"}""")
            listOf("""{"tags":[]}""", """{"externalIds":[]}""", """{"tags":[],"externalIds":[]}""").forEach { body ->
                val response = patch(id, body)
                assertThat(response.statusCode()).describedAs(body).isEqualTo(200)
                assertThat(response.headers().firstValue("ETag")).hasValue("\"1\"")
                assertThat(json.readTree(response.body()).path("version").asInt()).isEqualTo(1)
            }
            assertThat(patch(id, """{"tags":[]}""", ifMatch = "\"7\"").statusCode()).isEqualTo(412)
            assertThat(types(id)).containsExactly(REGISTERED)
        }

        @Test
        fun `merged attributes may not exceed fifty`() {
            val fifty = (1..50).joinToString(",") { "\"k$it\":$it" }
            val id = created("""{"categoryKey":"book","title":"속성","attributes":{$fifty}}""")
            val added = patch(id, """{"attributes":{"k51":51}}""")
            assertThat(added.statusCode()).isEqualTo(400)
            val errors =
                json.readTree(added.body()).path("errors").map { error ->
                    error.path("pointer").asText() to error.path("code").asText()
                }
            assertThat(errors).containsExactly("/attributes" to "MAX_PROPERTIES")
            val unchanged = json.readTree(call("GET", "/api/v1/contents/$id", owner).body())
            assertThat(unchanged.path("version").asInt()).isEqualTo(1)
            assertThat(unchanged.path("attributes").size()).isEqualTo(50)
            assertThat(types(id)).containsExactly(REGISTERED)

            val replaced = patch(id, """{"attributes":{"k50":"오십"}}""")
            assertThat(replaced.statusCode()).isEqualTo(200)
            assertThat(
                json
                    .readTree(replaced.body())
                    .path("attributes")
                    .path("k50")
                    .asText(),
            ).isEqualTo("오십")
        }

        @Test
        fun `patches racing with the same entity tag give one 200 and one 412`() {
            val id = created("""{"categoryKey":"book","title":"경쟁"}""")
            val responses =
                concurrently(
                    { patch(id, """{"title":"첫째"}""", ifMatch = "\"1\"") },
                    { patch(id, """{"title":"둘째"}""", ifMatch = "\"1\"") },
                )
            assertThat(responses.map { it.statusCode() }.sorted()).containsExactly(200, 412)
            assertThat(types(id)).containsExactly(REGISTERED, UPDATED)
        }

        @Test
        fun `if-match accepts strong tags, lists and the wildcard but never weak tags`() {
            val id = created("""{"categoryKey":"book","title":"태그"}""")
            assertThat(patch(id, """{"title":"a"}""", ifMatch = "W/\"1\"").statusCode()).isEqualTo(412)
            assertThat(patch(id, """{"title":"a"}""", ifMatch = "\"9\", \"1\"").statusCode()).isEqualTo(200)
            assertThat(patch(id, """{"title":"b"}""", ifMatch = "*").statusCode()).isEqualTo(200)
            assertThat(patch(id, """{"title":"c"}""", ifMatch = "\"1\"").statusCode()).isEqualTo(412)
        }

        @Test
        fun `review visibility needs both the review scope and MFA`() {
            val id = created("""{"categoryKey":"book","title":"검수 대기"}""")
            val cases =
                mapOf(
                    MockIssuer.user("$RW content.review:manage", mfa = true) to 200,
                    MockIssuer.user("$RW content.review:manage") to 404,
                    MockIssuer.user(RW, mfa = true) to 404,
                    MockIssuer.user("content.catalog:write content.review:manage", mfa = true) to 403,
                    other to 404,
                )
            cases.forEach { (token, status) ->
                assertThat(call("GET", "/api/v1/contents/$id", token).statusCode()).isEqualTo(status)
            }
        }

        @Test
        fun `catalog v2 lifecycle events share monotonically increasing versions across edits and reviews`() {
            for ((decision, expectedType) in listOf("APPROVE" to APPROVED, "REJECT" to REJECTED)) {
                val id = created("""{"categoryKey":"movie","title":"버전 검증"}""")
                assertThat(patch(id, """{"title":"검수 전 수정"}""").statusCode()).isEqualTo(200)
                val reviewed = review(id, decision)
                assertThat(reviewed.statusCode()).isEqualTo(200)
                assertThat(reviewed.headers().firstValue("ETag")).hasValue("\"3\"")
                assertThat(patch(id, """{"title":"검수 후 수정"}""", ifMatch = "\"3\"").statusCode()).isEqualTo(200)

                val emitted = events(id)
                assertThat(emitted.map { it.path("type").asText() })
                    .containsExactly(REGISTERED, UPDATED, expectedType, UPDATED)
                assertThat(emitted.map { it.path("data").path("version").asInt() })
                    .containsExactly(1, 2, 3, 4)
                assertThat(emitted.map { it.path("id").asText() }).doesNotHaveDuplicates()
                emitted.forEach { event ->
                    val type = event.path("type").asText()
                    assertThat(ContentEventContract.violations(type, event)).describedAs(type).isEmpty()
                    assertThat(event.path("partitionkey").asText()).isEqualTo(id)
                }
            }

            val raced = created("""{"categoryKey":"movie","title":"동시 검수"}""")
            val responses =
                concurrently(
                    { patch(raced, """{"title":"동시 수정"}""") },
                    { review(raced, "APPROVE") },
                )
            assertThat(responses.map { it.statusCode() }).containsOnly(200)
            val racedEvents = events(raced)
            assertThat(racedEvents.map { it.path("data").path("version").asInt() }).containsExactly(1, 2, 3)
            assertThat(racedEvents.map { it.path("type").asText() })
                .containsExactlyInAnyOrder(REGISTERED, UPDATED, APPROVED)
            assertThat(racedEvents.first().path("type").asText()).isEqualTo(REGISTERED)
        }

        /**
         * Holds the content hierarchy advisory lock on a separate connection until both requests are queued on it,
         * then releases it: the requests run with no other ordering help, as in the reviewed deadlock.
         */
        private fun whileHierarchyIsHeld(vararg requests: () -> HttpResponse<String>): List<HttpResponse<String>> {
            dataSource.connection.use { connection ->
                connection.createStatement().use { it.execute("SELECT pg_advisory_lock($HIERARCHY_LOCK)") }
                val executor = Executors.newFixedThreadPool(requests.size)
                try {
                    val futures = requests.map { request -> executor.submit<HttpResponse<String>> { request() } }
                    val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
                    while (waitingOnHierarchy() < requests.size && System.nanoTime() < deadline) Thread.sleep(20)
                    assertThat(waitingOnHierarchy()).isEqualTo(requests.size.toLong())
                    connection.createStatement().use { it.execute("SELECT pg_advisory_unlock($HIERARCHY_LOCK)") }
                    return futures.map { it.get(30, TimeUnit.SECONDS) }
                } finally {
                    executor.shutdownNow()
                }
            }
        }

        private fun waitingOnHierarchy(): Long =
            db
                .sql("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
                .query(Long::class.java)
                .single()

        private fun concurrently(vararg requests: () -> HttpResponse<String>): List<HttpResponse<String>> {
            val executor = Executors.newFixedThreadPool(requests.size)
            val start = CountDownLatch(1)
            try {
                val futures =
                    requests.map { request ->
                        executor.submit<HttpResponse<String>> {
                            start.await()
                            request()
                        }
                    }
                start.countDown()
                return futures.map { it.get(30, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
        }

        private fun created(body: String): String {
            val response = register(body, newId().toString())
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            return json.readTree(response.body()).path("contentId").asText()
        }

        private fun register(
            body: String,
            key: String,
        ) = call("POST", "/api/v1/contents", owner, body, headers = mapOf("Idempotency-Key" to key))

        private fun review(
            id: String,
            decision: String,
        ) = call(
            "POST",
            "/api/v1/contents/$id/review-decisions",
            reviewer,
            """{"decision":"$decision","reasonCode":null}""",
            headers = mapOf("Idempotency-Key" to newId().toString()),
        )

        private fun patch(
            id: String,
            body: String,
            ifMatch: String? = null,
        ) = call(
            "PATCH",
            "/api/v1/contents/$id",
            owner,
            body,
            "application/merge-patch+json",
            ifMatch?.let { mapOf("If-Match" to it) }.orEmpty(),
        )

        private fun events(id: String): List<JsonNode> =
            db
                .sql("SELECT payload FROM outbox_event WHERE partition_key = ? ORDER BY sequence_number")
                .param(id)
                .query { row, _ -> json.readTree(row.getString("payload")) }
                .list()

        private fun types(id: String) = events(id).map { it.path("type").asText() }

        private fun updates(id: String) = types(id).count { it == UPDATED }

        @Suppress("LongParameterList")
        private fun call(
            method: String,
            path: String,
            token: String,
            body: String? = null,
            contentType: String = "application/json",
            headers: Map<String, String> = emptyMap(),
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(20))
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
                    .header("Authorization", "Bearer $token")
            if (body != null) request.header("Content-Type", contentType)
            headers.forEach(request::header)
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private const val RW = "content.catalog:read content.catalog:write"
            private const val REGISTERED = "content.catalog.item-registered.v2"
            private const val APPROVED = "content.catalog.item-approved.v2"
            private const val REJECTED = "content.catalog.item-rejected.v2"
            private const val UPDATED = "content.catalog.item-updated.v1"

            /** JdbcContentStore's content hierarchy lock id ("contents" in ASCII). */
            private const val HIERARCHY_LOCK = 0x636f6e74656e7473L

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
