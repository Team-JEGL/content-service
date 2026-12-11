package com.github.teamjegl.content.tag

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import com.github.teamjegl.content.shared.web.CATALOG_READ
import com.github.teamjegl.content.shared.web.REVIEW_MANAGE
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.SqlArrayValue
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.UUID

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TagApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val viewer = newId()
        private val read = MockIssuer.user(CATALOG_READ, overrides = mapOf("sub" to viewer.toString()))

        @BeforeEach
        fun clearContent() {
            db.sql("DELETE FROM content").update()
        }

        @Test
        fun `uses distinct visible content counts for readers owners and MFA reviewers`() {
            seed("trail", "trail", "trail-public")
            seed("trail")
            seed("trail", "trail-own", owner = viewer, status = "PENDING", visibility = "PRIVATE")
            seed("trail", "trail-private", visibility = "PRIVATE")
            seed("trail", "trail-pending", status = "PENDING")
            seed("trail", "trail-rejected", status = "REJECTED")
            seed("trail", "trail-group", owner = viewer, ownerType = "GROUP", visibility = "PRIVATE")

            val visible = arrayOf("trail" to 3L, "trail-own" to 1L, "trail-public" to 1L)
            assertThat(items("trail")).containsExactly(*visible)
            assertThat(items("trail", "&limit=1")).containsExactly("trail" to 3L)
            val scopes = "$CATALOG_READ $REVIEW_MANAGE"
            val noMfa = MockIssuer.user(scopes, overrides = mapOf("sub" to viewer.toString()))
            assertThat(items("trail", token = noMfa)).containsExactly(*visible)
            assertThat(items("trail", token = MockIssuer.user(scopes, mfa = true))).containsExactly(
                "trail" to 7L,
                "trail-group" to 1L,
                "trail-own" to 1L,
                "trail-pending" to 1L,
                "trail-private" to 1L,
                "trail-public" to 1L,
                "trail-rejected" to 1L,
            )
        }

        @Test
        fun `matches literal case sensitive prefixes without trimming`() {
            seed("a%_\\trail", "axY\\trail", "A%_\\trail", "a b")
            assertThat(items("a%_\\")).containsExactly("a%_\\trail" to 1L)
            assertThat(items("a ")).containsExactly("a b" to 1L)
            assertThat(items("missing")).isEmpty()
        }

        @Test
        fun `default limit is twenty and the maximum limit is accepted`() {
            val tags = (1..21).map { "tag-" + it.toString().padStart(2, '0') }
            tags.chunked(20).forEach { seed(*it.toTypedArray()) }
            assertThat(items("tag-")).containsExactlyElementsOf(tags.take(20).map { it to 1L })
            assertThat(items("tag-", "&limit=100")).containsExactlyElementsOf(tags.map { it to 1L })
        }

        @Test
        fun `requires catalog read on a user token and validates query parameters`() {
            assertProblem(get("?prefix=a", null), 401, "AUTH_UNAUTHENTICATED")
            assertProblem(get("?prefix=a", MockIssuer.user(REVIEW_MANAGE, mfa = true)), 403, "AUTH_INSUFFICIENT_SCOPE")
            assertProblem(get("?prefix=a", MockIssuer.service("web-bff", CATALOG_READ)), 403, "AUTH_FORBIDDEN")
            listOf("", "?prefix=", "?prefix=a&limit=0", "?prefix=a&limit=101", "?prefix=a&limit=no").forEach {
                assertProblem(get(it), 400, "VALIDATION_FAILED")
            }
        }

        private fun seed(
            vararg tags: String,
            owner: UUID = newId(),
            ownerType: String = "USER",
            status: String = "APPROVED",
            visibility: String = "PUBLIC",
        ) {
            db
                .sql(
                    """
                    INSERT INTO content (id, category_key, title, attributes, visibility, review_status,
                        registered_by_type, registered_by_id, version, created_at, updated_at, tags)
                    VALUES (:id, 'movie', 'tagged item', '{}'::jsonb, :visibility, :status, :ownerType, :owner, 1,
                        now(), now(), :tags)
                    """.trimIndent(),
                ).param("id", newId())
                .param("visibility", visibility)
                .param("status", status)
                .param("ownerType", ownerType)
                .param("owner", owner)
                .param("tags", SqlArrayValue("text", *tags))
                .update()
        }

        private fun items(
            prefix: String,
            query: String = "",
            token: String = read,
        ): List<Pair<String, Long>> {
            val response = get("?prefix=${URLEncoder.encode(prefix, UTF_8)}$query", token)
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("TagList", response.body())).isEmpty()
            return json.readTree(response.body()).path("items").map {
                it.path("tag").asText() to it.path("usageCount").asLong()
            }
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
            query: String,
            token: String? = read,
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port/api/v1/tags$query"))
                    .timeout(Duration.ofSeconds(20))
            if (token != null) request.header("Authorization", "Bearer $token")
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("spring.flyway.init-sqls") { "CREATE SCHEMA IF NOT EXISTS tag_test" }
                registry.add("spring.flyway.default-schema") { "tag_test" }
                registry.add("spring.datasource.hikari.connection-init-sql") { "SET search_path TO tag_test" }
            }
        }
    }
