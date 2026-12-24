package com.github.teamjegl.content.webfiction

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.event.ContentEventContract
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.webfiction.application.WebFictionWorkflowStore
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.ScrapingGuard
import com.github.teamjegl.content.webfiction.domain.VerificationMode
import com.github.teamjegl.content.webfiction.domain.VerificationStage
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
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebFictionWorkflowApiTest
    @Autowired
    constructor(
        private val workflowStore: WebFictionWorkflowStore,
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val user = MockIssuer.user(RW)
        private val other = MockIssuer.user(RW)
        private val reviewerId = newId()
        private val reviewer =
            MockIssuer.user(
                "$RW content.review:manage content.category:manage",
                mfa = true,
                overrides = mapOf("sub" to reviewerId.toString()),
            )

        @Test
        fun `webtoon and webnovel requests start in admin-only verification with ai precheck off`() {
            for (category in listOf("webtoon", "webnovel")) {
                val created =
                    register("""{"categoryKey":"$category","title":"유저 요청 $category","attributes":{"author":"작가"}}""")
                assertThat(created.statusCode()).describedAs(created.body()).isEqualTo(201)
                assertThat(OpenApiContract.violations("Content", created.body())).isEmpty()

                val body = json.readTree(created.body())
                val contentId = UUID.fromString(body.path("contentId").asText())
                assertThat(body.path("reviewStatus").asText()).isEqualTo("PENDING")
                assertThat(call("GET", "/api/v1/contents/$contentId", other).statusCode()).isEqualTo(404)

                val workflow = checkNotNull(workflowStore.find(contentId))
                assertThat(workflow.verificationMode).isEqualTo(VerificationMode.ADMIN_ONLY)
                assertThat(workflow.stage).isEqualTo(VerificationStage.AWAITING_ADMIN_REVIEW)
                assertThat(workflow.aiPrecheckStatus).isEqualTo(AiPrecheckStatus.DISABLED)
                assertThat(workflow.aiPrecheckedAt).isNull()
                assertThat(workflow.decidedBy).isNull()
            }
        }

        @Test
        fun `admin approval and rejection complete the web-fiction verification workflow`() {
            val approvedId =
                UUID.fromString(
                    json
                        .readTree(register("""{"categoryKey":"webtoon","title":"승인 대상 웹툰"}""").body())
                        .path("contentId")
                        .asText(),
                )
            val rejectedId =
                UUID.fromString(
                    json
                        .readTree(register("""{"categoryKey":"webnovel","title":"반려 대상 웹소설"}""").body())
                        .path("contentId")
                        .asText(),
                )

            assertThat(review(approvedId, "APPROVE", token = user).statusCode()).isEqualTo(403)
            val approved = review(approvedId, "APPROVE")
            assertThat(approved.statusCode()).describedAs(approved.body()).isEqualTo(200)
            assertThat(call("GET", "/api/v1/contents/$approvedId", other).statusCode()).isEqualTo(200)

            val approvedFlow = checkNotNull(workflowStore.find(approvedId))
            assertThat(approvedFlow.stage).isEqualTo(VerificationStage.ADMIN_APPROVED)
            assertThat(approvedFlow.decidedBy?.id).isEqualTo(reviewerId)
            assertThat(approvedFlow.decidedAt).isNotNull()

            val rejected = review(rejectedId, "REJECT")
            assertThat(rejected.statusCode()).describedAs(rejected.body()).isEqualTo(200)
            assertThat(call("GET", "/api/v1/contents/$rejectedId", other).statusCode()).isEqualTo(404)

            val rejectedFlow = checkNotNull(workflowStore.find(rejectedId))
            assertThat(rejectedFlow.stage).isEqualTo(VerificationStage.ADMIN_REJECTED)
            assertThat(rejectedFlow.decidedBy?.id).isEqualTo(reviewerId)
        }

        @Test
        fun `subcategory under webtoon inherits admin-only web-fiction workflow`() {
            val subKey = "fantasy-webtoon-${newId().toString().takeLast(8)}"
            val createdCat =
                call(
                    "POST",
                    "/api/v1/categories",
                    reviewer,
                    """{"key":"$subKey","parentKey":"webtoon","names":{"ko-KR":"판타지 웹툰"}}""",
                )
            assertThat(createdCat.statusCode()).isEqualTo(201)

            val created = register("""{"categoryKey":"$subKey","title":"하위 웹툰 요청"}""")
            assertThat(created.statusCode()).isEqualTo(201)
            val id = UUID.fromString(json.readTree(created.body()).path("contentId").asText())
            val workflow = checkNotNull(workflowStore.find(id))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.ADMIN_ONLY)
            assertThat(workflow.stage).isEqualTo(VerificationStage.AWAITING_ADMIN_REVIEW)
        }

        @Test
        fun `scraping guard rejects scraping keys, platform urls, html dumps and scraping providers`() {
            val cases =
                listOf(
                    """{"categoryKey":"webtoon","title":"t","attributes":{"scrapeUrl":"https://example.com"}}""" to
                        "/attributes/scrapeUrl",
                    """{"categoryKey":"webnovel","title":"t","attributes":{"src":"https://comic.naver.com/1"}}""" to
                        "/attributes/src",
                    """{"categoryKey":"webnovel","title":"t","description":"<html><body>copied</body></html>"}""" to
                        "/description",
                    """{"categoryKey":"webtoon","title":"t","description":"원문 https://page.kakao.com/1"}""" to
                        "/description",
                    """{"categoryKey":"webtoon","title":"t","externalIds":[{"provider":"naver-webtoon","id":"1"}]}""" to
                        "/externalIds/0",
                    """{"categoryKey":"webnovel","title":"t","externalIds":[{"provider":"ex","id":"https://a"}]}""" to
                        "/externalIds/0",
                )
            for ((body, pointer) in cases) {
                val response = register(body)
                assertScrapingForbidden(response, pointer)
            }
        }

        @Test
        fun `scraping guard also blocks patch attempts on existing web-fiction content`() {
            val created = register("""{"categoryKey":"webtoon","title":"정상 웹툰"}""")
            assertThat(created.statusCode()).isEqualTo(201)
            val id = json.readTree(created.body()).path("contentId").asText()

            val patchedAttr = patch(id, """{"attributes":{"crawlTarget":"https://ridibooks.com/books/1"}}""")
            assertScrapingForbidden(patchedAttr, "/attributes/crawlTarget")

            val patchedDesc = patch(id, """{"description":"<script>alert(1)</script>"}""")
            assertScrapingForbidden(patchedDesc, "/description")
        }

        @Test
        fun `moving approved content into webtoon or webnovel resets status to PENDING and aligns workflow`() {
            val movie = register("""{"categoryKey":"movie","title":"일반 영화"}""")
            assertThat(movie.statusCode()).isEqualTo(201)
            val id = UUID.fromString(json.readTree(movie.body()).path("contentId").asText())

            assertThat(review(id, "APPROVE").statusCode()).isEqualTo(200)
            assertThat(call("GET", "/api/v1/contents/$id", other).statusCode()).isEqualTo(200)

            // Moving an APPROVED non-web-fiction item to webtoon must revert it to PENDING.
            val moved = patch(id.toString(), """{"categoryKey":"webtoon"}""")
            assertThat(moved.statusCode()).describedAs(moved.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Content", moved.body())).isEmpty()
            val movedBody = json.readTree(moved.body())
            assertThat(movedBody.path("categoryKey").asText()).isEqualTo("webtoon")
            assertThat(movedBody.path("reviewStatus").asText()).isEqualTo("PENDING")
            assertThat(call("GET", "/api/v1/contents/$id", other).statusCode()).isEqualTo(404)

            val workflow = checkNotNull(workflowStore.find(id))
            assertThat(workflow.verificationMode).isEqualTo(VerificationMode.ADMIN_ONLY)
            assertThat(workflow.stage).isEqualTo(VerificationStage.AWAITING_ADMIN_REVIEW)
            assertThat(workflow.decidedBy).isNull()
            assertThat(workflow.decidedAt).isNull()

            val updatedEvent = events(id.toString()).last()
            assertThat(ContentEventContract.violations(UPDATED, updatedEvent)).isEmpty()
            assertThat(updatedEvent.at("/data/reviewStatus").asText()).isEqualTo("PENDING")
            assertThat(updatedEvent.at("/data/changedFields").map { it.asText() }).containsExactly("categoryKey")

            // Admin approves again, then moving webtoon -> webnovel also reverts to PENDING.
            assertThat(review(id, "APPROVE").statusCode()).isEqualTo(200)
            assertThat(checkNotNull(workflowStore.find(id)).stage).isEqualTo(VerificationStage.ADMIN_APPROVED)

            val switched = patch(id.toString(), """{"categoryKey":"webnovel"}""")
            assertThat(switched.statusCode()).describedAs(switched.body()).isEqualTo(200)
            assertThat(json.readTree(switched.body()).path("reviewStatus").asText()).isEqualTo("PENDING")
            val resetWorkflow = checkNotNull(workflowStore.find(id))
            assertThat(resetWorkflow.stage).isEqualTo(VerificationStage.AWAITING_ADMIN_REVIEW)
            assertThat(resetWorkflow.decidedBy).isNull()
            assertThat(resetWorkflow.decidedAt).isNull()
        }

        @Test
        fun `moving rejected content into webtoon or webnovel keeps REJECTED status without requeuing`() {
            // Case 1: REJECTED non-web-fiction content moved into webtoon stays REJECTED without workflow creation.
            val movie = register("""{"categoryKey":"movie","title":"반려된 일반 콘텐츠"}""")
            assertThat(movie.statusCode()).isEqualTo(201)
            val movieId = UUID.fromString(json.readTree(movie.body()).path("contentId").asText())
            assertThat(review(movieId, "REJECT").statusCode()).isEqualTo(200)

            val movedMovie = patch(movieId.toString(), """{"categoryKey":"webtoon"}""")
            assertThat(movedMovie.statusCode()).describedAs(movedMovie.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("Content", movedMovie.body())).isEmpty()
            val movedMovieBody = json.readTree(movedMovie.body())
            assertThat(movedMovieBody.path("categoryKey").asText()).isEqualTo("webtoon")
            assertThat(movedMovieBody.path("reviewStatus").asText()).isEqualTo("REJECTED")
            assertThat(call("GET", "/api/v1/contents/$movieId", other).statusCode()).isEqualTo(404)
            assertThat(workflowStore.find(movieId)).isNull()

            val movieEvent = events(movieId.toString()).last()
            assertThat(ContentEventContract.violations(UPDATED, movieEvent)).isEmpty()
            assertThat(movieEvent.at("/data/reviewStatus").asText()).isEqualTo("REJECTED")

            // Case 2: REJECTED webtoon moved into webnovel stays REJECTED and preserves ADMIN_REJECTED workflow.
            val webtoon = register("""{"categoryKey":"webtoon","title":"반려된 웹툰"}""")
            assertThat(webtoon.statusCode()).isEqualTo(201)
            val webtoonId = UUID.fromString(json.readTree(webtoon.body()).path("contentId").asText())
            assertThat(review(webtoonId, "REJECT").statusCode()).isEqualTo(200)
            val originalFlow = checkNotNull(workflowStore.find(webtoonId))
            assertThat(originalFlow.stage).isEqualTo(VerificationStage.ADMIN_REJECTED)

            val movedWebtoon = patch(webtoonId.toString(), """{"categoryKey":"webnovel"}""")
            assertThat(movedWebtoon.statusCode()).describedAs(movedWebtoon.body()).isEqualTo(200)
            val movedWebtoonBody = json.readTree(movedWebtoon.body())
            assertThat(movedWebtoonBody.path("categoryKey").asText()).isEqualTo("webnovel")
            assertThat(movedWebtoonBody.path("reviewStatus").asText()).isEqualTo("REJECTED")
            assertThat(call("GET", "/api/v1/contents/$webtoonId", other).statusCode()).isEqualTo(404)

            val preservedFlow = checkNotNull(workflowStore.find(webtoonId))
            assertThat(preservedFlow.stage).isEqualTo(VerificationStage.ADMIN_REJECTED)
            assertThat(preservedFlow.decidedBy).isEqualTo(originalFlow.decidedBy)
            assertThat(preservedFlow.decidedAt).isEqualTo(originalFlow.decidedAt)

            // Neither rejected item re-enters the PENDING admin review queue.
            val pendingQueue = call("GET", "/api/v1/content-reviews?status=PENDING&size=100", reviewer)
            assertThat(pendingQueue.statusCode()).describedAs(pendingQueue.body()).isEqualTo(200)
            val queuedIds = json.readTree(pendingQueue.body()).path("items").map { it.path("contentId").asText() }
            assertThat(queuedIds).doesNotContain(movieId.toString(), webtoonId.toString())
        }

        @Test
        fun `scraping guard applies only to webtoon and webnovel, allowing normal movie and book records`() {
            // Reviewer reproduction (1): movie description mentioning kakaopage.com is allowed.
            val movie =
                register(
                    """{"categoryKey":"movie","title":"원작 영화","description":"원작은 kakaopage.com 연재작"}""",
                )
            assertThat(movie.statusCode()).describedAs(movie.body()).isEqualTo(201)
            val movieId = json.readTree(movie.body()).path("contentId").asText()
            val moviePatched = patch(movieId, """{"description":"원작은 comic.naver.com 연재작"}""")
            assertThat(moviePatched.statusCode()).describedAs(moviePatched.body()).isEqualTo(200)

            // Reviewer reproduction (2): book with ridibooks external ID is allowed.
            val bookKey = "ridi-${newId()}"
            val bookBody =
                """{"categoryKey":"book","title":"전자책",""" +
                    """"externalIds":[{"provider":"ridibooks","id":"$bookKey"}]}"""
            val book = register(bookBody)
            assertThat(book.statusCode()).describedAs(book.body()).isEqualTo(201)
            val bookId = json.readTree(book.body()).path("contentId").asText()

            // Moving a book containing blocked web-fiction markers into webtoon is still caught.
            val sneakingIntoWebtoon = patch(bookId, """{"categoryKey":"webtoon"}""")
            assertScrapingForbidden(sneakingIntoWebtoon, "/externalIds/0")
        }

        private fun events(id: String) =
            db
                .sql("SELECT payload FROM outbox_event WHERE partition_key = ? ORDER BY sequence_number")
                .param(id)
                .query(String::class.java)
                .list()
                .map(json::readTree)

        private fun assertScrapingForbidden(
            response: HttpResponse<String>,
            expectedPointer: String,
        ) {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(400)
            assertThat(OpenApiContract.violations("Problem", response.body())).isEmpty()
            val errors =
                json.readTree(response.body()).path("errors").map {
                    it.path("pointer").asText() to it.path("code").asText()
                }
            assertThat(errors).contains(expectedPointer to ScrapingGuard.CODE)
        }

        private fun register(body: String) =
            call(
                "POST",
                "/api/v1/contents",
                user,
                body,
                headers = mapOf("Idempotency-Key" to newId().toString()),
            )

        private fun patch(
            id: String,
            body: String,
        ) = call("PATCH", "/api/v1/contents/$id", user, body, contentType = "application/merge-patch+json")

        private fun review(
            id: UUID,
            decision: String,
            token: String = reviewer,
        ) = call(
            "POST",
            "/api/v1/contents/$id/review-decisions",
            token,
            """{"decision":"$decision","reasonCode":null}""",
            headers = mapOf("Idempotency-Key" to newId().toString()),
        )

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
                    .header("Authorization", "Bearer $token")
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
            if (body != null) request.header("Content-Type", contentType)
            headers.forEach(request::header)
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private const val RW = "content.catalog:read content.catalog:write"
            private const val UPDATED = "content.catalog.item-updated.v1"

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
