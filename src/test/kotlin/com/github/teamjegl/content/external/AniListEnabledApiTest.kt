package com.github.teamjegl.content.external

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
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

/**
 * Verifies AniList detail-only non-persisted behavior when explicitly enabled via feature flag (D-V41-112, Duet-D18).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AniListEnabledApiTest
    @Autowired
    constructor(
        private val db: JdbcClient,
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val user = MockIssuer.user("content.catalog:read content.catalog:write")

        @BeforeEach
        fun resetMock() {
            aniListServer.resetAll()
        }

        @Test
        fun `when enabled, anilist returns detail with no-store and writes nothing to database`() {
            aniListServer.stubFor(
                post(anyUrl())
                    .withRequestBody(containing("154587"))
                    .willReturn(okJson(ANILIST_DETAIL_JSON)),
            )
            val contentBefore = count("content")
            val externalBefore = count("content_external_id")
            val outboxBefore = count("outbox_event")

            val response = call("GET", "/api/v1/external-providers/anilist/items/154587")
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
            assertThat(OpenApiContract.violations("ExternalContentDetail", response.body())).isEmpty()
            assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store")

            val body = json.readTree(response.body())
            assertThat(body.path("provider").asText()).isEqualTo("anilist")
            assertThat(body.path("externalId").asText()).isEqualTo("154587")
            assertThat(body.path("categoryKey").asText()).isEqualTo("animation")
            assertThat(body.path("persisted").asBoolean()).isFalse()
            assertThat(body.path("releaseDate").asText()).isEqualTo("2023-09-29")
            assertThat(body.at("/attributes/episodes").asInt()).isEqualTo(28)
            assertThat(body.path("tags").map { it.asText() }).containsExactly("Adventure", "Drama", "Fantasy")

            assertThat(count("content")).isEqualTo(contentBefore)
            assertThat(count("content_external_id")).isEqualTo(externalBefore)
            assertThat(count("outbox_event")).isEqualTo(outboxBefore)
        }

        @Test
        fun `even when enabled, anilist forbids search and import without outbound calls`() {
            val search = call("GET", "/api/v1/external-providers/anilist/search?query=frieren")
            assertThat(search.statusCode()).isEqualTo(422)
            assertThat(json.readTree(search.body()).path("code").asText()).isEqualTo("EXTERNAL_PROVIDER_DETAIL_ONLY")

            val imported =
                call(
                    "POST",
                    "/api/v1/external-providers/anilist/imports",
                    """{"externalId":"154587"}""",
                    headers = mapOf("Idempotency-Key" to newId().toString()),
                )
            assertThat(imported.statusCode()).isEqualTo(422)
            assertThat(json.readTree(imported.body()).path("code").asText()).isEqualTo("EXTERNAL_PROVIDER_NOT_STORABLE")
            assertThat(aniListServer.findAll(postRequestedFor(anyUrl()))).isEmpty()
        }

        @Test
        fun `anilist maps missing media and graphql errors cleanly`() {
            val notFoundBody = """{"data":{"Media":null},"errors":[{"status":404,"message":"Not Found"}]}"""
            aniListServer.stubFor(
                post(anyUrl()).withRequestBody(containing("999999")).willReturn(okJson(notFoundBody)),
            )
            val missing = call("GET", "/api/v1/external-providers/anilist/items/999999")
            assertThat(missing.statusCode()).isEqualTo(404)
            assertThat(json.readTree(missing.body()).path("code").asText()).isEqualTo("EXTERNAL_CONTENT_NOT_FOUND")

            val errorBody = """{"data":{"Media":null},"errors":[{"status":500,"message":"Upstream error"}]}"""
            aniListServer.stubFor(
                post(anyUrl()).withRequestBody(containing("777777")).willReturn(okJson(errorBody)),
            )
            val failed = call("GET", "/api/v1/external-providers/anilist/items/777777")
            assertThat(failed.statusCode()).isEqualTo(503)
            assertThat(json.readTree(failed.body()).path("code").asText()).isEqualTo("DEPENDENCY_UNAVAILABLE")
        }

        private fun count(table: String): Long = db.sql("SELECT count(*) FROM $table").query(Long::class.java).single()

        private fun call(
            method: String,
            path: String,
            body: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer $user")
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
            if (body != null) request.header("Content-Type", "application/json")
            headers.forEach(request::header)
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private val aniListServer = WireMockServer(options().dynamicPort()).apply { start() }

            private val ANILIST_DETAIL_JSON =
                """
                {
                  "data": {
                    "Media": {
                      "id": 154587,
                      "title": {
                        "native": "葬送のフリーレン",
                        "romaji": "Sousou no Frieren",
                        "english": "Frieren: Beyond Journey's End"
                      },
                      "description": "상세 화면 비저장 조회 테스트 설명",
                      "episodes": 28,
                      "format": "TV",
                      "status": "FINISHED",
                      "seasonYear": 2023,
                      "startDate": {"year": 2023, "month": 9, "day": 29},
                      "genres": ["Adventure", "Drama", "Fantasy"]
                    }
                  }
                }
                """.trimIndent()

            @JvmStatic
            @AfterAll
            fun stopMock() {
                aniListServer.stop()
            }

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("content.external.anilist.enabled") { true }
                registry.add("content.external.anilist.base-url", aniListServer::baseUrl)
            }
        }
    }
