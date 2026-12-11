package com.github.teamjegl.content.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.web.REVIEW_MANAGE
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContentReviewQueueApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val admin = MockIssuer.user(REVIEW_MANAGE, mfa = true)

        @BeforeEach
        fun clearQueue() {
            db.sql("DELETE FROM content").update()
        }

        @Test
        fun `queue requires a user with review scope and MFA`() {
            assertProblem(get(token = null), 401, "AUTH_UNAUTHENTICATED")
            val wrongScope = get(token = MockIssuer.user("content.category:manage", mfa = true))
            assertProblem(wrongScope, 403, "AUTH_INSUFFICIENT_SCOPE")
            assertThat(wrongScope.headers().firstValue("WWW-Authenticate"))
                .hasValue("Bearer error=\"insufficient_scope\", scope=\"$REVIEW_MANAGE\"")
            assertProblem(get(token = MockIssuer.user(REVIEW_MANAGE)), 403, "AUTH_MFA_REQUIRED")
            assertProblem(get(token = MockIssuer.service("web-bff", REVIEW_MANAGE)), 403, "AUTH_FORBIDDEN")
            page()
        }

        @Test
        fun `default pending queue and explicit filters return only matching content`() {
            val pending = seed(1, "PENDING", "2026-01-01")
            val approved = seed(2, "APPROVED", "2026-01-01")
            val rejected = seed(3, "REJECTED", "2026-01-01")
            val default = page()
            assertThat(ids(default)).containsExactly(pending)
            val content = default.path("items").first()
            assertThat(content.path("visibility").asText()).isEqualTo("PRIVATE")
            assertMetadata(default, 0, 20, 1, 1)
            assertThat(page("?status=PENDING")).isEqualTo(default)
            assertThat(ids(page("?status=APPROVED"))).containsExactly(approved)
            assertThat(ids(page("?status=REJECTED"))).containsExactly(rejected)
        }

        @Test
        fun `pages use oldest creation time then ascending id and keep filtered totals beyond the last page`() {
            val last = seed(4, "PENDING", "2026-02-02")
            val tiedSecond = seed(suffix = 6, "PENDING", "2026-02-01")
            val first = seed(7, "PENDING", "2026-01-31")
            val tiedFirst = seed(5, "PENDING", "2026-02-01")
            seed(suffix = 8, "APPROVED", "2026-01-30")

            val firstPage = page("?size=2")
            assertThat(ids(firstPage)).containsExactly(first, tiedFirst)
            assertMetadata(firstPage, 0, 2, 4, 2)

            val secondPage = page("?page=1&size=2")
            assertThat(ids(secondPage)).containsExactly(tiedSecond, last)
            assertMetadata(secondPage, 1, 2, 4, 2)

            val beyond = page("?page=2147483647&size=100")
            assertThat(ids(beyond)).isEmpty()
            assertMetadata(beyond, Int.MAX_VALUE, 100, 4, 1)

            val empty = page("?status=REJECTED&size=1")
            assertThat(ids(empty)).isEmpty()
            assertMetadata(empty, 0, 1, 0, 0)
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "page=-1",
                "page=2147483648",
                "page=no",
                "size=0",
                "size=101",
                "size=",
                "status=unknown",
                "status=",
            ],
        )
        fun `invalid query values return a contract problem`(query: String) {
            assertProblem(get("?$query"), 400, "VALIDATION_FAILED")
        }

        private fun seed(
            suffix: Int,
            status: String,
            date: String,
        ): String {
            val id = UUID.fromString("0195c000-0000-7000-8000-00000000000$suffix")
            db
                .sql(
                    """
                    INSERT INTO content (id, category_key, title, attributes, visibility, review_status,
                        registered_by_type, registered_by_id, version, created_at, updated_at)
                    VALUES (:id, 'movie', 'queue item', '{}'::jsonb, 'PRIVATE', :status, 'USER', :owner, 1,
                        CAST(:created AS timestamptz), CAST(:updated AS timestamptz))
                    """.trimIndent(),
                ).param("id", id)
                .param("status", status)
                .param("owner", newId())
                .param("created", "${date}T00:00:00Z")
                .param("updated", "2026-02-03T00:00:00Z")
                .update()
            return id.toString()
        }

        private fun page(query: String = ""): JsonNode {
            val response = get(query)
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ContentPage", response.body())).isEmpty()
            return json.readTree(response.body())
        }

        private fun ids(body: JsonNode) = body.path("items").map { it.path("contentId").asText() }

        private fun assertMetadata(
            body: JsonNode,
            number: Int,
            size: Int,
            totalElements: Int,
            totalPages: Int,
        ) {
            val metadata = body.path("page")
            assertThat(metadata.path("number").asInt()).isEqualTo(number)
            assertThat(metadata.path("size").asInt()).isEqualTo(size)
            assertThat(metadata.path("totalElements").asInt()).isEqualTo(totalElements)
            assertThat(metadata.path("totalPages").asInt()).isEqualTo(totalPages)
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

        private fun get(
            query: String = "",
            token: String? = admin,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/content-reviews$query"))
                    .timeout(Duration.ofSeconds(20))
            if (token != null) request.header("Authorization", "Bearer $token")
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("spring.flyway.init-sqls") { "CREATE SCHEMA IF NOT EXISTS review_queue_test" }
                registry.add("spring.flyway.default-schema") { "review_queue_test" }
                registry.add("spring.datasource.hikari.connection-init-sql") { "SET search_path TO review_queue_test" }
            }
        }
    }
