package com.github.teamjegl.content.external

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.teamjegl.content.MockIssuer
import com.github.teamjegl.content.OpenApiContract
import com.github.teamjegl.content.TestDatabase
import com.github.teamjegl.content.shared.domain.newId
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExternalProviderRateLimitApiTest
    @Autowired
    constructor(
        @LocalServerPort private val port: Int,
    ) {
        private val json = ObjectMapper()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

        @BeforeEach
        fun resetMocks() {
            tmdbServer.resetAll()
            musicBrainzServer.resetAll()
        }

        @Test
        fun `search, detail and import enforce per-user rate limits with 429 and Retry-After`() {
            tmdbServer.stubFor(get(urlPathEqualTo("/search/movie")).willReturn(okJson(TMDB_SEARCH_JSON)))
            tmdbServer.stubFor(get(urlPathEqualTo("/movie/701")).willReturn(okJson(tmdbDetailJson(701))))
            tmdbServer.stubFor(get(urlPathEqualTo("/movie/702")).willReturn(okJson(tmdbDetailJson(702))))

            val userA = MockIssuer.user(RW)
            val userB = MockIssuer.user(RW)
            val searchBase = "/api/v1/external-providers/tmdb/search?categoryKey=movie&query="

            // Search limit = 2 per user.
            assertThat(call("GET", "${searchBase}a", userA).statusCode()).isEqualTo(200)
            assertThat(call("GET", "${searchBase}b", userA).statusCode()).isEqualTo(200)
            assertRateLimited(call("GET", "${searchBase}c", userA))
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/search/movie")))).hasSize(2)

            // Another user has an independent bucket.
            assertThat(call("GET", "${searchBase}c", userB).statusCode()).isEqualTo(200)

            // Detail limit = 2 per user.
            val detailPath = "/api/v1/external-providers/tmdb/items/movie:701"
            assertThat(call("GET", detailPath, userA).statusCode()).isEqualTo(200)
            assertThat(call("GET", detailPath, userA).statusCode()).isEqualTo(200)
            assertRateLimited(call("GET", detailPath, userA))
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/701")))).hasSize(2)

            // Import limit = 1 per user; idempotent replay bypasses rate limit.
            val importKey = newId().toString()
            val firstImport = importTmdb(userA, 701, importKey)
            assertThat(firstImport.statusCode()).describedAs(firstImport.body()).isEqualTo(201)
            assertThat(importTmdb(userA, 701, importKey).statusCode()).isEqualTo(201)

            val importLimited = importTmdb(userA, 702, newId().toString())
            assertRateLimited(importLimited)
            assertThat(tmdbServer.findAll(getRequestedFor(urlPathEqualTo("/movie/702")))).isEmpty()
        }

        @Test
        fun `musicbrainz throttle fails fast with 503 when wait exceeds max-wait-ms`() {
            val mbid = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
            musicBrainzServer.stubFor(
                get(urlPathEqualTo("/release-group"))
                    .willReturn(
                        okJson(
                            """{"count":1,"release-groups":[{"id":"$mbid","title":"Album","primary-type":"Album"}]}""",
                        ),
                    ),
            )
            val userA = MockIssuer.user(RW)
            val userB = MockIssuer.user(RW)
            val path = "/api/v1/external-providers/musicbrainz/search?query=album&categoryKey=music"

            val first = call("GET", path, userA)
            assertThat(first.statusCode()).describedAs(first.body()).isEqualTo(200)

            // Second call needs ~2000ms > 50ms max-wait-ms -> immediate 503 without outbound call.
            val started = System.nanoTime()
            val second = call("GET", path, userB)
            val elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis()

            assertThat(second.statusCode()).describedAs(second.body()).isEqualTo(503)
            assertThat(second.headers().firstValue("Content-Type")).hasValue("application/problem+json")
            assertThat(second.headers().firstValue("Retry-After")).isPresent
            assertThat(OpenApiContract.violations("Problem", second.body())).isEmpty()
            assertThat(json.readTree(second.body()).path("code").asText()).isEqualTo("DEPENDENCY_UNAVAILABLE")
            assertThat(elapsedMs).isLessThan(1500L)
            assertThat(musicBrainzServer.findAll(getRequestedFor(urlPathEqualTo("/release-group")))).hasSize(1)
        }

        private fun importTmdb(
            token: String,
            movieId: Int,
            key: String,
        ) = call(
            "POST",
            "/api/v1/external-providers/tmdb/imports",
            token,
            """{"externalId":"movie:$movieId"}""",
            headers = mapOf("Idempotency-Key" to key),
        )

        private fun assertRateLimited(response: HttpResponse<String>) {
            assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(429)
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json")
            val retryAfter =
                response
                    .headers()
                    .firstValue("Retry-After")
                    .orElse(null)
                    ?.toLongOrNull()
            assertThat(retryAfter).isNotNull().isGreaterThanOrEqualTo(1L)
            assertThat(OpenApiContract.violations("Problem", response.body())).isEmpty()
            assertThat(json.readTree(response.body()).path("code").asText()).isEqualTo("RATE_LIMITED")
        }

        private fun call(
            method: String,
            path: String,
            token: String,
            body: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(10))
                    .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
                    .header("Authorization", "Bearer $token")
            if (body != null) request.header("Content-Type", "application/json")
            headers.forEach(request::header)
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        companion object {
            private const val RW = "content.catalog:read content.catalog:write"
            private const val TMDB_SEARCH_JSON =
                """{"page":1,"total_results":1,"results":[{"id":701,"title":"Movie","genre_ids":[18]}]}"""
            private val tmdbServer = WireMockServer(options().dynamicPort()).apply { start() }
            private val musicBrainzServer = WireMockServer(options().dynamicPort()).apply { start() }

            private fun tmdbDetailJson(id: Int) =
                """
                {"id":$id,"title":"Movie $id","overview":"desc",
                 "release_date":"2024-01-01","genres":[{"id":18,"name":"드라마"}]}
                """.trimIndent()

            @JvmStatic
            @AfterAll
            fun stopMocks() {
                tmdbServer.stop()
                musicBrainzServer.stop()
            }

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("content.external.tmdb.base-url", tmdbServer::baseUrl)
                registry.add("content.external.musicbrainz.base-url", musicBrainzServer::baseUrl)
                registry.add("content.external.musicbrainz.min-interval-ms") { 2000 }
                registry.add("content.external.musicbrainz.max-wait-ms") { 50 }
                registry.add("content.external.rate-limit.window-seconds") { 60 }
                registry.add("content.external.rate-limit.search-max-requests") { 2 }
                registry.add("content.external.rate-limit.detail-max-requests") { 2 }
                registry.add("content.external.rate-limit.import-max-requests") { 1 }
            }
        }
    }
