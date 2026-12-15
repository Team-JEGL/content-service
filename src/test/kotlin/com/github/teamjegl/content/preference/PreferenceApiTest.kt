package com.github.teamjegl.content.preference

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.event.ContentEventContract
import com.github.teamjegl.content.shared.domain.newId
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "server.tomcat.threads.max=2",
        "server.tomcat.threads.min-spare=1",
        "spring.datasource.hikari.maximum-pool-size=2",
    ],
)
class PreferenceApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val aliceId = newId()
        private val alice = MockIssuer.user(RW, overrides = mapOf("sub" to aliceId.toString()))
        private val bobId = newId()
        private val bob = MockIssuer.user(RW, overrides = mapOf("sub" to bobId.toString()))

        @BeforeEach
        fun resetSocial() = social.reset()

        @Test
        fun `liking is idempotent per user and emits one event per actual change`() {
            val content = seed()
            val first = likeState(call("PUT", like(content), alice))
            assertThat(first.path("liked").asBoolean()).isTrue()
            assertThat(first.path("likeCount").asLong()).isEqualTo(1)
            assertThat(likeState(call("PUT", like(content), alice))).isEqualTo(first)
            val both = likeState(call("PUT", like(content), bob))
            assertThat(both.path("likeCount").asLong()).isEqualTo(2)
            assertThat(likeState(call("GET", like(content), alice)).path("liked").asBoolean()).isTrue()

            val removed = likeState(call("DELETE", like(content), alice))
            assertThat(removed.path("liked").asBoolean()).isFalse()
            assertThat(removed.path("likeCount").asLong()).isEqualTo(1)
            assertThat(likeState(call("DELETE", like(content), alice))).isEqualTo(removed)
            call("PUT", like(content), alice, headers = mapOf("traceparent" to TRACEPARENT))

            val events = likeEvents(content, aliceId)
            assertThat(events.map { it.path("type").asText() })
                .containsExactly(LIKE_ADDED, LIKE_REMOVED, LIKE_ADDED)
            assertThat(events.map { it.path("data").path("version").asInt() }).containsExactly(1, 2, 3)
            assertThat(events.map { it.path("data").path("likeId").asText() }.toSet()).hasSize(1)
            assertThat(events.last().path("traceparent").asText()).isEqualTo(TRACEPARENT)
            assertThat(
                events
                    .first()
                    .path("data")
                    .path("user")
                    .path("id")
                    .asText(),
            ).isEqualTo(aliceId.toString())
            assertThat(likeEvents(content, bobId)).hasSize(1)
        }

        @Test
        fun `removing a like that never existed changes nothing`() {
            val content = seed()
            val state = likeState(call("DELETE", like(content), alice))
            assertThat(state.path("liked").asBoolean()).isFalse()
            assertThat(state.path("likeCount").asLong()).isZero()
            assertThat(likeEvents(content, aliceId)).isEmpty()
        }

        @Nested
        @TestPropertySource(properties = ["content.review.padding-ms=2000"])
        inner class PaddingRegression {
            @Test
            fun `padded reviews leave the server and database available for unrelated requests`(
                @LocalServerPort paddedPort: Int,
            ) {
                val content = seed()
                val path = review(content, createReview(content, alice))

                fun readReview() = call("GET", path, alice, targetPort = paddedPort).statusCode()
                // Warm token issuance and the unrelated endpoint before measuring completion order.
                assertThat(readReview()).isEqualTo(200)
                assertThat(call("GET", like(content), bob, targetPort = paddedPort).statusCode()).isEqualTo(200)
                social.reset()
                Executors.newVirtualThreadPerTaskExecutor().use { clients ->
                    val pending = List(4) { clients.submit<Int> { readReview() } }
                    await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(5)).until {
                        social.requests().size == pending.size
                    }
                    assertThat(call("GET", like(content), bob, targetPort = paddedPort).statusCode()).isEqualTo(200)
                    assertThat(pending.none { it.isDone }).isTrue()
                    pending.forEach { assertThat(it.get(5, TimeUnit.SECONDS)).isEqualTo(200) }
                }
            }
        }

        @Test
        fun `concurrent likes of one user store one like and one event`() {
            val content = seed()
            assertThat(concurrently { call("PUT", like(content), alice).statusCode() }).containsOnly(200)
            assertThat(likeState(call("GET", like(content), bob)).path("likeCount").asLong()).isEqualTo(1)
            assertThat(likeEvents(content, aliceId)).hasSize(1)
        }

        @Test
        fun `concurrent review creation stores and publishes exactly once`() {
            val content = seed()
            val responses = concurrently { call("POST", reviews(content), alice, REVIEW) }
            val created = responses.single { it.statusCode() == 201 }
            responses.filterNot { it === created }.forEach { assertProblem(it, 409, "CONTENT_REVIEW_EXISTS") }
            val id = reviewBody(created).required("reviewId").asText()
            assertThat(reviewEvents(id).map { it.path("type").asText() }).containsExactly(REVIEW_CREATED)
            assertThat(pageIds(content, alice, 1)).containsExactly(id)
        }

        private fun <T> concurrently(action: () -> T): List<T> {
            val executor = Executors.newFixedThreadPool(THREADS)
            val start = CountDownLatch(1)
            try {
                val calls =
                    (1..THREADS).map {
                        executor.submit<T> {
                            start.await()
                            action()
                        }
                    }
                start.countDown()
                return calls.map { it.get(30, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
        }

        @Test
        fun `only visible approved content takes likes and reviews`() {
            val pending = seed(status = "PENDING", owner = aliceId)
            val hidden = seed(visibility = "PRIVATE")
            val ownPrivate = seed(visibility = "PRIVATE", owner = aliceId)
            val rejected = seed(status = "REJECTED", owner = aliceId)

            assertProblem(call("PUT", like(pending), alice), 409, "CONTENT_NOT_APPROVED")
            assertProblem(call("POST", reviews(rejected), alice, REVIEW), 409, "CONTENT_NOT_APPROVED")
            assertProblem(call("PUT", like(pending), bob), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("GET", reviews(hidden), alice), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("PUT", like(newId()), alice), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("PUT", "/api/v1/contents/not-a-uuid/like", alice), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("PUT", like(ownPrivate), alice), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("GET", like(ownPrivate), bob), 404, "CONTENT_NOT_FOUND")
            assertThat(outboxRows("content.preference.events", pending)).isZero()
        }

        @Test
        fun `likes and reviews need user tokens with catalog scopes`() {
            val content = seed()
            assertProblem(call("GET", like(content), null), 401, "AUTH_UNAUTHENTICATED")
            val readOnly = MockIssuer.user("content.catalog:read")
            assertThat(call("GET", like(content), readOnly).statusCode()).isEqualTo(200)
            assertProblem(call("PUT", like(content), readOnly), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertProblem(call("POST", reviews(content), readOnly, REVIEW), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertProblem(call("PUT", like(content), MockIssuer.service("web-bff", RW)), 403, "AUTH_FORBIDDEN")
        }

        @Test
        fun `a user writes, edits and deletes one review with versioned events`() {
            val content = seed()
            val created = call("POST", reviews(content), alice, """{"body":"좋았다"}""")
            assertThat(created.statusCode()).describedAs(created.body()).isEqualTo(201)
            val review = reviewBody(created)
            val id = review.path("reviewId").asText()
            assertThat(created.headers().firstValue("Location")).hasValue("/api/v1/contents/$content/reviews/$id")
            assertThat(created.headers().firstValue("ETag")).hasValue("\"1\"")
            assertThat(review.path("author").path("id").asText()).isEqualTo(aliceId.toString())
            assertThat(review.path("version").asInt()).isEqualTo(1)

            assertProblem(call("POST", reviews(content), alice, REVIEW), 409, "CONTENT_REVIEW_EXISTS")
            assertProblem(call("PATCH", review(content, id), bob, """{"body":"남의 후기"}""", MERGE), 403, "AUTH_FORBIDDEN")
            val stale = patch(content, id, alice, """{"body":"x"}""", ifMatch = "\"9\"")
            assertProblem(stale, 412, "PRECONDITION_FAILED")
            val same = call("PATCH", review(content, id), alice, """{"body":"좋았다"}""", MERGE)
            assertThat(reviewBody(same).path("version").asInt()).isEqualTo(1)
            val edited =
                patch(content, id, alice, """{"body":"다시 봐도 좋았다"}""", ifMatch = "\"1\"")
            assertThat(reviewBody(edited).path("version").asInt()).isEqualTo(2)
            assertThat(edited.headers().firstValue("ETag")).hasValue("\"2\"")
            assertThat(reviewBody(call("GET", review(content, id), bob)).path("body").asText()).isEqualTo("다시 봐도 좋았다")

            assertProblem(call("DELETE", review(content, id), bob), 403, "AUTH_FORBIDDEN")
            assertThat(call("DELETE", review(content, id), alice).statusCode()).isEqualTo(204)
            assertThat(call("DELETE", review(content, id), alice).statusCode()).isEqualTo(204)
            assertProblem(call("GET", review(content, id), alice), 404, "CONTENT_REVIEW_NOT_FOUND")
            assertProblem(call("DELETE", review(content, id), bob), 404, "CONTENT_REVIEW_NOT_FOUND")
            assertProblem(call("PATCH", review(content, id), alice, REVIEW, MERGE), 404, "CONTENT_REVIEW_NOT_FOUND")

            val events = reviewEvents(id)
            assertThat(events.map { it.path("type").asText() })
                .containsExactly(REVIEW_CREATED, REVIEW_UPDATED, REVIEW_DELETED)
            assertThat(events.map { it.path("data").path("version").asInt() }).containsExactly(1, 2, 3)
            assertThat(events).allSatisfy { assertThat(it.path("data").has("body")).isFalse() }

            val again = reviewBody(call("POST", reviews(content), alice, REVIEW))
            assertThat(again.path("reviewId").asText()).isNotEqualTo(id)
            assertThat(again.path("version").asInt()).isEqualTo(1)
        }

        @Test
        fun `review lists are newest first and hide deleted reviews`() {
            val content = seed()
            val users = (1..3).map { MockIssuer.user(RW) }
            val ids = users.map { reviewBody(call("POST", reviews(content), it, REVIEW)).path("reviewId").asText() }
            call("DELETE", review(content, ids[1]), users[1])

            val page = call("GET", "${reviews(content)}?size=1", alice)
            assertThat(page.statusCode()).describedAs(page.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("UserReviewPage", page.body())).isEmpty()
            val body = json.readTree(page.body())
            assertThat(body.path("items").map { it.path("reviewId").asText() }).containsExactly(ids[2])
            assertThat(body.path("page").path("totalElements").asInt()).isEqualTo(2)
            assertThat(body.path("page").path("totalPages").asInt()).isEqualTo(2)
            val second = json.readTree(call("GET", "${reviews(content)}?page=1&size=1", alice).body())
            assertThat(second.path("items").map { it.path("reviewId").asText() }).containsExactly(ids[0])
            assertProblem(call("GET", "${reviews(content)}?size=101", alice), 400, "VALIDATION_FAILED")
            val malformed = call("GET", "${reviews(content)}/nope", alice)
            assertProblem(malformed, 404, "CONTENT_REVIEW_NOT_FOUND")
            assertProblem(call("GET", review(seed(), ids[0]), alice), 404, "CONTENT_REVIEW_NOT_FOUND")
        }

        @Test
        fun `review visibility filters detail, pages and totals`() {
            val content = seed()
            val created = reviewBody(call("POST", reviews(content), alice, REVIEW))
            val id = created.path("reviewId").asText()
            assertThat(created.path("visibility").asText()).isEqualTo("PUBLIC")
            assertThat(call("GET", review(content, id), bob).statusCode()).isEqualTo(200)

            for (visibility in listOf("FOLLOWERS", "PRIVATE")) {
                val edited = reviewBody(patch(content, id, alice, """{"visibility":"$visibility"}"""))
                assertThat(edited.path("visibility").asText()).isEqualTo(visibility)
                assertThat(edited.path("body")).isEqualTo(created.path("body"))
                assertProblem(call("GET", review(content, id), bob), 404, "CONTENT_REVIEW_NOT_FOUND")
                assertProblem(call("DELETE", review(content, id), bob), 404, "CONTENT_REVIEW_NOT_FOUND")
                for ((viewer, total) in listOf(alice to 1, bob to 0)) {
                    val page = json.readTree(call("GET", reviews(content), viewer).body())
                    assertThat(page.path("items")).hasSize(total)
                    assertThat(page.at("/page/totalElements").asInt()).isEqualTo(total)
                }
            }
            assertThat(call("DELETE", review(content, id), alice).statusCode()).isEqualTo(204)
            assertThat(reviewEvents(id).map { it.at("/data/visibility").asText() })
                .containsExactly("PUBLIC", "FOLLOWERS", "PRIVATE", "PRIVATE")
        }

        @Test
        fun `FOLLOWERS responds to follow changes and checks visibility before ownership`() {
            val content = seed()
            val id = createReview(content, alice, "FOLLOWERS")
            social.following = setOf(bobId to aliceId)
            assertThat(call("GET", review(content, id), bob).statusCode()).isEqualTo(200)
            assertThat(pageIds(content, bob, 1)).containsExactly(id)
            assertProblem(patch(content, id, bob, REVIEW, "\"9\""), 403, "AUTH_FORBIDDEN")
            assertProblem(call("DELETE", review(content, id), bob), 403, "AUTH_FORBIDDEN")
            social.following = setOf(aliceId to bobId)
            assertHidden(content, id, bob)
            assertThat(pageIds(content, bob, 0)).isEmpty()
            assertThat(call("GET", review(content, id), alice).statusCode()).isEqualTo(200)
        }

        @Test
        fun `one block hides public reviews in both directions like missing reviews`() {
            val content = seed()
            val first = createReview(content, alice)
            val second = createReview(content, bob)
            social.blocks = setOf(aliceId to bobId)
            assertHidden(content, first, bob)
            assertHidden(content, second, alice)
            assertThat(pageIds(content, alice, 1)).containsExactly(first)
            assertThat(pageIds(content, bob, 1)).containsExactly(second)
        }

        @Test
        fun `social failure hides others including public reviews and preserves own private review`() {
            val content = seed()
            val own = createReview(content, bob, "PRIVATE")
            val publicId = createReview(content, alice)
            val followers = createReview(content, MockIssuer.user(RW), "FOLLOWERS")
            social.unavailable()
            assertHidden(content, publicId, bob)
            assertHidden(content, followers, bob)
            assertThat(pageIds(content, bob, 1)).containsExactly(own)
            assertThat(call("GET", review(content, own), bob).statusCode()).isEqualTo(200)
            assertThat(call("DELETE", review(content, own), bob).statusCode()).isEqualTo(204)
        }

        @Test
        fun `list batches all active non-self authors before pagination including private reviews`() {
            val content = seed()
            createReview(content, alice)
            val publicId = newId()
            val hidden = createReview(content, bob)
            db
                .sql("UPDATE content_user_review SET hidden_at = now() WHERE id = ?")
                .param(UUID.fromString(hidden))
                .update()
            val authors = List(101) { newId() }
            authors.forEachIndexed { index, author ->
                db
                    .sql(
                        """
                        INSERT INTO content_user_review (id, content_id, author_id, body, version, created_at, updated_at, visibility)
                        VALUES (?, ?, ?, 'review', 1, now(), now(), ?)
                        """.trimIndent(),
                    ).param(if (index == 0) publicId else newId())
                    .param(content)
                    .param(author)
                    .param(if (index == 0) "PUBLIC" else "PRIVATE")
                    .update()
            }
            assertThat(pageIds(content, alice, 2)).containsExactly(publicId.toString())
            val batches = social.requests()
            assertThat(batches.map { it.required("viewerId").asText() }).containsOnly(aliceId.toString())
            assertThat(batches.map { it.required("authorIds").size() }).containsExactlyInAnyOrder(100, 1)
            assertThat(batches.flatMap { batch -> batch.required("authorIds").map { UUID.fromString(it.asText()) } })
                .containsExactlyInAnyOrderElementsOf(authors)
            assertHidden(content, hidden, alice)
        }

        private fun createReview(
            content: UUID,
            token: String,
            visibility: String = "PUBLIC",
        ): String {
            val body = """{"body":"후기","visibility":"$visibility"}"""
            return reviewBody(call("POST", reviews(content), token, body)).required("reviewId").asText()
        }

        private fun pageIds(
            content: UUID,
            token: String,
            total: Int,
        ): List<String> {
            val response = call("GET", "${reviews(content)}?size=1", token)
            assertThat(response.statusCode()).isEqualTo(200)
            val page = json.readTree(response.body())
            assertThat(page.requiredAt("/page/totalElements").asInt()).isEqualTo(total)
            assertThat(page.requiredAt("/page/totalPages").asInt()).isEqualTo(total)
            assertThat(page.required("items")).hasSize(minOf(total, 1))
            return page.required("items").map { it.required("reviewId").asText() }
        }

        private fun assertHidden(
            content: UUID,
            id: String,
            token: String,
        ) {
            val path = review(content, id)
            val headers = mapOf("traceparent" to TRACEPARENT, "If-Match" to "\"9\"")
            for (method in listOf("GET", "PATCH", "DELETE")) {
                val body = REVIEW.takeIf { method == "PATCH" }
                val missingPath = review(content, newId().toString())
                val missing = call(method, missingPath, token, body, MERGE, headers)
                val hidden = call(method, path, token, body, MERGE, headers)
                assertProblem(missing, 404, "CONTENT_REVIEW_NOT_FOUND")
                assertProblem(hidden, 404, "CONTENT_REVIEW_NOT_FOUND")
                assertThat(hidden.body()).isEqualTo(missing.body().replace(missingPath, path))
                assertThat(hidden.headers().map().filterKeys { it != "date" })
                    .isEqualTo(missing.headers().map().filterKeys { it != "date" })
            }
        }

        @Test
        fun `private content keeps existing preferences visible only to their authors`() {
            val content = seed(owner = bobId)
            assertThat(call("PUT", like(content), alice).statusCode()).isEqualTo(200)
            assertThat(call("PUT", like(content), bob).statusCode()).isEqualTo(200)
            val id = reviewBody(call("POST", reviews(content), alice, REVIEW)).path("reviewId").asText()
            db.sql("UPDATE content SET visibility = 'PRIVATE' WHERE id = ?").param(content).update()

            assertThat(likeState(call("GET", like(content), alice)).path("likeCount").asLong()).isEqualTo(1)
            assertThat(call("GET", review(content, id), alice).statusCode()).isEqualTo(200)
            val beforeLists = social.requests().size
            val page = json.readTree(call("GET", reviews(content), alice).body())
            assertThat(page.at("/page/totalElements").asInt()).isEqualTo(1)
            assertProblem(call("GET", reviews(content), bob), 404, "CONTENT_NOT_FOUND")
            assertThat(social.requests()).hasSize(beforeLists)
            assertProblem(call("GET", review(content, id), bob), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("DELETE", review(content, id), bob), 404, "CONTENT_NOT_FOUND")
            assertProblem(patch(content, id, alice, REVIEW), 404, "CONTENT_NOT_FOUND")
            assertThat(call("DELETE", review(content, id), alice).statusCode()).isEqualTo(204)
            assertThat(likeState(call("DELETE", like(content), alice)).path("likeCount").asLong()).isZero()
            assertProblem(call("GET", like(content), alice), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("DELETE", like(content), alice), 404, "CONTENT_NOT_FOUND")
            assertThat(likeState(call("GET", like(content), bob)).path("likeCount").asLong()).isEqualTo(1)
        }

        @ParameterizedTest
        @CsvSource(
            delimiter = '|',
            value = [
                "{}|/body|REQUIRED",
                "{\"body\":\"\"}|/body|LENGTH",
                "{\"body\":3}|/body|TYPE",
                "{\"body\":null}|/body|TYPE",
                "{\"body\":\"a\\u0000b\"}|/body|CHARACTER",
                "{\"body\":\"ok\",\"rating\":5}|/rating|UNKNOWN_PROPERTY",
                "[]|''|TYPE",
            ],
        )
        fun `invalid review bodies name the rejected member`(
            body: String,
            pointer: String,
            code: String,
        ) {
            val response = call("POST", reviews(seed()), alice, body)
            assertProblem(response, 400, "VALIDATION_FAILED")
            val errors =
                json.readTree(response.body()).path("errors").map { error ->
                    error.path("pointer").asText() to error.path("code").asText()
                }
            assertThat(errors).contains(pointer.trim('\'') to code)
        }

        @Test
        fun `review bodies count code points up to the limit`() {
            val content = seed()
            val longest = "😀".repeat(2000)
            assertThat(call("POST", reviews(content), alice, """{"body":"$longest"}""").statusCode()).isEqualTo(201)
            val tooLong = call("POST", reviews(content), bob, """{"body":"${"가".repeat(2001)}"}""")
            assertProblem(tooLong, 400, "VALIDATION_FAILED")
            assertProblem(patch(content, newId().toString(), alice, "{}"), 400, "VALIDATION_FAILED")
        }

        private fun seed(
            status: String = "APPROVED",
            visibility: String = "PUBLIC",
            owner: UUID = newId(),
        ): UUID {
            val id = newId()
            db
                .sql(
                    """
                    INSERT INTO content (id, category_key, title, attributes, visibility, review_status,
                        registered_by_type, registered_by_id, version, created_at, updated_at)
                    VALUES (:id, 'movie', 'preference target', '{}'::jsonb, :visibility, :status, 'USER', :owner, 1,
                        now(), now())
                    """.trimIndent(),
                ).param("id", id)
                .param("status", status)
                .param("visibility", visibility)
                .param("owner", owner)
                .update()
            return id
        }

        private fun likeState(response: HttpResponse<String>): JsonNode {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("LikeState", response.body())).isEmpty()
            return json.readTree(response.body())
        }

        private fun reviewBody(response: HttpResponse<String>): JsonNode {
            assertThat(response.statusCode()).describedAs(response.body()).isIn(200, 201)
            assertThat(OpenApiContract.violations("UserReview", response.body())).isEmpty()
            return json.readTree(response.body())
        }

        private fun likeEvents(
            content: UUID,
            user: UUID,
        ): List<JsonNode> =
            events(
                """
                SELECT payload FROM outbox_event WHERE topic = 'content.preference.events'
                  AND payload::jsonb -> 'data' ->> 'contentId' = :content
                  AND payload::jsonb -> 'data' -> 'user' ->> 'id' = :user
                ORDER BY sequence_number
                """.trimIndent(),
                mapOf("content" to content.toString(), "user" to user.toString()),
            )

        private fun reviewEvents(review: String): List<JsonNode> =
            events(
                "SELECT payload FROM outbox_event WHERE partition_key = :key ORDER BY sequence_number",
                mapOf("key" to review),
            )

        /** Every preference event in the outbox must satisfy its schema and use the entity id as partition key. */
        private fun events(
            sql: String,
            params: Map<String, Any>,
        ): List<JsonNode> {
            val rows =
                db
                    .sql(sql)
                    .params(params)
                    .query(String::class.java)
                    .list()
                    .map(json::readTree)
            rows.forEach { event ->
                val type = event.path("type").asText()
                assertThat(ContentEventContract.violations(type, event)).describedAs(type).isEmpty()
            }
            return rows
        }

        private fun outboxRows(
            topic: String,
            content: UUID,
        ): Long =
            db
                .sql(
                    """
                    SELECT count(*) FROM outbox_event
                    WHERE topic = ? AND payload::jsonb -> 'data' ->> 'contentId' = ?
                    """.trimIndent(),
                ).param(topic)
                .param(content.toString())
                .query(Long::class.java)
                .single()

        private fun assertProblem(
            response: HttpResponse<String>,
            status: Int,
            code: String,
        ) {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json")
            assertThat(OpenApiContract.violations("Problem", response.body())).isEmpty()
            assertThat(json.readTree(response.body()).path("code").asText()).isEqualTo(code)
        }

        private fun patch(
            content: UUID,
            review: String,
            token: String,
            body: String,
            ifMatch: String? = null,
        ): HttpResponse<String> {
            val headers = ifMatch?.let { mapOf("If-Match" to it) }.orEmpty()
            return call("PATCH", review(content, review), token, body, MERGE, headers)
        }

        private fun like(content: UUID) = "/api/v1/contents/$content/like"

        private fun reviews(content: UUID) = "/api/v1/contents/$content/reviews"

        private fun review(
            content: UUID,
            review: String,
        ) = "/api/v1/contents/$content/reviews/$review"

        @Suppress("LongParameterList")
        private fun call(
            method: String,
            path: String,
            token: String?,
            body: String? = null,
            contentType: String = "application/json",
            headers: Map<String, String> = emptyMap(),
            targetPort: Int = port,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$targetPort$path"))
                    .timeout(Duration.ofSeconds(20))
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
            if (body != null) request.header("Content-Type", contentType)
            if (token != null) request.header("Authorization", "Bearer $token")
            headers.forEach(request::header)
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private val social = WireMockSocial()

            @JvmStatic
            @AfterAll
            fun stopSocial() = social.shutdownServer()

            private const val RW = "content.catalog:read content.catalog:write"
            private const val MERGE = "application/merge-patch+json"
            private const val REVIEW = """{"body":"후기"}"""
            private const val LIKE_ADDED = "content.preference.like-added.v1"
            private const val LIKE_REMOVED = "content.preference.like-removed.v1"
            private const val REVIEW_CREATED = "content.preference.review-created.v1"
            private const val REVIEW_UPDATED = "content.preference.review-updated.v1"
            private const val REVIEW_DELETED = "content.preference.review-deleted.v1"
            private const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            private const val THREADS = 8

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                social.register(registry)
                TestDatabase.register(registry)
                registry.add("spring.flyway.init-sqls") { "CREATE SCHEMA IF NOT EXISTS preference_test" }
                registry.add("spring.flyway.default-schema") { "preference_test" }
                registry.add("spring.datasource.hikari.connection-init-sql") { "SET search_path TO preference_test" }
            }
        }
    }
