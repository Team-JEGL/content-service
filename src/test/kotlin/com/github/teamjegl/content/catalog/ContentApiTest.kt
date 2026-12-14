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
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContentApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val ownerId = newId()
        private val owner = MockIssuer.user(RW, overrides = mapOf("sub" to ownerId.toString()))
        private val other = MockIssuer.user(RW)
        private val reviewerId = newId()
        private val reviewer =
            MockIssuer.user("$RW content.review:manage", mfa = true, overrides = mapOf("sub" to reviewerId.toString()))
        private val reviewerWithoutMfa = MockIssuer.user("$RW content.review:manage")

        @Test
        fun `a user registers content that waits for review and emits item-registered`() {
            val response =
                register(
                    """
                    {"categoryKey":"series","title":"예시 시리즈 시즌 1","originalTitle":null,"tags":[],"externalIds":[],
                     "releaseDate":"2026-01-15","attributes":{"episodeCount":12,"network":"TV","dubbed":false,
                     "rating":4.50}}
                    """.trimIndent(),
                )
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            assertThat(OpenApiContract.violations("Content", response.body())).isEmpty()
            val body = json.readTree(response.body())
            val id = body.path("contentId").asText()
            assertThat(response.headers().firstValue("Location")).hasValue("/api/v1/contents/$id")
            assertThat(response.headers().firstValue("ETag")).hasValue("\"1\"")
            assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")
            assertThat(body.path("visibility").asText()).isEqualTo("PUBLIC")
            assertThat(body.path("version").asInt()).isEqualTo(1)
            assertThat(body.path("registeredBy").path("id").asText()).isEqualTo(ownerId.toString())
            assertThat(body.path("registeredBy").path("type").asText()).isEqualTo("USER")
            assertThat(body.path("attributes").path("episodeCount").asInt()).isEqualTo(12)
            assertThat(body.path("attributes").path("rating").decimalValue()).isEqualByComparingTo("4.5")
            assertThat(body.path("tags").isEmpty).isTrue()
            assertThat(body.path("createdAt").asText()).isEqualTo(body.path("updatedAt").asText())

            val events = events(id)
            assertThat(events).hasSize(1)
            val event = events.single()
            assertThat(ContentEventContract.violations(REGISTERED, event)).isEmpty()
            assertThat(event.path("type").asText()).isEqualTo(REGISTERED)
            assertThat(event.path("dataschema").asText())
                .isEqualTo("urn:team-jegl:contracts:content-service:event:$REGISTERED")
            assertThat(event.path("data").path("contentId").asText()).isEqualTo(id)
            assertThat(event.path("data").path("version").asInt()).isEqualTo(1)
            assertThat(event.path("data").path("reviewStatus").asText()).isEqualTo("PENDING")
            assertThat(event.path("data").path("registeredAt").asText()).isEqualTo(body.path("createdAt").asText())
            assertThat(event.path("traceparent").asText()).isEqualTo(TRACEPARENT)
            assertThat(partitionKeys(id)).containsOnly(id)

            val read = call("GET", "/api/v1/contents/$id", owner)
            assertThat(read.statusCode()).isEqualTo(200)
            assertThat(read.headers().firstValue("ETag")).hasValue("\"1\"")
            assertThat(json.readTree(read.body())).isEqualTo(body)
        }

        @Test
        fun `the same Idempotency-Key replays the first registration`() {
            val key = newId().toString()
            val body = """{"categoryKey":"movie","title":"한 번만","visibility":"PRIVATE"}"""
            val first = register(body, key = key)
            val reordered = register("""{"visibility":"PRIVATE","title":"한 번만","categoryKey":"movie"}""", key = key)
            assertThat(first.statusCode()).isEqualTo(201)
            assertThat(reordered.statusCode()).isEqualTo(201)
            val id = json.readTree(first.body()).path("contentId").asText()
            assertThat(json.readTree(reordered.body())).isEqualTo(json.readTree(first.body()))
            assertThat(events(id)).hasSize(1)

            val changed = register("""{"categoryKey":"movie","title":"다른 요청"}""", key = key)
            assertProblem(changed, 422, "IDEMPOTENCY_KEY_MISMATCH")
            val otherUser = register(body, token = other, key = key)
            assertThat(otherUser.statusCode()).isEqualTo(201)
            assertThat(json.readTree(otherUser.body()).path("contentId").asText()).isNotEqualTo(id)
        }

        @Test
        fun `concurrent retries with one Idempotency-Key register once`() {
            val key = newId().toString()
            val title = "동시 재시도 $key"
            val executor = Executors.newFixedThreadPool(THREADS)
            val start = CountDownLatch(1)
            try {
                val results =
                    (1..THREADS).map {
                        executor.submit<HttpResponse<String>> {
                            start.await()
                            register("""{"categoryKey":"book","title":"$title"}""", key = key)
                        }
                    }
                start.countDown()
                val responses = results.map { it.get(30, TimeUnit.SECONDS) }
                assertThat(responses.map { it.statusCode() }).containsOnly(201)
                assertThat(responses.map { json.readTree(it.body()).path("contentId").asText() }.toSet()).hasSize(1)
            } finally {
                executor.shutdownNow()
            }
            val rows =
                db
                    .sql("SELECT count(*) FROM content WHERE title = ?")
                    .param(title)
                    .query(Long::class.java)
                    .single()
            assertThat(rows).isOne()
        }

        @Test
        fun `registration needs an existing active category`() {
            val inactive = "retired-${newId().toString().takeLast(12)}"
            db
                .sql(
                    """
                    INSERT INTO category (id, category_key, names, active, created_at, updated_at)
                    VALUES (?, ?, '{"ko":"중단"}'::jsonb, FALSE, now(), now())
                    """.trimIndent(),
                ).params(newId(), inactive)
                .update()
            assertFieldError(register("""{"categoryKey":"$inactive","title":"t"}"""), "/categoryKey", "INACTIVE")
            val unknown = register("""{"categoryKey":"no-such-category","title":"t"}""")
            assertFieldError(unknown, "/categoryKey", "NOT_FOUND")

            val id = created("""{"categoryKey":"movie","title":"카테고리 이동"}""")
            assertFieldError(patch(id, """{"categoryKey":"$inactive"}"""), "/categoryKey", "INACTIVE")
            assertThat(events(id)).hasSize(1)
        }

        @Test
        fun `only the registrant, reviewers and everyone for approved public content can read it`() {
            val id = created("""{"categoryKey":"game","title":"검수 대기"}""")
            assertProblem(call("GET", "/api/v1/contents/$id", other), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("GET", "/api/v1/contents/$id", reviewerWithoutMfa), 404, "CONTENT_NOT_FOUND")
            assertThat(call("GET", "/api/v1/contents/$id", reviewer).statusCode()).isEqualTo(200)

            setReviewStatus(id, "APPROVED")
            assertThat(call("GET", "/api/v1/contents/$id", other).statusCode()).isEqualTo(200)
            assertThat(patch(id, """{"visibility":"PRIVATE"}""").statusCode()).isEqualTo(200)
            assertProblem(call("GET", "/api/v1/contents/$id", other), 404, "CONTENT_NOT_FOUND")

            setReviewStatus(id, "REJECTED")
            assertThat(patch(id, """{"visibility":"PUBLIC"}""").statusCode()).isEqualTo(200)
            assertProblem(call("GET", "/api/v1/contents/$id", other), 404, "CONTENT_NOT_FOUND")

            assertProblem(call("GET", "/api/v1/contents/${newId()}", owner), 404, "CONTENT_NOT_FOUND")
            assertProblem(call("GET", "/api/v1/contents/not-a-uuid", owner), 404, "CONTENT_NOT_FOUND")
        }

        @Test
        fun `the registrant edits content with merge patch and emits item-updated`() {
            val id =
                created(
                    """{"categoryKey":"series","title":"원래 제목","description":"설명","attributes":{"episodeCount":12}}""",
                )
            val response =
                patch(
                    id,
                    """{"title":"바뀐 제목","description":null,"attributes":{"episodeCount":13,"finale":true}}""",
                    ifMatch = "\"1\"",
                )
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Content", response.body())).isEmpty()
            assertThat(response.headers().firstValue("ETag")).hasValue("\"2\"")
            val body = json.readTree(response.body())
            assertThat(body.path("version").asInt()).isEqualTo(2)
            assertThat(body.path("title").asText()).isEqualTo("바뀐 제목")
            assertThat(body.path("description").isNull).isTrue()
            assertThat(body.path("attributes").path("episodeCount").asInt()).isEqualTo(13)
            assertThat(body.path("attributes").path("finale").asBoolean()).isTrue()
            assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")

            val updated = events(id).last()
            assertThat(ContentEventContract.violations(UPDATED, updated)).isEmpty()
            assertThat(updated.path("data").path("version").asInt()).isEqualTo(2)
            assertThat(updated.path("data").path("changedFields").map { it.asText() })
                .containsExactly("title", "description", "attributes")

            val unchanged = patch(id, """{"title":"바뀐 제목","tags":[]}""")
            assertThat(unchanged.statusCode()).isEqualTo(200)
            assertThat(json.readTree(unchanged.body()).path("version").asInt()).isEqualTo(2)
            assertThat(events(id)).hasSize(2)

            assertProblem(patch(id, """{"title":"늦은 수정"}""", ifMatch = "\"1\""), 412, "PRECONDITION_FAILED")
            assertThat(patch(id, """{"title":"와일드카드"}""", ifMatch = "*").statusCode()).isEqualTo(200)
        }

        @Test
        fun `only the registrant may edit`() {
            val id = created("""{"categoryKey":"music","title":"내 음악"}""")
            assertProblem(patch(id, """{"title":"남의 수정"}""", token = other), 404, "CONTENT_NOT_FOUND")
            setReviewStatus(id, "APPROVED")
            assertProblem(patch(id, """{"title":"남의 수정"}""", token = other), 403, "AUTH_FORBIDDEN")
            assertProblem(patch(id, """{"title":"검수자 수정"}""", token = reviewer), 403, "AUTH_FORBIDDEN")
            assertProblem(patch(newId().toString(), """{"title":"x"}"""), 404, "CONTENT_NOT_FOUND")
        }

        @Test
        fun `parents must be visible and the hierarchy stays acyclic`() {
            val series = created("""{"categoryKey":"series","title":"시리즈"}""")
            val season = created("""{"categoryKey":"series","title":"시즌 1","parentId":"$series"}""")
            val episode = created("""{"categoryKey":"series","title":"1화","parentId":"$season"}""")
            assertThat(json.readTree(call("GET", "/api/v1/contents/$episode", owner).body()).path("parentId").asText())
                .isEqualTo(season)

            assertProblem(patch(series, """{"parentId":"$episode"}"""), 409, "CONTENT_PARENT_CYCLE")
            assertProblem(patch(series, """{"parentId":"$series"}"""), 409, "CONTENT_PARENT_CYCLE")

            val hidden = json.readTree(register("""{"categoryKey":"series","title":"남의 것"}""", token = other).body())
            val hiddenId = hidden.path("contentId").asText()
            assertFieldError(
                register("""{"categoryKey":"series","title":"x","parentId":"$hiddenId"}"""),
                "/parentId",
                "NOT_FOUND",
            )
            assertFieldError(
                register("""{"categoryKey":"series","title":"x","parentId":"${newId()}"}"""),
                "/parentId",
                "NOT_FOUND",
            )

            val moved = patch(episode, """{"parentId":null}""")
            assertThat(json.readTree(moved.body()).path("parentId").isNull).isTrue()
            assertThat(
                events(episode)
                    .last()
                    .path("data")
                    .path("changedFields")
                    .map { it.asText() },
            ).containsExactly("parentId")
        }

        @Test
        fun `the parent cycle check walks deep chains and ends on corrupted cycles`() {
            val depth = 10_000
            val ids = (0..depth).map { newId() }
            db
                .sql(
                    """
                    INSERT INTO content (id, category_key, title, parent_id, attributes, visibility, review_status,
                        registered_by_type, registered_by_id, version, created_at, updated_at)
                    SELECT ids[i], 'book', 'chain ' || i, CASE WHEN i = 1 THEN NULL ELSE ids[i - 1] END, '{}'::jsonb,
                        'PUBLIC', 'PENDING', 'USER', CAST(:owner AS uuid), 1, now(), now()
                    FROM (SELECT CAST(:ids AS uuid[]) AS ids) AS chain, generate_series(1, :count) AS i ORDER BY i
                    """.trimIndent(),
                ).param("owner", ownerId.toString())
                .param("ids", ids.joinToString(",", "{", "}"))
                .param("count", ids.size)
                .update()
            val start = System.nanoTime()
            val root = ids.first().toString()
            assertProblem(patch(root, """{"parentId":"${ids.last()}"}"""), 409, "CONTENT_PARENT_CYCLE")
            val cycle = (System.nanoTime() - start) / 1_000_000
            val leaf = created("""{"categoryKey":"book","title":"잎"}""")
            val attachStart = System.nanoTime()
            assertThat(patch(leaf, """{"parentId":"${ids.last()}"}""").statusCode()).isEqualTo(200)
            val attach = (System.nanoTime() - attachStart) / 1_000_000
            println("content parent check depth=$depth cycleFound=${cycle}ms fullWalk=${attach}ms")

            val loopA = created("""{"categoryKey":"book","title":"loop a"}""")
            val loopB = created("""{"categoryKey":"book","title":"loop b","parentId":"$loopA"}""")
            db.sql("UPDATE content SET parent_id = ?::uuid WHERE id = ?::uuid").params(loopB, loopA).update()
            val outside = created("""{"categoryKey":"book","title":"바깥"}""")
            assertThat(patch(outside, """{"parentId":"$loopA"}""").statusCode()).isEqualTo(200)
        }

        @Test
        fun `concurrent edits of one item are versioned and emitted in order`() {
            val id = created("""{"categoryKey":"book","title":"0"}""")
            val executor = Executors.newFixedThreadPool(THREADS)
            val start = CountDownLatch(1)
            try {
                val results =
                    (1..THREADS).map { n ->
                        executor.submit<HttpResponse<String>> {
                            start.await()
                            patch(id, """{"title":"$n"}""")
                        }
                    }
                start.countDown()
                assertThat(results.map { it.get(30, TimeUnit.SECONDS).statusCode() }).containsOnly(200)
            } finally {
                executor.shutdownNow()
            }
            val versions = events(id).drop(1).map { it.path("data").path("version").asInt() }
            assertThat(versions).containsExactlyElementsOf((2..THREADS + 1).toList())
        }

        @ParameterizedTest
        @MethodSource("invalidBodies")
        fun `invalid create bodies name the rejected field`(
            body: String,
            pointer: String,
            code: String,
        ) {
            assertFieldError(register(body), pointer, code)
        }

        @Test
        fun `invalid patches name the rejected field`() {
            val id = created("""{"categoryKey":"book","title":"검증"}""")
            assertFieldError(patch(id, "{}"), "", "MIN_PROPERTIES")
            assertFieldError(patch(id, """{"reviewStatus":"APPROVED"}"""), "/reviewStatus", "UNKNOWN_PROPERTY")
            assertFieldError(patch(id, """{"title":null}"""), "/title", "TYPE")
            assertFieldError(patch(id, """{"categoryKey":null}"""), "/categoryKey", "TYPE")
            assertFieldError(patch(id, """{"attributes":null}"""), "/attributes", "TYPE")
            assertFieldError(patch(id, """{"attributes":{"note":null}}"""), "/attributes/note", "TYPE")
            val externalIds = patch(id, """{"externalIds":[{"provider":"tmdb","id":""}]}""")
            assertFieldError(externalIds, "/externalIds/0/id", "LENGTH")
            assertFieldError(patch(id, "[]"), "", "TYPE")
            assertThat(events(id)).hasSize(1)
        }

        @Test
        fun `the Idempotency-Key header is required and must be a uuid v7`() {
            assertFieldError(register(VALID, key = null), "#/header/Idempotency-Key", "REQUIRED")
            assertFieldError(register(VALID, key = UUID.randomUUID().toString()), "#/header/Idempotency-Key", "PATTERN")
        }

        @Test
        fun `writes need a user token with the write scope`() {
            val readOnly = MockIssuer.user("content.catalog:read")
            assertProblem(register(VALID, token = readOnly), 403, "AUTH_INSUFFICIENT_SCOPE")
            val service = MockIssuer.service("web-bff", RW)
            assertProblem(register(VALID, token = service), 403, "AUTH_FORBIDDEN")
            assertProblem(call("GET", "/api/v1/contents/${newId()}", service), 403, "AUTH_FORBIDDEN")
            val writeOnly = MockIssuer.user("content.catalog:write")
            assertProblem(call("GET", "/api/v1/contents/${newId()}", writeOnly), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertThat(call("GET", "/api/v1/contents/${newId()}", null).statusCode()).isEqualTo(401)
            val text = call("POST", "/api/v1/contents", owner, VALID, "text/plain")
            assertThat(text.statusCode()).isEqualTo(415)
            val patchAsJson = call("PATCH", "/api/v1/contents/${newId()}", owner, "{}", "application/json")
            assertThat(patchAsJson.statusCode()).isEqualTo(415)
        }

        @Test
        fun `an approved public child hides a parent the caller cannot see`() {
            val parent = created("""{"categoryKey":"movie","title":"parent","visibility":"PRIVATE"}""")
            val child = created("""{"categoryKey":"movie","title":"child","parentId":"$parent"}""")
            assertThat(review(child, "APPROVE").statusCode()).isEqualTo(200)

            val path = "/api/v1/contents/$child"
            val hidden = call("GET", path, other)
            assertThat(hidden.statusCode()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Content", hidden.body())).isEmpty()
            assertThat(json.readTree(hidden.body()).path("parentId").isNull).isTrue()
            assertThat(json.readTree(call("GET", path, owner).body()).path("parentId").asText()).isEqualTo(parent)

            assertThat(review(parent, "APPROVE").statusCode()).isEqualTo(200)
            assertThat(json.readTree(call("GET", path, other).body()).path("parentId").isNull).isTrue()
            assertThat(patch(parent, """{"visibility":"PUBLIC"}""").statusCode()).isEqualTo(200)
            assertThat(json.readTree(call("GET", path, other).body()).path("parentId").asText()).isEqualTo(parent)
        }

        @Test
        fun `approval publishes public content and replays the first review response`() {
            val id = created(VALID)
            val key = newId().toString()
            val review = review(id, "APPROVE", key)
            assertThat(review.statusCode()).describedAs(review.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Content", review.body())).isEmpty()
            val approved = json.readTree(review.body())
            assertThat(approved.path("reviewStatus").asText()).isEqualTo("APPROVED")
            assertThat(review.headers().firstValue("ETag")).hasValue("\"2\"")
            assertThat(call("GET", "/api/v1/contents/$id", other).statusCode()).isEqualTo(200)
            val event = events(id).last()
            assertThat(ContentEventContract.violations(APPROVED, event)).isEmpty()
            assertThat(event.path("type").asText()).isEqualTo(APPROVED)
            assertThat(event.path("data").path("version").asInt()).isEqualTo(2)
            assertThat(event.path("traceparent").asText()).isEqualTo(TRACEPARENT)
            val actor = event.path("data").path("reviewedBy")
            assertThat(actor.path("id").asText()).isEqualTo(reviewerId.toString())
            val approvedAt = event.path("data").path("approvedAt").asText()
            assertThat(approvedAt).isEqualTo(approved.path("updatedAt").asText())

            assertProblem(patch(id, """{"title":"stale etag"}""", ifMatch = "\"1\""), 412, "PRECONDITION_FAILED")
            assertThat(patch(id, """{"title":"edited after approval"}""").statusCode()).isEqualTo(200)
            assertThat(json.readTree(review(id, "APPROVE", key).body())).isEqualTo(approved)
            assertProblem(review(id, "REJECT", key), 422, "IDEMPOTENCY_KEY_MISMATCH")
            assertProblem(review(created(VALID), "APPROVE", key), 422, "IDEMPOTENCY_KEY_MISMATCH")
            assertProblem(review(id, "REJECT"), 409, "CONTENT_REVIEW_NOT_PENDING")
            val emitted = events(id)
            assertThat(emitted.map { it.path("type").asText() }).containsExactly(REGISTERED, APPROVED, UPDATED)
            assertThat(emitted.map { it.path("data").path("version").asInt() }).containsExactly(1, 2, 3)
            assertThat(partitionKeys(id)).containsOnly(id)
        }

        @Test
        fun `rejection is hidden from other users and stores a null reason in the event`() {
            val id = created(VALID)
            val response = review(id, "REJECT")
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(response.headers().firstValue("ETag")).hasValue("\"2\"")
            assertThat(json.readTree(response.body()).path("reviewStatus").asText()).isEqualTo("REJECTED")
            assertProblem(call("GET", "/api/v1/contents/$id", other), 404, "CONTENT_NOT_FOUND")
            assertThat(call("GET", "/api/v1/contents/$id", owner).statusCode()).isEqualTo(200)
            assertProblem(review(id, "APPROVE"), 409, "CONTENT_REVIEW_NOT_PENDING")
            val emitted = events(id)
            val event = emitted.last()
            assertThat(ContentEventContract.violations(REJECTED, event)).isEmpty()
            assertThat(event.path("type").asText()).isEqualTo(REJECTED)
            assertThat(event.path("data").path("version").asInt()).isEqualTo(2)
            assertThat(event.path("traceparent").asText()).isEqualTo(TRACEPARENT)
            assertThat(event.path("data").path("reasonCode").isNull).isTrue()
            assertThat(emitted.map { it.path("type").asText() }).containsExactly(REGISTERED, REJECTED)
            assertThat(emitted.map { it.path("data").path("version").asInt() }).containsExactly(1, 2)
            assertThat(partitionKeys(id)).containsOnly(id)
        }

        @Test
        fun `review requires admin scope and MFA and validates the contract request`() {
            val id = created(VALID)
            assertProblem(review(id, "APPROVE", token = null), 401, "AUTH_UNAUTHENTICATED")
            assertProblem(review(id, "APPROVE", token = owner), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertProblem(review(id, "APPROVE", token = reviewerWithoutMfa), 403, "AUTH_MFA_REQUIRED")
            assertProblem(review(newId().toString(), "APPROVE"), 404, "CONTENT_NOT_FOUND")
            assertFieldError(review(id, "PENDING"), "/decision", "ENUM")
            assertFieldError(review(id, "REJECT", reason = "\"OTHER\""), "/reasonCode", "UNSUPPORTED")
            assertFieldError(review(id, "APPROVE", key = null), "#/header/Idempotency-Key", "REQUIRED")
            assertThat(events(id)).hasSize(1)
        }

        @Test
        fun `concurrent retries with one Idempotency-Key replay the first review`() {
            val id = created(VALID)
            val key = newId().toString()
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val attempts =
                    List(2) {
                        executor.submit<HttpResponse<String>> {
                            ready.countDown()
                            start.await()
                            review(id, "APPROVE", key)
                        }
                    }
                assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue()
                start.countDown()
                val (first, retry) = attempts.map { it.get(20, TimeUnit.SECONDS) }
                assertThat(first.statusCode()).describedAs(first.body()).isEqualTo(200)
                assertThat(retry.statusCode()).describedAs(retry.body()).isEqualTo(200)
                assertThat(json.readTree(first.body()).path("reviewStatus").asText()).isEqualTo("APPROVED")
                assertThat(retry.body()).isEqualTo(first.body())
                assertThat(first.headers().firstValue("ETag")).hasValue("\"2\"")
                assertThat(retry.headers().firstValue("ETag")).isEqualTo(first.headers().firstValue("ETag"))
                assertThat(events(id).map { it.path("type").asText() }).containsExactly(REGISTERED, APPROVED)
            } finally {
                executor.shutdownNow()
            }
        }

        @Test
        fun `a service token with review scope cannot change review state`() {
            val id = created(VALID)
            val path = "/api/v1/contents/$id"
            val before = call("GET", path, owner)
            assertThat(before.statusCode()).isEqualTo(200)
            val pending = json.readTree(before.body())
            assertThat(pending.path("reviewStatus").asText()).isEqualTo("PENDING")

            val service = MockIssuer.service("web-bff", "content.review:manage")
            assertProblem(review(id, "APPROVE", token = service), 403, "AUTH_FORBIDDEN")

            val after = call("GET", path, owner)
            assertThat(after.statusCode()).isEqualTo(200)
            assertThat(json.readTree(after.body())).isEqualTo(pending)
            assertThat(after.headers().firstValue("ETag")).isEqualTo(before.headers().firstValue("ETag"))
            assertThat(events(id).map { it.path("type").asText() }).containsExactly(REGISTERED)
        }

        @Test
        fun `concurrent conflicting review decisions emit exactly one event`() {
            val id = created(VALID)
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val results =
                    listOf("APPROVE", "REJECT").map { decision ->
                        executor.submit<Int> {
                            start.await()
                            review(id, decision).statusCode()
                        }
                    }
                start.countDown()
                assertThat(results.map { it.get(20, TimeUnit.SECONDS) }).containsExactlyInAnyOrder(200, 409)
                assertThat(events(id)).hasSize(2)
            } finally {
                executor.shutdownNow()
            }
        }

        private fun review(
            id: String,
            decision: String,
            key: String? = newId().toString(),
            token: String? = reviewer,
            reason: String = "null",
        ) = call(
            "POST",
            "/api/v1/contents/$id/review-decisions",
            token,
            """{"decision":"$decision","reasonCode":$reason}""",
            headers =
                buildMap {
                    put("traceparent", TRACEPARENT)
                    if (key != null) put("Idempotency-Key", key)
                },
        )

        private fun created(body: String): String {
            val response = register(body)
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(201)
            return json.readTree(response.body()).path("contentId").asText()
        }

        private fun register(
            body: String,
            token: String = owner,
            key: String? = newId().toString(),
        ): HttpResponse<String> {
            val headers =
                buildMap {
                    put("traceparent", TRACEPARENT)
                    if (key != null) put("Idempotency-Key", key)
                }
            return call("POST", "/api/v1/contents", token, body, headers = headers)
        }

        private fun patch(
            id: String,
            body: String,
            token: String = owner,
            ifMatch: String? = null,
        ) = call(
            "PATCH",
            "/api/v1/contents/$id",
            token,
            body,
            MERGE_PATCH,
            ifMatch?.let { mapOf("If-Match" to it) }.orEmpty(),
        )

        private fun setReviewStatus(
            id: String,
            status: String,
        ) {
            db
                .sql("UPDATE content SET review_status = ? WHERE id = ?::uuid")
                .params(status, id)
                .update()
        }

        private fun events(id: String): List<JsonNode> =
            db
                .sql("SELECT payload FROM outbox_event WHERE partition_key = ? ORDER BY sequence_number")
                .param(id)
                .query(String::class.java)
                .list()
                .map(json::readTree)

        private fun partitionKeys(id: String): List<String> =
            db
                .sql("SELECT partition_key FROM outbox_event WHERE payload::jsonb -> 'data' ->> 'contentId' = ?")
                .param(id)
                .query { row, _ -> row.getString("partition_key") }
                .list()

        private fun assertFieldError(
            response: HttpResponse<String>,
            pointer: String,
            code: String,
        ) {
            assertProblem(response, 400, "VALIDATION_FAILED")
            val errors =
                json.readTree(response.body()).path("errors").map { error ->
                    error.path("pointer").asText() to error.path("code").asText()
                }
            assertThat(errors).contains(pointer to code)
        }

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

        @Suppress("LongParameterList")
        private fun call(
            method: String,
            path: String,
            token: String?,
            body: String? = null,
            contentType: String = "application/json",
            headers: Map<String, String> = emptyMap(),
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(20))
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
            if (body != null) request.header("Content-Type", contentType)
            if (token != null) request.header("Authorization", "Bearer $token")
            headers.forEach(request::header)
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private const val RW = "content.catalog:read content.catalog:write"
            private const val MERGE_PATCH = "application/merge-patch+json"
            private const val REGISTERED = "content.catalog.item-registered.v2"
            private const val APPROVED = "content.catalog.item-approved.v2"
            private const val REJECTED = "content.catalog.item-rejected.v2"
            private const val UPDATED = "content.catalog.item-updated.v1"
            private const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            private const val VALID = """{"categoryKey":"movie","title":"유효"}"""
            private const val BASE = """"categoryKey":"movie","title":"t""""
            private const val THREADS = 8

            @JvmStatic
            fun invalidBodies(): List<Arguments> =
                listOf(
                    arguments("""{"title":"t"}""", "/categoryKey", "REQUIRED"),
                    arguments("""{"categoryKey":"Movie","title":"t"}""", "/categoryKey", "PATTERN"),
                    arguments("""{"categoryKey":"movie"}""", "/title", "REQUIRED"),
                    arguments("""{"categoryKey":"movie","title":""}""", "/title", "LENGTH"),
                    arguments("""{"categoryKey":"movie","title":"${"가".repeat(201)}"}""", "/title", "LENGTH"),
                    arguments("""{"categoryKey":"movie","title":"a\u0000b"}""", "/title", "CHARACTER"),
                    arguments("""{"categoryKey":"movie","title":7}""", "/title", "TYPE"),
                    arguments("""{"categoryKey":"movie","title":"t","description":3}""", "/description", "TYPE"),
                    arguments("""{"categoryKey":"movie","title":"t","parentId":"not-uuid"}""", "/parentId", "PATTERN"),
                    arguments("""{$BASE,"releaseDate":"2026-02-30"}""", "/releaseDate", "FORMAT"),
                    arguments("""{$BASE,"releaseDate":"20260101"}""", "/releaseDate", "FORMAT"),
                    arguments("""{"categoryKey":"movie","title":"t","visibility":"FRIENDS"}""", "/visibility", "ENUM"),
                    arguments("""{"categoryKey":"movie","title":"t","attributes":[]}""", "/attributes", "TYPE"),
                    arguments("""{$BASE,"attributes":{"Bad":1}}""", "/attributes/Bad", "PATTERN"),
                    arguments("""{"categoryKey":"movie","title":"t","attributes":{"a":{}}}""", "/attributes/a", "TYPE"),
                    arguments("""{"categoryKey":"movie","title":"t","tags":["#드라마"]}""", "/tags/0", "PATTERN"),
                    arguments("""{"categoryKey":"movie","title":"t","tags":["a","a"]}""", "/tags/1", "DUPLICATE"),
                    arguments("""{"categoryKey":"movie","title":"t","tags":"드라마"}""", "/tags", "TYPE"),
                    arguments("""{$BASE,"reviewStatus":"APPROVED"}""", "/reviewStatus", "UNKNOWN_PROPERTY"),
                    arguments("""{"categoryKey":"movie","title":"t","version":3}""", "/version", "UNKNOWN_PROPERTY"),
                    arguments("[]", "", "TYPE"),
                )

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
